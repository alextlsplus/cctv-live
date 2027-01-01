package com.cctvlive.app.player

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 「央视官网」线路：在应用内原样加载央视网的官方直播页，由官方播放器自己取流、解码，
 * 应用只把页面上的视频铺满屏幕并隐藏其余网页元素。
 *
 * 全程不需要触摸或鼠标：自动播放、不可获得焦点，遥控器按键仍由 MainActivity 统一处理。
 * 每秒读取一次视频进度，回报「是否在正常走画面」与「是否出现地区限制提示」，供自动切源使用。
 */
@SuppressLint("SetJavaScriptEnabled")
class WebStage(private val host: FrameLayout, private val callback: Callback) {

    interface Callback {
        /** [playing] 画面在前进；[blocked] 官方播放器提示当前地区不可播放，或网页组件无法创建 */
        fun onWebState(playing: Boolean, blocked: Boolean)

        /** 页面（重新）开始加载：监控应重新计时 */
        fun onWebReloaded()
    }

    private val handler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    /** 盖在网页上的黑幕：画面走起来之前不让用户看到官网页面本身 */
    private var cover: View? = null
    private var url: String? = null
    private var session = -1
    private var foreground = true
    private var lastTime = -1.0

    private val poll = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, POLL_MS)
        }
    }

    /** [target] 为空表示当前不是官网线路；[playSession] 变化表示需要重新加载同一页面。 */
    fun show(target: String?, playSession: Int) {
        if (target == url && (target == null || playSession == session)) return
        url = target
        session = playSession
        if (target == null) unload() else if (foreground) load(target)
    }

    fun setForeground(value: Boolean) {
        if (foreground == value) return
        foreground = value
        val target = url ?: return
        if (value) load(target) else unload()
    }

    fun destroy() {
        handler.removeCallbacks(poll)
        webView?.let {
            host.removeAllViews()
            it.stopLoading()
            it.destroy()
        }
        webView = null
        cover = null
    }

    private fun load(target: String) {
        val view = webView ?: create()?.also { webView = it }
        if (view == null) {
            callback.onWebState(playing = false, blocked = true)
            return
        }
        host.visibility = View.VISIBLE
        cover?.visibility = View.VISIBLE
        lastTime = -1.0
        callback.onWebReloaded()
        view.loadUrl(target)
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, POLL_MS)
    }

    private fun unload() {
        handler.removeCallbacks(poll)
        host.visibility = View.GONE
        webView?.let {
            it.stopLoading()
            it.loadUrl("about:blank")
        }
    }

    private fun create(): WebView? = try {
        val view = WebView(host.context)
        view.setBackgroundColor(Color.BLACK)
        view.isFocusable = false
        view.isFocusableInTouchMode = false
        view.isClickable = false
        view.isLongClickable = false
        view.isVerticalScrollBarEnabled = false
        view.isHorizontalScrollBarEnabled = false
        view.overScrollMode = View.OVER_SCROLL_NEVER
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            userAgentString = USER_AGENT
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setSupportMultipleWindows(false)
        }
        view.webViewClient = object : WebViewClient() {
            // 只允许网页地址，拦截唤起其他应用的链接
            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                !url.startsWith("http", ignoreCase = true)
        }
        view.webChromeClient = WebChromeClient()
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        host.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        cover = View(host.context).also {
            it.setBackgroundColor(Color.BLACK)
            host.addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        view
    } catch (e: Throwable) {
        Log.w(TAG, "web view unavailable", e)
        null
    }

    private fun tick() {
        val view = webView ?: return
        if (url == null || !foreground) return
        view.evaluateJavascript(SCRIPT) { raw ->
            if (url == null || !foreground) return@evaluateJavascript
            val json = try {
                JSONObject(JSONTokener(raw).nextValue() as String)
            } catch (e: Throwable) {
                return@evaluateJavascript
            }
            val time = json.optDouble("t", -1.0)
            val playing = json.optInt("w") > 0 && lastTime >= 0 && time > lastTime
            if (time >= 0) lastTime = time
            if (playing) cover?.visibility = View.GONE
            callback.onWebState(playing, json.optBoolean("b"))
        }
    }

    companion object {
        private const val TAG = "CCTV"
        private const val POLL_MS = 1_000L

        /** 桌面浏览器标识：官网对手机标识会跳转到引导下载页 */
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        /** 官方播放器需要较新的系统网页组件；低于该版本的设备不启用官网线路 */
        private const val MIN_WEBVIEW_MAJOR = 80

        /**
         * 每秒执行：画面出来之后把视频铺满屏幕并隐藏其余网页元素、保持有声播放
         * （实测：画面出来之前就改样式，官方播放器不会起播），
         * 返回 {t: 播放进度, w: 画面宽度, b: 是否出现地区限制提示}。
         */
        private const val SCRIPT = """(function(){
try{
var v=document.querySelector('video');var w=v?v.videoWidth:0;
if(w&&!window.__cl){window.__cl=1;var s=document.createElement('style');
s.textContent='html,body{background:#000!important;overflow:hidden!important}body *{visibility:hidden!important}video{visibility:visible!important;position:fixed!important;left:0!important;top:0!important;width:100vw!important;height:100vh!important;z-index:2147483647!important;background:#000!important;object-fit:contain!important}';
document.documentElement.appendChild(s);}
if(w){v.controls=false;if(v.muted)v.muted=false;if(v.paused){var p=v.play();if(p&&p.catch)p.catch(function(){});}}
var box=document.querySelector('#player');
var b=!w&&!!box&&/暂不支持播放/.test(box.textContent||'');
return JSON.stringify({t:v?v.currentTime:-1,w:w,b:b});
}catch(e){return JSON.stringify({t:-1,w:0,b:false});}
})()"""

        private var supportedCache: Boolean? = null

        /** 本机的系统网页组件是否足够新；版本读不到时按可用处理，播放失败会自动切到其他线路。 */
        fun supported(context: Context): Boolean {
            supportedCache?.let { return it }
            val result = checkSupported(context.applicationContext)
            supportedCache = result
            return result
        }

        private fun checkSupported(context: Context): Boolean {
            val pm = context.packageManager
            if (!pm.hasSystemFeature(PackageManager.FEATURE_WEBVIEW)) return false
            var versionName: String? = null
            if (Build.VERSION.SDK_INT >= 26) {
                versionName = try {
                    WebView.getCurrentWebViewPackage()?.versionName
                } catch (e: Throwable) {
                    null
                }
            }
            if (versionName == null) {
                for (name in arrayOf("com.google.android.webview", "com.android.webview")) {
                    versionName = try {
                        pm.getPackageInfo(name, 0).versionName
                    } catch (e: Throwable) {
                        null
                    }
                    if (versionName != null) break
                }
            }
            val major = versionName?.substringBefore('.')?.trim()?.toIntOrNull() ?: return true
            Log.i(TAG, "system web view version $major")
            return major >= MIN_WEBVIEW_MAJOR
        }
    }
}
