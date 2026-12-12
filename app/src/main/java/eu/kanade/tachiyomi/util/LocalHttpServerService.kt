package eu.kanade.tachiyomi.util

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.torrentServer.service.TorrentServerService.Companion.applicationContext
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.i18n.ank.AMR
import uy.kohesive.injekt.injectLazy
import java.io.IOException

class LocalHttpServerService : Service() {

    companion object {
        const val CHANNEL_ID = "LocalHttpServerChannel"
        const val NOTIFICATION_ID = 1
        const val ACTION_START = "eu.kanade.tachiyomi.ACTION_START_SERVER"
        const val ACTION_STOP = "eu.kanade.tachiyomi.ACTION_STOP_SERVER"
        fun stop() {
            try {
                val intent =
                    Intent(applicationContext, LocalHttpServerService::class.java).apply {
                        action = ACTION_STOP
                    }
                applicationContext.startService(intent)
            } catch (e: Exception) {
                println(e.stackTrace)
            }
        }
    }
    private val prefserver: LocalHttpServerHolder by injectLazy()
    private var port = prefserver.port().get()
    var server: LocalHttpServer? = null

    override fun onCreate() {
        super.onCreate()

        server = LocalHttpServer(port, contentResolver)
        try {
            server?.start()
            logcat(LogPriority.DEBUG) { "Local HTTP server started at $port" }
        } catch (e: IOException) {
            logcat(LogPriority.ERROR) { "Error to start local HTTP server" }
            stopSelf()
            return
        }

        createNotificationChannel()

        val stopIntent = Intent(this, LocalHttpServerService::class.java).apply {
            action = ACTION_STOP
        }
        val pendingStopIntent = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentText(stringResource(AMR.strings.server_local_notification_casting))
            .setSmallIcon(R.drawable.cast_ic_notification_0)
            .addAction(
                R.drawable.quantum_ic_stop_white_24,
                "Stop",
                pendingStopIntent,
            )
            .setOngoing(true)
            .build()

        startForeground(NOTIFICATION_ID, notification)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
        }
        return START_STICKY
    }

    /**
     * Android 15 limits how long a `dataSync` foreground service may run and, once the limit is
     * reached, expects the app to stop it. The desktop mirror needs the server for far longer than
     * that, and the capture keeps its own foreground service running, so the server drops its
     * notification and keeps serving instead of letting the system kill the whole app.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        logcat(LogPriority.WARN) { "Local HTTP server reached the foreground service time limit" }
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
    }

    override fun onDestroy() {
        server?.stop()
        logcat(LogPriority.DEBUG) { "Stopping local HTTP server" }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Creates the notification channel (required for Android Oreo or higher).
     */
    private fun createNotificationChannel() {
        val name = stringResource(MR.strings.app_name)
        val descriptionText = stringResource(AMR.strings.server_local_notification_channel_description)
        val importance = NotificationManager.IMPORTANCE_LOW
        val channel = NotificationChannel(CHANNEL_ID, name, importance).apply {
            description = descriptionText
        }
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.createNotificationChannel(channel)
    }
}
