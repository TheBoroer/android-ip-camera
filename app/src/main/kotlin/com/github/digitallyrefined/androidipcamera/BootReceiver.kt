package com.github.digitallyrefined.androidipcamera

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import com.github.digitallyrefined.androidipcamera.activities.MainActivity

/**
 * Starts the streaming service after the device boots, when the "start_on_boot" preference is
 * enabled. Useful for unattended installations where the device is expected to come back online by
 * itself after a power cut or a reboot.
 *
 * StreamingService owns the camera and the HTTP server. The app is also opened (see [openApp])
 * because Android withholds the camera from a service started at boot until the app is shown.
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

        // The activity is what normally calls startStreamingServer() once it binds, and it may not
        // be allowed to open (see openApp), so ask the service to start the server itself.
        val serviceIntent = Intent(context, StreamingService::class.java).apply {
            action = StreamingService.ACTION_START_SERVER
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start streaming service on boot", e)
        }

        openApp(context)
    }

    /**
     * Brings MainActivity to the front. Since Android 11 a camera foreground service started from
     * the background (as it is here) is refused the camera until the app has been in the
     * foreground once; showing the activity is what gives the camera back. Android only lets an
     * app open an activity from the background when it holds "Display over other apps", so
     * without it this is skipped and the camera waits until someone opens the app.
     */
    private fun openApp(context: Context) {
        if (!canOpenFromBackground(context)) {
            Log.w(TAG, "Not opening the app on boot: 'Display over other apps' is not granted")
            return
        }
        val launch = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        try {
            context.startActivity(launch)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open the app on boot", e)
        }
    }

    companion object {
        private const val TAG = "BootReceiver"

        /** True when Android lets this app open its activity from the background. */
        fun canOpenFromBackground(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Settings.canDrawOverlays(context)
    }
}
