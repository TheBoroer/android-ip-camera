package com.github.digitallyrefined.androidipcamera.activities

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import com.github.digitallyrefined.androidipcamera.R
import com.github.digitallyrefined.androidipcamera.StreamingService
import com.github.digitallyrefined.androidipcamera.databinding.ActivityMainBinding
import com.github.digitallyrefined.androidipcamera.helpers.ListenInterface
import com.github.digitallyrefined.androidipcamera.helpers.MotionMonitor
import com.github.digitallyrefined.androidipcamera.helpers.RelayAssociation
import com.github.digitallyrefined.androidipcamera.helpers.RtspServer
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {
    private lateinit var viewBinding: ActivityMainBinding
    private var streamingService: StreamingService? = null
    private var isBound = false
    private var hasRequestedPermissions = false
    private var userHiddenPreview = false
    // Between onResume and onPause. Lifecycle state isn't RESUMED yet inside onResume itself.
    private var inForeground = false
    private lateinit var noClientMessage: TextView
    private lateinit var backGestureCallback: OnBackPressedCallback
    // pipeView's surface size while it exists (null once destroyed).
    private var pipeSurfaceSize: Pair<Int, Int>? = null
    // Wake-on-motion: the live picture shows until this time after a tap on the black screen.
    private var peekUntil = 0L
    private val peekEndRunnable = Runnable { applyMotionWake() }

    // Held in a field: SharedPreferences only keeps a weak reference to listeners.
    private val wakePreferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == MotionMonitor.PREF_WAKE_SCREEN || key == MotionMonitor.PREF_ENABLED) {
            runOnUiThread { applyMotionWake() }
        }
    }

    private val pipeSurfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {}
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            pipeSurfaceSize = width to height
            syncScreenOutput()
        }
        override fun surfaceDestroyed(holder: SurfaceHolder) {
            pipeSurfaceSize = null
            // Blocks until the GL pipe has let go of the surface, which must happen before
            // this callback returns.
            if (isBound) streamingService?.setScreenOutput(null)
        }
    }
    /** Pairing details from an androidipcamera://associate intent, waiting for the service. */
    private var pendingAssociation: RelayAssociation.PairingIntent? = null
    private var associationInFlight = false

    // The relay URL shown under the local URLs depends on whether this camera
    // is still associated. The relay client clears the association from a
    // background thread when the relay rejects the device, so refresh the
    // preview when that flag changes.
    private val relayPreferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "relay_connected") {
                runOnUiThread { updateIpAddressText() }
            }
        }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, service: IBinder) {
            val binder = service as StreamingService.LocalBinder
            streamingService = binder.getService()
            isBound = true

            // Connect UI listeners
            streamingService?.onClientConnected = {
                runOnUiThread { updatePreview() }
            }
            streamingService?.onClientDisconnected = {
                runOnUiThread { updatePreview() }
            }
            streamingService?.onScreenModeChanged = {
                runOnUiThread { updatePreview() }
            }
            streamingService?.onMotionChanged = {
                runOnUiThread { applyMotionWake() }
            }
            applyMotionWake()
            streamingService?.onLog = { message ->
                Log.i(TAG, "Service: $message")
            }

            // The service may have been restarted in the background (where Android does not
            // allow camera/microphone foreground service types). The activity is now in the
            // foreground, so retry the types before starting the server and camera.
            streamingService?.ensureForegroundTypes()

            // Initialize Server
            streamingService?.startStreamingServer()

            updatePreview()

            // An association intent may have arrived before the service was bound.
            processPendingAssociation()
        }

        override fun onServiceDisconnected(arg0: ComponentName) {
            isBound = false
            streamingService = null
        }
    }

    private val cameraRestartReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.github.digitallyrefined.androidipcamera.RESTART_CAMERA") {
                if (allPermissionsGranted() && isBound) {
                    // Trigger camera restart in service by re-setting preview or calling explicit method
                    // For now, re-setting preview triggers restart in service if camera was running
                    updatePreview()
                }
            }
        }
    }

    private val closeAppReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.github.digitallyrefined.androidipcamera.CLOSE_APP") {
                finishAndRemoveTask()
            }
        }
    }

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Initialize view binding first
        viewBinding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(viewBinding.root)
        noClientMessage = findViewById(R.id.noClientMessage)
        viewBinding.pipeView.holder.addCallback(pipeSurfaceCallback)

        captureAssociationIntent(intent)

        backGestureCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                hideShowPreview()
            }
        }
        onBackPressedDispatcher.addCallback(this, backGestureCallback)

        supportActionBar?.hide()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            val controller = window.insetsController
            controller?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    )
        }

        if (!allPermissionsGranted() && !hasRequestedPermissions) {
            hasRequestedPermissions = true
            val toRequest = (REQUIRED_PERMISSIONS + OPTIONAL_PERMISSIONS).distinct().toTypedArray()
            ActivityCompat.requestPermissions(this, toRequest, REQUEST_CODE_PERMISSIONS)
        } else if (allPermissionsGranted()) {
            startService()
        } else {
            finish()
        }

        ContextCompat.registerReceiver(this, cameraRestartReceiver, IntentFilter("com.github.digitallyrefined.androidipcamera.RESTART_CAMERA"), ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(this, closeAppReceiver, IntentFilter("com.github.digitallyrefined.androidipcamera.CLOSE_APP"), ContextCompat.RECEIVER_NOT_EXPORTED)

        updatePreview()
        updateIpAddressText()

        findViewById<ImageButton>(R.id.settingsButton).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        findViewById<ImageButton>(R.id.hidePreviewButton).setOnClickListener {
            hideShowPreview()
        }

        findViewById<ImageButton>(R.id.exitButton).setOnClickListener {
            exitApp()
        }

        viewBinding.motionBlackout.setOnClickListener {
            peekUntil = SystemClock.elapsedRealtime() + PEEK_MS
            viewBinding.root.removeCallbacks(peekEndRunnable)
            viewBinding.root.postDelayed(peekEndRunnable, PEEK_MS)
            applyMotionWake()
        }
        // Registered for the activity's whole life so the lock-screen flags follow the setting.
        PreferenceManager.getDefaultSharedPreferences(this)
            .registerOnSharedPreferenceChangeListener(wakePreferenceListener)
        applyMotionWake()
    }

    private fun startService() {
        val intent = Intent(this, StreamingService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        inForeground = true
        if (isBound) updatePreview()
        applyMotionWake()
        // Refresh the IP address text in case the port was changed in settings
        updateIpAddressText()
        PreferenceManager.getDefaultSharedPreferences(this)
            .registerOnSharedPreferenceChangeListener(relayPreferenceListener)
        checkNotificationChannelEnabled()
    }

    private fun updateIpAddressText() {
        val ipAddressText = findViewById<TextView>(R.id.ipAddressText)
        val ipAddress = getLocalIpAddress()
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val tlsEnabled = prefs.getBoolean("tls_enabled", true)
        val protocol = if (tlsEnabled) "https" else "http"
        val rtspProtocol = if (tlsEnabled) "rtsps" else "rtsp"
        val port = prefs.getString("server_port", "4444")?.toIntOrNull() ?: 4444
        val rtspPort = prefs.getString(RtspServer.PREF_PORT, null)?.toIntOrNull() ?: RtspServer.DEFAULT_PORT
        val rtspEnabled = prefs.getBoolean(RtspServer.PREF_ENABLED, false)
        val onvifPort = prefs.getString("onvif_port", null)?.toIntOrNull() ?: 8000
        val rtspUrls = if (rtspEnabled) {
            "\n$rtspProtocol://$ipAddress:$rtspPort${RtspServer.PATH} (& ${RtspServer.SUB_PATH})" +
                "\nONVIF $protocol://$ipAddress:$onvifPort"
        } else {
            ""
        }
        val relayUrl = RelayAssociation.load(this)?.serverUrl
        val tapToSetupRelayPressed = prefs.getBoolean(PREF_TAP_TO_SETUP_RELAY_PRESSED, false)
        val showRelaySetupHint = relayUrl == null && !tapToSetupRelayPressed
        if (showRelaySetupHint) {
            ipAddressText.isClickable = true
            ipAddressText.setOnClickListener {
                prefs.edit().putBoolean(PREF_TAP_TO_SETUP_RELAY_PRESSED, true).apply()
                updateIpAddressText()
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(RelayAssociation.FALLBACK_SERVER_URL)))
            }
        } else {
            ipAddressText.setOnClickListener(null)
            ipAddressText.isClickable = false
        }
        val baseText = "$protocol://$ipAddress:$port$rtspUrls"
        val displayedRelayUrl = relayUrl ?: if (showRelaySetupHint) "Tap to setup optional cloud relay" else null
        ipAddressText.text = if (displayedRelayUrl == null) baseText else "$baseText\n$displayedRelayUrl"
    }

    private fun checkNotificationChannelEnabled() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            val channel = manager.getNotificationChannel("streaming_service_channel")
            if (channel != null && channel.importance == android.app.NotificationManager.IMPORTANCE_NONE) {
                Toast.makeText(this, "Notification permissions are required for the camera server to function", Toast.LENGTH_LONG).show()
                exitApp()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        inForeground = false
        PreferenceManager.getDefaultSharedPreferences(this)
            .unregisterOnSharedPreferenceChangeListener(relayPreferenceListener)
        if (isBound) {
            streamingService?.setPreviewSurface(null)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureAssociationIntent(intent)
    }

    private fun captureAssociationIntent(intent: Intent?) {
        if (intent == null) return
        // Some QR scanners (e.g. LineageOS) cannot open custom-scheme links and
        // only offer to share the scanned text, so accept the link via
        // ACTION_SEND as well as the normal VIEW deep link.
        val sharedText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
        val pairing = RelayAssociation.parseIntent(intent.data)
            ?: RelayAssociation.parseSharedText(sharedText)
            ?: return
        // Consume the deep link/shared text so a configuration change does not
        // replay the one-time pairing code.
        intent.data = null
        intent.removeExtra(Intent.EXTRA_TEXT)
        intent.clipData = null
        pendingAssociation = pairing
        Log.i(TAG, "Association intent for ${pairing.serverUrl}")
        processPendingAssociation()
    }

    /** Runs once the service is bound. */
    private fun processPendingAssociation() {
        val pairing = pendingAssociation ?: return
        val service = streamingService
        if (!isBound || service == null || associationInFlight) return
        pendingAssociation = null
        associationInFlight = true
        Toast.makeText(this, "Connecting to relay…", Toast.LENGTH_SHORT).show()
        service.associateRelay(pairing.serverUrl, pairing.code) { success, message ->
            associationInFlight = false
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            if (success) {
                // The relay connection starts outbound; the local preview can go back to idle.
                updateIpAddressText()
            }
            // An intent that arrived while this association was running.
            processPendingAssociation()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        viewBinding.root.removeCallbacks(peekEndRunnable)
        PreferenceManager.getDefaultSharedPreferences(this)
            .unregisterOnSharedPreferenceChangeListener(wakePreferenceListener)
        if (isBound) {
            // The service outlives this activity; don't leave it holding our screen surface.
            streamingService?.onMotionChanged = null
            streamingService?.setScreenOutput(null)
            unbindService(connection)
            isBound = false
        }
        unregisterReceiver(cameraRestartReceiver)
        unregisterReceiver(closeAppReceiver)
    }

    public fun exitApp() {
        val stopIntent = Intent(this, StreamingService::class.java).apply {
            action = StreamingService.ACTION_STOP_SERVICE
        }
        startService(stopIntent)

        try {
            unbindService(connection)
        } catch (e: IllegalArgumentException) {
            // Ignore if not bound
        }
        isBound = false
        streamingService = null
        val intent = Intent(this, StreamingService::class.java)
        stopService(intent)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_PERMISSIONS) {
            if (allPermissionsGranted()) {
                if (!hasAudioPermission()) {
                    Toast.makeText(this, "Microphone permission denied audio streaming disabled", Toast.LENGTH_LONG).show()
                }
                startService()
            } else {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("Permissions Required")
                    .setMessage("Camera and notification permissions are required for the camera server to function. Please enable them in App Settings.")
                    .setPositiveButton("Settings") { _, _ ->
                        val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = android.net.Uri.fromParts("package", packageName, null)
                        }
                        startActivity(intent)
                    }
                    .setOnCancelListener {
                        exitApp()
                    }
                    .show()
            }
        }

        checkNotificationChannelEnabled()
    }

    private fun getLocalIpAddress(): String {
        ListenInterface.specificIpv4(this)?.let { return it }
        try {
            NetworkInterface.getNetworkInterfaces().toList().forEach { networkInterface ->
                networkInterface.inetAddresses.toList().forEach { address ->
                    if (!address.isLoopbackAddress && address is Inet4Address) {
                        return address.hostAddress ?: "unknown"
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return "unknown"
    }

    private fun hideShowPreview() {
        val viewFinder = viewBinding.viewFinder
        val rootView = viewBinding.root
        val ipAddressText = findViewById<TextView>(R.id.ipAddressText)
        val settingsButton = findViewById<ImageButton>(R.id.settingsButton)
        val hidePreviewButton = findViewById<ImageButton>(R.id.hidePreviewButton)
        val exitButton = findViewById<ImageButton>(R.id.exitButton)

        if (!userHiddenPreview) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

            viewFinder.visibility = View.INVISIBLE
            viewBinding.pipeView.visibility = View.GONE   // destroys its surface, detaching the pipe
            ipAddressText.visibility = View.GONE
            settingsButton.visibility = View.GONE
            noClientMessage.visibility = View.GONE
            hidePreviewButton.visibility = View.GONE
            exitButton.visibility = View.GONE
            rootView.setBackgroundColor(android.graphics.Color.BLACK)
            userHiddenPreview = true
            backGestureCallback.isEnabled = true

            if (isBound) {
                streamingService?.setPreviewSurface(null)
            }

            runOnUiThread {
                Toast.makeText(this, "Black screen, swipe back to exit", Toast.LENGTH_SHORT).show()
            }
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

            ipAddressText.visibility = View.VISIBLE
            settingsButton.visibility = View.VISIBLE
            hidePreviewButton.visibility = View.VISIBLE
            exitButton.visibility = View.VISIBLE

            userHiddenPreview = false
            backGestureCallback.isEnabled = false
            updatePreview()
        }
    }

    /**
     * Keep the live preview on screen, including while viewers are streaming. On lenses that can
     * run the H.264 encoder the camera's encoder output is always bound, so CameraX can't also run
     * its own preview (see StreamingService.screenPreviewSuppressed): pipeView shows and the
     * service draws the encoder's frames onto it. Other lenses use CameraX's preview (viewFinder).
     * The viewFinder provider is passed either way: it tells the service the screen wants the
     * camera, and the service only binds it when there's no pipe. The user's black-screen mode is
     * left alone, and the provider is only attached while the activity is in the foreground
     * (onPause detaches it; pipeView detaches itself when its surface is destroyed).
     *
     * A lens without the pipe whose camera is busy (viewers, motion detection, a recording) won't
     * be restarted just to add CameraX's preview (see StreamingService.screenPreviewPaused), so
     * the screen shows a message until the camera restarts for another reason.
     */
    private fun updatePreview() {
        if (userHiddenPreview) return
        val suppressed = streamingService?.screenPreviewSuppressed() == true
        if (isBound && inForeground) {
            streamingService?.setPreviewSurface(viewBinding.viewFinder.surfaceProvider)
        }
        val paused = !suppressed && streamingService?.screenPreviewPaused() == true
        noClientMessage.text = getString(R.string.preview_paused_camera_in_use)
        noClientMessage.visibility = if (paused) View.VISIBLE else View.GONE
        viewBinding.root.setBackgroundColor(
            if (suppressed || paused) android.graphics.Color.BLACK else android.graphics.Color.TRANSPARENT)
        viewBinding.viewFinder.visibility = if (suppressed || paused) View.INVISIBLE else View.VISIBLE
        viewBinding.pipeView.visibility = if (suppressed) View.VISIBLE else View.GONE
        syncScreenOutput()
    }

    /**
     * Wake-on-motion (peephole) mode. Between motion events a black cover hides the picture and
     * the window drops to its lowest brightness, so the screen looks off until the phone's own
     * timeout really switches it off. The picture shows while there is motion and for [PEEK_MS]
     * after a tap. The service turns the screen on when motion starts; showing over the lock
     * screen lets the picture appear without unlocking. Only active while motion detection is on,
     * otherwise the screen would just stay black.
     */
    private fun applyMotionWake() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val enabled = prefs.getBoolean(MotionMonitor.PREF_WAKE_SCREEN, false) &&
            prefs.getBoolean(MotionMonitor.PREF_ENABLED, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(enabled)
            setTurnScreenOn(enabled)
        } else {
            @Suppress("DEPRECATION")
            val flags = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            if (enabled) window.addFlags(flags) else window.clearFlags(flags)
        }
        val motion = streamingService?.isMotionActive() == true
        val peeking = SystemClock.elapsedRealtime() < peekUntil
        val dark = enabled && !motion && !peeking
        viewBinding.motionBlackout.visibility = if (dark) View.VISIBLE else View.GONE
        val brightness = if (dark) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
            else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (window.attributes.screenBrightness != brightness) {
            window.attributes = window.attributes.apply { screenBrightness = brightness }
        }
    }

    /** Hands pipeView's surface to the service while it's showing; otherwise detaches it. */
    private fun syncScreenOutput() {
        if (!isBound) return
        val size = pipeSurfaceSize
        val holder = viewBinding.pipeView.holder
        if (viewBinding.pipeView.visibility == View.VISIBLE && size != null && holder.surface.isValid) {
            streamingService?.setScreenOutput(holder.surface, size.first, size.second, displayRotationDegrees())
        } else {
            streamingService?.setScreenOutput(null)
        }
    }

    private fun displayRotationDegrees(): Int {
        val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
        return when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun allPermissionsGranted() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(baseContext, it) == PackageManager.PERMISSION_GRANTED
    }
    private fun hasAudioPermission() =
        ContextCompat.checkSelfPermission(baseContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "MainActivity"
        private const val REQUEST_CODE_PERMISSIONS = 10
        private const val PREF_TAP_TO_SETUP_RELAY_PRESSED = "tap_to_setup_relay_pressed"
        /** How long a tap on the black wake-on-motion screen shows the camera. */
        private const val PEEK_MS = 30_000L
        private val REQUIRED_PERMISSIONS = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.POST_NOTIFICATIONS
            )
            // WRITE_EXTERNAL_STORAGE is required on API 24-28 for the legacy
            // local MP4 recording path (scoped storage / MediaStore used on 29+).
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.READ_EXTERNAL_STORAGE
            )
            else -> arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
        }
        private val OPTIONAL_PERMISSIONS = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.NEARBY_WIFI_DEVICES
            )
        } else {
            arrayOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }
    }
}
