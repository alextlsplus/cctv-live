package com.cctvlive.app.data

import android.content.Context
import com.cctvlive.app.data.model.M3uEntry
import com.cctvlive.app.data.model.RemoteConfig
import com.cctvlive.app.engine.SourceSelector
import com.cctvlive.app.net.Http
import com.cctvlive.app.net.await
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

/**
 * 频道配置仓库 —— 三级加载：
 *  1. 本地缓存 files/channels_cache.json（上次成功拉取的远程配置）
 *  2. 内置 assets/channels.json（首次启动 / 无缓存）
 *  3. 远程配置 URL（后台异步；仅当 version 更大时覆盖缓存并热刷新）
 * 同时负责并发拉取 m3u_subscriptions 与用户自定义订阅，并归并到频道下。
 */
class ConfigRepository(context: Context, private val settingsStore: SettingsStore) {
    private val appContext = context.applicationContext
    private val gson = Gson()
    private val cacheFile = File(appContext.filesDir, "channels_cache.json")
    private val m3uDir = File(appContext.filesDir, "m3u")

    private val _config = MutableStateFlow(loadLocal())
    val config: StateFlow<RemoteConfig> = _config

    private val _m3uIndex = MutableStateFlow<Map<String, List<M3uEntry>>>(emptyMap())
    val m3uIndex: StateFlow<Map<String, List<M3uEntry>>> = _m3uIndex

    /** 秒开：缓存与内置配置取 version 较大者（应用升级后内置配置可能比旧缓存更新）。 */
    private fun loadLocal(): RemoteConfig {
        val bundled = try {
            parse(appContext.assets.open("channels.json").bufferedReader(Charsets.UTF_8).use { it.readText() })
        } catch (e: Exception) {
            null
        }
        val cached = try {
            if (cacheFile.exists()) parse(cacheFile.readText(Charsets.UTF_8)) else null
        } catch (e: Exception) {
            null
        }
        return when {
            cached != null && (bundled == null || cached.safeVersion >= bundled.safeVersion) -> cached
            bundled != null -> bundled
            else -> RemoteConfig(version = 0, channels = emptyList())
        }
    }

    private fun parse(json: String): RemoteConfig? {
        val parsed = gson.fromJson(json, RemoteConfig::class.java) ?: return null
        return if (parsed.safeChannels.isEmpty()) null else parsed
    }

    /** 拉取远程配置；仅当远程 version 大于本地时更新。返回是否发生更新。 */
    suspend fun refreshRemote(): Boolean = withContext(Dispatchers.IO) {
        val url = settingsStore.load().remoteConfigUrl.trim()
        if (!url.startsWith("http", ignoreCase = true) || url.contains('<')) return@withContext false
        try {
            val body = fetchText(url, 12_000) ?: return@withContext false
            val remote = parse(body) ?: return@withContext false
            if (remote.safeVersion > _config.value.safeVersion) {
                val tmp = File(cacheFile.parentFile, cacheFile.name + ".tmp")
                tmp.writeText(body, Charsets.UTF_8)
                if (!tmp.renameTo(cacheFile)) {
                    cacheFile.writeText(body, Charsets.UTF_8)
                    tmp.delete()
                }
                _config.value = remote
                true
            } else {
                false
            }
        } catch (e: Exception) {
            false
        }
    }

    /** 用磁盘上缓存的订阅文本立即建立索引（离线 / 冷启动秒开）。 */
    suspend fun loadCachedM3u() = withContext(Dispatchers.IO) {
        val parsed = allSubscriptions().mapNotNull { sub ->
            val file = cacheFileFor(sub.url)
            if (!file.exists()) return@mapNotNull null
            try {
                ParsedSubscription(sub.name, sub.nameEn, sub.labelNo, sub.weight, M3uParser.parse(file.readText(Charsets.UTF_8)))
            } catch (e: Exception) {
                null
            }
        }
        if (parsed.isNotEmpty()) {
            _m3uIndex.value = M3uMerger.merge(_config.value.safeChannels, parsed, blockedKeywords())
        }
    }

    /** 并发拉取全部订阅；单个订阅失败时回落到其磁盘缓存。返回索引是否变化。 */
    suspend fun refreshM3u(): Boolean = withContext(Dispatchers.IO) {
        val subs = allSubscriptions()
        val parsed = coroutineScope {
            subs.map { sub ->
                async {
                    val file = cacheFileFor(sub.url)
                    val fresh = try {
                        fetchText(sub.url, 20_000)?.takeIf { it.contains("http", ignoreCase = true) }
                    } catch (e: Exception) {
                        null
                    }
                    val text = if (fresh != null) {
                        try {
                            m3uDir.mkdirs()
                            file.writeText(fresh, Charsets.UTF_8)
                        } catch (ignored: Exception) {
                        }
                        fresh
                    } else {
                        try {
                            if (file.exists()) file.readText(Charsets.UTF_8) else null
                        } catch (e: Exception) {
                            null
                        }
                    }
                    text?.let { ParsedSubscription(sub.name, sub.nameEn, sub.labelNo, sub.weight, M3uParser.parse(it)) }
                }
            }.awaitAll().filterNotNull()
        }
        val merged = M3uMerger.merge(_config.value.safeChannels, parsed, blockedKeywords())
        val changed = merged != _m3uIndex.value
        _m3uIndex.value = merged
        changed
    }

    private data class Sub(val name: String, val nameEn: String?, val labelNo: Int, val url: String, val weight: Double)

    private fun allSubscriptions(): List<Sub> {
        val raw = ArrayList<Sub>()
        // 用户自定义订阅是首选线路：只要够播就优先于内置订阅（见 SourceSelector.PREFERRED_WEIGHT）
        settingsStore.load().customSubscriptions().forEach { (name, url) -> raw += Sub(name, null, 0, url, SourceSelector.USER_SUBSCRIPTION_WEIGHT) }
        _config.value.subscriptions.forEach { sub ->
            raw += Sub(sub.name?.trim().orEmpty(), sub.nameEn?.trim()?.takeIf { it.isNotEmpty() }, 0, sub.url!!.trim(), sub.weight ?: 1.0)
        }
        // labelNo：无名订阅在界面上显示为「订阅源 N / Playlist N」
        return raw.distinctBy { it.url }.mapIndexed { index, sub -> sub.copy(labelNo = index + 1) }
    }

    private suspend fun fetchText(url: String, timeoutMs: Long): String? = withTimeoutOrNull(timeoutMs) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", Http.FALLBACK_UA)
            .header("Cache-Control", "no-cache")
            .build()
        Http.client().newCall(request).await().use { response ->
            if (!response.isSuccessful) null else response.body?.string()
        }
    }

    private fun cacheFileFor(url: String): File {
        val digest = MessageDigest.getInstance("MD5").digest(url.toByteArray(Charsets.UTF_8))
        return File(m3uDir, digest.joinToString("") { "%02x".format(it) } + ".m3u")
    }

    private fun blockedKeywords(): List<String> =
        _config.value.globalConfig?.blockedUrlKeywords.orEmpty().filterNotNull().map { it.trim() }.filter { it.isNotEmpty() }
}
