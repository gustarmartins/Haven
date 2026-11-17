package sh.haven.feature.sftp.attach

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.SystemClock
import android.text.format.Formatter
import dagger.hilt.android.qualifiers.ApplicationContext
import sh.haven.feature.sftp.R
import javax.inject.Inject
import javax.inject.Singleton

/** Observes the existing transfer; notification permission never gates an upload. */
@Singleton
class TerminalUploadNotifications @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private var lastUpdate = Long.MIN_VALUE
    private var lastPhase: Pair<TerminalAttachCoordinator.Stage, Int>? = null
    private var channelReady = false

    @Synchronized
    fun update(progress: TerminalAttachCoordinator.Progress) {
        val now = SystemClock.elapsedRealtime()
        val phase = progress.stage to progress.fileIndex
        if (phase == lastPhase && now - lastUpdate < 500) return
        lastPhase = phase
        lastUpdate = now
        show {
            setContentTitle(uploadTitle(context, progress))
            setContentText(uploadDetails(context, progress))
            setOngoing(true)
            val determinate = progress.stage == TerminalAttachCoordinator.Stage.UPLOADING && progress.totalBytes > 0
            setProgress(100, uploadPercent(progress), !determinate)
        }
    }

    @Synchronized
    fun finish(uploaded: Int, failed: Int) {
        lastPhase = null
        show {
            setContentTitle(context.getString(if (failed == 0) R.string.terminal_upload_done else R.string.terminal_upload_failed))
            setContentText(context.getString(R.string.terminal_upload_result, uploaded, failed))
            setProgress(0, 0, false)
            setOngoing(false)
            setAutoCancel(true)
        }
    }

    @Synchronized
    fun cancelled() {
        lastPhase = null
        show {
            setContentTitle(context.getString(R.string.terminal_upload_cancelled))
            setProgress(0, 0, false)
            setOngoing(false)
            setAutoCancel(true)
        }
    }

    private fun show(configure: Notification.Builder.() -> Unit) {
        // A disabled notification channel or denied POST_NOTIFICATIONS must
        // leave the transport and its in-app progress completely functional.
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (!channelReady) {
                manager.createNotificationChannel(NotificationChannel(
                    CHANNEL, context.getString(R.string.terminal_upload_channel), NotificationManager.IMPORTANCE_LOW,
                ).apply { setSound(null, null); enableVibration(false) })
                channelReady = true
            }
            val notification = Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setCategory(Notification.CATEGORY_PROGRESS)
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { intent ->
                notification.setContentIntent(PendingIntent.getActivity(
                    context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ))
            }
            notification.configure()
            manager.notify(CHANNEL, 1, notification.build())
        }
    }

    private companion object { const val CHANNEL = "terminal_file_uploads" }
}

internal fun uploadPercent(progress: TerminalAttachCoordinator.Progress): Int =
    if (progress.totalBytes > 0) {
        (progress.transferredBytes.toDouble() / progress.totalBytes * 100).toInt().coerceIn(0, 100)
    } else 0

internal fun uploadTitle(context: Context, progress: TerminalAttachCoordinator.Progress): String {
    val phase = context.getString(when (progress.stage) {
        TerminalAttachCoordinator.Stage.CONNECTING -> R.string.terminal_upload_connecting
        TerminalAttachCoordinator.Stage.PREPARING -> R.string.terminal_upload_preparing
        TerminalAttachCoordinator.Stage.UPLOADING -> R.string.terminal_upload_sending
        TerminalAttachCoordinator.Stage.FINISHING -> R.string.terminal_upload_finishing
    })
    return context.getString(R.string.terminal_upload_title, phase, progress.fileIndex, progress.fileCount, progress.fileName)
}

internal fun uploadDetails(context: Context, progress: TerminalAttachCoordinator.Progress): String {
    val sent = Formatter.formatShortFileSize(context, progress.transferredBytes.coerceAtLeast(0))
    return if (progress.totalBytes > 0) {
        context.getString(R.string.terminal_upload_bytes, uploadPercent(progress), sent,
            Formatter.formatShortFileSize(context, progress.totalBytes))
    } else context.getString(R.string.terminal_upload_bytes_unknown, sent)
}
