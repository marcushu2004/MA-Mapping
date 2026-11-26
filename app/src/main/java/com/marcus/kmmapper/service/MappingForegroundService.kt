package com.marcus.kmmapper.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.widget.Toast
import com.marcus.kmmapper.R
import com.marcus.kmmapper.core.MapperCore
import com.marcus.kmmapper.ui.MainActivity

/**
 * Keeps the mapping session alive and visible while the target game is in the foreground.
 */
class MappingForegroundService : Service() {

    /** Target app of the running session, used by the overlay editor action. */
    private var packageName: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        // A session that dies after reporting "running" must not survive as a silent zombie:
        // tear everything down and tell the player why.
        MapperCore.onFatal = { reason ->
            Toast.makeText(applicationContext, reason, Toast.LENGTH_LONG).show()
            MapperCore.stop(this)
            OverlayService.hide(this)
            EditorOverlayService.hide(this)
            stopSelf()
        }
    }

    override fun onDestroy() {
        if (MapperCore.onFatal != null) MapperCore.onFatal = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: getString(R.string.mapping_running)
        packageName = intent?.getStringExtra(EXTRA_PACKAGE).orEmpty()
        startForeground(NOTIFICATION_ID, buildNotification(title))
        return START_STICKY
    }

    private fun buildNotification(title: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        // Reachable while the game is in front: opens the overlay editor on the live screen.
        val edit = PendingIntent.getService(
            this, 1,
            Intent(this, EditorOverlayService::class.java)
                .putExtra(EditorOverlayService.EXTRA_PACKAGE, packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle(title)
            .setContentText(getString(R.string.mapping_running))
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(0, "悬浮编辑", edit)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.app_name),
                    NotificationManager.IMPORTANCE_LOW
                )
                ch.setShowBadge(false)
                nm.createNotificationChannel(ch)
            }
        }
    }

    companion object {
        private const val CHANNEL_ID = "kmm_mapping"
        private const val NOTIFICATION_ID = 0x4B4D
        const val EXTRA_TITLE = "title"
        const val EXTRA_PACKAGE = "package"

        fun start(ctx: Context, title: String, packageName: String = "") {
            val i = Intent(ctx, MappingForegroundService::class.java)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_PACKAGE, packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, MappingForegroundService::class.java))
        }
    }
}
