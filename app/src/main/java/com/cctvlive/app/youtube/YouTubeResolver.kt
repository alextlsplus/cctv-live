package com.cctvlive.app.youtube

import android.os.SystemClock
import com.cctvlive.app.net.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * YouTube 官方直播流原生提取（不使用 WebView）：
 *  1. 频道直播页（https://www.youtube.com/@xxx/live）→ 取 canonical 链接得到当前直播的 videoId；
 *  2. NewPipeExtractor 解析该视频，取 hlsManifestUrl（.m3u8）交给 ExoPlayer。
 * 解析结果带时效令牌（约 6 小时），缓存 4 小时；播放遇到 403 时以 force=true 重新解析。
 */
object YouTubeResolver {
    /** 频道当前没有在直播（界面据此显示「未开播」而不是「失效」） */
    const val NOT_LIVE = "channel is not live"
    private const val CACHE_TTL_MS = 4 * 60 * 60 * 1000L

    private val VIDEO_ID = Regex("[A-Za-z0-9_-]{11}")
    private val CANONICAL = Regex("<link rel=\"canonical\" href=\"https://www\\.youtube\\.com/watch\\?v=([A-Za-z0-9_-]{11})\"")
    private val OG_URL = Regex("<meta property=\"og:url\" content=\"https://www\\.youtube\\.com/watch\\?v=([A-Za-z0-9_-]{11})\"")
    private val WATCH_PARAM = Regex("[?&]v=([A-Za-z0-9_-]{11})")
    private val SHORT_LINK = Regex("youtu\\.be/([A-Za-z0-9_-]{11})")
    private val LIVE_PATH = Regex("youtube\\.com/(?:live|embed)/([A-Za-z0-9_-]{11})")

    private class Cached(val hlsUrl: String, val at: Long)

    private val cache = ConcurrentHashMap<String, Cached>()

    fun isYouTubeHost(url: String): Boolean =
        url.contains("googlevideo.com") || url.contains("youtube.com") || url.contains("youtu.be")

    fun invalidate(pageUrl: String) {
        cache.remove(pageUrl)
    }

    @Throws(IOException::class)
    suspend fun resolve(pageUrl: String, force: Boolean = false): String = withContext(Dispatchers.IO) {
        if (!force) {
            cache[pageUrl]?.let { cached ->
                if (SystemClock.elapsedRealtime() - cached.at < CACHE_TTL_MS) return@withContext cached.hlsUrl
            }
        }
        val videoId = directVideoId(pageUrl) ?: findLiveVideoId(pageUrl)
        val info = try {
            StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId")
        } catch (e: IOException) {
            throw e
        } catch (t: Throwable) {
            throw IOException("YouTube extraction failed: ${t.javaClass.simpleName}: ${t.message}", t)
        }
        val hls = info.hlsUrl
        if (hls.isNullOrBlank()) throw IOException("no live HLS stream")
        cache[pageUrl] = Cached(hls, SystemClock.elapsedRealtime())
        hls
    }

    private fun directVideoId(url: String): String? {
        WATCH_PARAM.find(url)?.let { return it.groupValues[1] }
        SHORT_LINK.find(url)?.let { return it.groupValues[1] }
        LIVE_PATH.find(url)?.let { return it.groupValues[1] }
        if (VIDEO_ID.matches(url)) return url
        return null
    }

    /** 频道的 /live 页面在有直播时，其 canonical 链接指向 watch?v=<直播视频 ID>。 */
    private fun findLiveVideoId(pageUrl: String): String {
        val request = Request.Builder()
            .url(pageUrl)
            .header("User-Agent", NewPipeDownloader.USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.8")
            .header("Cookie", NewPipeDownloader.CONSENT_COOKIE)
            .build()
        return Http.client().newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("YouTube live page HTTP ${response.code}")
            val redirected = WATCH_PARAM.find(response.request.url.toString())?.groupValues?.get(1)
            if (redirected != null) {
                redirected
            } else {
                val html = response.body?.string().orEmpty()
                CANONICAL.find(html)?.groupValues?.get(1)
                    ?: OG_URL.find(html)?.groupValues?.get(1)
                    ?: throw IOException(NOT_LIVE)
            }
        }
    }
}
