package com.yinyue.player.domain.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test

/**
 * 真机 2026-11-20 log 实锤三根因的针对性回归（用例数字全部来自真机原始日志）：
 *
 * 根因①（慢轮可播链从不被播放）：慢轮检测 2.9-4.2s 吃光 4.5s 全局预算，检出的
 *   3-6 条可播链拿着已耗尽的 deadline 进 playResolved 瞬间失败 → "全部候选失败"
 *   → 2s 抖动重试整轮重来 → 二次剔除 → YY-SKIP 九张机。
 *   钉死：slowAttemptDeadlineAt 与全局 deadline 解耦（预算纪律管"多久找到可播"，
 *   不拦"可播了却没播"）。调用点接线由工作流冒烟第 12 项（H·时长剔除无缝 failover）
 *   设备端复验。
 *
 * 根因②（时长校验基准过期）：九张机命中 244s 校验却用 220s；大鱼 313s 流被过期
 *   295s 基准冤枉剔除（校准 317s 后 313 vs 317 仅差 4s 应一次通过）→ 整轮重试。
 *   钉死：pickCheckBaseline live 优先 + durationOffWithin ±5s 语义 + 校准晚到后
 *   instantBaseline 现读即得新值（校验时刻现读的调用点由工作流冒烟第 13 项 I 复验）。
 *
 * 根因③（剔除的链不记仇）：kw 对九张机稳定返回 205s 剪辑版，元数据谎报骗过候选
 *   窗口，每次竞速都赢 → 每次起播白放 1.5-2s 错版本再被踢 = "链接跳几次、时长变几次"。
 *   钉死：pruneDurationRejected 过滤语义；调用点接线由工作流冒烟第 12 项复验。
 */
class DurationGuardTest {

    // ---------- 根因②：校验基准 ----------

    @Test
    fun `根因② 校准晚到的 live 基准优先于捕获快照`() {
        // 大鱼真机案例：捕获 295s（过期），校准 317s 已落会话表
        val picked = PlaybackCoordinator.pickCheckBaseline(captured = 295_000L, live = 317_000L)
        assertEquals(317_000L, picked)
    }

    @Test
    fun `根因② live 为空时回退捕获快照`() {
        assertEquals(220_000L, PlaybackCoordinator.pickCheckBaseline(captured = 220_000L, live = null))
    }

    @Test
    fun `根因② live 与 captured 相同也稳定返回`() {
        assertEquals(244_000L, PlaybackCoordinator.pickCheckBaseline(captured = 244_000L, live = 244_000L))
    }

    @Test
    fun `根因② 两者皆空则跳过校验`() {
        assertNull(PlaybackCoordinator.pickCheckBaseline(captured = null, live = null))
    }

    @Test
    fun `根因② 大鱼 313s vs 校准 317s 差 4s 必须放行（旧版过期 295s 基准冤枉剔除）`() {
        val live = PlaybackCoordinator.pickCheckBaseline(captured = 295_000L, live = 317_000L)!!
        assertFalse(PlaybackCoordinator.durationOffWithin(streamDurMs = 313_000L, baselineMs = live))
    }

    @Test
    fun `根因② 九张机 205s vs 查找表 244s 差 39s 必须剔除`() {
        assertTrue(PlaybackCoordinator.durationOffWithin(streamDurMs = 205_000L, baselineMs = 244_000L))
    }

    @Test
    fun `根因② 山水之间 229s vs 276s 差 46s 必须剔除`() {
        assertTrue(PlaybackCoordinator.durationOffWithin(streamDurMs = 229_000L, baselineMs = 276_000L))
    }

    @Test
    fun `根因② ±5s 边界：5s 内放行 超过 5s 剔除`() {
        assertFalse(PlaybackCoordinator.durationOffWithin(streamDurMs = 245_000L, baselineMs = 244_000L)) // 差 1s
        assertFalse(PlaybackCoordinator.durationOffWithin(streamDurMs = 249_000L, baselineMs = 244_000L)) // 差 5s（含）
        assertTrue(PlaybackCoordinator.durationOffWithin(streamDurMs = 249_001L, baselineMs = 244_000L)) // 差 5.001s
        assertFalse(PlaybackCoordinator.durationOffWithin(streamDurMs = 239_000L, baselineMs = 244_000L)) // 反向差 5s
        assertTrue(PlaybackCoordinator.durationOffWithin(streamDurMs = 238_999L, baselineMs = 244_000L)) // 反向差 5.001s
    }

