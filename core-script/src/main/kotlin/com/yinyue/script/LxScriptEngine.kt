package com.yinyue.script

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.AsyncFunctionBinding
import com.dokar.quickjs.binding.FunctionBinding
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

object Md5 {
    fun hex(input: String): String =
        MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

/**
 * 洛雪自定义源脚本引擎（Spike 版）。
 *
 * 事件模型对齐 lx-music-desktop preload.js（API 2.0.0）：
 * 脚本只在加载时执行一次，通过 lx.send('inited', {sources}) 声明能力，
 * 之后长驻响应 lx.on('request', handler)，handler 返回 Promise<string>。
 *
 * 桥接方式：Kotlin 注册少量全局 native 函数（__lx_*），
 * 由注入的 JS shim 组装出 window.lx 完整 API；请求经 async IIFE + await
 * 回传结果（quickjs-kt 的 evaluate 支持顶层 await 并驱动 Promise 作业）。
 *
 * 超时：用协程 withTimeout 打断 evaluate（quickjs-kt 支持取消中断死循环）。
 */
class LxScriptEngine(
    /** 域名白名单；空集合 = 不限制 */
    private val allowedHosts: Set<String> = emptySet(),
    /** 单次取链请求默认超时（v3.0：脚本级 8 秒） */
    private val defaultRequestTimeoutMs: Long = 8_000,
    private val initTimeoutMs: Long = 10_000,
    /** 脚本 console 输出回调（level, text）；默认丢弃，App 层接 Log 便于排查脚本问题 */
    private val consoleSink: (level: String, text: String) -> Unit = { _, _ -> },
    /** 脚本上报更新回调（原始 payload JSON）；App 层据此提示用户 */
    private val updateAlertSink: (payloadJson: String) -> Unit = {},
    /** 脚本持久化存储（v3.0 §3.2 localStorage）：App 层注入文件实现即可跨重启保留 */
    private val storage: LxStorage = LxMemoryStorage(),
) : AutoCloseable {

    private val gson = Gson()
    private var quickJs: QuickJs? = null
    private var pumpJob: Job? = null

    // 专用引擎线程（2026-11-17 SIGSEGV 第二根因，tombstone 实锤）：
    // QuickJS 的栈限（js_check_stack_overflow）按**运行时创建线程**的栈底计算；
    // 之前 create 与 evaluate 落在任意 Default 工作线程上，线程不同则栈区域不同，
    // 限值比对失效 → 深嵌套脚本解析时 js_parse_expr_binary 自递归直穿 guard page
    // （SEGV_ACCERR, "likely due to stack overflow"）。修复：create/evaluate/close
    // 全部钉死在同一个专用线程（64MB 栈），栈限基准与执行现场一致，QuickJS 自身
    // 的溢出检查恢复有效；顺带把 native 侧串行化成单线程语义（evalMutex 之上的
    // 第二道保险），并在 load 入口用 ScriptGuard 静态拒绝超深嵌套脚本（解析期
    // 崩溃无法兜底，唯一防线是拒绝执行）。
    private val engineExecutor = Executors.newSingleThreadExecutor(
        BigStackThreadFactory("lx-qjs-engine", ENGINE_STACK_BYTES),
    )
    private val engineDispatcher: CoroutineDispatcher = engineExecutor.asCoroutineDispatcher()

    /** 同一实例的求值串行化（请求与定时器泵并发时保护 QuickJS 单线程语义） */
    private val evalMutex = Mutex()
    private var initDeferred: CompletableDeferred<LxInitedPayload>? = null
    private val pendingResults = ConcurrentHashMap<Long, CompletableDeferred<String>>()
    private val idCounter = AtomicLong(1)

    /**
     * 晚到结果复用（2026-12-05 三 AVD 实锤，第 2 类"大部分触发 B 站兜底"最后一环）：
     *
     * 1010 手机版脚本单链 httpGet 超时 8s、成功链还要再做一次 ≤4s 的可播放性预检，
     * 因此一次 `musicUrl` 的**合法**耗时上限是 ~12s（首链失败后还要串行换下一条）。
     * 旧实现外层 `withTimeout(8s)` 与脚本单链超时**同值**：脚本刚超时、正要切下一条
     * 好链时被外层掐断，`pendingResults.remove(id)` 把已经/即将产出的结果一并丢弃；
     * 下一轮只能从头再发一次请求，于是日志出现「每轮 8s 超时 → 8 条候选全灭 → B 站兜底」，
     * 而 9s 后同一个 kw 请求 818ms 就成功（脚本内部已把坏链打入冷却）。
     *
     * 修复：外层超时不再等于脚本内部预算（见 [DEFAULT_REQUEST_TIMEOUT_MS]）；且超时后
     * **保留**在途请求，JS 侧迟到完成的结果按 (source, quality, musicInfo) 缓存
     * [LATE_RESULT_TTL_MS]，下一次同参数请求直接命中，不再重复打网络。
     */
    private data class LateResult(val url: String, val atMs: Long)

    /** 同参数在途请求：多轮编排（竞速/慢轮/收尾/救场）复用同一个 JS 请求，不重复打网络 */
    private data class PendingRequest(val deferred: CompletableDeferred<String>, val startedAtMs: Long)

    private val lateResults = ConcurrentHashMap<String, LateResult>()
    private val pendingByKey = ConcurrentHashMap<String, PendingRequest>()

    var header: LxScriptHeader? = null
        private set
    var initedPayload: LxInitedPayload? = null
        private set

    /** 脚本上报的更新信息（原始 JSON）；null = 未上报 */
    var reportedUpdateJson: String? = null
        private set

    val isLoaded: Boolean
        get() = quickJs != null

    /** 加载并初始化脚本；脚本必须在此期间 send(inited)，否则超时报错 */
    suspend fun load(
        script: String,
        scriptInfo: LxCurrentScriptInfo = LxCurrentScriptInfo(),
    ): LxInitedPayload {
        check(quickJs == null) { "engine already loaded" }
        // 不可信脚本静态预检（2026-11-17：超深嵌套社区脚本把 QuickJS 解析器栈打爆，
        // tombstone 实锤 js_parse_expr_binary 自递归；解析期崩溃无超时/锁可救，
        // 必须在进入 QuickJS 之前拒绝）——不合规直接抛，候选按失败处理。
        ScriptGuard.validate(script)
        header = LxScriptHeaderParser.parse(script)

        val deferred = CompletableDeferred<LxInitedPayload>()
        initDeferred = deferred
        // 哨兵先行：保证 QuickJS 实例计数恒 ≥ 1（否则并行 close 交叉会清空
        // 进程级 JNI 类缓存，见 companion 注释）
        ensureSentinel()
        val qjs = withContext(engineDispatcher) {
            withWriteGate {
                val instance = QuickJs.create(engineDispatcher)
                // QuickJS 内部栈上限：越限时 js_check_stack_overflow 抛 JS 异常而非
                // 穿透 guard page（ScriptGuard 之外的第二道解析/递归防线）
                runCatching { instance.maxStackSize = JS_MAX_STACK_BYTES }
                instance
            }
        }
        quickJs = qjs
        try {
            registerNatives(qjs, scriptInfo)
            // 附加 ";void 0" 使脚本完成值为 undefined，避免 evaluate<Unit> 的类型转换问题
            withContext(engineDispatcher) {
                withReadGate { qjs.evaluate<Unit>(shim(gson.toJson(scriptInfo)) + "\n;void 0") }
            }
            // rawScript：部分脚本读自身源码做自更新（落雪 currentScriptInfo.rawScript）
            runCatching {
                withContext(engineDispatcher) {
                    withReadGate { qjs.evaluate<Unit>("globalThis.__lx_script_info.rawScript = ${gson.toJson(script)};\n;void 0") }
                }
            }
            withContext(engineDispatcher) {
                withReadGate { qjs.evaluate<Unit>(script + "\n;void 0") }
            }
            // 定时器泵必须在等待 inited 前启动：部分脚本（统一音乐源等）用 setTimeout
            // 延迟发送 inited；旧实现等 inited 后才启动泵 → 永远等不到 → 10s 超时加载失败。
            // 脚本求值已完成，泵只按 300ms tick 驱动已登记的定时器，不会插队加载期求值。
            startTimerPump(qjs)
            val payload = withTimeout(initTimeoutMs) { deferred.await() }
            return payload
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    /**
     * 定时器泵：脚本用 setTimeout/setInterval 做延迟初始化与更新检查（星海音乐源等）。
     * JS 侧只登记，这里按 tick 驱动；与请求共用一把锁，避免同一实例并发求值。
     */
    private fun startTimerPump(qjs: QuickJs) {
        if (pumpJob != null) return
        pumpJob = CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            while (isActive) {
                delay(300)
                if (quickJs !== qjs) return@launch
                runCatching {
                    evalMutex.withLock {
                        withContext(engineDispatcher) {
                            withReadGate { qjs.evaluate<Int>("\n__lx_pump_timers()\n") }
                        }
                    }
                }
            }
        }
    }

    /**
     * 走脚本取播放链接：request({source, action:'musicUrl', info:{type, musicInfo}})
     * 返回值校验对齐 preload.js：必须 http(s) 且长度 ≤ 2048。
     */
    suspend fun resolveMusicUrl(
        source: String,
        quality: String,
        musicInfoJson: String,
        timeoutMs: Long = defaultRequestTimeoutMs,
    ): String {
        val qjs = quickJs ?: error("engine not loaded")
        val lateKey = listOf(source, quality, musicInfoJson).joinToString("\u0000")
        lateResults[lateKey]?.let { hit ->
            if (System.currentTimeMillis() - hit.atMs <= LATE_RESULT_TTL_MS) return hit.url
            lateResults.remove(lateKey, hit)
        }
        // 同参数请求在途 → 直接等它，不再提交第二份（2026-12-05 三 AVD 实锤：
        // 每轮编排都重发同一请求，脚本每次都要重新走 8s 超时 + 4s 预检，永远等不到结果）。
        val now = System.currentTimeMillis()
        pendingByKey[lateKey]?.let { pending ->
            if (now - pending.startedAtMs <= PENDING_MAX_AGE_MS) {
                return awaitPending(pending.deferred, timeoutMs)
            }
            pendingByKey.remove(lateKey, pending)
        }
        val deferred = CompletableDeferred<String>()
        val id = idCounter.getAndIncrement()
        val mine = PendingRequest(deferred, now)
        val raced = pendingByKey.putIfAbsent(lateKey, mine)
        if (raced != null) {
            return awaitPending(raced.deferred, timeoutMs)
        }
        pendingResults[id] = deferred
        // 结果无论是否被本次等待接走，都登记为"晚到可用"：本次已超时的情况下，
        // 下一轮同参数请求直接命中，避免"每轮重发 → 每轮再超时"的死亡螺旋。
        deferred.invokeOnCompletion { cause ->
            pendingResults.remove(id)
            pendingByKey.remove(lateKey, mine)
            if (cause == null) {
                runCatching {
                    rememberLateResult(lateKey, parseMusicUrlResult(deferred.getCompleted()))
                }
            }
        }
        val argsJson = gson.toJson(
            mapOf(
                "source" to source,
                "action" to "musicUrl",
                "info" to mapOf(
                    "type" to quality,
                    "musicInfo" to JsonParser.parseString(musicInfoJson),
                ),
            ),
        )
        val expr = """
            await (async () => {
              const r = await globalThis.__lx_dispatch_request($id, ${jStr(argsJson)});
              globalThis.__lx_report_result($id, JSON.stringify(r));
            })()
        """.trimIndent()
        val resultJson: String = try {
            withTimeout(timeoutMs) {
                // 提交段必须持 evalMutex（2026-11-16 SIGSEGV 根因，native 堆栈实锤）：
                // async IIFE 提交是同步 JS 执行（到第一个 await 挂起才返回），与定时器泵的
                // 持锁 tick 并发进入 libquickjs（非线程安全）→ js_regexp_test →
                // JS_ToStringInternal SIGSEGV（批量探测高密度 resolve 首次大量触发）。
                // 锁内只提交（async IIFE 挂起即返回），deferred.await 在锁外由泵 tick 推进——
                // 提交锁短暂释放后泵才能 tick，无死锁。
                evalMutex.withLock {
                    withContext(engineDispatcher) { withReadGate { qjs.evaluate<Unit>(expr) } }
                }
                deferred.await()
            }
        } catch (e: TimeoutCancellationException) {
            // 外部（编排预算）取消 ≠ 脚本超时：原样抛出，让上层区分"预算用完"与"脚本挂死"，
            // 也避免把 8.5s 的编排取消伪装成「脚本请求超时（20000ms）」误导定位。
            if (!currentCoroutineContext().isActive) throw e
            // 本引擎自身超时：刻意不 remove——JS 侧仍在跑，迟到结果由 invokeOnCompletion 登记。
            throw LxScriptTimeoutException("脚本请求超时（${timeoutMs}ms）")
        } catch (e: LxScriptRequestException) {
            pendingResults.remove(id)
            pendingByKey.remove(lateKey, mine)
            deferred.completeExceptionally(e)
            throw e
        } catch (e: QuickJsException) {
            pendingResults.remove(id)
            pendingByKey.remove(lateKey, mine)
            val wrapped = LxScriptRequestException("脚本执行失败: ${e.message}")
            deferred.completeExceptionally(wrapped)
            throw wrapped
        }
        return parseMusicUrlResult(resultJson)
    }

    /** 测试/诊断用：在脚本上下文里求值一个表达式（与请求共用锁）；结果统一按可空类型读出 */
    suspend inline fun <reified T> evalForTest(expression: String): T? = evalRaw(expression) as? T

    @PublishedApi
    internal suspend fun evalRaw(expression: String): Any? {
        val qjs = quickJs ?: return null
        return evalMutex.withLock {
            withContext(engineDispatcher) {
                withReadGate { runCatching { qjs.evaluate<Any?>("\n($expression)\n") }.getOrNull() }
            }
        }
    }

    override fun close() {
        pumpJob?.cancel()
        pumpJob = null
        // close 与持锁 evaluate/泵 tick 并发 = use-after-free（热加载/删除正在使用的
        // 引擎时触发）。有限等待持锁方退出后 close；超时则强制（防御挂死）。
        // close 本身也必须落引擎线程（与 create/evaluate 同线程，栈限基准一致）。
        runCatching {
            kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeoutOrNull(3_000L) {
                    evalMutex.withLock {
                        withContext(engineDispatcher) { withReadGate { quickJs?.close() } }
                    }
                } ?: runCatching { withContext(engineDispatcher) { withReadGate { quickJs?.close() } } }
            }
        }
        quickJs = null
        initDeferred = null
        val closedErr = kotlinx.coroutines.CancellationException("engine closed")
        pendingResults.values.forEach { it.cancel(closedErr) }
        pendingByKey.values.forEach { it.deferred.cancel(closedErr) }
        pendingResults.clear()
        pendingByKey.clear()
        lateResults.clear()
        runCatching { engineExecutor.shutdownNow() }
    }

    private companion object {
        /**
         * 晚到结果有效期：脚本内部链路冷却 10 分钟，但请求结果只代表"这一刻的直链"，
         * 取 60s 足够覆盖编排侧的重试窗口，又不至于把过期直链当新鲜结果。
         */
        const val LATE_RESULT_TTL_MS = 60_000L
        const val LATE_RESULT_MAX_ENTRIES = 64

        /** 在途请求最大存活：超过即视为脚本挂死，允许重新提交（防陈旧条目永久阻塞） */
        const val PENDING_MAX_AGE_MS = 90_000L

        /** 引擎线程栈：64MB，给 QuickJS 解析器递归留足余量（配合 ScriptGuard 深度上限） */
        const val ENGINE_STACK_BYTES: Long = 64L * 1024 * 1024

        /** QuickJS 内部栈上限：32MB（< 引擎线程栈 64MB，越限时 QuickJS 抛 JS 异常而非爆栈） */
        const val JS_MAX_STACK_BYTES: Long = 32L * 1024 * 1024

        /**
         * 哨兵引擎（2026-11-17 SIGABRT 根因修复）：
         * quickjs-kt 的 JNI 类缓存是**进程级 static**（jni_globals_generated.c 的 _cls_*），
         * 仅在 `instance_count <= 0` 时被 release_globals 的 clear_jni_refs_cache 删除。
         * 多引擎并行时，一个实例 close 使 count 归 0 → clear 删光 static 引用，而另一实例
         * 的 initGlobals/求值正持有这些引用 → `DeleteGlobalRef stale reference` →
         * JNI abort（SIGABRT）。库自身无锁不修。
         * 规避：进程内常驻一个**永不关闭**的空 QuickJs 实例，count 恒 ≥ 1 → clear 永不
         * 触发 → static 缓存不会被 close 路径删掉。
         * 哨兵只 create 不 evaluate 不 close，成本 = 一个空 runtime + 一条大栈线程（懒提交）。
         *
         * 【2026-11-17 验证补充】哨兵只封住了 count→0 的 clear 路径，防不住并发 create
         * 之间的交叉（initGlobals 的 set_cls_* 删旧引新本身无锁）——批量探测 4 并发
         * create 实测仍 1/4 会话 SIGABRT。完整修复见下方 [lifecycleGate]。
         */
        @Volatile
        private var sentinel: QuickJs? = null

        private val sentinelExecutor = Executors.newSingleThreadExecutor(
            BigStackThreadFactory("lx-qjs-sentinel", ENGINE_STACK_BYTES),
        )
        private val sentinelDispatcher: CoroutineDispatcher = sentinelExecutor.asCoroutineDispatcher()

        private val sentinelMutex = Mutex()

        /** 确保哨兵实例存活（任何引擎 create 之前调用） */
        suspend fun ensureSentinel() {
            if (sentinel != null) return
            sentinelMutex.withLock {
                if (sentinel == null) {
                    sentinel = withContext(sentinelDispatcher) {
                        withWriteGate { QuickJs.create(sentinelDispatcher) }
                    }
                }
            }
        }

        /**
         * 进程级引擎生命周期闸门（2026-11-17 SIGABRT 残余根因，A 类回归清零补丁）：
         * quickjs-kt 1.0.15 的 `QuickJs.create` → JNI `initGlobals` 会对**进程级 static**
         * `_cls_*`（jni_globals_generated.c `set_cls_unit` 等）做
         * `DeleteGlobalRef(旧) + NewGlobalRef(新)`，库自身无锁。
         * - create×create：两个并发 create 同时读到同一个旧 `_cls_unit` 句柄并各自
         *   DeleteGlobalRef，后者删到已被释放的句柄 → `stale reference with serial
         *   number 2 v. current 3` JNI abort（实测批量探测 PROBE_CONCURRENCY=4，
         *   1/4 会话崩，栈：LxScriptEngine$load→QuickJs$Companion.create→initGlobals）。
         * - create×evaluate：evaluate/defineBinding 会读取 `_cls_*`（cls_unit(env) 等），
         *   create 的 Delete 让并发求值拿到 stale ref——同族崩溃，机理相同。
         * 哨兵（ensureSentinel）只保证 instance_count ≥ 1，使 close 的
         * clear_jni_refs_cache 不触发（count→0 路径），防不住以上两条交叉路径。
         * 闸门语义：**create 独占写锁；evaluate/defineBinding/close 持读锁**——
         * 读读并发不受影响（批量探测 4 并发吞吐不变），写锁仅覆盖 create 的毫秒级窗口。
         * 所有闸门获取/释放都在单个线程的同步段内完成（不跨挂起点持锁），无死锁回路：
         * 写锁段不获取任何其他锁；读锁段最内层，外层的 evalMutex/sentinelMutex 各处获取顺序一致。
         */
        private val lifecycleGate = java.util.concurrent.locks.ReentrantReadWriteLock(true)

        private inline fun <T> withWriteGate(block: () -> T): T {
            val lock = lifecycleGate.writeLock()
            lock.lock()
            return try { block() } finally { lock.unlock() }
        }

        // inline：调用方的 block 里常含 suspend 调用（qjs.evaluate），非内联 lambda 体
        // 不允许挂起；内联后代码落回调用方上下文（suspend/非 suspend 均可用）。
        private inline fun <T> withReadGate(block: () -> T): T {
            val lock = lifecycleGate.readLock()
            lock.lock()
            return try { block() } finally { lock.unlock() }
        }
    }

    // ---------- 内部实现 ----------

    private fun parseMusicUrlResult(resultJson: String): String {
        val el = JsonParser.parseString(resultJson)
        if (el.isJsonObject) {
            val err = el.asJsonObject.get("__lx_error")?.takeIf { !it.isJsonNull }?.asString
            if (err != null) throw LxScriptRequestException(err)
        }
        if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
            val url = el.asString
            if (Regex("^https?://").containsMatchIn(url) && url.length <= 2048) return url
            throw LxScriptRequestException("脚本返回的 URL 非法（须 http(s) 且 ≤2048 字符）")
        }
        throw LxScriptRequestException("脚本返回类型无效（musicUrl 期望字符串）")
    }

