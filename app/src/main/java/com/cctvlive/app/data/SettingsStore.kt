package com.cctvlive.app.data

import android.content.Context
import android.content.SharedPreferences
import com.cctvlive.app.BuildConfig

/** 用户设置快照。data class 便于整体比较，判断哪些部分需要热生效。 */
data class Settings(
    val remoteConfigUrl: String,
    val proxyPrefix: String,
    val dohMode: String,
    val userAgent: String,
    val referer: String,
    val httpProxy: String,
    val customM3u: String,
    /** 网络区域：自动判断 / 强制中国大陆 / 强制海外 */
    val regionMode: String = SettingsStore.REGION_AUTO
) {
    /** 影响 OkHttpClient 构建的设置 */
    val networkKey: String get() = "$dohMode|$httpProxy"

    /** 影响候选线路列表（请求头、反代副本）的设置 */
    val sourceKey: String get() = "$proxyPrefix|$userAgent|$referer|$regionMode"

    /** 自定义 M3U：每行 "链接" 或 "名称,链接"；返回 (名称, 链接)，未写名称时名称为空串 */
    fun customSubscriptions(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (line in customM3u.lines()) {
            val text = line.trim()
            if (text.isEmpty() || text.startsWith("#")) continue
            val schemeAt = text.indexOf("http")
            if (schemeAt < 0) continue
            val url = text.substring(schemeAt).trim()
            val label = text.substring(0, schemeAt).trim().trimEnd(',', '，', ' ')
            out += label to url
        }
        return out
    }
}

class SettingsStore(context: Context) {
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun load(): Settings = Settings(
        remoteConfigUrl = sp.getString(K_REMOTE, null) ?: BuildConfig.DEFAULT_REMOTE_CONFIG_URL,
        proxyPrefix = sp.getString(K_PROXY_PREFIX, "").orEmpty(),
        dohMode = sp.getString(K_DOH, DOH_OFF) ?: DOH_OFF,
        userAgent = sp.getString(K_UA, "").orEmpty(),
        referer = sp.getString(K_REFERER, "").orEmpty(),
        httpProxy = sp.getString(K_HTTP_PROXY, "").orEmpty(),
        customM3u = sp.getString(K_M3U, "").orEmpty(),
        regionMode = sp.getString(K_REGION, REGION_AUTO) ?: REGION_AUTO
    )

    fun save(s: Settings) {
        sp.edit()
            .putString(K_REMOTE, s.remoteConfigUrl.trim())
            .putString(K_PROXY_PREFIX, s.proxyPrefix.trim())
            .putString(K_DOH, s.dohMode)
            .putString(K_UA, s.userAgent.trim())
            .putString(K_REFERER, s.referer.trim())
            .putString(K_HTTP_PROXY, s.httpProxy.trim())
            .putString(K_M3U, s.customM3u.trim())
            .putString(K_REGION, s.regionMode)
            .apply()
    }

    fun defaults(): Settings = Settings(
        remoteConfigUrl = BuildConfig.DEFAULT_REMOTE_CONFIG_URL,
        proxyPrefix = "", dohMode = DOH_OFF, userAgent = "", referer = "", httpProxy = "", customM3u = ""
    )

    var lastChannelId: String?
        get() = sp.getString(K_LAST_CHANNEL, null)
        set(value) = sp.edit().putString(K_LAST_CHANNEL, value).apply()

    /** 是否自动检查并下载应用更新；在设置页切换后立即生效 */
    var autoUpdate: Boolean
        get() = sp.getBoolean(K_AUTO_UPDATE, true)
        set(value) = sp.edit().putBoolean(K_AUTO_UPDATE, value).apply()

    /** 最近一次自动判断的结果：true = 中国大陆，false = 海外，null = 尚未判断过 */
    var detectedMainland: Boolean?
        get() = if (sp.contains(K_DETECTED_MAINLAND)) sp.getBoolean(K_DETECTED_MAINLAND, false) else null
        set(value) {
            val editor = sp.edit()
            if (value == null) editor.remove(K_DETECTED_MAINLAND) else editor.putBoolean(K_DETECTED_MAINLAND, value)
            editor.apply()
        }

    companion object {
        const val REGION_AUTO = "auto"
        const val REGION_MAINLAND = "cn"
        const val REGION_OVERSEAS = "global"

        const val DOH_OFF = "off"
        const val DOH_CLOUDFLARE = "cloudflare"
        const val DOH_ALIDNS = "alidns"

        private const val K_REMOTE = "remote_config_url"
        private const val K_AUTO_UPDATE = "auto_update"
        private const val K_PROXY_PREFIX = "proxy_prefix"
        private const val K_DOH = "doh_mode"
        private const val K_UA = "user_agent"
        private const val K_REFERER = "referer"
        private const val K_HTTP_PROXY = "http_proxy"
        private const val K_M3U = "custom_m3u"
        private const val K_LAST_CHANNEL = "last_channel"
        private const val K_REGION = "region_mode"
        private const val K_DETECTED_MAINLAND = "detected_mainland"
    }
}