    @Test
    fun `根因② 守卫：基准≤30s 或流≤1s 不判（避免污染基准误杀）`() {
        assertFalse(PlaybackCoordinator.durationOffWithin(streamDurMs = 205_000L, baselineMs = 30_000L))
        assertFalse(PlaybackCoordinator.durationOffWithin(streamDurMs = 1_000L, baselineMs = 244_000L))
        assertFalse(PlaybackCoordinator.durationOffWithin(streamDurMs = 0L, baselineMs = 244_000L))
    }

    @Test
    fun `根因② 校准晚到后校验时刻现读即得新值（会话表回填即时生效）`() {
        // playInternal 开头：表空 → instantBaseline 只能拿实体聚合值（九张机真机 220s）
        assertNull(
            StandardDurationResolver.instantBaseline("根因②测试曲", "叶炫清", 220_000L)?.takeIf { it != 220_000L },
        )
        assertEquals(220_000L, StandardDurationResolver.instantBaseline("根因②测试曲", "叶炫清", 220_000L))
        // 后台校准回填 244s（calibrateInBackground 命中写会话表）
        StandardDurationResolver.table[StandardDurationResolver.keyOf("根因②测试曲", "叶炫清")] = 244_000L
        seededKeys += StandardDurationResolver.keyOf("根因②测试曲", "叶炫清")
        // 校验时刻现读：拿到校准值 244s，而不是 playInternal 开头捕获的 220s
        assertEquals(244_000L, StandardDurationResolver.instantBaseline("根因②测试曲", "叶炫清", 220_000L))
        // 配合 pickCheckBaseline：live(244) 优先于 captured(220)
        assertEquals(
            244_000L,
            PlaybackCoordinator.pickCheckBaseline(captured = 220_000L, live = 244_000L),
        )
    }

    // ---------- 根因①：慢轮可播链的起播窗口 ----------

    @Test
    fun `根因① 可播链起播窗口从本尝试时刻起算 与全局 deadline 解耦`() {
        val now = 1_000_000L
        val exhaustedDeadline = now - 4_500L // 全局预算早已耗尽（真机慢轮检测 2.9-4.2s 后的现场）
        val attemptDeadline = PlaybackCoordinator.slowAttemptDeadlineAt(now)
        assertEquals(now + 2_500L, attemptDeadline)
        assertTrue("可播链必须拿到完整起播窗，不得沿用已耗尽的全局 deadline", attemptDeadline > exhaustedDeadline)
    }

    @Test
    fun `根因① 起播窗额度与抖动重试同量级（2_5s）`() {
        val now = 2_000_000L
        assertEquals(2_500L, PlaybackCoordinator.slowAttemptDeadlineAt(now) - now)
        assertEquals(2_500L, PlaybackCoordinator.AWAIT_START_TIMEOUT_MS)
    }

    // ---------- 根因③：剔除的链不记仇 ----------

    @Test
    fun `根因③ 时长剔除的链不再进候选`() {
        val cands = listOf(101L, 102L, 103L, 104L)
        val pruned = PlaybackCoordinator.pruneDurationRejected(cands, setOf(102L)) { it.toLong() }
        assertEquals(listOf(101L, 103L, 104L), pruned)
    }

    @Test
    fun `根因③ 剔除集为空时不做任何过滤`() {
        val cands = listOf(1L, 2L, 3L)
        assertEquals(cands, PlaybackCoordinator.pruneDurationRejected(cands, emptySet()) { it.toLong() })
    }

    @Test
    fun `根因③ 全部被剔除则候选清空（宁缺毋滥走慢轮与兜底）`() {
        val pruned = PlaybackCoordinator.pruneDurationRejected(listOf(7L, 8L), setOf(7L, 8L)) { it.toLong() }
        assertEquals(emptyList<Long>(), pruned)
    }

    @Test
    fun `根因③ 真机场景 kw 205s 剔除后 同一链不允许第二次竞速再赢`() {
        // 第一次起播：race winner kw(205s) 被剔除 → 记仇
        val rejected = mutableSetOf(129L) // 九张机的 kw 链 id（真机 musicId=129 场景）
        // 第二次起播（抖动重试/再次点歌）：候选构建时该链被 prune
        val secondAttempt = PlaybackCoordinator.pruneDurationRejected(listOf(129L, 130L, 131L), rejected) { it.toLong() }
        assertEquals(listOf(130L, 131L), secondAttempt)
    }

