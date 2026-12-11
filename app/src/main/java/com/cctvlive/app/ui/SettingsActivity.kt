package com.cctvlive.app.ui

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.lifecycleScope
import com.cctvlive.app.App
import com.cctvlive.app.BuildConfig
import com.cctvlive.app.R
import com.cctvlive.app.data.Settings
import com.cctvlive.app.data.SettingsStore
import com.cctvlive.app.databinding.ActivitySettingsBinding
import com.cctvlive.app.net.Http
import com.cctvlive.app.update.AppUpdater
import com.cctvlive.app.update.UpdateResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 网络 / 配置设置。保存后写入 SharedPreferences，回到播放页时由
 * MainViewModel.onSettingsMaybeChanged 立即热生效，无需重启应用。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var store: SettingsStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyOrientationPolicy()
        val app = application as App
        store = app.settingsStore

        binding.tvAbout.text =
            getString(R.string.about_fmt, BuildConfig.VERSION_NAME, app.configRepository.config.value.safeVersion)
        fill(store.load())
        val detected = when (store.detectedMainland) {
            true -> getString(R.string.region_cn)
            false -> getString(R.string.region_global)
            null -> getString(R.string.region_unknown)
        }
        binding.tvRegionDetected.text = getString(R.string.region_detected, detected)

        setupLanguage()
        setupUpdate()

        binding.btnSave.setOnClickListener { save() }
        binding.btnClearProxy.setOnClickListener {
            binding.etProxyPrefix.setText("")
            save()
        }
        binding.btnReset.setOnClickListener { fill(store.defaults()) }
        binding.btnBack.setOnClickListener { finish() }
        binding.btnSave.requestFocus()
    }

    private var updateDialog: AlertDialog? = null
    private var checkJob: Job? = null

    /** 应用更新：显示当前版本、自动更新开关（切换即生效）、手动检查。 */
    private fun setupUpdate() {
        binding.tvVersion.text = getString(R.string.update_current, BuildConfig.VERSION_NAME)
        binding.rgAutoUpdate.check(if (store.autoUpdate) R.id.rbAutoUpdateOn else R.id.rbAutoUpdateOff)
        binding.rgAutoUpdate.setOnCheckedChangeListener { _, checkedId ->
            store.autoUpdate = checkedId == R.id.rbAutoUpdateOn
        }
        binding.btnCheckUpdate.setOnClickListener { checkUpdateNow() }
    }

    private fun checkUpdateNow() {
        if (checkJob?.isActive == true) return
        binding.tvUpdateStatus.setText(R.string.update_checking)
        checkJob = lifecycleScope.launch {
            val gateway = binding.etProxyPrefix.text.toString().trim()
            val result = AppUpdater.checkAndDownload(applicationContext, gateway) { version, percent ->
                binding.tvUpdateStatus.post {
                    binding.tvUpdateStatus.text = getString(R.string.update_downloading, version, percent)
                }
            }
            if (isFinishing) return@launch
            when (result) {
                is UpdateResult.Ready -> {
                    binding.tvUpdateStatus.text = getString(R.string.update_ready, result.update.versionName)
                    updateDialog?.dismiss()
                    updateDialog = UpdateUi.showDialog(this@SettingsActivity, result.update) { updateDialog = null }
                }
                UpdateResult.UpToDate -> binding.tvUpdateStatus.setText(R.string.update_latest)
                UpdateResult.Unavailable -> binding.tvUpdateStatus.setText(R.string.update_unavailable)
                UpdateResult.Failed -> binding.tvUpdateStatus.setText(R.string.update_failed)
            }
        }
    }

    override fun onDestroy() {
        updateDialog?.dismiss()
        updateDialog = null
        super.onDestroy()
    }

    /** 当前应用内语言：空列表 = 跟随系统 */
    private fun currentLanguageButton(): Int {
        val locales = AppCompatDelegate.getApplicationLocales()
        if (locales.isEmpty) return R.id.rbLangSystem
        return if (locales[0]?.language == "zh") R.id.rbLangZh else R.id.rbLangEn
    }

    /**
     * 语言切换即时生效：AppCompat 负责持久化（autoStoreLocales）并自动重建所有 Activity。
     * 重建后输入框内容由系统的视图状态恢复机制保留，播放页的 ViewModel 不销毁，频道不丢失。
     */
    private fun setupLanguage() {
        binding.rgLanguage.check(currentLanguageButton())
        binding.rgLanguage.setOnCheckedChangeListener { _, checkedId ->
            if (checkedId == -1 || checkedId == currentLanguageButton()) return@setOnCheckedChangeListener
            val locales = when (checkedId) {
                R.id.rbLangZh -> LocaleListCompat.forLanguageTags("zh-CN")
                R.id.rbLangEn -> LocaleListCompat.forLanguageTags("en")
                else -> LocaleListCompat.getEmptyLocaleList()
            }
            AppCompatDelegate.setApplicationLocales(locales)
        }
    }

    private fun fill(s: Settings) {
        binding.etProxyPrefix.setText(s.proxyPrefix)
        binding.etRemoteUrl.setText(s.remoteConfigUrl)
        binding.etM3u.setText(s.customM3u)
        binding.etHttpProxy.setText(s.httpProxy)
        binding.etUserAgent.setText(s.userAgent)
        binding.etReferer.setText(s.referer)
        binding.rgRegion.check(
            when (s.regionMode) {
                SettingsStore.REGION_MAINLAND -> R.id.rbRegionCn
                SettingsStore.REGION_OVERSEAS -> R.id.rbRegionGlobal
                else -> R.id.rbRegionAuto
            }
        )
        binding.rgDoh.check(
            when (s.dohMode) {
                SettingsStore.DOH_CLOUDFLARE -> R.id.rbDohCf
                SettingsStore.DOH_ALIDNS -> R.id.rbDohAli
                else -> R.id.rbDohOff
            }
        )
    }

    private fun save() {
        val proxyPrefix = binding.etProxyPrefix.text.toString().trim()
        val remoteUrl = binding.etRemoteUrl.text.toString().trim().ifEmpty { BuildConfig.DEFAULT_REMOTE_CONFIG_URL }
        val httpProxy = binding.etHttpProxy.text.toString().trim()

        for (url in listOf(proxyPrefix, remoteUrl)) {
            if (url.isNotEmpty() && !url.startsWith("http://", true) && !url.startsWith("https://", true)) {
                toast(getString(R.string.invalid_url, url))
                return
            }
        }
        if (httpProxy.isNotEmpty() && Http.parseProxy(httpProxy) == null) {
            toast(getString(R.string.invalid_proxy))
            return
        }

        store.save(
            Settings(
                remoteConfigUrl = remoteUrl,
                proxyPrefix = proxyPrefix,
                dohMode = when (binding.rgDoh.checkedRadioButtonId) {
                    R.id.rbDohCf -> SettingsStore.DOH_CLOUDFLARE
                    R.id.rbDohAli -> SettingsStore.DOH_ALIDNS
                    else -> SettingsStore.DOH_OFF
                },
                userAgent = binding.etUserAgent.text.toString().trim(),
                referer = binding.etReferer.text.toString().trim(),
                httpProxy = httpProxy,
                customM3u = binding.etM3u.text.toString().trim(),
                regionMode = when (binding.rgRegion.checkedRadioButtonId) {
                    R.id.rbRegionCn -> SettingsStore.REGION_MAINLAND
                    R.id.rbRegionGlobal -> SettingsStore.REGION_OVERSEAS
                    else -> SettingsStore.REGION_AUTO
                }
            )
        )
        toast(getString(R.string.saved))
        finish()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
