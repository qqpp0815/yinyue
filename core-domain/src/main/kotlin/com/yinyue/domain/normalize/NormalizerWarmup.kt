package com.yinyue.domain.normalize

/**
 * 归一层预热（F 根因修复②，2026-11-20 模拟器 instrumentation 定位）：
 *
 * MetadataNormalizer.normalizeSong/normalizeArtist 里的繁转简（opencc4j
 * ZhConverterUtil.toSimple）**首次调用**要在进程内加载整本 OpenCC 词典，冷进程实测
 * ~3.3s（模拟器打点：keyOf 首次 3326ms，第二次 1ms； accompanying 10MB NativeAlloc GC）。
 * 该首载只要发生在起播热路径的 keyOf（playInternal → instantBaseline → keyOf）就把
 * 起播全局预算（4.5s）吃光 → 竞速/慢轮被截断跳过 → B站兜底整曲（用户 F：冷启动首曲
 * 停留非脚本源）。第 1 轮看到的「官网查询 ~4s」里 ~3.3s 其实也是这段首载。
 *
 * 修复：进程启动时在后台线程调用 [warm]，把一次性词典加载挪出起播路径——预热完成后
 * keyOf 恒为毫秒级，归一结果与未预热完全一致（warm 不改变任何归一语义）。
 */
object NormalizerWarmup {

    @Volatile
    private var warmed = false

    /** 幂等：重复调用无副作用、无重复加载；内部异常不外抛（归一层各调用点自带 runCatching 兜底）。 */
    fun warm() {
        if (warmed) return
        synchronized(this) {
            if (warmed) return
            runCatching {
                // 走真实归一链路：normalizeSong + normalizeArtist 都会触发 opencc4j 首载，
                // 一次把两条路径的词典/类初始化全部焐热。
                MetadataNormalizer.normalizedKey("预热曲名", "预热歌手")
            }
            warmed = true
        }
    }
}