    // ---------- 根因④：连切×时长剔除的亚军接播 ----------

    private fun attempt(id: Long, url: String): SourceResolution.Attempt {
        val link = com.yinyue.player.data.db.entity.AudioLink(
            id = id,
            musicId = 1,
            scriptId = "s",
            platform = "kw",
            remoteTrackId = "t$id",
            priorityScore = 0,
            scriptPriority = 0,
            responseTimeMs = null,
            originTag = -1,
            durationMs = null,
        )
        val resolved = MusicUrlResolver.Resolved(
            url = url, scriptId = "s", scriptPriority = 0, responseTimeMs = 0,
            quality = com.yinyue.player.data.source.model.QualityType.K128,
        )
        return SourceResolution.Attempt(link, resolved)
    }

    @Test
    fun `根因④ 冠军被剔除后亚军按就绪顺序接播`() {
        // 真机/模拟器复现现场：race 冠军 kw(89s 片段) 被时长校验剔除，亚军立即接播
        val ranked = listOf(attempt(11L, "http://kw/89s"), attempt(12L, "http://wy/244s"), attempt(13L, "http://tx/244s"))
        val tried = setOf(11L)
        val ups = PlaybackCoordinator.runnerUpAttempts(ranked, tried)
        assertEquals(listOf("http://wy/244s", "http://tx/244s"), ups.map { it.resolved.url })
    }

    @Test
    fun `根因④ 亚军接播跳过已试过的链`() {
        val ranked = listOf(attempt(11L, "a"), attempt(12L, "b"), attempt(13L, "c"))
        val tried = setOf(11L, 12L) // 冠军 + 已接播失败的 12
        val ups = PlaybackCoordinator.runnerUpAttempts(ranked, tried)
        assertEquals(listOf("c"), ups.map { it.resolved.url })
    }

    @Test
    fun `根因④ 仅冠军无亚军时接播序列为空（原行为回退慢轮）`() {
        val ranked = listOf(attempt(11L, "a"))
        assertTrue(PlaybackCoordinator.runnerUpAttempts(ranked, setOf(11L)).isEmpty())
    }

    // ---------- 根因⑤：连切但本次有时长剔除 → 保留慢轮 ----------

    @Test
    fun `根因⑤ 连切无剔除仍跳慢轮（快速找歌体验不变）`() {
        assertTrue(PlaybackCoordinator.skipSlowRoundForRapid(rapid = true, hadDurationReject = false))
    }

    @Test
    fun `根因⑤ 连切但本次有时长剔除不得跳慢轮（真机山水之间 229s-200s-213s 三条坏链烧尽后跳歌）`() {
        assertFalse(PlaybackCoordinator.skipSlowRoundForRapid(rapid = true, hadDurationReject = true))
    }

    @Test
    fun `根因⑤ 非连切恒不跳慢轮（剔除与否都一样）`() {
        assertFalse(PlaybackCoordinator.skipSlowRoundForRapid(rapid = false, hadDurationReject = false))
        assertFalse(PlaybackCoordinator.skipSlowRoundForRapid(rapid = false, hadDurationReject = true))
    }

    // ---------- 根因⑥：冷启动引擎未就绪 → 兜底前等待重试 ----------

    @Test
    fun `根因⑥ 整链没尝试过脚本且引擎未满载 → 等待引擎后重试`() {
        // 真机 09:36 情歌现场：4 条候选，tx/wy/kg attempted=false（引擎缺失），kw 超时
        assertTrue(PlaybackCoordinator.engineNotReadyNeedsWait(triedEmpty = true, hasScript = true, loaded = 2, total = 13))
    }

    @Test
    fun `根因⑥ 已尝试过脚本 → 直接按原口径走（引擎等待不兜底掩盖真实失败）`() {
        assertFalse(PlaybackCoordinator.engineNotReadyNeedsWait(triedEmpty = false, hasScript = true, loaded = 2, total = 13))
    }

    @Test
    fun `根因⑥ 无脚本或引擎已满载 → 不等待`() {
        assertFalse(PlaybackCoordinator.engineNotReadyNeedsWait(triedEmpty = true, hasScript = false, loaded = 0, total = 13))
        assertFalse(PlaybackCoordinator.engineNotReadyNeedsWait(triedEmpty = true, hasScript = true, loaded = 13, total = 13))
        assertFalse(PlaybackCoordinator.engineNotReadyNeedsWait(triedEmpty = true, hasScript = true, loaded = 13, total = 0))
    }

