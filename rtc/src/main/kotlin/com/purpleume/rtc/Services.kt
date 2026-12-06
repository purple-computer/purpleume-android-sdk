package com.purpleume.rtc

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import com.purpleume.rtc.android.hasPermission
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

private const val SCREEN_CHANNEL = "purpleume_screen_share"
private const val SCREEN_NOTIFICATION_ID = 0x70550001
private const val ROOM_NOTIFICATION_ID = 0x70550002

/** `false` when the service is not in the merged manifest (an app may remove it). */
private fun startService(context: Context, intent: Intent): Boolean =
    (if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)) != null

/** Screen sharing entry points that need an Activity. */
object ScreenShare {
    /**
     * The system consent dialog for screen capture. Launch it with
     * `registerForActivityResult(StartActivityForResult())` (or `startActivityForResult`) and
     * pass the result's `data` Intent to [LocalParticipant.publishScreen] when the result code
     * is `RESULT_OK`. The consent is single-use: ask again for every share.
     */
    fun createPermissionIntent(context: Context): Intent =
        (context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).createScreenCaptureIntent()
}

/**
 * Foreground service of type `mediaProjection` that Android requires while the screen is
 * captured. Declared in the SDK's manifest; started by [LocalParticipant.publishScreen] and
 * stopped when the screen track is unpublished. Applications never start it themselves.
 */
class ScreenCaptureService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val waiter = started
        try {
            val notification = pendingNotification ?: defaultNotification()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(SCREEN_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(SCREEN_NOTIFICATION_ID, notification)
            }
            waiter?.complete(Unit)
        } catch (e: Exception) {
            // Typically ForegroundServiceStartNotAllowedException (started from the background)
            // or SecurityException (no consent yet on Android 14+).
            waiter?.completeExceptionally(e)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun defaultNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(SCREEN_CHANNEL, "Screen sharing", NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, SCREEN_CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle(applicationInfo.loadLabel(packageManager))
            .setContentText("Sharing your screen")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        started = null
        super.onDestroy()
    }

    internal companion object {
        @Volatile
        private var started: CompletableDeferred<Unit>? = null

        @Volatile
        private var pendingNotification: Notification? = null

        /** Start the service and wait until it is in the foreground. */
        suspend fun start(context: Context, notification: Notification?) {
            val waiter = CompletableDeferred<Unit>()
            started = waiter
            pendingNotification = notification
            if (!startService(context, Intent(context, ScreenCaptureService::class.java))) {
                started = null
                pendingNotification = null
                throw err(PurpleumeErrorCode.DEVICE_PERMISSION_DENIED, "ScreenCaptureService is not declared: it was removed from the app's manifest")
            }
            withTimeoutOrNull(5_000) { waiter.await() }
                ?: throw err(PurpleumeErrorCode.TIMEOUT, "the screen-share foreground service did not start")
        }

        fun stop(context: Context) {
            pendingNotification = null
            runCatching { context.stopService(Intent(context, ScreenCaptureService::class.java)) }
        }
    }
}

/**
 * Optional foreground service that keeps a call alive while your app is in the background.
 *
 * Opt in by declaring it in **your** manifest (the SDK does not, so apps that do not need
 * background calls carry no extra foreground-service declarations):
 *
 * ```xml
 * <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
 * <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE" />
 * <uses-permission android:name="android.permission.FOREGROUND_SERVICE_CAMERA" />
 * <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK" />
 * <service android:name="com.purpleume.rtc.RoomForegroundService"
 *     android:exported="false"
 *     android:foregroundServiceType="microphone|camera|mediaPlayback" />
 * ```
 *
 * Call [start] while your activity is visible (Android 14+ refuses to start `microphone` /
 * `camera` services from the background) and [stop] when the call ends. While it runs, the SDK
 * keeps capturing the camera in the background; without it, camera capture is paused whenever
 * no activity is visible and resumed when one returns.
 */
class RoomForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = pendingNotification
        if (notification == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                // Only the types whose runtime permission is granted may be requested.
                var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                if (hasPermission(this, Manifest.permission.RECORD_AUDIO)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (hasPermission(this, Manifest.permission.CAMERA)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                startForeground(pendingId, notification, types)
            } else {
                startForeground(pendingId, notification)
            }
            running = true
        } catch (e: Exception) {
            android.util.Log.w("purpleume", "RoomForegroundService could not enter the foreground: ${e.javaClass.simpleName}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var pendingNotification: Notification? = null

        @Volatile
        private var pendingId = ROOM_NOTIFICATION_ID

        @Volatile
        private var running = false

        /** True while the service is in the foreground. */
        val isRunning: Boolean get() = running

        /**
         * Start the service with your ongoing-call [notification] (create its channel yourself).
         * Must be called while the app is in the foreground.
         */
        fun start(context: Context, notification: Notification, notificationId: Int = ROOM_NOTIFICATION_ID) {
            pendingNotification = notification
            pendingId = notificationId
            startService(context.applicationContext, Intent(context.applicationContext, RoomForegroundService::class.java))
        }

        /** Stop the service. */
        fun stop(context: Context) {
            pendingNotification = null
            context.applicationContext.stopService(Intent(context.applicationContext, RoomForegroundService::class.java))
        }
    }
}
