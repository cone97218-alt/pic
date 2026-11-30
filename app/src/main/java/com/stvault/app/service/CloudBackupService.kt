package com.stvault.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.stvault.app.R
import com.stvault.app.core.CloudBackupManager
import com.stvault.app.ui.CloudBackupActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Foreground service that runs GitHub cloud backup / restore reliably in the background
 * with live progress updates in the notification shade and a Cancel action.
 */
class CloudBackupService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastNotifyMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        scope.launch(Dispatchers.Default) {
            CloudBackupManager.getInstance(this@CloudBackupService).progressFlow.collectLatest { p ->
                if (!p.isRunning) return@collectLatest
                val now = System.currentTimeMillis()
                // Throttle notification updates to avoid flooding NotificationManager
                if (now - lastNotifyMs < 350L && p.current < p.total) return@collectLatest
                lastNotifyMs = now
                val title = if (p.total > 0) "${p.stage} (${p.current}/${p.total})" else p.stage.ifBlank { "云端存档同步中..." }
                val nm = getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIF_ID, buildProgressNotification(title, p.detail, p.current, p.total))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_BACKUP
        val mgr = CloudBackupManager.getInstance(this)

        if (action == ACTION_CANCEL) {
            mgr.cancelCurrentTask()
            return START_NOT_STICKY
        }

        val initialTitle = if (action == ACTION_RESTORE) "正在从云端恢复存档..." else "正在进行云端存档..."
        startForeground(NOTIF_ID, buildProgressNotification(initialTitle, "准备中，可放心切到后台", 0, 0))

        if (mgr.isRunning()) {
            return START_NOT_STICKY
        }

        scope.launch {
            val (ok, resultTitle, resultMsg) = if (action == ACTION_RESTORE) {
                val sha = intent?.getStringExtra(EXTRA_COMMIT_SHA)
                val fullOverwrite = intent?.getBooleanExtra(EXTRA_FULL_OVERWRITE, false) == true
                val res = mgr.restoreFromCommit(sha, fullOverwrite)
                Triple(res.success, if (res.success) "云端恢复完成" else "云端恢复失败", res.message)
            } else {
                val trigger = intent?.getStringExtra(EXTRA_TRIGGER).orEmpty().ifBlank { "手动存档" }
                val res = mgr.backupNow(trigger = trigger)
                Triple(res.success, if (res.success) "云端存档完成" else "云端存档失败", res.message)
            }

            postResultNotification(ok, resultTitle, resultMsg)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "云端存档同步",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "GitHub 私有仓库后台存档与恢复进度通知"
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildProgressNotification(title: String, detail: String, current: Int, total: Int): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, CloudBackupActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelPi = PendingIntent.getService(
            this, 1, Intent(this, CloudBackupService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_module_theme)
            .setContentTitle(title)
            .setContentText(detail.ifBlank { "可切到后台运行，完成后会通知你" })
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "取消", cancelPi)

        if (total > 0) {
            builder.setProgress(total, current.coerceIn(0, total), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun postResultNotification(success: Boolean, title: String, msg: String) {
        try {
            val openPi = PendingIntent.getActivity(
                this, 2, Intent(this, CloudBackupActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_module_theme)
                .setContentTitle(title)
                .setContentText(msg)
                .setStyle(NotificationCompat.BigTextStyle().bigText(msg))
                .setContentIntent(openPi)
                .setAutoCancel(true)
                .build()
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(RESULT_NOTIF_ID, notif)
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val CHANNEL_ID = "st_cloud_backup_channel"
        private const val NOTIF_ID = 4101
        private const val RESULT_NOTIF_ID = 4102

        const val ACTION_BACKUP = "com.stvault.app.action.CLOUD_BACKUP"
        const val ACTION_RESTORE = "com.stvault.app.action.CLOUD_RESTORE"
        const val ACTION_CANCEL = "com.stvault.app.action.CLOUD_CANCEL"

        const val EXTRA_TRIGGER = "extra_trigger"
        const val EXTRA_COMMIT_SHA = "extra_commit_sha"
        const val EXTRA_FULL_OVERWRITE = "extra_full_overwrite"

        fun startBackup(context: Context, trigger: String = "手动存档") {
            val i = Intent(context, CloudBackupService::class.java).apply {
                action = ACTION_BACKUP
                putExtra(EXTRA_TRIGGER, trigger)
            }
            ContextCompat.startForegroundService(context, i)
        }

        fun startRestore(context: Context, commitSha: String?, fullOverwrite: Boolean) {
            val i = Intent(context, CloudBackupService::class.java).apply {
                action = ACTION_RESTORE
                putExtra(EXTRA_COMMIT_SHA, commitSha)
                putExtra(EXTRA_FULL_OVERWRITE, fullOverwrite)
            }
            ContextCompat.startForegroundService(context, i)
        }
    }
}