    // ---------- 根因⑨：±5s 校验被"流时长未就绪"静默跳过（2026-11-22 用户快切实测） ----------
    // mp3 流起播后 ~1-2s 才解析出时长，校验跑在前面 6/6 被静默跳过 = 用户"时长一致"
    // 判据失效，错版本（89s/205s 片段）会整曲裸奔。基线可信时等待再校验。

    @Test
    fun `根因⑨ 基线可信且流时长未就绪 → 等待后再校验`() {
        assertTrue(PlaybackCoordinator.durationVerifyWaitNeeded(streamDurMs = 0L, baselineMs = 244_000L))
        assertTrue(PlaybackCoordinator.durationVerifyWaitNeeded(streamDurMs = 1_000L, baselineMs = 173_000L))
    }

    @Test
    fun `根因⑨ 流时长已就绪或无基线 → 不等待直接校验`() {
        assertFalse(PlaybackCoordinator.durationVerifyWaitNeeded(streamDurMs = 205_000L, baselineMs = 244_000L))
        assertFalse(PlaybackCoordinator.durationVerifyWaitNeeded(streamDurMs = 0L, baselineMs = null))
        assertFalse(PlaybackCoordinator.durationVerifyWaitNeeded(streamDurMs = 0L, baselineMs = 30_000L))
    }

    @Test
    fun `根因⑨ 等待预算量级（总 1500ms 步进 150ms）`() {
        assertEquals(10, PlaybackCoordinator.DURATION_WAIT_POLLS)
        assertEquals(150L, PlaybackCoordinator.DURATION_WAIT_STEP_MS)
    }

    // ---------- 根因⑩：同平台坏链接播连踢（真机 12:40:51 山水之间 kw 200s→229s→213s 三连踢） ----------

    private fun att(id: Long, platform: String, url: String): SourceResolution.Attempt {
        val link = com.yinyue.player.data.db.entity.AudioLink(
            id = id,
            musicId = 1,
            scriptId = "s",
            platform = platform,
            remoteTrackId = "t$id",
            priorityScore = 0,
            scriptPriority = 0,
            responseTimeMs = null,
            originTag = -1,
            durationMs = null,
        )
        return SourceResolution.Attempt(
            link,
            MusicUrlResolver.Resolved(
                url = url, scriptId = "s", scriptPriority = 0, responseTimeMs = 0,
                quality = com.yinyue.player.data.source.model.QualityType.K128,
            ),
        )
    }

    @Test
    fun `根因⑩ 同平台被剔2条后 该平台候选降级到队尾`() {
        // 真机 12:40:51 现场：champion kw(200s) + 亚军 kw(229s)/kw(213s) + wy——
        // kw 两条被剔（计数=2）后，接播必须先试 wy 而不是第三条 kw
        val ranked = listOf(
            att(1L, "kw", "http://kw/200s"),
            att(2L, "kw", "http://kw/229s"),
            att(3L, "wy", "http://wy/276s"),
            att(4L, "kw", "http://kw/213s"),
        )
        val tried = setOf(1L, 2L) // champion + 第一条亚军均已剔除
        val rejects = mapOf("kw" to 2)
        assertEquals(
            "http://wy/276s",
            PlaybackCoordinator.pickNextRunnerUp(ranked, tried, rejects)!!.resolved.url,
        )
    }

    @Test
    fun `根因⑩ 同平台只剔1条时 不降级（按就绪原序）`() {
        val ranked = listOf(
            att(1L, "kw", "a"),
            att(2L, "kw", "b"),
            att(3L, "wy", "c"),
        )
        val rejects = mapOf("kw" to 1)
        val first = PlaybackCoordinator.pickNextRunnerUp(ranked, tried = setOf(1L), platformRejects = rejects)!!
        assertEquals("b", first.resolved.url) // 只剔过 1 条 kw，第二条 kw 仍按原序先试
    }

    @Test
    fun `根因⑩ 全部平台都被剔≥2 → 回退到高剔除平台（宁试可疑 不判死）`() {
        val ranked = listOf(att(1L, "kw", "a"), att(2L, "kw", "b"))
        val rejects = mapOf("kw" to 3)
        val picked = PlaybackCoordinator.pickNextRunnerUp(ranked, tried = setOf(1L), platformRejects = rejects)!!
        assertEquals("b", picked.resolved.url)
    }

