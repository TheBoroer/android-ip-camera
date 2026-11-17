package com.github.digitallyrefined.androidipcamera

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import com.github.digitallyrefined.androidipcamera.activities.MainActivity

/**
 * Brings streaming back after the device boots, when the "start_on_boot" preference is enabled.
 * Useful for unattended installations where the device is expected to come back online by itself
 * after a power cut or a reboot.
 *
 * Android only lets the camera work once the app has been in the foreground:
 *  - Android 11+ refuses the camera to a camera service started from the background (BOOT_COMPLETED)
 *    until the app has been shown.
 *  - Android 14+ goes further and rejects starting such a service from the background at all, which
 *    would crash the process in a loop.
 * So the receiver opens the app (see [openApp]) when Android allows it, which needs "Display over
 * other apps", and otherwise posts a notification that opens the app when tapped. Below Android 14
 * the service is also started directly, so the web server is reachable before anyone opens the app.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != "android.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }

        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.getBoolean("start_on_boot", false)) return

        // The service is a camera foreground service; without the permission it cannot start.
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "start_on_boot is enabled but the camera permission is not granted")
            return
        }

        // Android 14 (API 34) rejects startForeground() with the camera/microphone types from the
        // background, so there the app has to be opened first; it starts the service itself.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !startService(context)) {
            if (!openApp(context)) postStartNotification(context)
            return
        }

        // Opening the app is what gives the camera to the service. If Android won't let us, ask
        // the user to tap a notification instead (Android 11+ withholds the camera until then).
        if (!openApp(context) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            postStartNotification(context)
        }
    }

    /** Starts the streaming service and its servers without an activity. False if Android refused. */
    private fun startService(context: Context): Boolean {
        // The activity is what normally calls startStreamingServer() once it binds, and it may not
        // be allowed to open, so ask the service to start the server itself.
        val serviceIntent = Intent(context, StreamingService::class.java).apply {
            action = StreamingService.ACTION_START_SERVER
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
            true
        } catch (e: Exception) {
            // Some OEM builds reject a background foreground-service start even on older versions.
            Log.e(TAG, "Failed to start streaming service on boot", e)
            false
        }
    }

    /**
     * Brings MainActivity to the front, which starts the service and gives it the camera. Android
     * only lets an app open an activity from the background when it holds "Display over other
     * apps", so without it this does nothing. Returns whether the app was opened.
     */
    private fun openApp(context: Context): Boolean {
        if (!canOpenFromBackground(context)) {
            Log.w(TAG, "Not opening the app on boot: 'Display over other apps' is not granted")
            return false
        }
        val launch = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        return try {
            context.startActivity(launch)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open the app on boot", e)
            false
        }
    }

    /** "Tap to start streaming" notification, for when the app can't be opened automatically. */
    private fun postStartNotification(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "start_on_boot is enabled but notifications are not granted")
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Start on boot",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Shown after a restart so streaming can be started"
            }
            context.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }

        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Android IP Camera")
            .setContentText("Tap to start streaming")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "Android requires the app to be opened before the camera and microphone can start. Tap to start streaming."
                )
            )
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.e(TAG, "Could not post the start-on-boot notification", e)
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
        private const val CHANNEL_ID = "start_on_boot_channel"
        private const val NOTIFICATION_ID = 2

        /** True when Android lets this app open its activity from the background. */
        fun canOpenFromBackground(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Settings.canDrawOverlays(context)

        /** Removes the "tap to start" prompt once the app is running. */
        fun cancelStartNotification(context: Context) {
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        }
    }
}
