package com.cctvlive.app.net

import android.content.Context
import android.os.Build
import com.cctvlive.app.R
import com.cctvlive.app.data.Settings
import com.cctvlive.app.data.SettingsStore
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.dnsoverhttps.DnsOverHttps
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 全局 OkHttp 网络层：配置拉取、M3U 订阅、测速、NewPipe 解析与 ExoPlayer 播放共用同一个连接池。
 * 设置变更（DoH / HTTP 代理）后调用 [rebuild] 即可热生效。
 */
object Http {
    const val FALLBACK_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val DOH_CLOUDFLARE_URL = "https://cloudflare-dns.com/dns-query"
    private const val DOH_ALIDNS_URL = "https://dns.alidns.com/dns-query"

    private lateinit var appContext: Context
    private lateinit var base: OkHttpClient

    @Volatile
    private var current: OkHttpClient? = null

    fun init(context: Context, settings: Settings) {
        appContext = context.applicationContext
        val builder = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
        installLegacyTrust(builder)
        base = builder.build()
        rebuild(settings)
    }

    fun client(): OkHttpClient = current ?: base

    fun rebuild(settings: Settings) {
        val builder = base.newBuilder()

        parseProxy(settings.httpProxy)?.let { builder.proxy(it) }

        val dohUrl = when (settings.dohMode) {
            SettingsStore.DOH_CLOUDFLARE -> DOH_CLOUDFLARE_URL
            SettingsStore.DOH_ALIDNS -> DOH_ALIDNS_URL
            else -> null
        }
        if (dohUrl != null) {
            builder.dns(buildDoh(dohUrl, settings.dohMode))
        }
        current = builder.build()
    }

    fun parseProxy(text: String): Proxy? {
        val value = text.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
        if (value.isEmpty()) return null
        val idx = value.lastIndexOf(':')
        if (idx <= 0) return null
        val port = value.substring(idx + 1).toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        return Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(value.substring(0, idx), port))
    }

    /** DoH 解析失败（被墙 / 超时）时自动回落系统 DNS，避免整个应用断网。 */
    private fun buildDoh(url: String, mode: String): Dns {
        val literals = if (mode == SettingsStore.DOH_ALIDNS) {
            listOf("223.5.5.5", "223.6.6.6", "2400:3200::1")
        } else {
            listOf("1.1.1.1", "1.0.0.1", "104.16.248.249", "2606:4700:4700::1111")
        }
        // IP 字面量不会触发 DNS 查询
        val bootstrapHosts: List<InetAddress> = try {
            literals.map { InetAddress.getByName(it) }
        } catch (e: Exception) {
            emptyList()
        }
        val dohBuilder = DnsOverHttps.Builder()
            .client(base)
            .url(url.toHttpUrl())
            .includeIPv6(true)
        if (bootstrapHosts.isNotEmpty()) dohBuilder.bootstrapDnsHosts(bootstrapHosts)
        val doh = dohBuilder.build()
        return object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                return try {
                    doh.lookup(hostname).ifEmpty { Dns.SYSTEM.lookup(hostname) }
                } catch (e: Exception) {
                    Dns.SYSTEM.lookup(hostname)
                }
            }
        }
    }

    /**
     * Android 7.1 以下的系统证书库不含 Let's Encrypt 的 ISRG Root X1（旧交叉签名已于 2024 年彻底失效）。
     * Conscrypt 只解决 TLS 协议 / 密码套件问题，并不自带根证书，因此这里把 ISRG Root X1 作为附加信任锚：
     * 先走系统校验，失败后再用内置根证书校验一次。
     */
    private fun installLegacyTrust(builder: OkHttpClient.Builder) {
        if (Build.VERSION.SDK_INT >= 25) return
        try {
            val system = defaultTrustManager(null)
            val extraStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
            val factory = CertificateFactory.getInstance("X.509")
            appContext.resources.openRawResource(R.raw.isrg_root_x1).use { input ->
                extraStore.setCertificateEntry("isrg_root_x1", factory.generateCertificate(input))
            }
            val extra = defaultTrustManager(extraStore)
            val composite = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                    system.checkClientTrusted(chain, authType)

                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    try {
                        system.checkServerTrusted(chain, authType)
                    } catch (first: CertificateException) {
                        try {
                            extra.checkServerTrusted(chain, authType)
                        } catch (second: CertificateException) {
                            throw first
                        }
                    }
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> =
                    system.acceptedIssuers + extra.acceptedIssuers
            }
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, arrayOf(composite), null)
            builder.sslSocketFactory(sslContext.socketFactory, composite)
        } catch (t: Throwable) {
            // 失败则保持系统默认信任链
        }
    }

    private fun defaultTrustManager(store: KeyStore?): X509TrustManager {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(store)
        return factory.trustManagers.first { it is X509TrustManager } as X509TrustManager
    }
}

/** 可取消的挂起式请求：协程取消时同步取消底层连接。 */
suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation {
        try {
            cancel()
        } catch (ignored: Throwable) {
        }
    }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) {
                cont.resume(response)
            } else {
                response.close()
            }
        }
    })
}
