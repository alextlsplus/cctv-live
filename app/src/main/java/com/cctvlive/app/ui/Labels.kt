package com.cctvlive.app.ui

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import com.cctvlive.app.R
import com.cctvlive.app.data.model.ChannelConfig
import com.cctvlive.app.data.model.SourceKind
import com.cctvlive.app.data.model.StreamSource

/**
 * 按「当前 Activity 生效的语言」拼装频道名与线路名。
 * 必须传入 Activity 的 Context：应用内切换语言后只有 Activity 的资源会被 AppCompat 重新本地化。
 */
object Labels {
    /** values/bools.xml 为 true，values-zh/bools.xml 为 false */
    fun preferEnglish(context: Context): Boolean =
        context.resources.getBoolean(R.bool.prefer_english_names)

    fun channel(context: Context, channel: ChannelConfig?): String =
        channel?.displayName(preferEnglish(context)).orEmpty()

    fun source(context: Context, source: StreamSource?): String {
        source ?: return ""
        if (source.kind == SourceKind.YOUTUBE) return context.getString(R.string.source_youtube)
        if (source.kind == SourceKind.WEB) return context.getString(R.string.source_official_web)

        val english = preferEnglish(context)
        var label = (if (english) source.nameEn?.takeIf { it.isNotBlank() } else null) ?: source.name
        if (label.isBlank()) {
            label = context.getString(
                if (source.kind == SourceKind.CUSTOM) R.string.source_custom_n else R.string.source_sub_n,
                source.labelNo
            )
        }
        if (source.ordinal > 1) label += " #${source.ordinal}"
        if (source.isProxied) label += " " + context.getString(R.string.suffix_boost)
        return label
    }
}

/**
 * 手机（最小宽度 < 600dp）锁定横屏；平板不锁定方向。
 * 新版 Android 在大屏设备上会忽略方向锁定并把应用缩成一块贴在屏幕顶部，所以平板改由应用自己适配竖屏。
 */
fun Activity.applyOrientationPolicy() {
    if (resources.configuration.smallestScreenWidthDp < 600) {
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }
}
