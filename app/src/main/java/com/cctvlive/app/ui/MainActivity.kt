package com.cctvlive.app.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.cctvlive.app.BuildConfig
import com.cctvlive.app.R
import com.cctvlive.app.data.model.ProbeStatus
import com.cctvlive.app.youtube.YouTubeResolver
import com.cctvlive.app.data.model.SourceState
import com.cctvlive.app.databinding.ActivityMainBinding
import com.cctvlive.app.update.ReadyUpdate
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels()

    private val handler = Handler(Looper.getMainLooper())
    private val hideBarRunnable = Runnable { hideBarIfIdle() }
    private val hideOsdRunnable = Runnable { if (lastState?.phase == Phase.PLAYING) binding.osd.isVisible = false }
    private val hideNoticeRunnable = Runnable { binding.tvNotice.isVisible = false }

    private lateinit var channelAdapter: ChannelAdapter
    private lateinit var chipAdapter: SourceChipAdapter

    private var lastState: UiState? = null
    private var lastBackAt = 0L
    private var drawerOpen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyOrientationPolicy()
        binding.container.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ -> fitStage(r - l, b - t) }
        enterImmersive()

        channelAdapter = ChannelAdapter { index ->
            viewModel.selectChannel(index)
            closeDrawer()
        }
        binding.rvChannels.layoutManager = LinearLayoutManager(this)
        binding.rvChannels.adapter = channelAdapter
        binding.rvChannels.itemAnimator = null

        chipAdapter = SourceChipAdapter { key ->
            viewModel.selectSource(key)
            showBar()
        }
        binding.rvSources.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvSources.adapter = chipAdapter
        binding.rvSources.itemAnimator = null

        binding.btnMenu.setOnClickListener { openDrawer() }
        binding.btnSettings.setOnClickListener { openSettings() }
        binding.scrim.setOnClickListener { closeDrawer() }
        binding.btnRetry.setOnClickListener { viewModel.retry() }
        binding.btnOtherChannel.setOnClickListener { openDrawer() }
        binding.btnNetSettings.setOnClickListener { openSettings() }
        binding.tvAbout.text = getString(R.string.about_fmt, BuildConfig.VERSION_NAME, 0L)

        setupTouch()
        setupBack()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect { render(it) } }
                launch { viewModel.events.collect { onEvent(it) } }
                launch { viewModel.pendingUpdate.collect { showUpdateDialog(it) } }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.attach(binding.playerView)
        viewModel.setForeground(true)
        showBar()
    }

    override fun onResume() {
        super.onResume()
        enterImmersive()
        // 设置页保存后回到这里：热生效（重建候选线路并刷新测速）
        viewModel.onSettingsMaybeChanged()
    }

    override fun onStop() {
        // 语言切换等配置变更引起的重建不暂停播放，保持当前频道连续
        if (!isChangingConfigurations) viewModel.setForeground(false)
        super.onStop()
    }

    private var updateDialog: AlertDialog? = null

    /** 新版本已在后台下载并校验完成：询问是否安装。安装本身由系统安装器完成，需要用户确认。 */
    private fun showUpdateDialog(update: ReadyUpdate?) {
        updateDialog?.dismiss()
        updateDialog = null
        if (update == null || isFinishing) return
        updateDialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_title, update.versionName))
            .setMessage(R.string.update_message)
            .setPositiveButton(R.string.update_install) { _, _ ->
                viewModel.dismissUpdate()
                installUpdate(update)
            }
            .setNegativeButton(R.string.update_later) { _, _ -> viewModel.dismissUpdate() }
            .setOnCancelListener { viewModel.dismissUpdate() }
            .show()
    }

    private fun installUpdate(update: ReadyUpdate) {
        try {
            val uri = if (Build.VERSION.SDK_INT >= 24) {
                FileProvider.getUriForFile(this, "$packageName.fileprovider", update.file)
            } else {
                Uri.fromFile(update.file)
            }
            startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.update_no_installer, Toast.LENGTH_LONG).show()
        } catch (e: IllegalArgumentException) {
            Toast.makeText(this, R.string.update_no_installer, Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        updateDialog?.dismiss()
        updateDialog = null
        handler.removeCallbacksAndMessages(null)
        viewModel.attach(null)
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive()
    }

    /** 竖屏（平板等不锁定横屏的设备）：舞台按 16:9 垂直居中，而不是贴在屏幕顶部；横屏铺满。 */
    private fun fitStage(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val target = if (height > width) width * 9 / 16 else ViewGroup.LayoutParams.MATCH_PARENT
        val lp = binding.stage.layoutParams
        if (lp.height != target) {
            lp.height = target
            binding.stage.post { binding.stage.layoutParams = lp }
        }
    }

    private fun enterImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, binding.root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    // ------------------------------------------------------------------ 渲染

    private fun render(state: UiState) {
        val previous = lastState
        lastState = state
        val channel = state.channel

        channelAdapter.submit(state.channels, state.currentIndex)
        if (previous?.configVersion != state.configVersion) {
            binding.tvAbout.text = getString(R.string.about_fmt, BuildConfig.VERSION_NAME, state.configVersion)
        }

        // 台标 OSD：换台时显示 4 秒，非正常播放阶段常驻
        binding.tvOsdNumber.text = channel?.safeNumber.orEmpty()
        binding.tvOsdName.text = Labels.channel(this, channel)
        if (previous == null || previous.currentIndex != state.currentIndex || previous.phase != state.phase) {
            binding.osd.isVisible = true
            handler.removeCallbacks(hideOsdRunnable)
            if (state.phase == Phase.PLAYING) handler.postDelayed(hideOsdRunnable, OSD_MS)
        }

        // 中央加载提示
        val current = state.current
        when (state.phase) {
            Phase.PROBING -> {
                binding.loadingBox.isVisible = true
                binding.tvLoading.text = if (state.sources.isEmpty()) {
                    getString(R.string.probing)
                } else {
                    getString(R.string.probing_progress, state.probeDone, state.sources.size)
                }
            }
            Phase.CONNECTING -> {
                binding.loadingBox.isVisible = true
                binding.tvLoading.text = getString(R.string.connecting, Labels.source(this, current?.source))
            }
            else -> binding.loadingBox.isVisible = false
        }

        // 无可用数据源卡片
        val showCard = state.phase == Phase.NO_SOURCE
        if (showCard) {
            val name = Labels.channel(this, channel)
            binding.tvNoSourceMsg.text = if (state.sources.isEmpty()) {
                getString(R.string.no_source_msg_empty, name)
            } else {
                getString(R.string.no_source_msg, name, state.sources.size)
            }
        }
        if (binding.noSourceCard.isVisible != showCard) {
            binding.noSourceCard.isVisible = showCard
            if (showCard && !drawerOpen) {
                binding.btnRetry.requestFocus()
            } else if (!showCard && !drawerOpen) {
                binding.stage.requestFocus()
            }
        }

        // 底部状态栏：当前线路 + 实时速率 + 其余线路测速结果
        binding.tvCurrentName.text = when {
            current != null -> Labels.source(this, current.source)
            state.phase == Phase.NO_SOURCE -> getString(R.string.no_source_title)
            else -> getString(R.string.probing)
        }
        binding.tvCurrentSpeed.text = when {
            current == null -> ""
            state.phase == Phase.PLAYING || state.speedKBps > 0 -> formatSpeed(state.speedKBps)
            else -> ""
        }
        chipAdapter.submitList(state.sources.filter { it.source.key != state.currentKey }.map { toChip(it) })

        if (previous == null || previous.phase != state.phase || previous.currentKey != state.currentKey) showBar()
    }

    private fun toChip(state: SourceState): SourceChip {
        val name = Labels.source(this, state.source)
        val suffix = when {
            state.playFailed -> getString(R.string.status_failed)
            state.probe.status == ProbeStatus.OK -> formatSpeed(state.probe.speedKBps)
            state.probe.status == ProbeStatus.TIMEOUT -> getString(R.string.status_timeout)
            state.probe.error == YouTubeResolver.NOT_LIVE -> getString(R.string.status_not_live)
            state.probe.status == ProbeStatus.FAILED -> getString(R.string.status_failed)
            state.probe.status == ProbeStatus.TESTING -> getString(R.string.status_testing)
            else -> getString(R.string.status_pending)
        }
        return SourceChip(
            key = state.source.key,
            label = "$name · $suffix",
            available = state.usable,
            testing = !state.probe.done
        )
    }

    private fun formatSpeed(kbps: Double): String =
        if (kbps >= 1024) String.format(Locale.US, "%.1f MB/s", kbps / 1024.0)
        else String.format(Locale.US, "%.0f KB/s", kbps)

    private fun onEvent(event: UiEvent) {
        when (event) {
            is UiEvent.ShowBar -> showBar()
            is UiEvent.Notice -> {
                val arg = event.source?.let { Labels.source(this, it) } ?: event.arg
                binding.tvNotice.text = if (arg != null) getString(event.resId, arg) else getString(event.resId)
                binding.tvNotice.isVisible = true
                handler.removeCallbacks(hideNoticeRunnable)
                handler.postDelayed(hideNoticeRunnable, NOTICE_MS)
                showBar()
            }
        }
    }

    // ------------------------------------------------------------------ 状态栏显隐

    private fun showBar() {
        handler.removeCallbacks(hideBarRunnable)
        binding.statusBar.animate().cancel()
        binding.statusBar.isVisible = true
        binding.statusBar.alpha = 1f
        handler.postDelayed(hideBarRunnable, BAR_AUTO_HIDE_MS)
    }

    /** 仅在正常播放且无操作时淡出；测速 / 连接 / 无源 / 抽屉打开期间保持显示。 */
    private fun hideBarIfIdle() {
        if (lastState?.phase != Phase.PLAYING || drawerOpen) {
            handler.postDelayed(hideBarRunnable, BAR_AUTO_HIDE_MS)
            return
        }
        binding.statusBar.animate().alpha(0f).setDuration(350).withEndAction {
            binding.statusBar.isVisible = false
        }.start()
    }

    private fun toggleBar() {
        if (binding.statusBar.isVisible && binding.statusBar.alpha > 0.9f && lastState?.phase == Phase.PLAYING) {
            handler.removeCallbacks(hideBarRunnable)
            hideBarIfIdle()
        } else {
            showBar()
        }
    }

    // ------------------------------------------------------------------ 抽屉

    private fun openDrawer() {
        if (drawerOpen) return
        drawerOpen = true
        binding.scrim.isVisible = true
        binding.drawer.isVisible = true
        val width = resources.getDimension(R.dimen.drawer_width)
        binding.drawer.animate().cancel()
        binding.drawer.translationX = -width
        binding.drawer.animate().translationX(0f).setDuration(160).start()

        val index = lastState?.currentIndex ?: 0
        val layoutManager = binding.rvChannels.layoutManager as LinearLayoutManager
        layoutManager.scrollToPositionWithOffset(index, binding.rvChannels.height / 3)
        binding.rvChannels.post {
            (layoutManager.findViewByPosition(index) ?: binding.rvChannels).requestFocus()
        }
        showBar()
    }

    private fun closeDrawer() {
        if (!drawerOpen) return
        drawerOpen = false
        binding.drawer.animate().cancel()
        binding.drawer.isVisible = false
        binding.scrim.isVisible = false
        if (binding.noSourceCard.isVisible) binding.btnRetry.requestFocus() else binding.stage.requestFocus()
        showBar()
    }

    private fun openSettings() {
        closeDrawer()
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    // ------------------------------------------------------------------ 遥控器

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_VOLUME_UP ||
            code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_MUTE ||
            code == KeyEvent.KEYCODE_HOME || code == KeyEvent.KEYCODE_POWER
        ) {
            return super.dispatchKeyEvent(event)
        }
        val down = event.action == KeyEvent.ACTION_DOWN
        // 按下任意键都让状态栏重新浮现
        if (down && event.repeatCount == 0) showBar()

        if (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_SETTINGS) {
            if (down && event.repeatCount == 0) openSettings()
            return true
        }

        // 抽屉打开：焦点交给列表，上下选台、确认键换台；右键收起
        if (drawerOpen) {
            return when (code) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (down) closeDrawer()
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> true
                else -> super.dispatchKeyEvent(event)
            }
        }

        when (code) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                if (down) viewModel.channelUp()
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                if (down) viewModel.channelDown()
                return true
            }
        }

        // 无源卡片显示时：左右 / 确认键用于在三个按钮间移动与点击
        if (binding.noSourceCard.isVisible) return super.dispatchKeyEvent(event)

        return when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (down && event.repeatCount == 0) viewModel.stepSource(-1)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (down && event.repeatCount == 0) viewModel.stepSource(1)
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_SPACE -> {
                if (down && event.repeatCount == 0) openDrawer()
                true
            }
            else -> super.dispatchKeyEvent(event)
        }
    }

    private fun setupBack() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (drawerOpen) {
                    closeDrawer()
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastBackAt < EXIT_WINDOW_MS) {
                    finish()
                } else {
                    lastBackAt = now
                    Toast.makeText(this@MainActivity, R.string.press_back_again, Toast.LENGTH_SHORT).show()
                }
            }
        })
    }

    // ------------------------------------------------------------------ 触屏

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouch() {
        val minFling = 60 * resources.displayMetrics.density
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                toggleBar()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                openDrawer()
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                val start = e1 ?: return false
                val dx = e2.x - start.x
                val dy = e2.y - start.y
                if (abs(dy) > abs(dx) && abs(dy) > minFling) {
                    if (dy < 0) viewModel.channelDown() else viewModel.channelUp()
                    return true
                }
                if (abs(dx) > abs(dy) && abs(dx) > minFling) {
                    // 从左边缘右滑：呼出频道抽屉；其余横滑：切换数据源
                    if (dx > 0 && start.x < 48 * resources.displayMetrics.density) {
                        openDrawer()
                    } else {
                        viewModel.stepSource(if (dx < 0) 1 else -1)
                    }
                    return true
                }
                return false
            }
        })
        binding.touchLayer.setOnTouchListener { _, event -> detector.onTouchEvent(event) }
    }

    private companion object {
        const val BAR_AUTO_HIDE_MS = 6_000L
        const val OSD_MS = 4_000L
        const val NOTICE_MS = 5_000L
        const val EXIT_WINDOW_MS = 2_000L
    }
}