    private fun parseInitedPayload(payloadJson: String): LxInitedPayload {
        val root = JsonParser.parseString(payloadJson).asJsonObject
        val sourcesJson = root.getAsJsonObject("sources")
        val sources = LinkedHashMap<String, LxSourceInfo>()
        sourcesJson?.entrySet()?.forEach { (key, value) ->
            if (key !in LxSpec.ALLOWED_SOURCES || !value.isJsonObject) return@forEach
            val o = value.asJsonObject
            val allowedActions = LxSpec.allowedActions(key)
            val actions = o.getAsJsonArray("actions")?.map { it.asString }
                ?.filter { it in allowedActions } ?: emptyList()
            val qualitys = o.getAsJsonArray("qualitys")?.map { it.asString }
                ?.filter { it in LxSpec.ALLOWED_QUALITYS } ?: emptyList()
            sources[key] = LxSourceInfo(
                name = key,
                type = o.get("type")?.takeIf { it.isJsonPrimitive }?.asString ?: "music",
                actions = actions,
                qualitys = qualitys,
            )
        }
        val openDevTools = root.get("openDevTools")?.takeIf { it.isJsonPrimitive }?.asBoolean
        return LxInitedPayload(openDevTools, sources)
    }

    private fun registerNatives(qjs: QuickJs, scriptInfo: LxCurrentScriptInfo) {
        // defineBinding 走 JNI，同样读取进程级 _cls_* static —— 持读闸门（与 create 互斥）
        withReadGate { registerNativesLocked(qjs, scriptInfo) }
    }

