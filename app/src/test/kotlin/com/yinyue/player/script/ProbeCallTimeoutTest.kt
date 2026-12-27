package com.yinyue.player.script

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 探测/下载客户端整呼叫硬顶回归（第 5 轮冒烟疑点5 实锤，2026-11-28）：
 *
 * 实锤形态：第二次批量探测在 293/300 卡死 25 分钟（『春日影 v1.js』下载挂起），
 * force-stop 才脱困。根因：connectTimeout(5s)/readTimeout(8s) 只约束建连与**相邻字节
 * 间隔**——慢滴流响应（服务器持续小流量供字节）可无限绕过 readTimeout。
 * 修复：callTimeout=30s 为整个呼叫（DNS+建连+读完全部字节）的绝对上限。
 */
class ProbeCallTimeoutTest {

    @Test
    fun `探测客户端配置整呼叫硬顶 30s（慢滴流到点必断，不再挂死探测）`() {
        assertEquals(30_000L, SourceBatchProber.PROBE_CALL_TIMEOUT_MS)
        assertEquals(
            "OkHttpClient 必须带 callTimeout（readTimeout 对慢滴流无效）",
            30_000L,
            SourceBatchProber.http.callTimeoutMillis.toLong(),
        )
    }

    @Test
    fun `connect与read超时口径不回归（既有快失败语义保留）`() {
        assertEquals(5_000, SourceBatchProber.http.connectTimeoutMillis)
        assertEquals(8_000, SourceBatchProber.http.readTimeoutMillis)
    }
}
