package com.cctvlive.app.update

import android.content.Context
import android.os.Build
import android.util.Log
import com.cctvlive.app.BuildConfig
import com.cctvlive.app.engine.SourceBuilder
import com.cctvlive.app.net.Http
import com.cctvlive.app.net.await
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** 云端编译时随 APK 一起发布的 version.json。 */
data class UpdateManifest(
    @SerializedName("version_code") val versionCode: Int = 0,
    @SerializedName("version_name") val versionName: String? = null,
    @SerializedName("apk") val apk: String? = null,
    @SerializedName("size") val size: Long = 0,
    @SerializedName("sha256") val sha256: String? = null
)

/** 已下载并通过校验、可以交给系统安装器的新版本。 */
data class ReadyUpdate(val versionCode: Int, val versionName: String, val file: File)

/**
 * 应用自更新：读取 GitHub Releases（latest-debug）里的 version.json（失败时依次改用 jsDelivr 镜像、反代网关），
 * 版本号更大时后台下载 APK，校验大小与 SHA-256 后返回，由界面提示用户安装。
 * Android 不允许普通应用静默安装，最后一步必须由用户在系统安装界面确认。
 */
object AppUpdater {
    private const val TAG = "CCTV"
    private const val MAX_APK_BYTES = 200L * 1024 * 1024
    private val SAFE_NAME = Regex("[A-Za-z0-9._-]+")
    private val gson = Gson()

    /** 本地构建没有仓库信息（占位符），不检查更新。 */
    val enabled: Boolean get() = !BuildConfig.GITHUB_REPO.contains('<')

    private fun releaseUrl(name: String) =
        "https://github.com/${BuildConfig.GITHUB_REPO}/releases/download/latest-debug/$name"

    /** 云端编译同时把安装包发布到 dist 分支；jsDelivr 在中国大陆可直连，GitHub 不行。 */
    private fun mirrorUrl(name: String) =
        "https://cdn.jsdelivr.net/gh/${BuildConfig.GITHUB_REPO}@dist/$name"

    /** API 24 以下的系统安装器只认 file://，安装包必须放在外部缓存目录。 */
    private fun updateDir(context: Context): File? {
        val root = context.externalCacheDir
            ?: (if (Build.VERSION.SDK_INT >= 24) context.cacheDir else null)
            ?: return null
        val dir = File(root, "update")
        return if (dir.isDirectory || dir.mkdirs()) dir else null
    }

    /**
     * @param gatewayPrefix 用户配置的反代加速网关前缀；GitHub 与 jsDelivr 都失败时用它再试一次。
     * @return 有新版本且已下载校验通过时返回，否则 null。
     */
    suspend fun checkAndDownload(context: Context, gatewayPrefix: String): ReadyUpdate? = withContext(Dispatchers.IO) {
        if (!enabled) return@withContext null
        val dir = updateDir(context) ?: return@withContext null
        val routes = ArrayList<(String) -> String>()
        routes += { name -> releaseUrl(name) }
        routes += { name -> mirrorUrl(name) }
        if (gatewayPrefix.isNotBlank()) routes += { name -> SourceBuilder.proxiedUrl(gatewayPrefix, releaseUrl(name)) }

        for ((index, route) in routes.withIndex()) {
            try {
                val manifest = fetchManifest(route("version.json")) ?: continue
                if (manifest.versionCode <= BuildConfig.VERSION_CODE) {
                    dir.listFiles()?.forEach { it.delete() }
                    Log.i(TAG, "update: up to date (installed=${BuildConfig.VERSION_CODE}, latest=${manifest.versionCode})")
                    return@withContext null
                }
                val sha = manifest.sha256?.trim()?.lowercase().orEmpty()
                val apkName = manifest.apk?.takeIf { SAFE_NAME.matches(it) } ?: "app-debug.apk"
                if (sha.length != 64 || manifest.size <= 0 || manifest.size > MAX_APK_BYTES) {
                    Log.i(TAG, "update: manifest incomplete, ignored")
                    return@withContext null
                }
                val name = manifest.versionName?.takeIf { it.isNotBlank() } ?: manifest.versionCode.toString()
                val target = File(dir, "cctv-live-${manifest.versionCode}.apk")
                if (target.isFile && target.length() == manifest.size && sha256(target) == sha) {
                    return@withContext ReadyUpdate(manifest.versionCode, name, target)
                }
                dir.listFiles()?.forEach { it.delete() }
                val part = File(dir, target.name + ".part")
                Log.i(TAG, "update: downloading ${manifest.versionCode} (${manifest.size} bytes) route=$index")
                download(route(apkName), part, manifest.size)
                if (part.length() != manifest.size || sha256(part) != sha) {
                    part.delete()
                    Log.i(TAG, "update: checksum mismatch route=$index")
                    continue
                }
                if (!part.renameTo(target)) {
                    part.delete()
                    continue
                }
                Log.i(TAG, "update: ready ${manifest.versionCode}")
                return@withContext ReadyUpdate(manifest.versionCode, name, target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i(TAG, "update: route=$index failed: $e")
            }
        }
        null
    }

    private suspend fun fetchManifest(url: String): UpdateManifest? {
        val request = Request.Builder().url(url)
            .header("User-Agent", Http.FALLBACK_UA)
            .header("Cache-Control", "no-cache")
            .build()
        return Http.client().newCall(request).await().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val text = response.body?.source()?.let { source ->
                source.request(64 * 1024)
                source.buffer.snapshot().utf8()
            } ?: return@use null
            gson.fromJson(text, UpdateManifest::class.java)
        }
    }

    private suspend fun download(url: String, dest: File, expected: Long) {
        val request = Request.Builder().url(url).header("User-Agent", Http.FALLBACK_UA).build()
        Http.client().newCall(request).await().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("empty body")
            dest.outputStream().use { out ->
                val input = body.byteStream()
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    coroutineContext.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > expected) throw IOException("larger than announced")
                    out.write(buffer, 0, n)
                }
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