    @Test
    fun `根因⑩ 全部候选已试 → 无接播（走慢轮救场）`() {
        val ranked = listOf(att(1L, "kw", "a"), att(2L, "kw", "b"))
        assertNull(PlaybackCoordinator.pickNextRunnerUp(ranked, tried = setOf(1L, 2L), platformRejects = mapOf("kw" to 2)))
    }

    // ---------- 根因⑪：解析坏容器计平台剔除 + 全新竞速冠军降级（真机 22547 会话实锤） ----------
    // 山水之间：mg race#3 坏容器(UnrecognizedInputFormat 3003) → 断点重竞速 race#4 又 mg
    // → 再坏（mg 解析最快反复夺冠）。分手快乐更糟：mg 撞满 2 次重试上限 → 17:41:10.380
    // 「播放中断且重试已耗尽」自动下一首跳歌（8 秒空窗 + 丢歌）。修复 = 解析错误计平台
    // 剔除（与时长剔除/起播失败同一计数器）+ 全新竞速冠军挑选让位给未剔平台。

    @Test
    fun `根因⑪ PARSING族3000-3999计入平台剔除 边界与IO族停滞族排除`() {
        assertTrue(PlaybackCoordinator.parseErrorCountsTowardPlatformReject(3003)) // UnrecognizedInputFormat 真机实锤
        assertTrue(PlaybackCoordinator.parseErrorCountsTowardPlatformReject(3000))
        assertTrue(PlaybackCoordinator.parseErrorCountsTowardPlatformReject(3999))
        assertFalse(PlaybackCoordinator.parseErrorCountsTowardPlatformReject(2999)) // IO 族上限外
        assertFalse(PlaybackCoordinator.parseErrorCountsTowardPlatformReject(2001)) // FILE_NOT_FOUND 缓存自愈路径
        assertFalse(PlaybackCoordinator.parseErrorCountsTowardPlatformReject(4000))
        assertFalse(PlaybackCoordinator.parseErrorCountsTowardPlatformReject(5505)) // 播放停滞（15s 无推进）不算
    }

    @Test
    fun `根因⑪ 解析坏池计数满2 冠军让位未剔平台（分手快乐复演）`() {
        // 真机 17:41:06→10.3 复演：mg 两次解析坏容器（计数=2）后，第 3 次重竞速冠军必须
        // 让位 wy——不再撞第三墙、不再「重试已耗尽」跳歌
        val ranked = listOf(att(1L, "mg", "u-mg1"), att(2L, "mg", "u-mg2"), att(3L, "wy", "u-wy"))
        assertEquals(
            "u-wy",
            PlaybackCoordinator.pickRaceChampion(ranked, mapOf("mg" to 2))!!.resolved.url,
        )
    }

    @Test
    fun `根因⑪ 剔次仅1不降级 首撞仍按就绪序（宁试可疑同⑩语义）`() {
        val ranked = listOf(att(1L, "mg", "u-mg1"), att(2L, "wy", "u-wy"))
        assertEquals("u-mg1", PlaybackCoordinator.pickRaceChampion(ranked, mapOf("mg" to 1))!!.resolved.url)
        assertEquals("u-mg1", PlaybackCoordinator.pickRaceChampion(ranked, emptyMap())!!.resolved.url)
    }

    @Test
    fun `根因⑪ 全部候选都被剔2 回退原序首条 空竞速返回null`() {
        val ranked = listOf(att(1L, "mg", "u-mg"), att(2L, "wy", "u-wy"))
        assertEquals(
            "u-mg",
            PlaybackCoordinator.pickRaceChampion(ranked, mapOf("mg" to 2, "wy" to 2))!!.resolved.url,
        )
        assertNull(PlaybackCoordinator.pickRaceChampion(emptyList(), mapOf("mg" to 2)))
    }

    // ---------- 零尝试救场闸门（第 3 轮冒烟 item15 实锤，2026-11-22） ----------
    // 冷启动 6s 点歌 → 候选准备 5133ms 吃光 4.5s 全局预算 → 「竞速跳过：全局预算仅剩
    // -633ms」→ 0 次尝试 → B站兜底直链 10.3s。旧闸门 engineNotReadyNeedsWait 只判
    // loaded<total，引擎满载 12/12（ScriptHealth ok=12/12）时"预算耗尽+tried=0"组合
    // 无任何覆盖。零尝试救场 = 引擎型 ∪ 预算型，救场竞速用本地窗口严格优于白等兜底。

