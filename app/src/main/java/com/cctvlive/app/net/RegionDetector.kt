package com.cctvlive.app.net

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 判断当前网络是「中国大陆」还是「海外」，用于决定是否启用 YouTube 官方源与 [加速] 反代线路。
 *
 * 并发做两件事（各自最多约 4 秒）：
 *  1. 出口 IP 归属地：请求 Cloudflare 的 /cdn-cgi/trace，读取其中的 `loc=XX`（不携带任何用户信息）；
 *  2. YouTube 连通性：请求 https://www.youtube.com/generate_204。
 *
 * 判定规则：
 *  - 归属地不是 CN                → 海外
 *  - 归属地是 CN，但 YouTube 可达  → 按海外处理（设备已有可用的代理 / 加速通道）
 *  - 归属地是 CN，且 YouTube 不可达 → 中国大陆
 *  - 归属地未知，YouTube 可达      → 海外
 *  - 两者都失败（多半是断网）      → null，保留上一次的判断
 * 请求经过全局 OkHttp，因此设置里的 HTTP 代理 / DoH 会被计入判断结果。
 */
object RegionDetector {
    private const val TRACE_URL = "https://www.cloudflare.com/cdn-cgi/trace"
    private const val YOUTUBE_PING_URL = "https://www.youtube.com/generate_204"
    private const val TIMEOUT_MS = 4_000L

    /** @return true = 中国大陆，false = 海外，null = 无法判断 */
    suspend fun detect(): Boolean? = coroutineScope {
        val client = Http.client().newBuilder()
            .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(TIMEOUT_MS + 1_000, TimeUnit.MILLISECONDS)
            .build()

        val country = async {
            withTimeoutOrNull(TIMEOUT_MS + 1_000) {
                try {
                    client.newCall(request(TRACE_URL)).await().use { response ->
                        if (!response.isSuccessful) {
                            null
                        } else {
                            response.body?.string()
                                ?.lineSequence()
                                ?.firstOrNull { it.startsWith("loc=") }
                                ?.substringAfter('=')?.trim()?.uppercase()
                                ?.takeIf { it.length == 2 }
                        }
                    }
                } catch (e: Exception) {
                    null
                }
            }
        }
        val youtubeReachable = async {
            withTimeoutOrNull(TIMEOUT_MS + 1_000) {
                try {
                    client.newCall(request(YOUTUBE_PING_URL)).await().use { it.code in 200..399 }
                } catch (e: Exception) {
                    false
                }
            } ?: false
        }

        val loc = country.await()
        val youtube = youtubeReachable.await()
        when {
            loc != null && loc != "CN" -> false
            youtube -> false
            loc == "CN" -> true
            else -> null
        }
    }

    private fun request(url: String): Request =
        Request.Builder().url(url).header("User-Agent", Http.FALLBACK_UA).header("Cache-Control", "no-cache").build()
}