    private fun registerNativesLocked(qjs: QuickJs, scriptInfo: LxCurrentScriptInfo) {
        qjs.defineBinding("__lx_send", object : FunctionBinding<Any?> {
            override fun invoke(args: Array<Any?>): Any? {
                val name = args.getOrNull(0) as? String
                val payloadJson = args.getOrNull(1) as? String ?: "{}"
                when (name) {
                    LxEventNames.INITED -> {
                        val payload = parseInitedPayload(payloadJson)
                        initedPayload = payload
                        initDeferred?.complete(payload)
                    }
                    // 脚本自报更新（落雪对齐）：每个脚本实例只接受一次，后续忽略
                    LxEventNames.UPDATE_ALERT -> {
                        if (reportedUpdateJson == null) {
                            reportedUpdateJson = payloadJson
                            runCatching { updateAlertSink(payloadJson) }
                        }
                    }
                }
                return null
            }
        })
        qjs.defineBinding("__lx_native_md5", object : FunctionBinding<String> {
            override fun invoke(args: Array<Any?>): String =
                Md5.hex(args.getOrNull(0)?.toString() ?: "")
        })
        qjs.defineBinding("__lx_native_request", object : AsyncFunctionBinding<String> {
            override suspend fun invoke(args: Array<Any?>): String {
                val url = args.getOrNull(0) as? String ?: ""
                val optionsJson = args.getOrNull(1) as? String
                return withContext(Dispatchers.IO) {
                    gson.toJson(LxHttp.request(url, optionsJson, allowedHosts))
                }
            }
        })
        // ── lx.utils 桥（对齐落雪 preload.js 的脚本可见面；Node Buffer/crypto/zlib 的等价实现）──
        qjs.defineBinding("__lx_buf_from", object : FunctionBinding<Any?> {
            override fun invoke(args: Array<Any?>): Any? = LxByteUtils.bufferFrom(args.getOrNull(0), args.getOrNull(1) as? String)
        })
        qjs.defineBinding("__lx_buf_to_string", object : FunctionBinding<Any?> {
            override fun invoke(args: Array<Any?>): Any? =
                LxByteUtils.bufToString(args.getOrNull(0), args.getOrNull(1) as? String)
        })
        qjs.defineBinding("__lx_aes", object : FunctionBinding<Any?> {
            override fun invoke(args: Array<Any?>): Any? = LxByteUtils.aesEncrypt(
                args.getOrNull(0), args.getOrNull(1) as? String, args.getOrNull(2), args.getOrNull(3),
            )
        })
        qjs.defineBinding("__lx_rsa", object : FunctionBinding<Any?> {
            override fun invoke(args: Array<Any?>): Any? =
                LxByteUtils.rsaEncrypt(args.getOrNull(0), args.getOrNull(1) as? String)
        })
        qjs.defineBinding("__lx_random_bytes", object : FunctionBinding<Any?> {
            override fun invoke(args: Array<Any?>): Any? =
                LxByteUtils.randomBytes((args.getOrNull(0) as? Number)?.toInt() ?: 0)
        })
        qjs.defineBinding("__lx_zlib_inflate", object : FunctionBinding<Any?> {
            override fun invoke(args: Array<Any?>): Any? = LxByteUtils.zlibInflate(args.getOrNull(0))
        })
        qjs.defineBinding("__lx_zlib_deflate", object : FunctionBinding<Any?> {
            override fun invoke(args: Array<Any?>): Any? = LxByteUtils.zlibDeflate(args.getOrNull(0))
        })
        qjs.defineBinding("__lx_console", object : FunctionBinding<Any?> {
            override fun invoke(args: Array<Any?>): Any? {
                val level = args.getOrNull(0) as? String ?: "log"
                val text = args.drop(1).joinToString(" ") { it?.toString() ?: "null" }
                runCatching { consoleSink(level, text) }
                return null
            }
        })
        // 受限 localStorage 的 native 支撑（读写由 App 注入的 storage 负责）
        qjs.defineBinding("__lx_storage_get", object : FunctionBinding<Any?> {
            override fun invoke(args: Array<Any?>): Any? = storage.get(args.getOrNull(0)?.toString() ?: "")
        })
        qjs.defineBinding("__lx_storage_set", object : FunctionBinding<Any?> {
            override fun invoke(args: Array<Any?>): Any? {
                storage.set(args.getOrNull(0)?.toString() ?: "", args.getOrNull(1)?.toString() ?: "")
                return null
            }
        })
        qjs.defineBinding("__lx_storage_remove", object : FunctionBinding<Any?> {
            override fun invoke(args: Array<Any?>): Any? {
                storage.remove(args.getOrNull(0)?.toString() ?: "")
                return null
            }
        })
        qjs.defineBinding("__lx_storage_clear", object : FunctionBinding<Any?> {
            override fun invoke(args: Array<Any?>): Any? {
                storage.clear()
                return null
            }
        })
        qjs.defineBinding("__lx_storage_keys", object : FunctionBinding<String> {
            override fun invoke(args: Array<Any?>): String = gson.toJson(storage.keys())
        })
        qjs.defineBinding("__lx_report_result", object : FunctionBinding<Any?> {
            override fun invoke(args: Array<Any?>): Any? {
                val id = (args.getOrNull(0) as? Number)?.toLong() ?: 0L
                val json = args.getOrNull(1) as? String ?: "null"
                pendingResults.remove(id)?.complete(json)
                return null
            }
        })
    }