    @Test
    fun `item15 实锤 引擎满载但预算耗尽且零尝试 → 必须救场`() {
        // 实锤现场：ScriptHealth ok=12/12、候选准备 5133ms、剩余 -633ms、tried=0
        assertTrue(
            PlaybackCoordinator.zeroAttemptNeedsRescue(
                triedEmpty = true, hasScript = true, loaded = 12, total = 12, remainingMs = -633L,
            ),
        )
    }

    @Test
    fun `引擎未满载时无论预算多少都救场（根因⑥ 口径并入）`() {
        assertTrue(
            PlaybackCoordinator.zeroAttemptNeedsRescue(
                triedEmpty = true, hasScript = true, loaded = 2, total = 12, remainingMs = 4_000L,
            ),
        )
        assertTrue(
            PlaybackCoordinator.zeroAttemptNeedsRescue(
                triedEmpty = true, hasScript = true, loaded = 2, total = 12, remainingMs = -633L,
            ),
        )
    }

    @Test
    fun `预算充足且引擎满载 → 不救场（正常竞速路径自行工作）`() {
        assertFalse(
            PlaybackCoordinator.zeroAttemptNeedsRescue(
                triedEmpty = true, hasScript = true, loaded = 12, total = 12, remainingMs = 3_000L,
            ),
        )
    }

    @Test
    fun `剩余恰好 MIN_BOOT_AWAIT_MS(800ms) 边界：引擎满载不救场（够再起播一次）`() {
        // 800ms 是"值得再起播一次"的保底：恰好达到时不触发预算型救场，避免与正常
        // 竞速尾窗重叠双跑；799ms（上一例）才走救场
        assertFalse(
            PlaybackCoordinator.zeroAttemptNeedsRescue(
                triedEmpty = true, hasScript = true, loaded = 12, total = 12, remainingMs = 800L,
            ),
        )
    }

    @Test
    fun `已尝试过脚本或无脚本 → 不救场（不掩盖真实失败与未导入终态）`() {
        // 已尝试：竞速/慢轮失败是真实证据，兜底门禁按原口径判
        assertFalse(
            PlaybackCoordinator.zeroAttemptNeedsRescue(
                triedEmpty = false, hasScript = true, loaded = 12, total = 12, remainingMs = -633L,
            ),
        )
        // 无脚本：终态提示"未导入音源脚本"职责，不是救场职责
        assertFalse(
            PlaybackCoordinator.zeroAttemptNeedsRescue(
                triedEmpty = true, hasScript = false, loaded = 0, total = 0, remainingMs = -633L,
            ),
        )
        // 剩余 799ms < MIN_BOOT_AWAIT_MS(800ms)：不足再起播一次，预算型救场生效
        assertTrue(
            PlaybackCoordinator.zeroAttemptNeedsRescue(
                triedEmpty = true, hasScript = true, loaded = 12, total = 12, remainingMs = 799L,
            ),
        )
    }

    // ---------- RC1：快竞冠军的起播窗（第 1 轮冒烟 J 复现实锤，2026-11-22） ----------
    // 复现现场：冷启动点山水之间 → 候选准备 2700ms + 竞速 1233ms → 全局预算仅剩 567ms
    // < MIN_BOOT_AWAIT_MS(800ms) → 冠军（已解析+探测通过）走 awaitStartWithin 被
    // budgetWithin 判 null → **零起播窗瞬间判死**，无任何等待日志；同轮 kw 源在断点
    // 重竞速给足窗口后 2662ms 正常起播——不是源坏，是没给机会。亚军/慢轮可播链/
    // 引擎重试早已本地窗（slowAttemptDeadlineAt），冠军是最后一个沿用全局 deadline 的
    // 起播点。

    @Test
    fun `RC1 全局预算被耗尽时冠军保底拿完整本地起播窗（旧版零窗口瞬杀）`() {
        val now = 3_000_000L
        val exhaustedGlobal = now + 567L // 剩余 567ms 的全局 deadline（复现现场实测值）
        val deadline = PlaybackCoordinator.winnerStartDeadline(exhaustedGlobal, now)
        assertEquals(now + 2_500L, deadline)
        assertTrue("冠军起播窗必须 ≥ 完整本地窗，不得沿用剩余 567ms 的全局 deadline", deadline > exhaustedGlobal)
    }

