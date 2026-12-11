package com.cctvlive.app.youtube

import com.cctvlive.app.net.Http
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException

/** NewPipeExtractor 的网络适配器：复用全局 OkHttp（Conscrypt / DoH / 代理均自动生效）。 */
class NewPipeDownloader : Downloader() {

    override fun execute(request: Request): Response {
        val method = request.httpMethod()
        val url = request.url()
        val data: ByteArray? = request.dataToSend()

        val body = when {
            data != null -> data.toRequestBody(null)
            method.equals("POST", true) || method.equals("PUT", true) -> ByteArray(0).toRequestBody(null)
            else -> null
        }

        val builder = okhttp3.Request.Builder()
            .method(method, body)
            .url(url)
            .header("User-Agent", USER_AGENT)
            // 跳过欧盟地区的 Cookie 同意页
            .header("Cookie", CONSENT_COOKIE)

        for ((name, values) in request.headers()) {
            builder.removeHeader(name)
            for (value in values) builder.addHeader(name, value)
        }

        return Http.client().newCall(builder.build()).execute().use { response ->
            if (response.code == 429) {
                throw ReCaptchaException("reCaptcha Challenge requested", url)
            }
            val text = response.body?.string().orEmpty()
            Response(
                response.code,
                response.message,
                response.headers.toMultimap(),
                text,
                response.request.url.toString()
            )
        }
    }

    companion object {
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"
        const val CONSENT_COOKIE = "SOCS=CAI; CONSENT=YES+cb"
    }
}
