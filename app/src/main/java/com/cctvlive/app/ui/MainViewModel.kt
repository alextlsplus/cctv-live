package com.cctvlive.app.ui

import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.PlaybackException
import androidx.media3.ui.PlayerView
import com.cctvlive.app.App
import com.cctvlive.app.R
import com.cctvlive.app.data.Settings
import com.cctvlive.app.data.SettingsStore
import com.cctvlive.app.data.model.ChannelConfig
import com.cctvlive.app.data.model.ProbeResult
import com.cctvlive.app.data.model.ProbeStatus
import com.cctvlive.app.data.model.SourceKind
import com.cctvlive.app.data.model.SourceState
import com.cctvlive.app.data.model.StreamSource
import com.cctvlive.app.engine.SourceBuilder
import com.cctvlive.app.engine.SourceSelector
import com.cctvlive.app.engine.SpeedProbe
import com.cctvlive.app.net.Http
import com.cctvlive.app.net.RegionDetector
import com.cctvlive.app.update.AppUpdater
import com.cctvlive.app.update.ReadyUpdate
import com.cctvlive.app.update.UpdateResult
import com.cctvlive.app.player.PlayerController
import com.cctvlive.app.player.WebStage
import com.cctvlive.app.youtube.NewPipeDownloader
import com.cctvlive.app.youtube.YouTubeResolver
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

enum class Phase { PROBING, CONNECTING, PLAYING, NO_SOURCE }

data class UiState(
    val channels: List<ChannelConfig> = emptyList(),
    val currentIndex: Int = 0,
    val sources: List<SourceState> = emptyList(),
    val currentKey: String? = null,
    val phase: Phase = Phase.PROBING,
    /** 当前线路实时下载速率 KB/s */
    val speedKBps: Double = 0.0,
    val configVersion: Long = 0,
    /** 每次开始播放「央视官网」线路加一，界面据此（重新）加载官方直播页 */
    val webSession: Int = 0
) {
    val channel: ChannelConfig? get() = channels.getOrNull(currentIndex)
    val current: SourceState? get() = sources.firstOrNull { it.source.key == currentKey }
    val probeDone: Int get() = sources.count { it.probe.done }

    /** 当前正在用「央视官网」线路时为官方直播页地址，否则为 null */
    val webUrl: String?
        get() = current?.source
            ?.takeIf { it.kind == SourceKind.WEB && (phase == Phase.CONNECTING || phase == Phase.PLAYING) }
            ?.url
}

sealed class UiEvent {
    /** 需要重新浮现状态栏并提示的事件（自动切源、网络异常等） */
    /** [source] 非空时由界面按当前语言取线路名作为格式化参数，否则使用 [arg] */
    class Notice(val resId: Int, val arg: String? = null, val source: StreamSource? = null) : UiEvent()
    object ShowBar : UiEvent()
}

/**
 * 调度核心：频道切换 → 重建候选线路 → 双轨并发测速 → 智能择优 → 播放期监控与自动切源。
 * 所有状态变更都发生在主线程（viewModelScope 默认 Dispatchers.Main）。
 */
class MainViewModel(application: Application) : AndroidViewModel(application), PlayerController.Callback, WebStage.Callback {

    private val app = application as App
    private val repo = app.configRepository
    private val store = app.settingsStore
    private var settings: Settings = store.load()

