package com.cctvlive.app.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.cctvlive.app.net.Http
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * ExoPlayer(Media3 1.8.0) 封装：
 *  - 硬件解码优先；初始化失败自动尝试下一个解码器，运行期解码异常则整体重建为「软件解码优先」；
 *  - 通过 TransferListener 统计真实下行字节数，供底部状态栏与低速切源监控使用；
 *  - 复用全局 OkHttp（Conscrypt / DoH / 代理 / 自定义 UA、Referer）。
 */
@OptIn(markerClass = [UnstableApi::class])
class PlayerController(context: Context, private val callback: Callback) {

    interface Callback {
        /** 首帧就绪，进入正常播放 */
        fun onPlaying()

        /** 无法在播放器内部自愈的错误；httpCode 为 0 表示非 HTTP 错误 */
        fun onFatalError(error: PlaybackException, httpCode: Int)

        /** 已自动降级为软件解码 */
        fun onDecoderFallback()
    }

    /** 每秒采样一次的传输快照 */
    class Sample(val bytes: Long, val active: Boolean)

    private class Playing(val url: String, val isHls: Boolean, val userAgent: String?, val referer: String?)

    private val appContext = context.applicationContext
    private val transferredBytes = AtomicLong()
    private val activeTransfers = AtomicInteger()
    private var softwarePreferred = false
    private var playWhenReady = true
    private var current: Playing? = null
    private var liveWindowRetries = 0
    private var view: PlayerView? = null

    private val transferListener = object : TransferListener {
        override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
            if (isNetwork) activeTransfers.incrementAndGet()
        }

        override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
            if (isNetwork) transferredBytes.addAndGet(bytesTransferred.toLong())
        }

        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
            if (isNetwork && activeTransfers.decrementAndGet() < 0) activeTransfers.set(0)
        }
    }

    private val codecSelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
        val infos = MediaCodecUtil.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
        if (softwarePreferred) infos.sortedBy { if (it.hardwareAccelerated) 1 else 0 } else infos
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) {
                liveWindowRetries = 0
                callback.onPlaying()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            handleError(error)
        }
    }

    private var player: ExoPlayer = buildPlayer()

    private fun buildPlayer(): ExoPlayer {
        val renderersFactory = DefaultRenderersFactory(appContext)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(codecSelector)
        // 针对低内存老设备收紧缓冲：最多缓冲 30 秒，起播 1.5 秒
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(12_000, 30_000, 1_500, 3_000)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        return ExoPlayer.Builder(appContext, renderersFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .also { it.addListener(playerListener) }
    }

    fun attach(playerView: PlayerView?) {
        if (view === playerView) {
            playerView?.player = player
            return
        }
        view?.player = null
        view = playerView
        playerView?.player = player
    }

    fun play(url: String, isHls: Boolean, userAgent: String?, referer: String?) {
        current = Playing(url, isHls, userAgent, referer)
        liveWindowRetries = 0
        startCurrent()
    }

    private fun startCurrent() {
        val target = current ?: return
        val headers = HashMap<String, String>()
        if (!target.referer.isNullOrBlank()) headers["Referer"] = target.referer
        val dataSourceFactory = OkHttpDataSource.Factory(Http.client())
            .setUserAgent(target.userAgent?.takeIf { it.isNotBlank() } ?: Http.FALLBACK_UA)
            .setDefaultRequestProperties(headers)
            .setTransferListener(transferListener)

        val itemBuilder = MediaItem.Builder().setUri(target.url)
        val mediaSource = if (target.isHls) {
            itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
            HlsMediaSource.Factory(dataSourceFactory)
                .setAllowChunklessPreparation(true)
                .createMediaSource(itemBuilder.build())
        } else {
            DefaultMediaSourceFactory(appContext)
                .setDataSourceFactory(dataSourceFactory)
                .createMediaSource(itemBuilder.build())
        }
        activeTransfers.set(0)
        player.setMediaSource(mediaSource)
        player.prepare()
        player.playWhenReady = playWhenReady
    }

    fun stop() {
        current = null
        player.stop()
        player.clearMediaItems()
        activeTransfers.set(0)
    }

    /** Activity 前后台切换：后台暂停，回到前台后跳到直播最新位置继续。 */
    fun setForeground(foreground: Boolean) {
        playWhenReady = foreground
        if (foreground && current != null) {
            if (player.playbackState == Player.STATE_IDLE) {
                startCurrent()
            } else {
                player.seekToDefaultPosition()
                player.playWhenReady = true
            }
        } else {
            player.playWhenReady = foreground
        }
    }

    fun release() {
        view?.player = null
        view = null
        player.removeListener(playerListener)
        player.release()
    }

    val hasMedia: Boolean get() = current != null
    val isBuffering: Boolean get() = player.playbackState == Player.STATE_BUFFERING && player.playWhenReady
    val bufferedAheadMs: Long get() = player.totalBufferedDuration

    /** 取出自上次调用以来的下行字节数。 */
    fun sample(): Sample {
        val bytes = transferredBytes.getAndSet(0)
        return Sample(bytes, bytes > 0 || activeTransfers.get() > 0)
    }

    private fun handleError(error: PlaybackException) {
        val code = error.errorCode
        // 1) 落后于直播窗口：跳回最新位置重试
        if (code == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW && liveWindowRetries < 3) {
            liveWindowRetries++
            player.seekToDefaultPosition()
            player.prepare()
            return
        }
        // 2) 硬件解码异常：重建播放器并改为软件解码优先
        val decoderError = code in PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
        if (decoderError && !softwarePreferred && current != null) {
            softwarePreferred = true
            rebuildPlayer()
            callback.onDecoderFallback()
            startCurrent()
            return
        }
        callback.onFatalError(error, httpCodeOf(error))
    }

    private fun rebuildPlayer() {
        val attached = view
        attached?.player = null
        player.removeListener(playerListener)
        player.release()
        player = buildPlayer()
        attached?.player = player
    }

    private fun httpCodeOf(error: Throwable): Int {
        var cause: Throwable? = error
        var depth = 0
        while (cause != null && depth < 8) {
            if (cause is HttpDataSource.InvalidResponseCodeException) return cause.responseCode
            cause = cause.cause
            depth++
        }
        return 0
    }
}