    @Test
    fun `RC1 全局预算充裕时冠军窗口与旧版一致（全局 deadline 优先，宽限不丢）`() {
        val now = 3_000_000L
        val global = now + 4_000L // 剩余 4s：旧版窗口 = min(2500, 4000) = 2500，宽限 max 1.5s 仍在
        assertEquals(global, PlaybackCoordinator.winnerStartDeadline(global, now))
    }

    @Test
    fun `RC1 全局略多于本地窗时取全局（慢连接宽限语义保留）`() {
        val now = 3_000_000L
        val global = now + 3_000L // 剩余 3s：窗口 2.5s 后还有 500ms 宽限余量（旧版口径）
        assertEquals(global, PlaybackCoordinator.winnerStartDeadline(global, now))
    }

    // ---------- RC3：预算饥饿慢轮 + 兜底门禁解锁（第 1 轮冒烟 J 实锤，2026-11-22） ----------
    // 本轮冒烟 4×『兜底门禁：仅跑0轮慢轮』+ 3×『慢轮跳过：全局预算仅剩-4832/-1999ms』，
    // 慢轮全程 0 次运行：竞速/起播窗吃光预算 → 慢轮跳过 → slowRoundsRun=0 < 2 → 门禁
    // 拦住 B站兜底 → 全部候选失败 → autoSkip。修复：预算饥饿且有过真实脚本尝试时给一次
    // 本地预算慢轮；其后仍失败则门禁放行兜底（有得听就行），不再死锁成跳歌。

    @Test
    fun `RC3 预算饥饿且第0轮且有过脚本尝试 → 放行一次饥饿慢轮`() {
        assertTrue(PlaybackCoordinator.starvationSlowRoundAllowed(round = 0, attemptedAnyScript = true))
    }

    @Test
    fun `RC3 零尝试不放行（零尝试场景由零尝试救场闸门负责，不重叠）`() {
        assertFalse(PlaybackCoordinator.starvationSlowRoundAllowed(round = 0, attemptedAnyScript = false))
    }

    @Test
    fun `RC3 第2轮及以后维持预算原判（救场只补一次）`() {
        assertFalse(PlaybackCoordinator.starvationSlowRoundAllowed(round = 1, attemptedAnyScript = true))
        assertFalse(PlaybackCoordinator.starvationSlowRoundAllowed(round = 2, attemptedAnyScript = true))
    }

    @Test
    fun `RC3 饥饿救场慢轮的本地预算量级（2s，并行探测足够一轮）`() {
        assertEquals(2_000L, PlaybackCoordinator.STARVATION_SLOW_BUDGET_MS)
    }

    @Test
    fun `RC3 饥饿但已真实尝试 → 门禁放行兜底（旧口径死锁成 autoSkip）`() {
        // 实锤现场：tried 非空（冠军+亚军起播失败）、slowRoundsRun=1（饥饿救场轮）、预算负值
        assertTrue(
            PlaybackCoordinator.fallbackGateDecision(
                autoSwitch = true, hasScript = true, noCandidatesLeft = false,
                slowRoundsRun = 1, starvedButAttempted = true,
            ),
        )
    }

    @Test
    fun `RC3 无饥饿轮时门禁口径不变（防兜底先于脚本机会的 F 根因保护不松动）`() {
        // 原有四条口径 + 新参数默认 false 时行为逐位一致
        assertFalse(
            PlaybackCoordinator.fallbackGateDecision(
                autoSwitch = true, hasScript = true, noCandidatesLeft = false,
                slowRoundsRun = 0, starvedButAttempted = false,
            ),
        )
        assertFalse(
            PlaybackCoordinator.fallbackGateDecision(
                autoSwitch = true, hasScript = true, noCandidatesLeft = false,
                slowRoundsRun = 1, starvedButAttempted = false,
            ),
        )
    }

    @Test
    fun `RC3 连切砍慢轮路径不经饥饿轮（slowRoundsRun=0 且无饥饿 → 门禁不放行，快速失败语义不变）`() {
        // 连切模式：skipSlowRoundForRapid 直接跳过慢轮块，starvationRoundRan 恒 false
        assertFalse(
            PlaybackCoordinator.fallbackGateDecision(
                autoSwitch = true, hasScript = true, noCandidatesLeft = false,
                slowRoundsRun = 0, starvedButAttempted = false,
            ),
        )
    }