    private val controller = PlayerController(application, this)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 8)

    /** 已下载好、等待用户确认安装的新版本 */
    private val _pendingUpdate = MutableStateFlow<ReadyUpdate?>(null)
    val pendingUpdate: StateFlow<ReadyUpdate?> = _pendingUpdate
    private var dismissedUpdateCode = 0
    val events: SharedFlow<UiEvent> = _events

    private var selectionJob: Job? = null
    private var backgroundProbeJob: Job? = null
    private var renewJob: Job? = null
    private val probeLimiter = Semaphore(MAX_PARALLEL_PROBES)

    private var m3uLoading = true
    private var detectedMainland: Boolean? = store.detectedMainland
    private var regionJob: Job? = null
    private var foreground = true

    // 播放期监控状态
    private var lastSwitchAt = 0L
    private var connectStartedAt = 0L
    private var lowSpeedTicks = 0
    private var lowSpeedStartBufferMs = 0L
    private var bufferingTicks = 0
    private var lastYoutubeRenewAt = 0L
    private val speedWindow = ArrayDeque<PlayerController.Sample>()
    private val switchedAway = HashSet<String>()
    /** 等待 YouTube 解析期间临时起播的线路；非空表示解析成功后可自动升级到 YouTube */
    private var interimKey: String? = null

    // 「央视官网」线路
    private val webSupported = WebStage.supported(application)
    private var lastWebAdvanceAt = 0L
    private var webStartFailures = 0
    private var webEverPlayed = false
    /** 本次运行中官网线路连续起播失败：之后不再尝试，避免每次换台都白等 */
    private var webDisabled = false
    /** 官方播放器提示当前地区不可播放的频道 */
    private val webBlockedChannels = HashSet<String>()

    init {
        val config = repo.config.value
        val channels = config.safeChannels
        val last = store.lastChannelId
        val startIndex = sequenceOf(last, "cctv14", "cctv1")
            .map { id -> channels.indexOfFirst { it.safeId == id } }
            .firstOrNull { it >= 0 } ?: 0
        _state.value = UiState(channels = channels, currentIndex = startIndex, configVersion = config.safeVersion)

        viewModelScope.launch { repo.config.drop(1).collect { onConfigChanged() } }
        viewModelScope.launch { repo.m3uIndex.drop(1).collect { onSourcesMaybeChanged() } }

        viewModelScope.launch {
            // 1) 先用磁盘缓存的订阅建立索引，立即起播（秒开）
            repo.loadCachedM3u()
            // 首次启动还没有区域判断结果：先等探测完成（最多约 5 秒）再选源，
            // 避免国内用户白等 YouTube 超时、或海外用户首播错过 YouTube 官方源
            val firstDetection = settings.regionMode == SettingsStore.REGION_AUTO && detectedMainland == null
            if (firstDetection) detectRegion()
            tune(_state.value.currentIndex, debounce = false)
            // 2) 后台检查远程配置版本，再刷新外部订阅；并复查网络区域（用户可能换了网络）
            launch { refreshRemoteData() }
            if (!firstDetection) redetectRegion()
        }
        viewModelScope.launch { monitorLoop() }
        viewModelScope.launch { maintenanceLoop() }
    }

    /** 运行期维护：每 30 分钟刷新一次远程线路配置与订阅，每 6 小时检查一次应用更新。 */
    private suspend fun maintenanceLoop() {
        delay(UPDATE_FIRST_DELAY_MS)
        var round = 0
        while (true) {
            if (round % UPDATE_EVERY_ROUNDS == 0) checkAppUpdate()
            delay(CONFIG_REFRESH_MS)
            round++
            if (!m3uLoading) refreshRemoteData()
        }
    }

    private suspend fun checkAppUpdate() {
        if (!store.autoUpdate) return
        val result = AppUpdater.checkAndDownload(getApplication(), settings.proxyPrefix)
        val ready = (result as? UpdateResult.Ready)?.update ?: return
        if (ready.versionCode != dismissedUpdateCode) _pendingUpdate.value = ready
    }

    /** 用户选择“稍后”：本次运行不再提示这个版本，下次启动再问。 */
    fun dismissUpdate() {
        _pendingUpdate.value?.let { dismissedUpdateCode = it.versionCode }
        _pendingUpdate.value = null
    }

    private suspend fun refreshRemoteData() {
        m3uLoading = true
        if (repo.refreshRemote()) {
            _events.tryEmit(UiEvent.Notice(R.string.config_updated, repo.config.value.safeVersion.toString()))
        }
        repo.refreshM3u()
        m3uLoading = false
        // 订阅拉取结束仍无任何线路：从「加载中」转为明确的无源提示
        val s = _state.value
        if (s.sources.isEmpty() && s.phase == Phase.PROBING) update { it.copy(phase = Phase.NO_SOURCE) }
    }

    // ------------------------------------------------------------------ 网络区域

    /** 当前是否按「中国大陆」处理：手动指定优先，否则用自动判断结果（未知时按海外，保留全部线路）。 */
    private fun isMainland(): Boolean = when (settings.regionMode) {
        SettingsStore.REGION_MAINLAND -> true
        SettingsStore.REGION_OVERSEAS -> false
        else -> detectedMainland == true
    }

    private suspend fun detectRegion() {
        val result = RegionDetector.detect()
        Log.i(TAG, "region detect: mainland=$result (previous=$detectedMainland, mode=${settings.regionMode})")
        result ?: return
        if (result == detectedMainland) return
        val before = isMainland()
        detectedMainland = result
        store.detectedMainland = result
        // 判断结果翻转：重建候选线路（正在正常播放且当前线路仍有效时只做增量合并，不打断播放）
        if (isMainland() != before) onSourcesMaybeChanged()
    }

    private fun redetectRegion() {
        regionJob?.cancel()
        regionJob = viewModelScope.launch { detectRegion() }
    }

    // ------------------------------------------------------------------ 对外操作

    fun attach(view: PlayerView?) = controller.attach(view)

    fun setForeground(value: Boolean) {
        foreground = value
        controller.setForeground(value)
        if (value) {
            bufferingTicks = 0
            lowSpeedTicks = 0
            lastSwitchAt = SystemClock.elapsedRealtime()
            lastWebAdvanceAt = lastSwitchAt + WEB_RELOAD_GRACE_MS
        }
    }

    fun channelUp() = stepChannel(-1)
    fun channelDown() = stepChannel(1)

    private fun stepChannel(delta: Int) {
        val s = _state.value
        if (s.channels.isEmpty()) return
        val size = s.channels.size
        tune(((s.currentIndex + delta) % size + size) % size)
    }

    fun selectChannel(index: Int) {
        if (index == _state.value.currentIndex && _state.value.phase != Phase.NO_SOURCE) return
        tune(index)
    }

    /** 重新测速连接当前频道 */
    fun retry() {
        tune(_state.value.currentIndex, debounce = false)
        if (!m3uLoading) viewModelScope.launch { refreshRemoteData() }
        redetectRegion()
    }

    /** 遥控器左右键 / 手势：在可用线路间循环切换 */
    fun stepSource(delta: Int) {
        val s = _state.value
        val usable = s.sources.filter { it.usable }
        if (usable.isEmpty()) return
        val at = usable.indexOfFirst { it.source.key == s.currentKey }
        val next = if (at < 0) usable.first() else usable[((at + delta) % usable.size + usable.size) % usable.size]
        if (next.source.key == s.currentKey) {
            _events.tryEmit(UiEvent.ShowBar)
            return
        }
        switchedAway.clear()
        interimKey = null
        startPlayback(next.source.key)
        _events.tryEmit(UiEvent.ShowBar)
    }

    /** 触屏点击状态栏上的线路标签：可用则直接切换，不可用则重新测速后再连接 */
    fun selectSource(key: String) {
        val s = _state.value
        val target = s.sources.firstOrNull { it.source.key == key } ?: return
        if (key == s.currentKey && s.phase != Phase.NO_SOURCE) return
        switchedAway.clear()
        interimKey = null
        if (target.usable) {
            startPlayback(key)
            return
        }
        viewModelScope.launch {
            setProbe(key, ProbeResult(ProbeStatus.TESTING))
            val result = SpeedProbe.probe(target.source)
            update { st -> st.copy(sources = st.sources.map { if (it.source.key == key) it.copy(probe = result, playFailed = false) else it }) }
            if (result.ok && _state.value.sources.any { it.source.key == key }) startPlayback(key)
        }
    }

    /** 从设置页返回时调用：比较快照，仅对发生变化的部分热生效。 */
    fun onSettingsMaybeChanged() {
        val fresh = store.load()
        val old = settings
        if (fresh == old) return
        settings = fresh
        val networkChanged = fresh.networkKey != old.networkKey
        if (networkChanged) {
            Http.rebuild(fresh)
            // 代理 / DoH 变了，出口可能随之改变
            redetectRegion()
        }
        if (fresh.remoteConfigUrl != old.remoteConfigUrl || fresh.customM3u != old.customM3u || networkChanged) {
            viewModelScope.launch { refreshRemoteData() }
        }
        if (networkChanged || fresh.sourceKey != old.sourceKey) {
            // 反代前缀 / 请求头变化：立即在内存中重建候选线路并重新测速
            tune(_state.value.currentIndex, debounce = false)
        }
    }

    // ------------------------------------------------------------------ 数据变更

    private fun onConfigChanged() {
        val config = repo.config.value
        val old = _state.value
        val currentId = old.channel?.safeId
        val channels = config.safeChannels
        val index = channels.indexOfFirst { it.safeId == currentId }
        update { it.copy(channels = channels, currentIndex = if (index >= 0) index else 0, configVersion = config.safeVersion) }
        if (index < 0) tune(0, debounce = false) else onSourcesMaybeChanged()
    }

    private fun buildSources(channel: ChannelConfig?): List<StreamSource> {
        channel ?: return emptyList()
        return SourceBuilder.build(
            channel,
            repo.config.value.globalConfig,
            repo.m3uIndex.value[channel.safeId].orEmpty(),
            settings,
            mainland = isMainland(),
            webEnabled = webSupported && !webDisabled && channel.safeId !in webBlockedChannels
        )
    }

    /** 配置或订阅索引更新后：正在正常播放则只增量合并新线路，否则重新择优。 */
    private fun onSourcesMaybeChanged() {
        val s = _state.value
        val fresh = buildSources(s.channel)
        if (fresh == s.sources.map { it.source }) return

        val currentStillThere = s.current?.let { cur -> fresh.any { it == cur.source } } == true
        if ((s.phase == Phase.PLAYING || s.phase == Phase.CONNECTING) && currentStillThere) {
            val merged = fresh.map { src -> s.sources.firstOrNull { it.source == src } ?: SourceState(src) }
            update { it.copy(sources = merged) }
            backgroundProbeJob?.cancel()
            backgroundProbeJob = viewModelScope.launch {
                probeAll(merged.filter { !it.probe.done }.map { it.source })
            }
        } else {
            tune(s.currentIndex, debounce = false)
        }
    }

    // ------------------------------------------------------------------ 择优流程

    private fun tune(index: Int, debounce: Boolean = true) {
        val channels = _state.value.channels
        if (channels.isEmpty()) {
            update { it.copy(phase = Phase.NO_SOURCE) }
            return
        }
        val safeIndex = index.coerceIn(0, channels.size - 1)
        selectionJob?.cancel()
        backgroundProbeJob?.cancel()
        renewJob?.cancel()
        controller.stop()
        resetMonitor()
        switchedAway.clear()
        store.lastChannelId = channels[safeIndex].safeId

        val sources = buildSources(channels[safeIndex]).map { SourceState(it) }
        update {
            it.copy(currentIndex = safeIndex, sources = sources, currentKey = null, phase = Phase.PROBING, speedKBps = 0.0)
        }
        _events.tryEmit(UiEvent.ShowBar)

        selectionJob = viewModelScope.launch {
            // 连续按键换台时防抖，避免为路过的频道发起测速
            if (debounce) delay(ZAP_DEBOUNCE_MS)
            runSelection()
        }
    }

    private suspend fun runSelection() {
        val sources = _state.value.sources.map { it.source }
        if (sources.isEmpty()) {
            // 首次安装且订阅尚在拉取：保持「加载中」，待索引到达后由 onSourcesMaybeChanged 重新触发
            if (!m3uLoading) update { it.copy(phase = Phase.NO_SOURCE) }
            return
        }
        var started = false
        interimKey = null
        coroutineScope {
            val youtube = sources.filter { it.kind == SourceKind.YOUTUBE }
            val others = sources.filter { it.kind != SourceKind.YOUTUBE }.map { source -> launch { probeOne(source) } }
            for (source in youtube) {
                launch {
                    val result = probeOne(source)
                    if (!result.ok) return@launch
                    // 可用的 YouTube 官方流拥有最高优先级：解析成功立即起播，不必等其余线路测完；
                    // 若此前已用其他线路临时起播且用户没有手动换过线路，则升级到 YouTube
                    val upgrade = started && interimKey != null && _state.value.currentKey == interimKey
                    if (!started || upgrade) {
                        started = true
                        interimKey = null
                        startPlayback(source.key)
                        if (upgrade) _events.tryEmit(UiEvent.ShowBar)
                    }
                }
            }
            // YouTube 首次解析可能要 10 秒以上：其余线路测完后先用最优的一条起播，不让用户干等
            if (youtube.isNotEmpty() && others.isNotEmpty()) {
                launch {
                    others.joinAll()
                    if (!started) {
                        val best = SourceSelector.pickBest(_state.value.sources.filter { it.source.kind != SourceKind.YOUTUBE })
                        if (best != null) {
                            started = true
                            interimKey = best.source.key
                            startPlayback(best.source.key)
                        }
                    }
                }
            }
        }
        interimKey = null
        if (!started) {
            val best = SourceSelector.pickBest(_state.value.sources)
            if (best != null) {
                startPlayback(best.source.key)
            } else {
                controller.stop()
                update { it.copy(phase = Phase.NO_SOURCE, currentKey = null, speedKBps = 0.0) }
                _events.tryEmit(UiEvent.ShowBar)
            }
        }
    }

    private suspend fun probeAll(sources: List<StreamSource>) = coroutineScope {
        for (source in sources) launch { probeOne(source) }
    }

    private suspend fun probeOne(source: StreamSource): ProbeResult = probeLimiter.withPermit {
        setProbe(source.key, ProbeResult(ProbeStatus.TESTING))
        val startedAt = SystemClock.elapsedRealtime()
        val result = SpeedProbe.probe(source)
        Log.i(TAG, "probe ${source.kind} proxied=${source.isProxied} ${result.status} http=${result.httpCode} " +
            "${result.speedKBps.toInt()}KB/s h=${result.height} ttfb=${result.ttfbMs}ms took=${SystemClock.elapsedRealtime() - startedAt}ms " +
            "err=${result.error} url=${source.url}")
        setProbe(source.key, result)
        result
    }

    private fun setProbe(key: String, probe: ProbeResult) {
        update { st -> st.copy(sources = st.sources.map { if (it.source.key == key) it.copy(probe = probe) else it }) }
    }

    private fun startPlayback(key: String) {
        val target = _state.value.sources.firstOrNull { it.source.key == key } ?: return
        val source = target.source
        renewJob?.cancel()
        resetMonitor()
        val now = SystemClock.elapsedRealtime()
        lastSwitchAt = now
        connectStartedAt = now
        val isWeb = source.kind == SourceKind.WEB
        update {
            it.copy(
                currentKey = key, phase = Phase.CONNECTING, speedKBps = 0.0,
                webSession = if (isWeb) it.webSession + 1 else it.webSession
            )
        }
        if (isWeb) {
            // 官网线路由界面上的官方网页播放器播放：这里只停掉内置播放器并开始计时
            controller.stop()
            lastWebAdvanceAt = now
            return
        }

        val isYoutube = source.kind == SourceKind.YOUTUBE
        controller.play(
            url = target.probe.playUrl ?: source.url,
            isHls = target.probe.isHls,
            userAgent = if (isYoutube) NewPipeDownloader.USER_AGENT else source.userAgent,
            referer = if (isYoutube) null else source.referer
        )
    }

    // ------------------------------------------------------------------ 播放器回调

    override fun onPlaying() {
        if (_state.value.current?.source?.kind == SourceKind.WEB) return
        if (_state.value.phase == Phase.CONNECTING) {
            bufferingTicks = 0
            update { it.copy(phase = Phase.PLAYING) }
        }
    }

    override fun onDecoderFallback() {
        _events.tryEmit(UiEvent.Notice(R.string.decoder_fallback))
    }

    override fun onFatalError(error: PlaybackException, httpCode: Int) {
        val current = _state.value.current ?: return
        if (current.source.kind == SourceKind.WEB) return
        Log.w(TAG, "playback error http=$httpCode ${error.errorCodeName} url=${current.source.url}", error)
        val now = SystemClock.elapsedRealtime()
        // YouTube 时效令牌过期（约 6 小时）：后台重新解析最新 m3u8 并无缝续播
        if (current.source.kind == SourceKind.YOUTUBE &&
            (httpCode == 403 || httpCode == 410) &&
            now - lastYoutubeRenewAt > YOUTUBE_RENEW_MIN_INTERVAL_MS
        ) {
            lastYoutubeRenewAt = now
            renewYoutube(current.source)
            return
        }
        failover(R.string.auto_switch_error, markFailed = true)
    }

    private fun renewYoutube(source: StreamSource) {
        renewJob?.cancel()
        renewJob = viewModelScope.launch {
            val fresh = withTimeoutOrNull(15_000) {
                try {
                    YouTubeResolver.resolve(source.url, force = true)
                } catch (e: Exception) {
                    null
                }
            }
            if (!isActive || _state.value.currentKey != source.key) return@launch
            if (fresh == null) {
                failover(R.string.auto_switch_error, markFailed = true)
                return@launch
            }
            update { st ->
                st.copy(sources = st.sources.map {
                    if (it.source.key == source.key) it.copy(probe = it.probe.copy(status = ProbeStatus.OK, playUrl = fresh)) else it
                })
            }
            _events.tryEmit(UiEvent.Notice(R.string.yt_renewed))
            startPlayback(source.key)
        }
    }

    /** 自动平滑切换到下一条可用线路；全部不可用时展示无源提示卡片。 */
    private fun failover(reasonRes: Int, markFailed: Boolean) {
        val s = _state.value
        val currentKey = s.currentKey
        if (markFailed && currentKey != null) {
            update { st -> st.copy(sources = st.sources.map { if (it.source.key == currentKey) it.copy(playFailed = true) else it }) }
        }
        if (currentKey != null) switchedAway += currentKey

        val states = _state.value.sources
        var next = SourceSelector.pickBest(states.filter { it.source.key != currentKey && it.source.key !in switchedAway })
        if (next == null) {
            // 一轮都切过了：清空轮转记录，允许回到之前的线路
            switchedAway.clear()
            if (currentKey != null) switchedAway += currentKey
            next = SourceSelector.pickNext(states, currentKey)
        }

        if (next != null) {
            startPlayback(next.source.key)
            _events.tryEmit(UiEvent.Notice(reasonRes, source = next.source))
        } else if (markFailed) {
            controller.stop()
            update { it.copy(phase = Phase.NO_SOURCE, currentKey = null, speedKBps = 0.0) }
            _events.tryEmit(UiEvent.ShowBar)
        } else {
            // 仅是低速 / 卡顿且没有别的线路可换：留在当前线路继续尝试
            resetMonitor()
            lastSwitchAt = SystemClock.elapsedRealtime()
            if (_state.value.current?.source?.kind == SourceKind.WEB) {
                // 官网线路卡住：重新加载官方直播页
                lastWebAdvanceAt = lastSwitchAt
                update { it.copy(webSession = it.webSession + 1) }
            }
        }
    }

    // ------------------------------------------------------------------ 播放期监控

    private fun resetMonitor() {
        lowSpeedTicks = 0
        bufferingTicks = 0
        speedWindow.clear()
        controller.sample()
    }

    /**
     * 每秒采样一次：
     *  - 连续 5 秒「正在下载且速率 < 150 KB/s 且缓冲余量不足」→ 低速切源；
     *  - 连续缓冲卡顿超过 4 秒 → 卡顿切源；
     *  - 两次自动切换之间至少间隔 15 秒冷却，防止来回跳变。
     */
    private suspend fun monitorLoop() {
        while (true) {
            delay(1_000)
            val phase = _state.value.phase
            if (!foreground || (phase != Phase.PLAYING && phase != Phase.CONNECTING)) continue
            if (_state.value.current?.source?.kind == SourceKind.WEB) {
                monitorWeb(phase)
                continue
            }
            if (!controller.hasMedia) continue

            val sample = controller.sample()
            speedWindow.addLast(sample)
            while (speedWindow.size > 3) speedWindow.removeFirst()
            val activeSamples = speedWindow.filter { it.active }
            val displaySpeed = if (activeSamples.isEmpty()) {
                _state.value.speedKBps
            } else {
                activeSamples.sumOf { it.bytes } / 1024.0 / activeSamples.size
            }
            if (displaySpeed != _state.value.speedKBps) update { it.copy(speedKBps = displaySpeed) }

            val now = SystemClock.elapsedRealtime()
            if (phase == Phase.CONNECTING) {
                if (now - connectStartedAt > CONNECT_TIMEOUT_MS && renewJob?.isActive != true) {
                    failover(R.string.auto_switch_error, markFailed = true)
                }
                continue
            }

            bufferingTicks = if (controller.isBuffering) bufferingTicks + 1 else 0
            val instantSpeed = sample.bytes / 1024.0
            val buffered = controller.bufferedAheadMs
            val starving = sample.active && instantSpeed < LOW_SPEED_KBPS && buffered < HEALTHY_BUFFER_MS
            if (starving) {
                if (lowSpeedTicks == 0) lowSpeedStartBufferMs = buffered
                lowSpeedTicks++
            } else {
                lowSpeedTicks = 0
            }
            // 低码率线路（如 100 KB/s 的标清转播）下载速率天然低于阈值：
            // 只要缓冲没有在缩水，就说明速率跟得上码率，不算低速。
            val draining = buffered <= lowSpeedStartBufferMs

            if (now - lastSwitchAt < SWITCH_COOLDOWN_MS) continue
            when {
                bufferingTicks > STALL_SECONDS -> failover(R.string.auto_switch_stall, markFailed = false)
                lowSpeedTicks >= LOW_SPEED_SECONDS && draining -> failover(R.string.auto_switch_low_speed, markFailed = false)
            }
        }
    }

    // ------------------------------------------------------------------ 央视官网线路

    /** 官网线路的监控：迟迟出不了画面 → 换线路；播放中画面停住超过 15 秒 → 换线路或重新加载。 */
    private fun monitorWeb(phase: Phase) {
        val now = SystemClock.elapsedRealtime()
        if (phase == Phase.CONNECTING) {
            if (now - connectStartedAt > WEB_CONNECT_TIMEOUT_MS) {
                Log.w(TAG, "official web line did not start in time")
                if (!webEverPlayed && ++webStartFailures >= WEB_MAX_START_FAILURES) webDisabled = true
                failover(R.string.auto_switch_error, markFailed = true)
            }
        } else if (now - lastWebAdvanceAt > WEB_STALL_MS && now - lastSwitchAt >= SWITCH_COOLDOWN_MS) {
            failover(R.string.auto_switch_stall, markFailed = false)
        }
    }

    override fun onWebState(playing: Boolean, blocked: Boolean) {
        val s = _state.value
        if (s.current?.source?.kind != SourceKind.WEB) return
        if (blocked) {
            Log.i(TAG, "official web line not available here for ${s.channel?.safeId}")
            s.channel?.safeId?.let { webBlockedChannels += it }
            failover(R.string.auto_switch_error, markFailed = true)
            return
        }
        if (!playing) return
        lastWebAdvanceAt = SystemClock.elapsedRealtime()
        if (s.phase == Phase.CONNECTING) {
            webEverPlayed = true
            update { it.copy(phase = Phase.PLAYING) }
        }
    }

    override fun onWebReloaded() {
        val now = SystemClock.elapsedRealtime()
        lastWebAdvanceAt = now + WEB_RELOAD_GRACE_MS
        if (_state.value.phase == Phase.CONNECTING) connectStartedAt = now
    }

    private inline fun update(block: (UiState) -> UiState) {
        _state.value = block(_state.value)
    }

    override fun onCleared() {
        controller.release()
        super.onCleared()
    }

    companion object {
        private const val TAG = "CCTV"
        private const val MAX_PARALLEL_PROBES = 8
        private const val ZAP_DEBOUNCE_MS = 350L
        private const val CONNECT_TIMEOUT_MS = 12_000L
        private const val SWITCH_COOLDOWN_MS = 15_000L
        private const val UPDATE_FIRST_DELAY_MS = 20_000L
        private const val CONFIG_REFRESH_MS = 30 * 60_000L
        private const val UPDATE_EVERY_ROUNDS = 12
        private const val LOW_SPEED_KBPS = 150.0
        private const val LOW_SPEED_SECONDS = 5
        private const val STALL_SECONDS = 4
        private const val HEALTHY_BUFFER_MS = 10_000L
        private const val YOUTUBE_RENEW_MIN_INTERVAL_MS = 60_000L
        private const val WEB_CONNECT_TIMEOUT_MS = 35_000L
        private const val WEB_STALL_MS = 15_000L
        private const val WEB_RELOAD_GRACE_MS = 15_000L
        private const val WEB_MAX_START_FAILURES = 2
    }
}
