package tv.own.owntv.features.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import tv.own.owntv.MainActivity
import tv.own.owntv.R
import tv.own.owntv.core.update.UpdateManager

/**
 * Mitsflix: keeps an app update downloading when the user leaves the app.
 *
 * The update (about 60 MB) downloads inside the app's process. Leaving the app while it ran let Android
 * pause or end that process, so the download stalled, failed or was lost. While it runs this foreground
 * service holds the process up and shows the progress as a notification. When the download is done the
 * installer opens as before; if the app was in the background then, a notification says to open
 * Mitsflix Player to finish. The service ends as soon as the download does.
 */
class UpdateDownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watch: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForeground first, with nothing before it that can fail (see WakeListenerService).
        val foreground = runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, progress(0), serviceType())
        }.isSuccess
        if (!foreground) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (watch == null) {
            val manager = runCatching { GlobalContext.get().get<UpdateManager>() }.getOrNull()
            if (manager == null) {
                stopSelf()
                return START_NOT_STICKY
            }
            watch = scope.launch {
                manager.state.collect { s ->
                    if (s is UpdateManager.State.Downloading) {
                        runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, progress(s.percent)) }
                    } else {
                        if (s is UpdateManager.State.Available) ready()
                        ServiceCompat.stopForeground(this@UpdateDownloadService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun serviceType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0

    private fun channel() {
        runCatching {
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, applicationContext.getString(R.string.mitsflix_update_channel), NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun progress(percent: Int): android.app.Notification {
        channel()
        val localized = applicationContext
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.owntv_notification)
            .setContentTitle(localized.getString(R.string.mitsflix_update_downloading_title))
            .setContentText(localized.getString(R.string.update_downloading, percent))
            .setProgress(100, percent, percent <= 0)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
            .build()
    }

    /** The download is done and the installer was asked to open: in case it couldn't show, say where to finish. */
    private fun ready() {
        channel()
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.owntv_notification)
            .setContentTitle(applicationContext.getString(R.string.mitsflix_update_downloading_title))
            .setContentText(applicationContext.getString(R.string.mitsflix_update_ready))
            .setAutoCancel(true)
            .setTimeoutAfter(READY_TIMEOUT_MS)
            .setContentIntent(openApp())
            .build()
        runCatching { getSystemService(NotificationManager::class.java)?.notify(READY_ID, n) }
    }

    companion object {
        private const val CHANNEL_ID = "mitsflix_app_update"
        private const val NOTIFICATION_ID = 4220
        private const val READY_ID = 4221
        private const val READY_TIMEOUT_MS = 30L * 60_000

        /** Starts the service for the download [UpdateManager.downloadAndInstall] has just begun. */
        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, UpdateDownloadService::class.java)) }
        }
    }
}
