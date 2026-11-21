package com.yinyue.player.player

import androidx.media3.common.Player

/**
 * 空 URI 占位项的纯决策函数（2026-11-21 冒烟第 16 项 K·空 URL 守卫，根因⑧）。
 *
 * 背景：车机队列同步（QueueAwarePlayer）把整个播放队列以**空 URI 占位项**全量塞进
 * delegate ExoPlayer 时间线（CarPlaylistSync 占位为空是既定设计；0.13.46 曾用合成
 * timeline 替代，引发时间停 00:00/大量跳歌/升级闪退三连事故被回退，见
 * QueueAwarePlayerGuardTest——占位项必须在 delegate 里）。当前曲缓冲到流尾时，
 * ExoPlayer 为无缝续播**预加载下一项**，空 URI 被当媒体打开：
 * CacheDataSource 未命中 → DefaultDataSource 无 scheme → 本地文件分支 →
 * FileDataSource.openLocalFile("") → ENOENT → onPlayerError，被
 * 「IO错误@尾部→自动下一首」自愈掩盖（冒烟全会话 7 次，每首完整播完触发一次）。
 * v0.13.82 的 playUrl 守卫只挡了直接起播注入点，未覆盖队列同步注入点。
 *
 * 本对象只做判定，不做 Android 运行时操作，供 JVM 单测直接钉住。
 */
internal object PlaceholderAdvance {

    /**
     * 占位项静音时长（10ms）。当前曲自然播完进入占位项的过渡由
     * PlayerController.onPositionDiscontinuity 拦截为"曲目播完"并立即切歌；
     * 若该链路失效，播放器以 10ms/项快速烧穿全部占位项到 ENDED 走既有续播链兜底，
     * 不会长时间静音卡死。必须为正（SilenceMediaSource/SinglePeriodTimeline 校验）。
     */
    const val PLACEHOLDER_SILENCE_DURATION_US: Long = 10_000L

    /**
     * 占位过渡 ENDED 回声的忽略窗口（毫秒）。live→blank 过渡瞬间播放器已在播 10ms
     * 静音期，服务端同进程 pause 常晚于该窗口落地 → 控制器侧仍收到 STATE_ENDED
     * （duration≈10ms）。此时"曲目播完"已由占位过渡信号发出，这条 ENDED 只是回声。
     */
    const val PLACEHOLDER_ADVANCE_ECHO_WINDOW_MS: Long = 3_000L

    /**
     * 是否忽略一次 STATE_ENDED（纯函数，第 2 轮冒烟 item4 实锤配套）：
     * 当前窗口是空占位项 且 近 [PLACEHOLDER_ADVANCE_ECHO_WINDOW_MS] 内已发过
     * live→blank 占位过渡信号 → 该 ENDED 是 10ms 静音期播完的回声，忽略——
     * 否则它在 playInternal 置 switching=true 之前重入 onTrackEnded → 二次
     * nextTrack 连跳两首（起风了→晚风被 21ms 后的占位 ENDED 抢跳成山水之间）。
     * 近窗无占位过渡信号的空占位 ENDED **不忽略**：那是"占位过渡拦截链失效、
     * 快速烧穿到 ENDED"的兜底信号（BlankPlaceholderMediaSource 设计兜底），必须放行。
     */
    fun shouldIgnoreBlankEndedEcho(currentUriBlank: Boolean, advanceWithinEchoWindow: Boolean): Boolean =
        currentUriBlank && advanceWithinEchoWindow

    /**
     * 空/无 scheme URI（= 队列同步占位项特征）：不得作为媒体数据源打开。
     * "file://" 无路径与空串同罪（FileDataSource File("") 同样 ENOENT），
     * 与 PlayerController.playUrl 的 v0.13.82 守卫同口径。
     */
    fun isBlankPlaceholderUri(url: String?): Boolean = url.isNullOrBlank() || url == "file://"

    /**
     * 播放器自然过渡进空占位项 = 前一曲真实播放完毕。
     * 判定三要素：① position discontinuity 原因是自动过渡（非 seek/replace）；
     * ② 旧窗口是 live 直链（非空 URI）；③ 新窗口是空占位项。
     * 烧穿的 blank→blank 步（fromUri 也为空）不判真——防止 onTrackEnded 重入连跳两首。
     */
    fun isPlaceholderAdvance(
        discontinuityReason: Int,
        fromUri: String?,
        toUri: String?,
    ): Boolean =
        discontinuityReason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION &&
            !isBlankPlaceholderUri(fromUri) &&
            isBlankPlaceholderUri(toUri)
}
