package com.cctvlive.app.data.model

import com.google.gson.annotations.SerializedName

/*
 * channels.json 的 Gson 映射。Gson 通过 Unsafe 实例化对象，不会执行 Kotlin 默认值，
 * 因此所有字段声明为可空，并通过扩展属性提供安全的默认值。
 */

data class RemoteConfig(
    @SerializedName("version") val version: Long? = null,
    @SerializedName("updated_at") val updatedAt: String? = null,
    @SerializedName("global_config") val globalConfig: GlobalConfig? = null,
    @SerializedName("channels") val channels: List<ChannelConfig?>? = null
) {
    val safeVersion: Long get() = version ?: 0L
    val safeChannels: List<ChannelConfig>
        get() = channels.orEmpty().filterNotNull().filter { !it.id.isNullOrBlank() && !it.name.isNullOrBlank() }
    val subscriptions: List<M3uSubscription>
        get() = globalConfig?.m3uSubscriptions.orEmpty().filterNotNull().filter { !it.url.isNullOrBlank() }
}

data class GlobalConfig(
    @SerializedName("default_user_agent") val defaultUserAgent: String? = null,
    @SerializedName("default_referer") val defaultReferer: String? = null,
    @SerializedName("m3u_subscriptions") val m3uSubscriptions: List<M3uSubscription?>? = null,
    /** 订阅线路的 URL 含其中任一关键字即丢弃（用于剔除内容错误的线路）。 */
    @SerializedName("blocked_url_keywords") val blockedUrlKeywords: List<String?>? = null
)

data class M3uSubscription(
    @SerializedName("name") val name: String? = null,
    @SerializedName("name_en") val nameEn: String? = null,
    @SerializedName("url") val url: String? = null,
    @SerializedName("weight") val weight: Double? = null
)

data class ChannelConfig(
    @SerializedName("id") val id: String? = null,
    @SerializedName("number") val number: String? = null,
    @SerializedName("name") val name: String? = null,
    /** 可选英文名；缺失或为空时界面回退显示 [name] */
    @SerializedName("name_en") val nameEn: String? = null,
    @SerializedName("aliases") val aliases: List<String?>? = null,
    @SerializedName("youtube_url") val youtubeUrl: String? = null,
    /** 央视网官方直播页地址；非空时生成「央视官网」线路，由应用内的官方网页播放器播放 */
    @SerializedName("official_page") val officialPage: String? = null,
    @SerializedName("custom_streams") val customStreams: List<CustomStream?>? = null
) {
    val safeId: String get() = id.orEmpty()
    val safeName: String get() = name.orEmpty()
    val safeNumber: String get() = number ?: ""

    /** 按当前语言取展示名：英文界面优先 name_en，缺失则回退 name。 */
    fun displayName(preferEnglish: Boolean): String =
        if (preferEnglish) nameEn?.trim()?.takeIf { it.isNotEmpty() } ?: safeName else safeName
    val safeAliases: List<String> get() = aliases.orEmpty().filterNotNull()
    val safeCustomStreams: List<CustomStream>
        get() = customStreams.orEmpty().filterNotNull().filter { !it.url.isNullOrBlank() }
}

data class CustomStream(
    @SerializedName("name") val name: String? = null,
    @SerializedName("url") val url: String? = null,
    @SerializedName("weight") val weight: Double? = null,
    @SerializedName("referer") val referer: String? = null,
    @SerializedName("user_agent") val userAgent: String? = null
)

// ---------------------------------------------------------------------------
// 运行期模型
// ---------------------------------------------------------------------------

/** 从外部 M3U 订阅中归并到某个频道下的一条线路。 */
data class M3uEntry(
    /** 订阅名（可为空串，界面用「订阅源 N」兜底） */
    val subscriptionName: String,
    val subscriptionNameEn: String?,
    /** 订阅在列表中的序号（1 起），用于无名订阅的兜底标签 */
    val labelNo: Int,
    /** 同一订阅内该频道的第几条线路（1 起），大于 1 时展示「#n」 */
    val ordinal: Int,
    val url: String,
    val weight: Double,
    val userAgent: String? = null,
    val referer: String? = null
)

enum class SourceKind { YOUTUBE, WEB, CUSTOM, M3U }

/** 参与测速 / 播放的一条候选线路。 */
data class StreamSource(
    /** 频道内唯一键 */
    val key: String,
    /**
     * 基础名称（不含语言相关的后缀）。最终展示文案由 ui/Labels 按当前语言拼装：
     * YouTube 用固定文案，反代线路追加「[加速] / [Boost]」，空名用「订阅源 N / Playlist N」兜底。
     */
    val name: String,
    val nameEn: String? = null,
    val labelNo: Int = 0,
    val ordinal: Int = 1,
    /** 实际请求地址：直连为原始地址，反代为「网关前缀 + 原始地址」；YouTube 为频道直播页地址 */
    val url: String,
    /** 原始地址（未套反代） */
    val rawUrl: String,
    val kind: SourceKind,
    val weight: Double,
    val userAgent: String?,
    val referer: String?,
    val isProxied: Boolean
)

enum class ProbeStatus { PENDING, TESTING, OK, TIMEOUT, FAILED }

data class ProbeResult(
    val status: ProbeStatus = ProbeStatus.PENDING,
    /** 首个分片实测下载速率 KB/s */
    val speedKBps: Double = 0.0,
    /** 索引请求首字节延迟 ms */
    val ttfbMs: Long = 0,
    val httpCode: Int = 0,
    /** 实际交给播放器的地址（YouTube 为解析出的 hlsManifestUrl） */
    val playUrl: String? = null,
    val isHls: Boolean = true,
    val error: String? = null,
    /** 画面高度（像素），0 表示没测出来 */
    val height: Int = 0
) {
    val ok: Boolean get() = status == ProbeStatus.OK
    val done: Boolean get() = status == ProbeStatus.OK || status == ProbeStatus.TIMEOUT || status == ProbeStatus.FAILED
}

/** 一条线路及其测速结果；[playFailed] 表示测速通过但实际播放失败。 */
data class SourceState(
    val source: StreamSource,
    val probe: ProbeResult = ProbeResult(),
    val playFailed: Boolean = false
) {
    val usable: Boolean get() = probe.ok && !playFailed
}