    /** 等待同参数在途请求；超时只停止等待，不取消底层 JS 请求 */
    private suspend fun awaitPending(deferred: CompletableDeferred<String>, timeoutMs: Long): String =
        try {
            withTimeout(timeoutMs) { deferred.await() }.let(::parseMusicUrlResult)
        } catch (e: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            throw LxScriptTimeoutException("脚本请求超时（${timeoutMs}ms）")
        }

    private fun rememberLateResult(key: String, url: String) {
        if (lateResults.size > LATE_RESULT_MAX_ENTRIES) {
            val now = System.currentTimeMillis()
            lateResults.entries.removeIf { now - it.value.atMs > LATE_RESULT_TTL_MS }
            if (lateResults.size > LATE_RESULT_MAX_ENTRIES) lateResults.clear()
        }
        lateResults[key] = LateResult(url, System.currentTimeMillis())
    }

    private fun jStr(s: String): String = gson.toJson(s)

    /** 注入的 JS shim：把 native 全局函数组装成 lx API（对齐 preload.js 的脚本可见面） */
    private fun shim(scriptInfoJson: String): String = """
        globalThis.__lx_handlers = { request: null };
        globalThis.__lx_script_info = $scriptInfoJson;
        // 落雪 preload 提供 console；混淆脚本常在加载期打日志，缺失会直接 ReferenceError
        globalThis.console = (function () {
          function emit(level) {
            return function () {
              var parts = [];
              for (var i = 0; i < arguments.length; i++) {
                var a = arguments[i];
                try { parts.push(typeof a === 'string' ? a : JSON.stringify(a)); }
                catch (e) { parts.push(String(a)); }
              }
              try { __lx_console(level, parts.join(' ')); } catch (e) {}
            };
          }
          return {
            log: emit('log'), info: emit('info'), warn: emit('warn'), error: emit('error'),
            debug: emit('debug'), trace: emit('trace'), dir: emit('log'), table: emit('log'),
            group: emit('group'), groupCollapsed: emit('group'), groupEnd: function () {},
            time: function () {}, timeEnd: function () {}, timeLog: function () {},
            assert: function (condition) { if (!condition) __lx_console('error', 'Assertion failed'); },
            count: function () {}, countReset: function () {}
          };
        })();
        // 浏览器环境最小面：落雪脚本跑在 Electron 渲染进程里，会直接引用 window/document/atob 等，
        // 缺失会导致加载期 ReferenceError（实测 FreeListen/洛雪音乐源 就卡在这里）
        globalThis.window = globalThis;
        globalThis.self = globalThis;
        globalThis.addEventListener = function () {};
        globalThis.removeEventListener = function () {};
        globalThis.atob = function (b64) {
          try { return __lx_buf_to_string(__lx_buf_from(String(b64), 'base64'), 'latin1'); } catch (e) { return ''; }
        };
        globalThis.btoa = function (s) {
          try { return __lx_buf_to_string(__lx_buf_from(String(s), 'latin1'), 'base64'); } catch (e) { return ''; }
        };
        globalThis.document = {
          createElement: function () {
            return { style: {}, setAttribute: function () {}, appendChild: function () {}, click: function () {},
                     addEventListener: function () {}, remove: function () {} };
          },
          getElementById: function () { return null; },
          querySelector: function () { return null; },
          addEventListener: function () {},
          body: { appendChild: function () {}, removeChild: function () {} },
          documentElement: { style: {} },
        };
        globalThis.location = { href: 'https://www.bilibili.com/', hostname: 'www.bilibili.com', protocol: 'https:' };
        globalThis.navigator = { userAgent: 'Mozilla/5.0 (Windows NT 10.0; Win64; x64)' };
        globalThis.process = { env: {}, platform: 'win32' };

        // 定时器：Node/浏览器都有，脚本常用 setTimeout 做延迟初始化与更新检查。
        // JS 侧只登记，Kotlin 侧按 tick 驱动 __lx_pump_timers（见 pumpTimers）。
        globalThis.__lx_timers = { next: 1, items: {} };
        globalThis.setTimeout = function (fn, ms) {
          var id = __lx_timers.next++;
          __lx_timers.items[id] = { fn: fn, at: Date.now() + (Number(ms) || 0), every: 0 };
          return id;
        };
        globalThis.setInterval = function (fn, ms) {
          var id = __lx_timers.next++;
          var every = Math.max(Number(ms) || 0, 10);
          __lx_timers.items[id] = { fn: fn, at: Date.now() + every, every: every };
          return id;
        };
        globalThis.clearTimeout = function (id) { delete __lx_timers.items[id]; };
        globalThis.clearInterval = globalThis.clearTimeout;
        globalThis.__lx_pump_timers = function () {
          var now = Date.now(), ran = 0;
          for (var id in __lx_timers.items) {
            var it = __lx_timers.items[id];
            if (!it || it.at > now) continue;
            if (it.every > 0) { it.at = now + it.every; } else { delete __lx_timers.items[id]; }
            try { it.fn(); } catch (e) { try { console.error('timer error: ' + e); } catch (_) {} }
            ran++;
          }
          return ran;
        };

        globalThis.lx = {
          EVENT_NAMES: { request: 'request', inited: 'inited', updateAlert: 'updateAlert' },
          version: '2.0.0',
          // 桌面端脚本预载面；个别源会按 env 差异走日志/协议分支
          env: globalThis.__lx_script_info.env || 'mobile',
          currentScriptInfo: globalThis.__lx_script_info,
          on: function (name, handler) {
            if (name === 'request') globalThis.__lx_handlers.request = handler;
            return Promise.resolve();
          },
          send: function (name, payload) {
            if (name === 'inited' && globalThis.__lx_is_inited) {
              return Promise.reject(new Error('Script is inited'));
            }
            if (name === 'updateAlert' && globalThis.__lx_update_alerted) {
              return Promise.reject(new Error('The update alert can only be called once.'));
            }
            if (name === 'updateAlert') {
              if (!payload || typeof payload !== 'object' || typeof payload.log !== 'string') {
                return Promise.reject(new Error('log is required.'));
              }
              globalThis.__lx_update_alerted = true;
            }
            if (name === 'inited') globalThis.__lx_is_inited = true;
            __lx_send(name, JSON.stringify(payload === undefined ? null : payload));
            return Promise.resolve();
          },
          showUpdateAlert: function () {},
          utils: {
            crypto: {
              md5: function (s) { return __lx_native_md5(String(s)); },
              aesEncrypt: function (buffer, mode, key, iv) { return __lx_aes(buffer, mode, key, iv); },
              rsaEncrypt: function (buffer, key) { return __lx_rsa(buffer, key); },
              randomBytes: function (size) { return __lx_random_bytes(size); }
            },
            buffer: {
              from: function () { return __lx_buf_from.apply(null, arguments); },
              bufToString: function (buf, format) { return __lx_buf_to_string(buf, format); }
            },
            zlib: {
              inflate: function (buf) { return Promise.resolve(__lx_zlib_inflate(buf)); },
              deflate: function (data) { return Promise.resolve(__lx_zlib_deflate(data)); }
            }
          },
          // 对齐落雪 needle 桥：callback(err, resp, body)，resp = {statusCode,statusMessage,headers,bytes,raw,body}
          // 且 resp.body 在可解析时自动 JSON 化；返回值是"中止函数"（脚本可能调用它取消请求）
          request: function (url, options, callback) {
            var aborted = false;
            var p = Promise.resolve(__lx_native_request(url, JSON.stringify(options || {})))
              .then(function (respJson) {
                var r = JSON.parse(respJson);
                if (r.err) {
                  if (callback) callback(r.err, null, null);
                  return { err: r.err, resp: null, body: null };
                }
                var raw = r.body === undefined ? null : r.body;
                var body = raw;
                try { body = JSON.parse(raw); } catch (e) {}
                var resp = {
                  statusCode: r.statusCode,
                  statusMessage: r.statusMessage || '',
                  headers: r.headers || {},
                  bytes: raw == null ? 0 : raw.length,
                  raw: raw,
                  body: body,
                };
                if (callback) callback(null, resp, body);
                return { err: null, resp: resp, body: body };
              });
            var abort = function () { aborted = true; };
            abort.then = function (onFulfilled, onRejected) { return p.then(onFulfilled, onRejected); };
            abort.catch = function (onRejected) { return p.catch(onRejected); };
            return abort;
          }
        };
        // ── v3.0 §3.2 桥接补齐：fetch / get / post 与受限 localStorage ──
        // fetch：现代语义，返回 Response-like（ok / status / headers / text() / json()）
        globalThis.fetch = function (url, options) {
          options = options || {};
          var method = (options.method || 'GET').toString().toUpperCase();
          var body = options.body;
          if (body !== undefined && body !== null && typeof body !== 'string') {
            try { body = JSON.stringify(body); } catch (e) { body = String(body); }
          }
          return new Promise(function (resolve, reject) {
            lx.request(url, { method: method, headers: options.headers || {}, body: body }, function (err, resp) {
              if (err) { reject(new Error(typeof err === 'string' ? err : JSON.stringify(err))); return; }
              var text = (resp && resp.raw != null) ? resp.raw : '';
              if (typeof text !== 'string') { try { text = JSON.stringify(text); } catch (e) { text = String(text); } }
              resolve({
                ok: resp.statusCode >= 200 && resp.statusCode < 300,
                status: resp.statusCode,
                statusText: resp.statusMessage || '',
                headers: resp.headers || {},
                url: url,
                text: function () { return Promise.resolve(text); },
                json: function () { return Promise.resolve(JSON.parse(text)); }
              });
            });
          });
        };
        // get / post：洛雪糖，直接给解析后的 body（与 lx.request 的回调形态一致，便于脚本二选一）
        function __lx_sugarRequest(url, options, method, body) {
          return new Promise(function (resolve, reject) {
            lx.request(url, { method: method, headers: (options && options.headers) || {}, body: body },
              function (err, resp, parsed) {
                if (err) { reject(new Error(typeof err === 'string' ? err : JSON.stringify(err))); return; }
                resolve({
                  statusCode: resp.statusCode,
                  statusMessage: resp.statusMessage || '',
                  headers: resp.headers || {},
                  raw: resp.raw,
                  body: parsed,
                  json: function () { return parsed; }
                });
              });
          });
        }
        globalThis.get = function (url, options) { return __lx_sugarRequest(url, options || {}, 'GET', undefined); };
        globalThis.post = function (url, body, options) {
          var b = body;
          if (b !== undefined && b !== null && typeof b !== 'string') {
            try { b = JSON.stringify(b); } catch (e) { b = String(b); }
          }
          return __lx_sugarRequest(url, options || {}, 'POST', b);
        };
        // 受限 localStorage：每个脚本一份（App 层按脚本持久化），仅脚本自身可见
        globalThis.localStorage = (function () {
          function allKeys() {
            try { return JSON.parse(__lx_storage_keys() || '[]'); } catch (e) { return []; }
          }
          var ls = {
            getItem: function (k) {
              var v = __lx_storage_get(String(k));
              return (v === null || v === undefined) ? null : String(v);
            },
            setItem: function (k, v) { __lx_storage_set(String(k), String(v)); },
            removeItem: function (k) { __lx_storage_remove(String(k)); },
            clear: function () { __lx_storage_clear(); },
            key: function (i) {
              var ks = allKeys();
              return (i >= 0 && i < ks.length) ? ks[i] : null;
            }
          };
          try { Object.defineProperty(ls, 'length', { get: function () { return allKeys().length; } }); } catch (e) {}
          return ls;
        })();
        // lx 命名空间下也挂一份（部分脚本写成 lx.get / lx.post）
        lx.fetch = globalThis.fetch;
        lx.get = globalThis.get;
        lx.post = globalThis.post;
        globalThis.__lx_dispatch_request = async function (id, argsJson) {
          const h = globalThis.__lx_handlers.request;
          if (!h) return { __lx_error: 'request handler not registered (missing lx.on(request))' };
          try {
            return await h(JSON.parse(argsJson));
          } catch (e) {
            return { __lx_error: String((e && e.message) ? e.message : e) };
          }
        };
    """.trimIndent()
}
