package com.cctvlive.app.engine

import android.os.SystemClock
import com.cctvlive.app.data.model.ProbeResult
import com.cctvlive.app.data.model.ProbeStatus
import com.cctvlive.app.data.model.SourceKind
import com.cctvlive.app.data.model.StreamSource
import com.cctvlive.app.net.Http
import com.cctvlive.app.net.await
import com.cctvlive.app.player.WebStage
import com.cctvlive.app.youtube.NewPipeDownloader
import com.cctvlive.app.youtube.YouTubeResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okio.BufferedSource
import java.io.InterruptedIOException
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * 单条线路测速：请求 .m3u8 索引（主索引则继续取码率最高的子索引）→ 下载首个视频分片，
 * 得到首字节延迟 TTFB 与实测下载速率 KB/s；403/404、超时、空列表均判为不可用。
 */
object SpeedProbe {
    private const val HTTP_TIMEOUT_MS = 12_000L
    private const val YOUTUBE_TIMEOUT_MS = 25_000L
    private const val SAMPLE_MAX_BYTES = 1024 * 1024L
    private const val SAMPLE_MAX_MS = 3_000L
    private const val PLAYLIST_MAX_BYTES = 512 * 1024L

    private val BANDWIDTH = Regex("BANDWIDTH=(\\d+)")
    private val RESOLUTION = Regex("RESOLUTION=(\\d+)x(\\d+)")
    private const val WEB_HEIGHT = 720
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "speed-probe").apply { isDaemon = true }
    }

    /** 记录一次测速发起的全部请求，协程取消 / 超时时统一中断，避免阻塞线程堆积。 */
    private class CallGroup {
        private val calls = ArrayList<Call>()
        private var cancelled = false

        @Synchronized
        fun newCall(request: Request): Call {
            val call = Http.client().newCall(request)
            if (cancelled) call.cancel() else calls += call
            return call
        }

        @Synchronized
        fun cancelAll() {
            cancelled = true
            calls.forEach {
                try {
                    it.cancel()
                } catch (ignored: Throwable) {
                }
            }
            calls.clear()
        }
    }

    suspend fun probe(source: StreamSource): ProbeResult =
        when (source.kind) {
            SourceKind.YOUTUBE -> probeYouTube(source)
            SourceKind.WEB -> probeWeb(source)
            else -> probeHttp(source.url, source.userAgent, source.referer)
        }

    /** 央视官网线路：视频由官方网页播放器自己取流，这里只确认直播页能打开。 */
    private suspend fun probeWeb(source: StreamSource): ProbeResult {
        val url = source.url.toHttpUrlOrNull() ?: return failed(0, 0, "bad url")
        val startedAt = SystemClock.elapsedRealtime()
        val result = withTimeoutOrNull(HTTP_TIMEOUT_MS) {
            try {
                // 关闭响应体会读网络，必须离开主线程
                withContext(Dispatchers.IO) {
                Http.client().newCall(request(url, WebStage.USER_AGENT, null)).await().use { response ->
                    val ttfb = SystemClock.elapsedRealtime() - startedAt
                    if (response.isSuccessful) {
                        ProbeResult(ProbeStatus.OK, ttfbMs = ttfb, httpCode = response.code, playUrl = source.url, isHls = false, height = WEB_HEIGHT)
                    } else {
                        failed(response.code, ttfb, "http ${response.code}")
                    }
                }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                ProbeResult(status = ProbeStatus.FAILED, error = e.message ?: e.javaClass.simpleName)
            }
        }
        return result ?: ProbeResult(status = ProbeStatus.TIMEOUT, error = "timeout")
    }

    /** YouTube：先原生解析 hlsManifestUrl，再对解析结果做一次真实测速确认可播。 */
    private suspend fun probeYouTube(source: StreamSource): ProbeResult {
        val result = withTimeoutOrNull(YOUTUBE_TIMEOUT_MS) {
            try {
                var hls = YouTubeResolver.resolve(source.url)
                var probe = probeHttp(hls, NewPipeDownloader.USER_AGENT, null)
                if (!probe.ok && probe.status != ProbeStatus.TIMEOUT) {
                    // 缓存的令牌可能已过期：强制重新解析一次
                    hls = YouTubeResolver.resolve(source.url, force = true)
                    probe = probeHttp(hls, NewPipeDownloader.USER_AGENT, null)
                }
                probe.copy(playUrl = hls, isHls = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                android.util.Log.w("CCTV", "youtube probe failed: ${source.url}", e)
                ProbeResult(status = ProbeStatus.FAILED, error = e.message ?: e.javaClass.simpleName)
            }
        }
        return result ?: ProbeResult(status = ProbeStatus.TIMEOUT, error = "timeout")
    }

    suspend fun probeHttp(url: String, userAgent: String?, referer: String?): ProbeResult {
        val group = CallGroup()
        val result = withTimeoutOrNull(HTTP_TIMEOUT_MS) {
            suspendCancellableCoroutine<ProbeResult> { cont ->
                cont.invokeOnCancellation { group.cancelAll() }
                executor.execute {
                    val value = try {
                        probeBlocking(group, url, userAgent, referer)
                    } catch (e: InterruptedIOException) {
                        ProbeResult(status = ProbeStatus.TIMEOUT, error = "timeout")
                    } catch (e: Throwable) {
                        ProbeResult(status = ProbeStatus.FAILED, error = e.message ?: e.javaClass.simpleName)
                    }
                    if (cont.isActive) cont.resume(value)
                }
            }
        }
        if (result == null) group.cancelAll()
        return result ?: ProbeResult(status = ProbeStatus.TIMEOUT, error = "timeout")
    }

    private fun request(url: HttpUrl, userAgent: String?, referer: String?): Request {
        val builder = Request.Builder().url(url)
            .header("User-Agent", userAgent?.takeIf { it.isNotBlank() } ?: Http.FALLBACK_UA)
            .header("Accept", "*/*")
        if (!referer.isNullOrBlank()) builder.header("Referer", referer)
        return builder.build()
    }

    private fun failed(code: Int, ttfb: Long, message: String) =
        ProbeResult(status = ProbeStatus.FAILED, httpCode = code, ttfbMs = ttfb, error = message)

    private fun probeBlocking(group: CallGroup, url: String, userAgent: String?, referer: String?): ProbeResult {
        val startUrl = url.toHttpUrlOrNull() ?: return failed(0, 0, "invalid url")
        val startedAt = SystemClock.elapsedRealtime()

        return group.newCall(request(startUrl, userAgent, referer)).execute().use { response ->
            val ttfb = SystemClock.elapsedRealtime() - startedAt
            if (!response.isSuccessful) return failed(response.code, ttfb, "HTTP ${response.code}")
            val body = response.body ?: return failed(response.code, ttfb, "empty body")
            val contentType = response.header("Content-Type").orEmpty().lowercase()
            val source = body.source()

            if (!looksLikePlaylist(source)) {
                // 非 HLS（如 FLV / TS 长连接）：直接对该响应流测速
                if (contentType.contains("text/html") || contentType.contains("json")) {
                    return failed(response.code, ttfb, "not media")
                }
                val sample = measure(source) ?: return failed(response.code, ttfb, "no data")
                return ProbeResult(ProbeStatus.OK, sample.speed, ttfb, response.code, url, isHls = false, height = sample.height)
            }

            var playlistUrl = response.request.url
            var playlist = readPlaylist(source)
            var declaredHeight = 0

            // 主索引：取 BANDWIDTH 最高的子索引继续
            if (playlist.contains("#EXT-X-STREAM-INF")) {
                val picked = pickVariant(playlist) ?: return failed(response.code, ttfb, "no variant")
                val variant = picked.first
                declaredHeight = picked.second
                val variantUrl = playlistUrl.resolve(variant) ?: return failed(response.code, ttfb, "bad variant url")
                group.newCall(request(variantUrl, userAgent, referer)).execute().use { variantResponse ->
                    if (!variantResponse.isSuccessful) {
                        return failed(variantResponse.code, ttfb, "HTTP ${variantResponse.code}")
                    }
                    playlistUrl = variantResponse.request.url
                    playlist = readPlaylist(variantResponse.body?.source() ?: return failed(0, ttfb, "empty body"))
                }
            }

            val segment = playlist.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                ?: return failed(response.code, ttfb, "no segment")
            val segmentUrl = playlistUrl.resolve(segment) ?: return failed(response.code, ttfb, "bad segment url")

            group.newCall(request(segmentUrl, userAgent, referer)).execute().use { segmentResponse ->
                if (!segmentResponse.isSuccessful) {
                    return failed(segmentResponse.code, ttfb, "segment HTTP ${segmentResponse.code}")
                }
                val sample = segmentResponse.body?.source()?.let { measure(it) }
                    ?: return failed(segmentResponse.code, ttfb, "empty segment")
                // 以分片里实际的画面为准，读不出来再用索引里声明的分辨率
                val height = if (sample.height > 0) sample.height else declaredHeight
                return ProbeResult(ProbeStatus.OK, sample.speed, ttfb, response.code, url, isHls = true, height = height)
            }
        }
    }

    private fun looksLikePlaylist(source: BufferedSource): Boolean {
        return try {
            source.request(16)
            val peek = source.peek()
            val head = peek.readUtf8(minOf(16L, source.buffer.size))
            head.contains("#EXTM3U") || head.trimStart('\uFEFF', ' ', '\r', '\n').startsWith("#EXT")
        } catch (e: Exception) {
            false
        }
    }

    private fun readPlaylist(source: BufferedSource): String {
        source.request(PLAYLIST_MAX_BYTES)
        return source.buffer.clone().readUtf8()
    }

    /** 返回码率最高的子索引地址及其声明的画面高度（未声明为 0）。 */
    private fun pickVariant(master: String): Pair<String, Int>? {
        var best: String? = null
        var bestHeight = 0
        var bestBandwidth = -1L
        var pending = -1L
        var pendingHeight = 0
        for (raw in master.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pending = BANDWIDTH.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                pendingHeight = RESOLUTION.find(line)?.groupValues?.get(2)?.toIntOrNull() ?: 0
            } else if (line.isNotEmpty() && !line.startsWith("#") && pending >= 0) {
                if (pending > bestBandwidth) {
                    bestBandwidth = pending
                    best = line
                    bestHeight = pendingHeight
                }
                pending = -1
            }
        }
        return best?.let { it to bestHeight }
    }

    /** 读取最多 1 MB / 3 秒，返回 KB/s；数据不足 1 KB 视为无效。 */
    private class Sample(val speed: Double, val height: Int)

    private fun measure(source: BufferedSource): Sample? {
        val buffer = ByteArray(16 * 1024)
        val kept = ByteArray(SAMPLE_MAX_BYTES.toInt())
        val begin = SystemClock.elapsedRealtime()
        var total = 0L
        while (total < SAMPLE_MAX_BYTES) {
            val read = source.read(buffer)
            if (read < 0) break
            System.arraycopy(buffer, 0, kept, total.toInt(), minOf(read, kept.size - total.toInt()))
            total += read
            if (SystemClock.elapsedRealtime() - begin >= SAMPLE_MAX_MS) break
        }
        if (total < 1024) return null
        val elapsedMs = (SystemClock.elapsedRealtime() - begin).coerceAtLeast(20)
        val speed = total / 1024.0 / (elapsedMs / 1000.0)
        return Sample(speed, VideoSize.detectHeight(kept, minOf(total, SAMPLE_MAX_BYTES).toInt()))
    }
}