    // ---------- 晚到补校验（第 5 轮冒烟疑点3 配套，2026-11-28） ----------

    /**
     * 实锤形态：wy 九张机长版 325s 流起播时校验跳过（流时长未就绪），作为唯一候选
     * 反复赢得竞速并多次触发 B站兜底，数分钟后下一次起播才被剔除。修复：跳过分支
     * 安排晚到补校验（30s 有界窗口），就绪即按同一 ±5s 判据补记剔除。
     */
    @Test
    fun `第5轮疑点3形态_wy长版325s_vs_表244s_按同一判据应剔除`() {
        assertTrue(PlaybackCoordinator.durationOffWithin(streamDurMs = 325_000L, baselineMs = 244_000L))
    }

    @Test
    fun `晚到补校验窗口量级（30s 收敛补记剔除，2s 步进轮询）`() {
        assertEquals(30_000L, PlaybackCoordinator.LATE_DURATION_VERIFY_WINDOW_MS)
        assertEquals(2_000L, PlaybackCoordinator.LATE_DURATION_VERIFY_STEP_MS)
    }

    // ---------- 兜底时长元数据口径（第 7 轮冒烟疑点4 配套，2026-11-28） ----------

    /**
     * 实锤形态：B站兜底起播传 null 时长 → 流自身时长晚到前 UI 回退声明时长（256s），
     * 拖尾 95% 按声明换算 243137ms，实际流 292778ms → 落点 83%。修复：传 B站 API
     * 自带的 MV 时长，元数据第一帧就可用；查找表基准不参与（豁免语义不变）。
     */
    @Test
    fun `兜底时长元数据采用B站API自带时长（声明回退窗根除）`() {
        assertEquals(292_778L, PlaybackCoordinator.fallbackItemDurationMs(292_778L))
        assertEquals(216_000L, PlaybackCoordinator.fallbackItemDurationMs(216_000L))
    }

    @Test
    fun `兜底时长API缺失或非正数回退null（刻意保留全流）`() {
        assertNull(PlaybackCoordinator.fallbackItemDurationMs(null))
        assertNull(PlaybackCoordinator.fallbackItemDurationMs(0L))
        assertNull(PlaybackCoordinator.fallbackItemDurationMs(-1L))
    }

    // ---------- 预热选链基准（2026-12-20 全量回归第 1 轮首曲失败实锤） ----------
    // 预热不带基准选链 → 锁定 364s 的 kw 错版本链；起播侧按池主导 237s ±5s 窗口把它
    // 过滤掉，锁失效只能现场重解析，弱网下 20s 超时首曲未起播。预热必须与起播同口径。

    @Test
    fun `预热选链基准 实体时长被池主导纠正为完整版`() {
        val pool = listOf(239_000L, 239_000L, 213_000L, 226_000L, 236_000L, 236_000L, 237_000L, 87_000L)
        val baseline = DurationGuardPolicy.preflightBaseline(
            songName = "预热基准测试曲",
            artistName = "测试歌手",
            entityDurationMs = 87_000L,
            poolDurationsMs = pool,
        )
        assertEquals(237_000L, baseline)
    }

    @Test
    fun `预热选链基准 无池样本时回退实体时长`() {
        val baseline = DurationGuardPolicy.preflightBaseline(
            songName = "预热基准无池",
            artistName = "测试歌手",
            entityDurationMs = 237_000L,
            poolDurationsMs = emptyList(),
        )
        assertEquals(237_000L, baseline)
    }

    @Test
    fun `预热选链基准 364s 错版本链在预热候选窗口外（起播侧必剔）`() {
        val baseline = DurationGuardPolicy.preflightBaseline(
            songName = "预热基准测试曲2",
            artistName = "测试歌手",
            entityDurationMs = 237_000L,
            poolDurationsMs = listOf(237_000L, 239_000L, 236_000L, 238_000L, 235_000L, 364_000L),
        )!!
        assertTrue(DurationGuardPolicy.durationOffWithin(364_000L, baseline))
        assertFalse(DurationGuardPolicy.durationOffWithin(239_000L, baseline))
    }

    // ---------- 会话表清理 ----------

    private val seededKeys = mutableListOf<String>()

    @After
    fun cleanup() {
        seededKeys.forEach { StandardDurationResolver.table.remove(it) }
        seededKeys.clear()
    }
}
