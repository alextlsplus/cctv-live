package com.cctvlive.app.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import com.cctvlive.app.R
import com.cctvlive.app.update.ReadyUpdate

/** 「发现新版本」对话框与调起系统安装器，播放页和设置页共用。 */
object UpdateUi {

    /** [onDecided] 在用户点了安装、稍后或取消后回调一次。安装本身由系统安装器完成，需要用户确认。 */
    fun showDialog(activity: Activity, update: ReadyUpdate, onDecided: () -> Unit): AlertDialog =
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.update_title, update.versionName))
            .setMessage(R.string.update_message)
            .setPositiveButton(R.string.update_install) { _, _ ->
                onDecided()
                install(activity, update)
            }
            .setNegativeButton(R.string.update_later) { _, _ -> onDecided() }
            .setOnCancelListener { onDecided() }
            .show()

    fun install(activity: Activity, update: ReadyUpdate) {
        try {
            // API 24 以下的系统安装器只认 file://
            val uri = if (Build.VERSION.SDK_INT >= 24) {
                FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", update.file)
            } else {
                Uri.fromFile(update.file)
            }
            activity.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(activity, R.string.update_no_installer, Toast.LENGTH_LONG).show()
        } catch (e: IllegalArgumentException) {
            Toast.makeText(activity, R.string.update_no_installer, Toast.LENGTH_LONG).show()
        }
    }
}
