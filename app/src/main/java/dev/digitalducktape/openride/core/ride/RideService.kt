// Added 2026-11-30 in the edonahue/OpenRide fork (branch hybrid/background-ride). Licensed under the Apache License 2.0,
// like the rest of OpenRide. See FORK.md.
package dev.digitalducktape.openride.core.ride

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import dev.digitalducktape.openride.MainActivity
import dev.digitalducktape.openride.OpenRideApplication
import dev.digitalducktape.openride.R
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Foreground service that exists only while a ride is Active or Paused. The ride itself runs in
 * [RideSessionManager] on the application's scope; this service holds a [RideWakeLock] so it keeps recording
 * with the screen off. Being a foreground service lifts the
 * process out of the cached tier, so Android doesn't kill it (and the unsaved ride) for memory while the
 * rider has Plex, a game or a class in front. Its notification ("Ride in progress") returns to the app.
 *
 * Started and stopped by [dev.digitalducktape.openride.OpenRideApplication] from the session state.
 */
class RideService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        holdCpuForRide()
        // If Android ever restarts the process, launch recovery handles the checkpoint; nothing to redeliver.
        return START_NOT_STICKY
    }

    private val scope = MainScope()
    private var watching = false
    private var wakeLock: RideWakeLock? = null

    /** Keeps the CPU awake while the ride needs it, so recording continues with the screen off. */
    private fun holdCpuForRide() {
        if (watching) return
        val manager = (application as? OpenRideApplication)?.appContainer?.rideSessionManager ?: return
        watching = true
        val lock = RideWakeLock(this).also { wakeLock = it }
        scope.launch {
            combine(manager.state, manager.autoPaused) { s, auto -> WakeHold.of(s, auto) }
                .distinctUntilChanged()
                .collect { lock.apply(it) }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.release()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Ride in progress", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while a ride is recording, so it keeps recording with other apps open"
                    setShowBadge(false)
                },
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Ride in progress")
            .setContentText("Tap to return to your ride")
            .setContentIntent(open)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_WORKOUT)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "ride"
        private const val NOTIFICATION_ID = 4101

        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, RideService::class.java)) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, RideService::class.java)) }
        }
    }
}
