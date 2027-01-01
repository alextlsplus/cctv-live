package com.cctvlive.app.engine

import com.cctvlive.app.data.Settings
import com.cctvlive.app.data.model.ChannelConfig
import com.cctvlive.app.data.model.GlobalConfig
import com.cctvlive.app.data.model.M3uEntry
import com.cctvlive.app.data.model.SourceKind
import com.cctvlive.app.data.model.StreamSource
import com.cctvlive.app.net.Http
import java.net.URLEncoder

/** 根据频道配置 + M3U 归并结果 + 用户设置，在内存中生成候选线路列表（直连 / [加速] 双轨）。 */
object SourceBuilder {
    /**
     * 套用反代网关前缀：
     *  - 前缀含 `=` 或 `?`（如 https://x.workers.dev/?token=cctv2026&url=）→ URL 编码后拼接到末尾；
     *  - 否则按路径拼接（如 https://proxy.example.com/ + https://origin/live.m3u8）。
     */
    fun proxiedUrl(prefix: String, rawUrl: String, referer: String? = null, defaultReferer: String? = null): String {
        val p = prefix.trim()
        return if (p.contains('=') || p.contains('?')) {
            val base = p + URLEncoder.encode(rawUrl, "UTF-8")
            // 配套 workers/proxy.js 支持通过 referer 参数透传单源自定义 Referer
            if (!referer.isNullOrBlank() && referer != defaultReferer) {
                base + "&referer=" + URLEncoder.encode(referer, "UTF-8")
            } else {
                base
            }
        } else {
            (if (p.endsWith("/")) p else "$p/") + rawUrl
        }
    }

    fun build(
        channel: ChannelConfig,
        global: GlobalConfig?,
        m3uEntries: List<M3uEntry>,
        settings: Settings,
        /** 中国大陆网络：不生成 YouTube 官方源，也不生成 [加速] 反代副本 */
        mainland: Boolean = false,
        /** 是否生成「央视官网」线路（系统网页组件过旧或该频道在当前地区被限制时为 false） */
        webEnabled: Boolean = true
    ): List<StreamSource> {
        val defaultUa = settings.userAgent.ifBlank { global?.defaultUserAgent.orEmpty() }.ifBlank { Http.FALLBACK_UA }
        val defaultReferer = settings.referer.ifBlank { global?.defaultReferer.orEmpty() }.trim()
        val proxyPrefix = settings.proxyPrefix.trim()
        val proxyEnabled = !mainland && proxyPrefix.startsWith("http", ignoreCase = true)

        val sources = ArrayList<StreamSource>()
        val seenRaw = HashSet<String>()

        // 1) YouTube 官方源：走 Google 全球 CDN，不生成 [加速] 副本
        val youtubeUrl = channel.youtubeUrl?.trim()
        if (!mainland && !youtubeUrl.isNullOrEmpty()) {
            sources += StreamSource(
                key = "yt",
                name = "",
                url = youtubeUrl,
                rawUrl = youtubeUrl,
                kind = SourceKind.YOUTUBE,
                weight = 10.0,
                userAgent = null,
                referer = null,
                isProxied = false
            )
        }

        // 1.5) 央视官网：官方网页播放器直接播放，国内外都可用，不测速、不生成 [加速] 副本
        val officialPage = channel.officialPage?.trim()
        if (webEnabled && !officialPage.isNullOrEmpty() && officialPage.startsWith("http", ignoreCase = true)) {
            sources += StreamSource(
                key = "web",
                name = "",
                url = officialPage,
                rawUrl = officialPage,
                kind = SourceKind.WEB,
                weight = 10.0,
                userAgent = null,
                referer = null,
                isProxied = false
            )
        }

        fun addDualTrack(
            name: String, nameEn: String?, labelNo: Int, ordinal: Int, rawUrl: String, kind: SourceKind,
            weight: Double, userAgent: String?, referer: String?
        ) {
            val url = rawUrl.trim()
            if (!url.startsWith("http", ignoreCase = true) || !seenRaw.add(url)) return
            val ua = userAgent?.takeIf { it.isNotBlank() } ?: defaultUa
            val ref = (referer?.takeIf { it.isNotBlank() } ?: defaultReferer).takeIf { it.isNotBlank() }
            // 原始直连线路
            sources += StreamSource(
                key = "d|$url", name = name, nameEn = nameEn, labelNo = labelNo, ordinal = ordinal,
                url = url, rawUrl = url, kind = kind, weight = weight, userAgent = ua, referer = ref, isProxied = false
            )
            // 反代加速线路：界面展示时追加「[加速] / [Boost]」后缀
            if (proxyEnabled) {
                sources += StreamSource(
                    key = "p|$url",
                    name = name,
                    nameEn = nameEn,
                    labelNo = labelNo,
                    ordinal = ordinal,
                    url = proxiedUrl(proxyPrefix, url, ref, "https://tv.cctv.com/"),
                    rawUrl = url,
                    kind = kind,
                    weight = weight,
                    userAgent = ua,
                    referer = ref,
                    isProxied = true
                )
            }
        }

        // 2) channels.json 中的 custom_streams
        channel.safeCustomStreams.forEachIndexed { index, stream ->
            addDualTrack(
                stream.name?.trim().orEmpty(), null, index + 1, 1,
                stream.url!!, SourceKind.CUSTOM, stream.weight ?: 1.0, stream.userAgent, stream.referer
            )
        }

        // 3) 从 m3u_subscriptions / 自定义订阅归并来的外部源
        for (entry in m3uEntries) {
            addDualTrack(
                entry.subscriptionName, entry.subscriptionNameEn, entry.labelNo, entry.ordinal,
                entry.url, SourceKind.M3U, entry.weight, entry.userAgent, entry.referer
            )
        }
        return sources
    }
}
