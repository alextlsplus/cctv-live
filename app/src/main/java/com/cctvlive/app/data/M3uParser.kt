package com.cctvlive.app.data

import com.cctvlive.app.data.model.ChannelConfig
import com.cctvlive.app.data.model.M3uEntry
import java.util.Locale

/** 一条 M3U / TXT 列表条目。 */
data class M3uItem(
    val title: String,
    val tvgName: String?,
    val url: String,
    val userAgent: String?,
    val referer: String?
)

object M3uParser {
    private val TVG_NAME = Regex("tvg-name=\"([^\"]*)\"", RegexOption.IGNORE_CASE)
    private val BRACKETS = Regex("[(（\\[【][^)）\\]】]*[)）\\]】]")
    private val SEPARATORS = Regex("[\\s\\-_]")

    /**
     * 频道名归一化：去除空格与短横线并转大写。
     * 同时剥离 iptv-org 风格的「(1080p)」「[Geo-blocked]」等括号后缀，
     * 使 "CCTV-1 (1080p)" → "CCTV1"、"CCTV-1 综合" → "CCTV1综合"。
     */
    fun normalize(name: String): String {
        val stripped = BRACKETS.replace(name, "")
        val base = if (SEPARATORS.replace(stripped, "").isEmpty()) name else stripped
        return SEPARATORS.replace(base, "").uppercase(Locale.ROOT)
    }

    fun parse(text: String): List<M3uItem> {
        val items = ArrayList<M3uItem>()
        var title: String? = null
        var tvgName: String? = null
        var userAgent: String? = null
        var referer: String? = null

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim().removePrefix("\uFEFF")
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    tvgName = TVG_NAME.find(line)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
                    title = extInfTitle(line)
                    userAgent = null
                    referer = null
                }
                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val option = line.substring("#EXTVLCOPT:".length)
                    val eq = option.indexOf('=')
                    if (eq > 0) {
                        val key = option.substring(0, eq).trim().lowercase(Locale.ROOT)
                        val value = option.substring(eq + 1).trim()
                        if (key == "http-user-agent") userAgent = value
                        if (key == "http-referrer" || key == "http-referer") referer = value
                    }
                }
                line.startsWith("#") -> Unit
                title != null -> {
                    addItem(items, title, tvgName, line, userAgent, referer)
                    title = null
                    tvgName = null
                    userAgent = null
                    referer = null
                }
                else -> {
                    // TXT 直播源格式：「频道名,http://...」，多个地址以 # 分隔
                    val comma = line.indexOf(",http", ignoreCase = true)
                    if (comma > 0) {
                        val name = line.substring(0, comma).trim()
                        line.substring(comma + 1).split('#').forEach { addItem(items, name, null, it.trim(), null, null) }
                    }
                }
            }
        }
        return items
    }

    /** 取 #EXTINF 行中位于引号之外的最后一个逗号之后的文本作为频道名。 */
    private fun extInfTitle(line: String): String {
        var inQuotes = false
        var cut = -1
        for (i in line.indices) {
            val c = line[i]
            if (c == '"') inQuotes = !inQuotes
            if (c == ',' && !inQuotes) cut = i
        }
        if (cut < 0) cut = line.lastIndexOf(',')
        return if (cut >= 0) line.substring(cut + 1).trim() else ""
    }

    private fun addItem(
        out: MutableList<M3uItem>, title: String, tvgName: String?, rawUrl: String, ua: String?, referer: String?
    ) {
        var url = rawUrl
        var userAgent = ua
        var ref = referer
        // 兼容 「url|User-Agent=xxx&Referer=yyy」 写法
        val pipe = url.indexOf('|')
        if (pipe > 0) {
            url.substring(pipe + 1).split('&').forEach { pair ->
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val key = pair.substring(0, eq).trim().lowercase(Locale.ROOT)
                    val value = pair.substring(eq + 1).trim()
                    if (key == "user-agent") userAgent = value
                    if (key == "referer" || key == "referrer") ref = value
                }
            }
            url = url.substring(0, pipe).trim()
        }
        // 「地址$线路备注」写法
        val dollar = url.indexOf('$')
        if (dollar > 0) url = url.substring(0, dollar).trim()
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return
        if (title.isEmpty() && tvgName.isNullOrEmpty()) return
        out += M3uItem(title, tvgName, url, userAgent, ref)
    }
}

/** 订阅元信息 + 已解析条目 */
data class ParsedSubscription(
    val name: String,
    val nameEn: String?,
    val labelNo: Int,
    val weight: Double,
    val items: List<M3uItem>
)

object M3uMerger {
    /** 同一订阅内，单个频道最多保留的线路数，避免测速并发过大 */
    private const val MAX_PER_SUBSCRIPTION = 6

    /**
     * 将各订阅的条目按「归一化名称 == 频道 name / aliases 归一化值」归并到频道下，
     * 并继承订阅的 weight。返回 channelId → 线路列表。
     */
    fun merge(
        channels: List<ChannelConfig>,
        subscriptions: List<ParsedSubscription>,
        blockedKeywords: List<String> = emptyList()
    ): Map<String, List<M3uEntry>> {
        val aliasToChannel = HashMap<String, String>()
        for (channel in channels) {
            val names = ArrayList<String>()
            names += channel.safeName
            names += channel.safeAliases
            for (name in names) {
                val key = M3uParser.normalize(name)
                if (key.isNotEmpty() && !aliasToChannel.containsKey(key)) aliasToChannel[key] = channel.safeId
            }
        }

        val result = LinkedHashMap<String, MutableList<M3uEntry>>()
        val seenUrls = HashMap<String, HashSet<String>>()
        for (sub in subscriptions) {
            val countPerChannel = HashMap<String, Int>()
            for (item in sub.items) {
                val channelId = aliasToChannel[M3uParser.normalize(item.title)]
                    ?: item.tvgName?.let { aliasToChannel[M3uParser.normalize(it)] }
                    ?: continue
                if (blockedKeywords.any { item.url.contains(it, ignoreCase = true) }) continue
                val count = countPerChannel[channelId] ?: 0
                if (count >= MAX_PER_SUBSCRIPTION) continue
                if (!seenUrls.getOrPut(channelId) { HashSet() }.add(item.url)) continue
                countPerChannel[channelId] = count + 1
                result.getOrPut(channelId) { ArrayList() } += M3uEntry(
                    subscriptionName = sub.name,
                    subscriptionNameEn = sub.nameEn,
                    labelNo = sub.labelNo,
                    ordinal = count + 1,
                    url = item.url,
                    weight = sub.weight,
                    userAgent = item.userAgent,
                    referer = item.referer
                )
            }
        }
        return result
    }
}
