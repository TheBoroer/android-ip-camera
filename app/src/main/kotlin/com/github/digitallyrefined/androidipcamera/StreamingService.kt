package com.github.digitallyrefined.androidipcamera

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.Camera
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.view.Surface
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.util.Size
import android.widget.Toast
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.github.digitallyrefined.androidipcamera.helpers.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** (success, httpStatusLine, jsonBody) */
private typealias RecordingResponse = Triple<Boolean, String, String>

/**
 * Two backends behind CaptureBackend, auto-picked by hardware level (override via api pref):
 *   CameraX (global default) — ImageAnalysis YUV -> encoder + ImageCapture full-res stills.
 *   Camera1 (LEGACY HALs)    — preview -> GL pipe -> surface encoder; true 1920×1080 + video snapshot.
 * Full-res still from the live camera is concurrent; the other camera is captured by switching and
 * back (single HAL → one camera open at a time). Resolution is user-selectable.
 */
@Suppress("DEPRECATION")
class StreamingService : LifecycleService() {

    private val binder = LocalBinder()
    var streamingServerHelper: StreamingServerHelper? = null
    /** Optional RTSP server (Settings > RTSP Stream) sharing the H.264 encoder with the HTTP server. */
    private var rtspServer: RtspServer? = null
    /** Optional ONVIF service (Settings > ONVIF) advertising the RTSP stream and motion events. */
    @Volatile private var onvifServer: OnvifServer? = null
    private var multicastLock: android.net.wifi.WifiManager.MulticastLock? = null
    /** Motion detection over the capture frames already delivered to the streaming pipeline. */
    private var motionMonitor: MotionMonitor? = null

    // Streaming encoders (initialized when server is created)
    private var h264StreamingEncoder: H264StreamingEncoder? = null
    private var mjpegStreamingEncoder: MjpegStreamingEncoder? = null
    /** Outbound relay connection to the public server, when this camera is associated. */
    @Volatile private var relayClient: RelayClient? = null
    private val encoders: List<StreamingEncoder>
        get() = listOfNotNull(h264StreamingEncoder, mjpegStreamingEncoder)

    /** Motion detection is on: the camera must keep delivering frames even with no viewer. */
    private fun motionEnabled(): Boolean = motionMonitor?.enabled == true

    @Volatile private var glPipe: CameraGlPipe? = null          // Camera1 H.264 GL pipe
    @Volatile private var cameraXGlPipe: CameraGlPipe? = null   // CameraX H.264 GL pipe
    @Volatile private var backend: CaptureBackend? = null   // CameraXCapture (default) or Camera1Capture (legacy)
    @Volatile private var captureRunning = false
    // What the running camera was configured for. A viewer joining or leaving, or the phone
    // preview coming and going, restarts the camera only when this no longer covers the demand
    // (see runningConfigServesDemand): a restart freezes every viewer for ~3 s.
    @Volatile private var runningNeedsFrames = false
    @Volatile private var runningWithEncoderSurface = false
    @Volatile private var runningPreviewProvider: Preview.SurfaceProvider? = null
    /**
     * Lens and size ([encoderSurfaceKey]) whose session could not bind the encoder surface next to
     * the other streams. It runs without one from then on; asking again would only fail again and
     * restart the camera every time a viewer joins.
     */
    @Volatile private var encoderSurfaceFailedKey: String? = null
    /** Last [screenPreviewSuppressed] and [screenPreviewPaused] values MainActivity was told about. */
    @Volatile private var notifiedScreenMode: Pair<Boolean, Boolean>? = null
    /**
     * True while the camera is open *only* to keep the torch lit. The camera is otherwise opened on
     * demand, so without this the torch would die the moment the last viewer left — and a blanket
     * "don't release while the torch is on" guard would leak a camera session that nothing closes.
     */
    @Volatile private var cameraHeldForTorch = false
    /** True while the torch is lit through [setDeviceTorch] (CameraManager.setTorchMode) rather
     *  than the streaming camera's own session. Tracked so it can be released on shutdown — unlike
     *  session-bound torch, a setTorchMode torch survives process death. */
    @Volatile private var deviceTorchOn = false
    @Volatile private var localRecorder: LocalRecorder? = null
    /** Serializes manual and motion-triggered recording start/stop transitions. */
    private val recordingLock = Any()
    /** Pending auto-stop for a motion-triggered recording (cancelled when motion resumes). */
    @Volatile private var motionStopJob: kotlinx.coroutines.Job? = null
    /** Ends a motion event kept across a camera restart if the camera never delivers frames again. */
    @Volatile private var motionExpireJob: kotlinx.coroutines.Job? = null
    /** Smaller encoder feeding the RTSP sub stream (/live/sub) while it has viewers. */
    @Volatile private var subEncoder: H264HardwareEncoder? = null

    /**
     * Keeps the CPU awake while a viewer is connected. Without it the device enters deep sleep
     * shortly after the screen turns off, the camera stops delivering frames, and WebRTC viewers
     * freeze until the phone is unlocked again.
     */
    private var streamingWakeLock: PowerManager.WakeLock? = null
    /** Keeps the screen lit during a motion event in wake-on-motion mode. Main thread only. */
    private var motionScreenWakeLock: PowerManager.WakeLock? = null

    @Volatile private var frontFacing = false             // false = back camera (read across threads)
    @Volatile private var selectedCameraId: String? = null

    /**
     * True once the foreground service was started with the camera/microphone types. Android 14+
     * refuses those types when the service is started from the background, so the regular
     * foreground notification may be running without camera/microphone access until an activity
     * brings the app back to the foreground.
     */
    @Volatile private var whileInUseForegroundAllowed = false
    /** True once any foreground notification was successfully posted (with or without types). */
    @Volatile private var foregroundNotificationStarted = false

    private var currentSurfaceProvider: Preview.SurfaceProvider? = null

    /** True while a /video/snapshot request is running; lets startCamera() know frames are needed
     *  so a frame-less CameraX backend falls back to Camera1 before the capture attempt. */
    @Volatile private var snapshotInProgress = false

    /** True while /record/start is bringing the H.264 encoder up with no viewers connected. Makes
     *  startCamera() deliver frames and initialize the encoder so recording works without streaming.
     *  Cleared once localRecorder takes over (or the start fails), so the no-viewer baseline returns. */
    @Volatile private var recordingNeeded = false

    /** Latest good full-res capture per camera ("front"/"back"), with the time it was taken. */
    private data class CachedSnapshot(val jpeg: ByteArray, val atMs: Long)
    private val snapCache = ConcurrentHashMap<String, CachedSnapshot>()
    private val snapLock = Any()
    private val cameraMutex = Mutex()
    private var pendingStartJob: kotlinx.coroutines.Job? = null
    private var torchVerifyJob: kotlinx.coroutines.Job? = null
    /** Queued retry of a camera Android refused; read from HTTP threads (snapshot). */
    @Volatile private var cameraAccessRetryJob: kotlinx.coroutines.Job? = null
    @Volatile private var cameraCloseStartTime: Long = 0L

    var onClientConnected: (() -> Unit)? = null
    var onClientDisconnected: (() -> Unit)? = null
    /** [screenPreviewSuppressed] changed without a viewer event (the encoder surface failed to bind). */
    var onScreenModeChanged: (() -> Unit)? = null
    /** A motion event started (true) or ended (false). Called on the frame analysis thread. */
    var onMotionChanged: ((Boolean) -> Unit)? = null
    var onLog: ((String) -> Unit)? = null

    /** Whether a motion event is in progress right now. */
    fun isMotionActive(): Boolean = motionMonitor?.detector?.active == true

    private val notificationChannelReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                intent?.action == NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED) {
                val channelId = intent.getStringExtra(NotificationManager.EXTRA_NOTIFICATION_CHANNEL_ID)
                if (channelId == CHANNEL_ID) {
                    val channel = getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL_ID)
                    if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) handleStopService()
                }
            }
        }
    }

    companion object {
        private const val TAG = "StreamingService"
        private const val RETENTION_PURGE_INTERVAL_MS = 60 * 60 * 1000L
        /** Safety cap on one wake-on-motion screen lock, in case a motion end is never reported. */
        private const val MOTION_WAKE_MAX_MS = 30 * 60 * 1000L
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "streaming_service_channel"
        private const val PREF_CAMERA_ID = "camera_id"
        private const val PREF_ONVIF_NAME = "onvif_name"
        private const val PREF_ONVIF_PORT = "onvif_port"
        /** "on"/"off". Already surfaced by /info.json, which until now reported a value nobody wrote. */
        private const val PREF_CAMERA_TORCH = "camera_torch"
        /** Hard cap for a single /video/snapshot pipeline run (switch + capture). */
        private const val SNAPSHOT_DEADLINE_MS = 12_000L
        /** A cached capture older than this is treated as stale and never served. */
        private const val SNAPSHOT_CACHE_MAX_AGE_MS = 5_000L
        /** "Match stream" only reuses a streamed frame that is at most this old. */
        private const val SNAPSHOT_STREAM_FRESH_MS = 3_000L
        /** How long a "match stream" snapshot waits for a usable live frame before taking a full still. */
        private const val SNAPSHOT_STREAM_WAIT_MS = 4_000L
        /** A session's first frames are skipped for this long while auto-exposure settles. */
        private const val SNAPSHOT_SETTLE_MS = 1_000L
        /** CameraX grace period for its first analysis frame; if none arrives the session never
         *  configured and the service falls back to the Camera1 backend. */
        private const val CAMERAX_FRAME_GRACE_MS = 8_000L
        /** How long to wait before reopening a camera Android refused (see scheduleCameraAccessRetry). */
        private const val CAMERA_ACCESS_RETRY_MS = 30_000L
        const val ACTION_STOP_SERVICE = "com.github.digitallyrefined.androidipcamera.STOP_SERVICE"
        const val ACTION_RESTART_NOTIFICATION = "com.github.digitallyrefined.androidipcamera.RESTART_NOTIFICATION"
        const val ACTION_RESTART_SERVER = "com.github.digitallyrefined.androidipcamera.RESTART_SERVER"
        const val ACTION_START_SERVER = "com.github.digitallyrefined.androidipcamera.START_SERVER"
        const val ACTION_DISCONNECT_RELAY = "com.github.digitallyrefined.androidipcamera.DISCONNECT_RELAY"

        /**
         * Turns a pan in viewer directions (+x right, +y down on the streamed picture) into the
         * sensor's own axes. The stream is the sensor frame turned clockwise by [rotation] (a
         * multiple of 90) and then flipped left-right if [mirror], so this undoes the flip first
         * and then turns back.
         */
        internal fun viewerPanToSensor(x: Float, y: Float, rotation: Int, mirror: Boolean): Pair<Float, Float> {
            val ux = if (mirror) -x else x
            return when (((rotation % 360) + 360) % 360) {
                90 -> y to -ux
                180 -> -ux to -y
                270 -> -y to ux
                else -> ux to y
            }
        }
    }

    inner class LocalBinder : Binder() { fun getService(): StreamingService = this@StreamingService }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        // Binding means an activity is coming to the foreground; retry the restricted FGS types
        // in case the service was restarted in the background.
        ensureForegroundTypes()
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundNotificationStarted) return START_NOT_STICKY
        when (intent?.action) {
            ACTION_STOP_SERVICE -> { handleStopService(); return START_NOT_STICKY }
            ACTION_RESTART_NOTIFICATION ->
                if (!startForegroundService()) { stopSelf(); return START_NOT_STICKY }
            ACTION_RESTART_SERVER -> if (ensureForegroundTypes()) restartServer()
            ACTION_DISCONNECT_RELAY -> { disconnectRelay(); return START_STICKY }
            // Cold start with no activity bound (e.g. from BootReceiver): the activity normally
            // calls startStreamingServer() after binding, so start it here instead.
            ACTION_START_SERVER -> if (whileInUseForegroundAllowed) startStreamingServer()
        }
        // A null intent means the system re-created this START_STICKY service after killing the
        // process. Nothing starts the server in that path — no activity binds, and onCreate() only
        // posts the notification — so the service comes back looking healthy (foreground
        // notification, camera available) with nothing listening on the port. startStreamingServer()
        // early-returns when the socket is already open, so this is safe to reach on any path.
        // Without camera/microphone access the server would not be able to serve video, so wait
        // until an activity brings the app to the foreground.
        if (intent == null && whileInUseForegroundAllowed) startStreamingServer()
        return super.onStartCommand(intent, flags, startId)
    }

    private fun handleStopService() {
        sendBroadcast(Intent("com.github.digitallyrefined.androidipcamera.CLOSE_APP").setPackage(packageName))
        stopForeground(true); stopSelf()
    }

    private fun restartServer() {
        lifecycleScope.launch(Dispatchers.IO) {
            streamingServerHelper?.stopServer()
            rtspServer?.stop()
            stopOnvif()
            kotlinx.coroutines.delay(500)
            streamingServerHelper?.startStreamingServer()
            startRtspServerIfEnabled()
            startOnvifIfEnabled()
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!startForegroundService()) {
            Log.e(TAG, "Unable to start the foreground service; stopping")
            stopSelf()
            return
        }
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val savedCameraId = prefs.getString(PREF_CAMERA_ID, null)
        if (savedCameraId != null) {
            // resolveCamera maps "1:3" → the openable camera ID (e.g. "3") and correct facing
            val resolved = resolveCamera(savedCameraId)
            if (resolved != null) {
                frontFacing = resolved.first
                selectedCameraId = resolved.second
            } else {
                frontFacing = cameraIdMatchesFacing(savedCameraId, true) == true
                selectedCameraId = savedCameraId.takeIf { cameraIdMatchesFacing(it, frontFacing) == true }
            }
        } else {
            frontFacing = false
            selectedCameraId = null
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            registerReceiver(notificationChannelReceiver,
                IntentFilter(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED))
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startNotificationChannelCheckFallback()
        }
        startRecordingRetention()
        PreferenceManager.getDefaultSharedPreferences(this)
            .registerOnSharedPreferenceChangeListener(wakeScreenPrefListener)
    }

    // ---------------- recording retention (auto-purge) ----------------

    private val retentionMutex = Mutex()

    // Held in a field: SharedPreferences only keeps a weak reference to listeners.
    private val retentionPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        // Covers both the web UI and the phone's settings screen, plus a new storage folder.
        if (key == RecordingsHelper.PREF_RETENTION_DAYS ||
            key == RecordingsHelper.PREF_RECORDING_STORAGE_URI) {
            lifecycleScope.launch(Dispatchers.IO) { purgeExpiredRecordings() }
        }
    }

    /** Purges old recordings now and then every hour while the service runs. */
    private fun startRecordingRetention() {
        PreferenceManager.getDefaultSharedPreferences(this)
            .registerOnSharedPreferenceChangeListener(retentionPrefListener)
        lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                purgeExpiredRecordings()
                kotlinx.coroutines.delay(RETENTION_PURGE_INTERVAL_MS)
            }
        }
    }

    private suspend fun purgeExpiredRecordings() = retentionMutex.withLock {
        try {
            RecordingsHelper.purgeExpired(this, keepFolder = localRecorder?.folder)
        } catch (e: Exception) {
            Log.w(TAG, "Recording retention purge failed: ${e.message}")
        }
    }

    // ---------------- wake screen on motion (peephole mode) ----------------

    // Held in a field: SharedPreferences only keeps a weak reference to listeners.
    private val wakeScreenPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        // Covers both the web UI and the phone's settings screen. Turning it on mid-event lights
        // the screen right away; turning it off lets go of the screen.
        if (key == MotionMonitor.PREF_WAKE_SCREEN) launchMain { updateMotionScreenWake(isMotionActive()) }
    }

    /**
     * Wake-on-motion: lights the screen when a motion event starts and keeps it lit until the event
     * ends; after that the phone's own screen timeout switches it off. MainActivity shows over the
     * lock screen and stays black between events, so the screen only shows the camera while
     * something is moving. When the screen was off and the app wasn't on top, the app is brought
     * up too. Android allows that from the background only with "Display over other apps" (or when
     * the app was the last thing on screen), so without it the screen may wake on another app.
     */
    private fun updateMotionScreenWake(motionActive: Boolean) {
        val wanted = motionActive && PreferenceManager.getDefaultSharedPreferences(this)
            .getBoolean(MotionMonitor.PREF_WAKE_SCREEN, false)
        val held = motionScreenWakeLock?.isHeld == true
        if (wanted == held) return
        if (!wanted) {
            motionScreenWakeLock?.let { if (it.isHeld) it.release() }
            motionScreenWakeLock = null
            return
        }
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        val screenWasOff = !powerManager.isInteractive
        // A service has no window to turn the screen on with, so this deprecated full-screen lock
        // is still the way to do it. ON_AFTER_RELEASE restarts the screen timeout when it's let go.
        @Suppress("DEPRECATION")
        motionScreenWakeLock = powerManager.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE,
            "$packageName:motionWake"
        ).apply {
            setReferenceCounted(false)
            acquire(MOTION_WAKE_MAX_MS)
        }
        if (screenWasOff) {
            // If MainActivity was on top this just re-delivers it; otherwise it comes to the front.
            try {
                startActivity(Intent(this, com.github.digitallyrefined.androidipcamera.activities.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            } catch (e: Exception) {
                Log.w(TAG, "Wake on motion: could not bring the app up: ${e.message}")
            }
        }
    }

    private fun startNotificationChannelCheckFallback() {
        lifecycleScope.launch(Dispatchers.Main) {
            while (isActive) {
                val channel = getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL_ID)
                if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) { handleStopService(); break }
                kotlinx.coroutines.delay(5000)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        PreferenceManager.getDefaultSharedPreferences(this)
            .unregisterOnSharedPreferenceChangeListener(retentionPrefListener)
        PreferenceManager.getDefaultSharedPreferences(this)
            .unregisterOnSharedPreferenceChangeListener(wakeScreenPrefListener)
        motionScreenWakeLock?.let { if (it.isHeld) it.release() }
        motionScreenWakeLock = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            try { unregisterReceiver(notificationChannelReceiver) } catch (_: Exception) {}
        safeStopRecording()
        // The service is going away, so the torch has nothing left to keep the camera open for;
        // clearing this first stops the guard in stopCamera() from leaking the session.
        cameraHeldForTorch = false
        stopCamera()
        // A setTorchMode torch outlives the process — release it explicitly or the LED burns
        // forever after the service is stopped.
        if (deviceTorchOn) setDeviceTorch(false)
        // Plain thread: the lifecycle scope is already cancelled once the service is destroyed.
        rtspServer?.let { server -> Thread { server.stop() }.start() }
        motionMonitor?.detector?.reset()
        stopOnvif()
        relayClient?.stop()
        relayClient = null
        releaseStreamingWakeLock()
        lifecycleScope.launch(Dispatchers.IO) { streamingServerHelper?.stopStreamingServer() }
    }

    /**
     * Starts (or updates) the foreground notification with camera/microphone access.
     *
     * Returns true when any foreground notification was posted. If Android rejects the
     * camera/microphone types because the service was started in the background, a notification
     * without those types is posted instead so the process does not crash; the types are retried
     * by [ensureForegroundTypes] once an activity brings the app to the foreground.
     */
    private fun startForegroundService(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL_ID, "Streaming Service", NotificationManager.IMPORTANCE_LOW))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                startForeground(
                    NOTIFICATION_ID,
                    buildForegroundNotification(cameraActive = true),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
                markForegroundStarted(whileInUseAllowed = true)
                return true
            } catch (e: SecurityException) {
                // Expected after a background start (boot, START_STICKY restart): camera and
                // microphone are while-in-use permissions and cannot be claimed from the background.
                Log.w(TAG, "Camera/microphone foreground service not allowed in the background", e)
                whileInUseForegroundAllowed = false
                return try {
                    // Passing NONE explicitly is required: the two-argument startForeground() uses
                    // the manifest types and would be rejected again.
                    startForeground(
                        NOTIFICATION_ID,
                        buildForegroundNotification(cameraActive = false),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
                    )
                    markForegroundStarted(whileInUseAllowed = false)
                    true
                } catch (fallback: Exception) {
                    Log.e(TAG, "Unable to start the foreground service", fallback)
                    foregroundNotificationStarted = false
                    false
                }
            }
        }
        startForeground(NOTIFICATION_ID, buildForegroundNotification(cameraActive = true))
        markForegroundStarted(whileInUseAllowed = true)
        return true
    }

    private fun markForegroundStarted(whileInUseAllowed: Boolean) {
        whileInUseForegroundAllowed = whileInUseAllowed
        foregroundNotificationStarted = true
        // The service notification supersedes the "tap to start" prompt posted after boot.
        try { BootReceiver.cancelStartNotification(this) } catch (_: Exception) {}
    }

    /**
     * Retries the camera/microphone foreground service types. Safe to call repeatedly; only
     * startForeground() with the real types is attempted while the app is in the foreground.
     */
    fun ensureForegroundTypes(): Boolean {
        if (whileInUseForegroundAllowed) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            whileInUseForegroundAllowed = true
            return true
        }
        return try {
            startForeground(
                NOTIFICATION_ID,
                buildForegroundNotification(cameraActive = true),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
            markForegroundStarted(whileInUseAllowed = true)
            Log.i(TAG, "Foreground service promoted to camera/microphone types")
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "Still not allowed to use camera/microphone in a foreground service", e)
            false
        }
    }

    private fun buildForegroundNotification(cameraActive: Boolean): Notification {
        val contentPI = PendingIntent.getActivity(this, 0,
            Intent(this, com.github.digitallyrefined.androidipcamera.activities.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stopPI = PendingIntent.getService(this, 1,
            Intent(this, StreamingService::class.java).setAction(ACTION_STOP_SERVICE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val restartPI = PendingIntent.getService(this, 2,
            Intent(this, StreamingService::class.java).setAction(ACTION_RESTART_NOTIFICATION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(if (cameraActive) "Android IP Camera Streaming" else "Android IP Camera")
            .setContentText(if (cameraActive) "Camera server is running in background" else "Tap to start streaming")
            .setSmallIcon(R.drawable.ic_notification)
            .setLargeIcon(BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher))
            .setContentIntent(contentPI)
            .addAction(R.drawable.ic_notification, "Exit App", stopPI)
            .setDeleteIntent(restartPI)
            .setOngoing(true)
            .build()
    }

    // MainActivity attaches PreviewView here; camera restarts when a surface is set while streaming.
    fun setPreviewSurface(surfaceProvider: Preview.SurfaceProvider?) {
        currentSurfaceProvider = surfaceProvider
        // The app is on screen, which is what gives a background-started service its camera
        // access back: stop waiting out a refused camera and try now.
        if (surfaceProvider != null) { cameraAccessRetryJob?.cancel(); cameraAccessRetryJob = null }
        // Recording owns the camera session: stopping or restarting the camera now would tear
        // down the encoder and finalize the file, so leave the pipeline alone until it stops.
        if (localRecorder?.isRecording == true) return
        val shouldRun = encoders.any { it.hasClients() } || currentSurfaceProvider != null || motionEnabled()
        if (shouldRun) {
            // MainActivity calls this on every viewer change; leave a camera alone that already
            // shows what the screen wants, or the viewers freeze for nothing.
            if (runningConfigServesDemand()) return
            debouncedStartCamera(ifNeeded = true)
        } else {
            launchMain {
                stopCamera()
                bridgeTorchAcrossIdle()
            }
        }
    }
    fun isCameraRunning() = captureRunning
    fun hasActiveClients() = encoders.any { it.hasClients() } || localRecorder?.isRecording == true || motionEnabled()

    /**
     * True when the camera's encoder output is (or is about to be) bound. On top of frame analysis
     * and still capture, CameraX's own screen preview would then be a 4th camera stream, which
     * most HALs can't run, so MainActivity shows the GL pipe's copy of the frames instead (see
     * [setScreenOutput]). Lenses without a surface encoder keep CameraX's preview: their H.264
     * runs from analysis frames, there is no pipe, and hiding the preview would leave the screen
     * black whenever an RTSP viewer is connected or a clip is recording.
     */
    fun screenPreviewSuppressed(): Boolean =
        wantsEncoderSurface() ||
            // A recording is about to create the encoder, on a lens that will bind its surface.
            ((recordingNeeded || localRecorder?.isRecording == true) && surfaceEncoderUsable()) ||
            // Camera1 always runs the pipe, and a session started before a fallback keeps its pipe.
            (captureRunning && runningWithEncoderSurface)

    private class ScreenOutput(val surface: Surface, val width: Int, val height: Int, val displayRotation: Int)
    @Volatile private var screenOutput: ScreenOutput? = null

    /**
     * Shows the camera on the phone screen through the H.264 GL pipe, for when
     * [screenPreviewSuppressed] keeps CameraX's own preview off. The pipe already holds every
     * frame on the GPU for the encoder, so the screen costs one more draw, not another camera
     * stream. The surface is kept and re-attached to each new pipe after camera restarts.
     * [displayRotation] is the screen's rotation in degrees. Null detaches it and returns once the
     * pipe has stopped drawing, so the caller can let the surface be destroyed. Main thread only.
     */
    fun setScreenOutput(surface: Surface?, width: Int = 0, height: Int = 0, displayRotation: Int = 0) {
        screenOutput = surface?.let { ScreenOutput(it, width, height, displayRotation) }
        (cameraXGlPipe ?: glPipe)?.let { attachScreenOutput(it) }
    }

    private fun attachScreenOutput(pipe: CameraGlPipe) {
        val out = screenOutput
        if (out == null) {
            pipe.setScreenOutput(null)
            return
        }
        // Same orientation CameraX gives its preview: turn the sensor's picture upright for the
        // screen's current rotation, and mirror the front camera like a selfie view. The
        // stream's own rotate/mirror controls are for viewers and don't apply here.
        val sensor = try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = selectedCameraId ?: firstCameraIdForFacing(frontFacing)
            id?.let { parseCameraToken(it) }?.let { token ->
                cm.getCameraCharacteristics(token.physicalId ?: token.logicalId)
                    .get(CameraCharacteristics.SENSOR_ORIENTATION)
            }
        } catch (_: Exception) { null } ?: 90
        val rotation = if (frontFacing) (sensor + out.displayRotation) % 360
            else (sensor - out.displayRotation + 360) % 360
        if (!pipe.setScreenOutput(out.surface, out.width, out.height, rotation, frontFacing)) {
            Log.w(TAG, "Could not draw the camera onto the screen surface")
        }
    }
    fun switchCamera() {
        selectCamera(!frontFacing, null)
        PreferenceManager.getDefaultSharedPreferences(this).edit()
            .putString(PREF_CAMERA_ID, camId())
            .apply()
        if (captureRunning) debouncedStartCamera(force = true)
    }

    fun getLocalIpAddress(): String {
        // A server limited to one interface should advertise that address, not whichever IPv4
        // address happens to be enumerated first.
        ListenInterface.specificIpv4(this)?.let { return it }
        try {
            NetworkInterface.getNetworkInterfaces().toList().forEach { ni ->
                ni.inetAddresses.toList().forEach { a ->
                    if (!a.isLoopbackAddress && a is Inet4Address) return a.hostAddress ?: "unknown"
                }
            }
        } catch (_: Exception) {}
        return "unknown"
    }

    // ---------------- server lifecycle (TLS cert + on-demand camera) ----------------

    fun startStreamingServer() {
        try {
            val secureStorage = SecureStorage(this)
            if (CertificateHelper.certificateExists(this)) {
                if (secureStorage.getSecureString(SecureStorage.KEY_CERT_PASSWORD, null).isNullOrEmpty()) {
                    File(filesDir, "personal_certificate.p12").let { if (it.exists()) it.delete() }
                    generateCertificateAndStart()
                } else initServer()
            } else generateCertificateAndStart()
        } catch (e: Exception) { Log.e(TAG, "start server: ${e.message}") }
    }

    // ---------------- relay association ----------------

    val isRelayAssociated: Boolean get() = RelayAssociation.load(this) != null
    val isRelayConnected: Boolean get() = relayClient?.isConnected == true

    /**
     * Exchange a one-time pairing code for a device token, then bring the outbound
     * connection up. Called from the activity when an androidipcamera://associate
     * intent is opened.
     */
    fun associateRelay(serverUrl: String, code: String, onResult: (success: Boolean, message: String) -> Unit) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val credentials = RelayAssociation.associate(this@StreamingService, serverUrl, code)
                val relay = relayClient
                if (relay != null) {
                    relay.restartAfterAssociation()
                } else {
                    // The HTTP server has not been initialized yet; starting it also creates
                    // the relay client, which reads the credentials we just stored.
                    kotlinx.coroutines.withContext(Dispatchers.Main) { startStreamingServer() }
                }
                Log.i(TAG, "Associated relay: ${credentials.deviceId} @ ${credentials.serverUrl}")
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    onResult(true, "Associated with ${credentials.serverUrl}")
                }
            } catch (e: Exception) {
                Log.e(TAG, "relay associate failed: ${e.message}")
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    onResult(false, e.message ?: "Association failed")
                }
            }
        }
    }

    /**
     * Forget the relay association, stop the outbound connection, and remove
     * this camera from the relay's database. Everything that can block (secure
     * storage, socket shutdown, HTTP delete) runs on the IO dispatcher so the
     * Settings UI stays responsive. The relay section is disabled through the
     * relay_deleting preference until the remote delete finishes.
     */
    fun disconnectRelay() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        prefs.edit()
            .putBoolean("relay_deleting", true)
            .putLong("relay_deleting_since", System.currentTimeMillis())
            .apply()

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val credentials = RelayAssociation.load(this@StreamingService)
                val relay = relayClient
                if (relay != null) {
                    relay.disconnect()
                } else {
                    RelayAssociation.clear(this@StreamingService)
                    prefs.edit()
                        .putBoolean("relay_connected", false)
                        .putString("relay_status", "Not associated")
                        .putLong("relay_status_updated_at", System.currentTimeMillis())
                        .apply()
                }
                if (credentials != null) {
                    val removed = RelayAssociation.deleteRemote(credentials)
                    if (removed) {
                        Log.i(TAG, "Removed relay device ${credentials.deviceId}")
                    } else {
                        Log.w(TAG, "Could not remove relay device ${credentials.deviceId}")
                    }
                }
            } catch (error: Exception) {
                Log.w(TAG, "Relay disconnect failed: ${error.message}")
            } finally {
                // Whether the remote delete succeeded or exhausted its retries,
                // the user asked to disconnect: always forget the association.
                runCatching { RelayAssociation.clear(this@StreamingService) }
                    .onFailure { Log.w(TAG, "Could not clear relay association: ${it.message}") }
                prefs.edit()
                    .putBoolean("relay_connected", false)
                    .putString("relay_status", "Not associated")
                    .putLong("relay_status_updated_at", System.currentTimeMillis())
                    .putBoolean("relay_deleting", false)
                    .remove("relay_deleting_since")
                    .apply()
            }
        }
    }

    private fun generateCertificateAndStart() {
        val pw = generateRandomPassword()
        lifecycleScope.launch(Dispatchers.IO) {
            val certFile = CertificateHelper.generateCertificate(this@StreamingService, pw)
            if (certFile != null) {
                SecureStorage(this@StreamingService).putSecureString(SecureStorage.KEY_CERT_PASSWORD, pw)
                PreferenceManager.getDefaultSharedPreferences(this@StreamingService).edit().remove("certificate_path").apply()
                kotlinx.coroutines.delay(100)
                initServer()
            } else launch(Dispatchers.Main) {
                Toast.makeText(this@StreamingService, "Failed to generate certificate", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun initServer() {
        if (streamingServerHelper == null) {
            streamingServerHelper = StreamingServerHelper(
                this,
                onLog = { Log.i(TAG, "Server: $it"); onLog?.invoke(it) },
                onClientConnected = { handleClientConnected() },
                onClientDisconnected = { handleClientDisconnected() },
                onControlCommand = { key, value, ts -> handleRemoteControl(key, value, ts) },
                onSnapshot = { id -> snapshot(id) },
                onRecordStart = { startRecording() },
                onRecordStop = { stopRecording() },
                onRecordStatus = { getRecordingStatus() },
                // /control/stop must also drop RTSP viewers, which the HTTP server does not own.
                onStreamingEnabledChanged = { enabled -> if (!enabled) rtspServer?.disconnectAll() },
                // backend is set before the camera opens, so this also covers a start in progress.
                isCameraInUse = { backend != null || captureRunning }
            )
            // Initialize encoders with the streaming server helper
            h264StreamingEncoder = H264StreamingEncoder(this, streamingServerHelper!!) { Log.i(TAG, "H264: $it"); onLog?.invoke(it) }
                .also { it.bitrateFor = { w, h -> mainBitrate(w, h) } }
            mjpegStreamingEncoder = MjpegStreamingEncoder(this, streamingServerHelper!!) { Log.i(TAG, "MJPEG: $it"); onLog?.invoke(it) }
            motionMonitor = MotionMonitor(this) { active ->
                Log.i(TAG, "Motion ${if (active) "started" else "ended"}")
                onvifServer?.setMotion(active)
                // Report the start to the relay too, when the camera is associated.
                if (active) relayClient?.sendMotion()
                handleMotionRecording(active)
                applyMainBitrate(active)
                launchMain { updateMotionScreenWake(active) }
                onMotionChanged?.invoke(active)
            }
            rtspServer = RtspServer(
                AndroidRtspHost(
                    this,
                    onLog = { Log.i(TAG, "RTSP: $it"); onLog?.invoke(it) },
                    clientConnected = { handleClientConnected() },
                    clientDisconnected = { handleClientDisconnected() },
                    keyFrameRequest = { stream ->
                        val sub = subEncoder
                        if (stream == RtspStream.SUB && sub != null) sub.requestKeyFrame()
                        else h264StreamingEncoder?.h264HardwareEncoder?.requestKeyFrame()
                    },
                    streamingEnabled = { streamingServerHelper?.isStreamingEnabled() != false }
                ),
                DeviceMemoryHelper.rtspSendQueueCapacity(this),
                // Same certificate as the web server; null when TLS is disabled.
                tls = { TlsHelper.serverConfig(this) }
            )
            h264StreamingEncoder?.rtspServer = rtspServer

            val relay = RelayClient(
                this,
                onLog = { Log.i(TAG, "Relay: $it"); onLog?.invoke("Relay: $it") },
                onStatusChanged = { connected, status ->
                    Log.i(TAG, "Relay status: ${if (connected) "connected" else "disconnected"} - $status")
                },
                // A browser WebRTC viewer starts or stops the camera through the relay. The
                // encoder taps the same frames, so the normal connected/disconnected paths apply.
                onMediaActiveChanged = { active ->
                    if (active) handleClientConnected() else handleClientDisconnected()
                },
                onKeyFrameRequest = {
                    h264StreamingEncoder?.h264HardwareEncoder?.requestKeyFrame()
                }
            )
            relayClient = relay
            h264StreamingEncoder?.relayClient = relay
            relay.start()
        }
        streamingServerHelper?.startStreamingServer()
        startRtspServerIfEnabled()
        startOnvifIfEnabled()
        // Motion detection persisted as on keeps the camera running with no viewer.
        if (motionEnabled()) launchMain { startCameraIfNeeded() }
    }

    /** Starts (or stops) the RTSP server to match the RTSP/ONVIF setting. ONVIF is enabled by the
     *  same preference and advertises this stream. */
    private fun startRtspServerIfEnabled() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val enabled = prefs.getBoolean(RtspServer.PREF_ENABLED, false)
        if (enabled) rtspServer?.start() else rtspServer?.stop()
    }

    // ---------------- ONVIF ----------------

    private fun stopOnvif() {
        try { onvifServer?.stop() } catch (e: Exception) { Log.w(TAG, "onvif stop: ${e.message}") }
        onvifServer = null
        try { multicastLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        multicastLock = null
    }

    /** Starts the ONVIF service when RTSP/ONVIF is enabled. It never keeps the camera open by
     *  itself: video viewers (RTSP/HTTP) and motion detection do that on demand. */
    private fun startOnvifIfEnabled() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        if (!prefs.getBoolean(RtspServer.PREF_ENABLED, false)) {
            stopOnvif()
            return
        }
        if (onvifServer != null) return
        val rtspPort = prefPort(RtspServer.PREF_PORT, RtspServer.DEFAULT_PORT)
        val version = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (_: Exception) { "" }
        val onvif = OnvifServer(
            port = prefPort(PREF_ONVIF_PORT, 8000),
            host = { getLocalIpAddress() },
            info = {
                OnvifDeviceInfo(
                    manufacturer = Build.MANUFACTURER.replaceFirstChar { it.uppercase() },
                    model = Build.MODEL,
                    firmware = "AndroidIPCamera $version",
                    serial = deviceId(),
                    hardwareId = Build.DEVICE,
                    mac = pseudoMac(),
                    name = prefs.getString(PREF_ONVIF_NAME, null)?.takeIf { it.isNotBlank() } ?: Build.MODEL,
                )
            },
            stream = {
                // The stream's real frame: cut to the frame shape and turned by rotate=.
                val size = surfaceEncoderSize(desiredSize())
                val fps = (prefs.getString("stream_fps", "30")?.toIntOrNull() ?: 30).coerceIn(1, 60)
                val scheme = if (TlsHelper.isEnabled(this)) "rtsps" else "rtsp"
                OnvifStreamInfo(
                    rtspUrl = "$scheme://${getLocalIpAddress()}:$rtspPort${RtspServer.PATH}",
                    width = size.width, height = size.height, fps = fps,
                    bitrateKbps = mainBitrate(size.width, size.height, still = false) / 1000,
                )
            },
            credentials = { streamCredentials() },
            // Snapshots use the regular still-capture path, so they work whether or not a
            // stream is running (a snapshot opens the camera on demand and restores the stream).
            snapshot = { snapshot(camId()) },
            onLog = { Log.i(TAG, "ONVIF: $it"); onLog?.invoke("ONVIF: $it") },
            // Same certificate as the web server; null when TLS is disabled.
            tls = { TlsHelper.serverConfig(this) },
            bindAddress = ListenInterface.resolve(this)
        )
        try {
            multicastLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager)
                .createMulticastLock("onvif-discovery").apply { setReferenceCounted(false); acquire() }
        } catch (e: Exception) { Log.w(TAG, "multicast lock: ${e.message}") }
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                onvif.start()
                // Settings may have changed while the service was binding.
                if (!PreferenceManager.getDefaultSharedPreferences(this@StreamingService)
                        .getBoolean(RtspServer.PREF_ENABLED, false)) {
                    onvif.stop()
                    return@launch
                }
                onvifServer = onvif
                motionMonitor?.detector?.let { if (it.active) onvif.setMotion(true) }
            } catch (e: Exception) {
                Log.e(TAG, "ONVIF start failed", e)
                onLog?.invoke("ONVIF failed to start: ${e.message}")
                try { multicastLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
                multicastLock = null
            }
        }
    }

    private fun streamCredentials(): Pair<String, String>? {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        if (!prefs.getBoolean("enable_auth", true)) return null
        val ss = SecureStorage(this)
        val u = InputValidator.validateAndSanitizeUsername(ss.getSecureString(SecureStorage.KEY_USERNAME, "") ?: "")
        val p = InputValidator.validateAndSanitizePassword(ss.getSecureString(SecureStorage.KEY_PASSWORD, "") ?: "")
        return if (u.isNullOrBlank() || p.isNullOrBlank()) null else u to p
    }

    private fun prefPort(key: String, def: Int): Int =
        PreferenceManager.getDefaultSharedPreferences(this).getString(key, null)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: def

    /** Stable pseudo-MAC/serial from ANDROID_ID (Android hides the real Wi-Fi MAC from apps). */
    private fun deviceId(): String =
        android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: "0000000000000000"

    private fun pseudoMac(): String {
        val h = java.security.MessageDigest.getInstance("SHA-256").digest(deviceId().toByteArray())
        h[0] = ((h[0].toInt() and 0xFC) or 0x02).toByte()   // locally administered, unicast
        return (0 until 6).joinToString(":") { String.format(Locale.US, "%02x", h[it]) }
    }

    /** Keeps the CPU and camera pipeline running while a viewer is connected. */
    private fun acquireStreamingWakeLock() {
        val lock = streamingWakeLock ?: run {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "$packageName:streaming"
            ).apply { setReferenceCounted(false) }.also { streamingWakeLock = it }
        }
        if (!lock.isHeld) lock.acquire()
    }

    private fun releaseStreamingWakeLock() {
        streamingWakeLock?.let { if (it.isHeld) it.release() }
    }

    /** A viewer (HTTP or RTSP) connected: make sure the camera runs in a configuration that serves it. */
    private fun handleClientConnected() {
        acquireStreamingWakeLock()
        launchMain {
            onClientConnected?.invoke()
            // While recording, the camera is already running and feeding the encoder; a
            // restart would finalize the recording, and new viewers pick up the existing
            // stream, so no reconfiguration is needed (the sub stream encoder needs no restart).
            if (localRecorder?.isRecording == true) {
                updateSubStream()
                return@launchMain
            }
            if (runningConfigServesDemand()) {
                Log.i(TAG, "Viewer joined the running stream (no camera restart)")
                joinRunningStream()
            } else if (captureRunning) {
                debouncedStartCamera(ifNeeded = true)
            } else {
                startCameraIfNeeded()
            }
        }
    }

    /**
     * Whether the camera should bind the H.264 surface encoder. Bound whenever the lens supports
     * it, viewers or not: an H.264 / RTSP viewer (Home Assistant on every motion event) then taps
     * the running session instead of restarting the camera to add the encoder, which froze every
     * viewer and reset the zoom for ~3 s. With no H.264 consumer the encoder simply isn't fed
     * (see [encoderFeedWanted]).
     */
    private fun wantsEncoderSurface(): Boolean = h264StreamingEncoder != null && surfaceEncoderUsable()

    /** The lens can take the encoder surface and this lens and size haven't failed to bind it. */
    private fun surfaceEncoderUsable(): Boolean =
        supportsSurfaceEncoder() && encoderSurfaceFailedKey != encoderSurfaceKey()

    private fun encoderSurfaceKey(): String = "${camId()}@${desiredSize()}"

    /**
     * Tell MainActivity when the screen has to switch between the pipe and CameraX's preview for
     * a reason it can't see itself: a lens switch from the web UI, or the encoder failing to bind.
     * Posted, so it runs after the current camera start has settled its state.
     */
    private fun notifyScreenModeIfChanged() {
        launchMain {
            val now = screenPreviewSuppressed() to screenPreviewPaused()
            if (now == notifiedScreenMode) return@launchMain
            notifiedScreenMode = now
            onScreenModeChanged?.invoke()
        }
    }

    /**
     * Whether the running camera already serves every current consumer, so nothing needs a
     * restart. Frames flow to all encoders from one session (each encoder only skips frames while
     * it has no viewers), so extra viewers just tap it. A restart is needed only to start
     * delivering frames, to bind the H.264 encoder surface, or to bind a different on-phone
     * preview. A running superset is fine: it is shed once the last viewer leaves.
     */
    private fun runningConfigServesDemand(): Boolean {
        if (!captureRunning || backend == null) return false
        val needsFrames = cameraInUse()
        if (needsFrames && !runningNeedsFrames) return false
        if (wantsEncoderSurface() && !runningWithEncoderSurface) return false
        // With the pipe running (CameraX encoder surface, or Camera1) the screen is drawn from the
        // pipe whenever MainActivity attaches it, so the screen coming and going changes nothing.
        // Without it, CameraX's own preview is a separate camera output, and the screen may only
        // add or drop it while nothing else uses the camera. Restarting a camera that viewers,
        // motion detection or a recording are using just for the screen freezes all of them
        // (see AGENTS.md); the screen shows [screenPreviewPaused] instead.
        if (!runningWithEncoderSurface && runningPreviewProvider !== currentSurfaceProvider && !needsFrames) return false
        return true
    }

    /**
     * True when the screen wants the camera but can't have it without a restart: a lens with no
     * GL pipe whose running session has no screen preview, while viewers, motion detection or a
     * recording use the camera (see [runningConfigServesDemand]). MainActivity shows a message
     * instead of the picture. Clears itself once the camera restarts or stops for another reason.
     */
    fun screenPreviewPaused(): Boolean =
        captureRunning && !runningWithEncoderSurface && currentSurfaceProvider != null &&
            runningPreviewProvider !== currentSurfaceProvider && cameraInUse()

    /** Whether anything besides the phone screen needs frames from the camera right now. */
    private fun cameraInUse(): Boolean =
        snapshotInProgress || recordingNeeded || encoders.any { it.hasClients() } ||
            localRecorder?.isRecording == true || motionEnabled()

    /**
     * Whether the main H.264 encoder's output has a consumer right now: a main-stream viewer or
     * a recording. The GL pipes poll this per frame (see [CameraGlPipe.encoderFeed]); the sub
     * stream is a separate output and doesn't count.
     */
    private fun encoderFeedWanted(): Boolean =
        streamingServerHelper?.getH264Clients()?.isNotEmpty() == true ||
            rtspServer?.hasMainVideoClients() == true ||
            recordingNeeded || localRecorder?.isRecording == true

    /**
     * True when the main stream may drop to its "bitrate when still": motion detection is on,
     * no motion event is running (pass [motionActive] from the motion callback itself), and nothing
     * is being recorded. A motion clip keeps recording for its stop delay after the motion ends,
     * and that tail stays at full quality too; [stopRecording] drops the rate once it closes.
     */
    private fun streamIsStill(motionActive: Boolean = isMotionActive()): Boolean =
        motionEnabled() && !motionActive && localRecorder?.isRecording != true

    /** Target bitrate for a main-stream encoder of [width]x[height] (see [StreamBitrate]). */
    private fun mainBitrate(width: Int, height: Int, still: Boolean = streamIsStill()): Int {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        return H264HardwareEncoder.clampBitrate(
            StreamBitrate.targetBps(width, height, StreamBitrate.quality(prefs), StreamBitrate.stillRate(prefs), still)
        )
    }

    /**
     * Retargets the running main encoder after a stream quality, still bitrate, motion or recording
     * change. No restart: viewers keep their stream. When motion raises the rate, a keyframe is
     * requested so the picture sharpens at once instead of over the next second.
     */
    private fun applyMainBitrate(motionActive: Boolean = isMotionActive()) {
        val enc = h264StreamingEncoder?.h264HardwareEncoder ?: return
        val target = mainBitrate(enc.width, enc.height, streamIsStill(motionActive))
        val raised = target > enc.bitRate
        if (enc.setBitrate(target) && raised && motionActive) enc.requestKeyFrame()
    }

    /** A viewer joined a camera that already serves it: hook up what is per-viewer. */
    private fun joinRunningStream() {
        updateSubStream()
        // A new H.264 viewer can only start decoding at a keyframe; don't make it wait for the next.
        h264StreamingEncoder?.h264HardwareEncoder?.requestKeyFrame()
    }

    private fun handleClientDisconnected() {
        launchMain {
            onClientDisconnected?.invoke()
            // Recording owns the camera: stopping or restarting it now would finalize
            // the file, and remaining viewers keep their existing stream as-is.
            if (localRecorder?.isRecording == true) {
                updateSubStream()
                return@launchMain
            }
            if (!hasActiveClients()) {
                // No viewers left: the device may sleep again.
                releaseStreamingWakeLock()
                // Reload/idle: keep the LED lit across the session gap before the
                // shed-restart tears the streaming camera down.
                bridgeTorchAcrossIdle()
                if (currentSurfaceProvider == null) {
                    // Last client gone and no on-screen preview: drop back to the idle
                    // configuration (CameraX instead of a Camera1 fallback) and keep the camera
                    // warm for snapshots. Force ignores the hasClients() bypass so the
                    // reconfiguration actually happens.
                    pendingStartJob?.cancel()
                    pendingStartJob = lifecycleScope.launch(Dispatchers.Main) {
                        kotlinx.coroutines.delay(300)
                        if (!captureRunning) return@launch   // camera stopped meanwhile
                        if (encoders.any { it.hasClients() } || currentSurfaceProvider != null || motionEnabled()) return@launch
                        // Already the idle configuration: a restart would rebuild the same session.
                        if (backend is CameraXCapture && runningWithEncoderSurface == wantsEncoderSurface()) return@launch
                        startCamera(force = true)
                    }
                } else if (!runningConfigServesDemand()) {
                    debouncedStartCamera(ifNeeded = true)
                }
            } else if (captureRunning) {
                // Viewers or motion detection remain, and the running camera is a superset of
                // what they need: shrinking it would freeze them through a restart. An unwatched
                // H.264 encoder just stops being fed (encoderFeedWanted); only the RTSP sub
                // stream is per-viewer.
                Log.i(TAG, "Viewer left; camera stays up for the remaining consumers (no camera restart)")
                updateSubStream()
            }
        }
    }

    private fun launchMain(block: suspend () -> Unit) { lifecycleScope.launch(Dispatchers.Main) { block() } }

    // ---------------- camera ----------------

    private fun allPermissionsGranted() =
        ContextCompat.checkSelfPermission(baseContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun camId(): String = selectedCameraId ?: if (frontFacing) "front" else "back"

    // "CameraX bound but never delivered frames" is remembered per camera, not per device: a lens
    // CameraX can't open (e.g. a hidden physical id) must not push every other lens onto the
    // Camera1 backend, which has no manual focus/exposure path.
    private fun camera2UnusableKey(): String = "camera2_unusable_${camId()}"

    private fun isCamera2Unusable(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(camera2UnusableKey(), false)

    private fun markCamera2Unusable(prefs: SharedPreferences) =
        prefs.edit().putBoolean(camera2UnusableKey(), true).apply()

    // Also drops the legacy device-wide "camera2_unusable" key from older builds.
    private fun clearCamera2Unusable(prefs: SharedPreferences) {
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith("camera2_unusable") }.forEach { editor.remove(it) }
        editor.apply()
    }

    private data class CameraToken(val logicalId: String, val physicalId: String?)

    private fun parseCameraToken(cameraId: String): CameraToken {
        val logicalId = cameraId.substringBefore(':')
        val physicalId = cameraId.substringAfter(':', "").takeIf { it.isNotBlank() }
        return CameraToken(logicalId, physicalId)
    }

    private fun cameraIdMatchesFacing(cameraId: String, front: Boolean): Boolean? = try {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val token = parseCameraToken(cameraId)

        // If the logical ID is not in the camera list, it might be a physical ID
        // Try to find which logical camera it belongs to
        val actualLogicalId = if (cm.cameraIdList.contains(token.logicalId)) {
            token.logicalId
        } else {
            // Search for the logical camera that has this physical ID
            cm.cameraIdList.firstOrNull { logicalId ->
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        cm.getCameraCharacteristics(logicalId).physicalCameraIds.contains(token.logicalId)
                    } else false
                } catch (_: Throwable) { false }
            } ?: token.logicalId
        }

        if (!cm.cameraIdList.contains(actualLogicalId)) {
            null
        } else {
            val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val ch = cm.getCameraCharacteristics(actualLogicalId)
            val actualPhysicalId = if (token.physicalId != null) {
                token.physicalId
            } else if (actualLogicalId != token.logicalId) {
                // The original value was a physical ID, use it as the physical ID
                token.logicalId
            } else {
                null
            }
            // On older devices, physical IDs might be valid camera IDs themselves
            val hasPhysicalCameraIds = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                ch.physicalCameraIds.contains(actualPhysicalId)
            val physicalMatches = actualPhysicalId == null ||
                hasPhysicalCameraIds ||
                cm.cameraIdList.contains(actualPhysicalId)
            physicalMatches && ch.get(CameraCharacteristics.LENS_FACING) == want &&
                canProduceImages(cm, ch, actualPhysicalId)
        }
    } catch (_: Throwable) {
        null
    }

    /** Whether the lens that would actually be opened can stream (see [isBackwardCompatible]). */
    private fun canProduceImages(cm: CameraManager, logical: CameraCharacteristics, physicalId: String?): Boolean {
        val ch = physicalId?.let { id ->
            try { cm.getCameraCharacteristics(id) } catch (_: Throwable) { null }
        } ?: logical
        return ch.isBackwardCompatible()
    }

    private fun firstCameraIdForFacing(front: Boolean): String? = try {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        cm.cameraIdList.firstOrNull {
            val ch = cm.getCameraCharacteristics(it)
            ch.get(CameraCharacteristics.LENS_FACING) == want && ch.isBackwardCompatible()
        }
    } catch (_: Exception) {
        null
    }

    private fun selectCamera(front: Boolean, cameraId: String?) {
        frontFacing = front
        selectedCameraId = cameraId
            ?.takeIf { cameraIdMatchesFacing(it, front) == true }
            ?: selectedCameraId?.takeIf { cameraIdMatchesFacing(it, front) == true }
            ?: firstCameraIdForFacing(front)
    }

    private fun camera1IndexForFacing(front: Boolean): Int {
        val want = if (front) Camera.CameraInfo.CAMERA_FACING_FRONT else Camera.CameraInfo.CAMERA_FACING_BACK
        val info = Camera.CameraInfo()
        for (i in 0 until Camera.getNumberOfCameras()) { Camera.getCameraInfo(i, info); if (info.facing == want) return i }
        return 0
    }

    private fun camera1IndexForSelectedOrFacing(front: Boolean): Int {
        val selected = selectedCameraId?.toIntOrNull()
        return if (selected != null && selected in 0 until Camera.getNumberOfCameras()) {
            selected
        } else {
            camera1IndexForFacing(front)
        }
    }

    /** Is the current camera a LEGACY Camera2 HAL? (CameraX caps low there → use Camera1 for 1080p.) */
    private fun isLegacy(): Boolean = try {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val want = if (frontFacing) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val id = selectedCameraId
            ?.let { parseCameraToken(it).logicalId }
            ?.takeIf { it in cm.cameraIdList }
            ?: cm.cameraIdList.firstOrNull { cameraId ->
                try {
                    cm.getCameraCharacteristics(cameraId).get(CameraCharacteristics.LENS_FACING) == want
                } catch (_: Exception) {
                    false
                }
            }
            ?: cm.cameraIdList.first()
        cm.getCameraCharacteristics(id).get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ==
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
    } catch (e: Exception) {
        Log.w(TAG, "isLegacy check failed, defaulting to false (camerax)", e)
        false
    }

    private fun cameraHardwareLevel(cameraId: String?): Int? = try {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val want = if (frontFacing) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val id = cameraId
            ?.let { parseCameraToken(it).logicalId }
            ?.takeIf { it in cm.cameraIdList }
            ?: cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want }
            ?: cm.cameraIdList.firstOrNull()
        id?.let { cm.getCameraCharacteristics(it).get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) }
    } catch (_: Exception) { null }

    /** Encoder frame for a surface path: [want] cut to the frame shape, then turned only by the
     *  manual rotate= control. */
    private fun surfaceEncoderSize(want: Size): Size {
        val rotation = quantizedRotation(readRotatePref())
        val crop = FrameCrop.region(want.width, want.height, rotation, readFrameAspect())
        val (w, h) = CameraGlPipe.frameSize(crop.width, crop.height, rotation)
        return Size(w, h)
    }

    /** Per-camera frame shape as width/height seen by viewers; null for the full picture. */
    private fun readFrameAspect(): Double? =
        FrameCrop.readAspect(PreferenceManager.getDefaultSharedPreferences(this), camId())

    /**
     * Whether this lens binds the H.264 encoder surface, which is what runs the GL pipe: the one
     * camera output that the encoder and the phone screen both draw from. Without the pipe the
     * screen needs its own camera output, so every screen on/off (wake on motion, opening the app)
     * would restart a camera that viewers and motion detection are using (see AGENTS.md).
     *
     * LIMITED qualifies (the Galaxy A50's lenses are all LIMITED): the encoder surface takes the
     * place of CameraX's own preview, so the session is encoder + analysis + still capture, the
     * same three streams the HAL already runs as preview + analysis + still capture whenever the
     * screen is on. A lens that still can't bind it is caught by [encoderSurfaceFailedKey] and
     * falls back to analysis frames.
     */
    private fun supportsSurfaceEncoder(): Boolean {
        if (frontFacing) return false
        val level = cameraHardwareLevel(selectedCameraId) ?: return false
        return level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED ||
               level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL ||
               level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3
    }

    /** auto | camerax | camera1. auto → Camera1 on LEGACY HALs (true 1080p), CameraX everywhere else. */
    private fun chooseApi(): String =
        when (val pref = PreferenceManager.getDefaultSharedPreferences(this).getString("capture_api", "auto") ?: "auto") {
            "camerax", "camera1" -> pref
            else -> if (isLegacy()) "camera1" else "camerax"
        }

    /** Desired stream size from the resolution pref; "auto" → preset target, otherwise the picked WxH. */
    private fun desiredSize(): Size {
        val caps = H264HardwareEncoder.caps()
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val streamRes = prefs.getString("stream_res", "auto") ?: "auto"
        if (streamRes == "auto") {
            val quality = prefs.getString("camera_resolution", "low") ?: "low"
            val target = when (quality) {
                "high" -> Size(1280, 720)
                "medium" -> Size(960, 720)
                "low" -> Size(800, 600)
                else -> Size(800, 600)
            }
            return fitToEncoderCaps(target.width, target.height, caps.maxW, caps.maxH)
        }
        val m = Regex("(\\d+)x(\\d+)").find(streamRes)
        val w = m?.groupValues?.get(1)?.toIntOrNull() ?: 1920
        val h = m?.groupValues?.get(2)?.toIntOrNull() ?: 1080
        // Keep the selected aspect ratio when the encoder cannot take the full size; capping
        // width and height independently would turn e.g. 1080x1920 into a square frame.
        return fitToEncoderCaps(w, h, caps.maxW, caps.maxH)
    }

    /** Scale [w]×[h] down to fit the encoder caps without changing its aspect ratio. */
    private fun fitToEncoderCaps(w: Int, h: Int, maxW: Int, maxH: Int): Size {
        if (w <= maxW && h <= maxH) return Size(w, h)
        val scale = minOf(maxW.toDouble() / w, maxH.toDouble() / h)
        fun even(v: Double) = ((v.toInt().coerceAtLeast(2)) / 2) * 2
        return Size(even(w * scale), even(h * scale))
    }

    private suspend fun startCameraIfNeeded() { if (!captureRunning) startCamera(ifNeeded = true) }

    /**
     * Debounced camera restart. Coalesces rapid [startCamera] calls (e.g. when a settings
     * change fires both a resolution and a camera-restart broadcast) into a single restart
     * after [delayMs]. Immediate restarts (force=true) bypass the debounce.
     * [ifNeeded]: for demand changes (screen, viewers), not setting changes. The camera may still
     * be starting when they ask, so check again once the lock is ours and skip the restart if the
     * session that just came up already serves them.
     */
    private fun debouncedStartCamera(force: Boolean = false, delayMs: Long = 300, ifNeeded: Boolean = false) {
        if (force) {
            pendingStartJob?.cancel()
            pendingStartJob = null
            launchMain { startCamera(force = true) }
            return
        }
        pendingStartJob?.cancel()
        pendingStartJob = lifecycleScope.launch(Dispatchers.Main) {
            kotlinx.coroutines.delay(delayMs)
            startCamera(ifNeeded = ifNeeded)
        }
    }

    /** [ifNeeded]: skip if, once the lock is ours, the camera already serves the demand. A viewer
     *  that joins mid-restart waits here, and the restart it waited on usually covers it. */
    private suspend fun startCamera(force: Boolean = false, ifNeeded: Boolean = false) = cameraMutex.withLock {
        if (ifNeeded && runningConfigServesDemand()) {
            joinRunningStream()
            return@withLock
        }
        // Android refused the camera and a retry is queued. Viewers (re)connecting would each try
        // again and be refused again; leave it to the retry, an explicit restart (force), or the
        // app coming to the foreground (setPreviewSurface cancels the wait).
        if (!force && cameraAccessRetryJob?.isActive == true) return@withLock
        Log.i(TAG, "startCamera() called. force=$force, selectedCameraId=$selectedCameraId, frontFacing=$frontFacing, currentSurfaceProvider=$currentSurfaceProvider, captureRunning=$captureRunning")
        if (!allPermissionsGranted()) {
            Log.w(TAG, "startCamera bypassed: permissions not granted")
            return@withLock
        }
        val hasClients = encoders.any { it.hasClients() }
        if (!force && !hasClients && currentSurfaceProvider == null && !motionEnabled()) {
            Log.i(TAG, "startCamera bypassed: no force, no clients, and preview surface is null")
            return@withLock
        }
        // An explicit restart must always be able to tear down the current session — even one the
        // torch is holding open. Otherwise the flag permanently neuters stopCamera(), the old
        // backend leaks (its HAL device stays claimed), and on single-HAL devices every later
        // camera open fails until process death. Restore the hold after a successful start.
        val resumeTorchHold = cameraHeldForTorch
        cameraHeldForTorch = false
        stopCamera()
        h264StreamingEncoder?.awaitRelease()
        try {
            val want = desiredSize()
            val prefs = PreferenceManager.getDefaultSharedPreferences(this)
            // If no camera id has been resolved yet (fresh process / the UI never sent a camera
            // control), pin the facing-default to a real Camera2 id. Otherwise `camId()` falls back
            // to "back"/"front" and every per-camera pref (rotate/zoom/exposure/...) is written and
            // read under a placeholder key, while `/info.json` lensSettings looks them up by the real
            // camera id — so on page refresh those values appear reset to defaults.
            if (selectedCameraId == null) {
                firstCameraIdForFacing(frontFacing)?.let { resolved ->
                    selectedCameraId = resolved
                    prefs.edit().putString(PREF_CAMERA_ID, camId()).apply()
                }
            }
            val camxUnusable = isCamera2Unusable(prefs)
            // The on-phone preview is only wired to CameraX, so the idle/preview-only state is
            // ALWAYS CameraX — its Preview use case renders even on devices whose Camera2 session
            // never configures ImageAnalysis/ImageCapture. The backend choice only matters when
            // frames are actually needed (clients / recording / snapshot in flight): then honor the
            // API preference and the known-bad-Camera2 flag, which route to the Camera1 backend.
            val needsFrames = snapshotInProgress || recordingNeeded ||
                encoders.any { it.hasClients() } || localRecorder?.isRecording == true || motionEnabled()
            val useCamera1 = needsFrames && (chooseApi() == "camera1" || camxUnusable)
            if (useCamera1) {
                if (camxUnusable) {
                    Log.i(TAG, "Camera2 known unusable for camera ${camId()} and frames are needed, using Camera1 backend")
                }
                startCamera1Backend(want)
            } else {
                startCameraXBackend(want)
                // CameraX can bind without the session ever configuring (e.g. "Unable to configure
                // camera ... TimeoutException") — no analysis frames ever arrive. Detect that and fall
                // back to the Camera1 backend so streaming and snapshots keep working on such devices.
                if (needsFrames && !waitForCameraXFrame()) {
                    if ((backend as? CameraXCapture)?.accessBlocked == true) {
                        // Android refused the camera (service started from the background, another
                        // app holds it, ...). Camera2 is fine and Camera1 would be refused the same
                        // way, so flag nothing, release, and try again later.
                        Log.w(TAG, "Camera ${camId()} access blocked by Android; not marking Camera2 broken, retrying in ${CAMERA_ACCESS_RETRY_MS / 1000}s (opening the app restores access after a background start)")
                        stopCamera()
                        scheduleCameraAccessRetry()
                        return@withLock
                    }
                    Log.w(TAG, "CameraX bound but no frames within ${CAMERAX_FRAME_GRACE_MS}ms — Camera2 session config failed on this device; falling back to Camera1")
                    stopCamera()
                    // Remember this camera is Camera2-broken (not the API preference) so the CameraX
                    // on-phone preview can come back once frames are no longer needed, while future
                    // frame-needing starts of this camera go straight to Camera1 without another 8s wait.
                    markCamera2Unusable(prefs)
                    startCamera1Backend(want)
                }
            }
            // Persist the active camera id so encoders and helpers can read per-camera prefs
            try {
                prefs.edit().putString(PREF_CAMERA_ID, camId()).apply()
            } catch (_: Exception) {}

            captureRunning = true
            runningNeedsFrames = needsFrames   // after any Camera1 fallback, whose stopCamera() clears it
            encoders.forEach { it.start() }
            updateSubStream()
            // A motion event that outlived the restart lost its clip in stopCamera(); start a new
            // one. Skipped while startRecording() is the one restarting the camera for its encoder.
            if (!recordingNeeded && motionMonitor?.detector?.active == true &&
                localRecorder?.isRecording != true) {
                lifecycleScope.launch(Dispatchers.IO) { startMotionRecordingIfNeeded() }
            }
            // Still no viewers? The camera is open purely to keep the torch lit.
            if (resumeTorchHold && !hasActiveClients() && currentSurfaceProvider == null) {
                cameraHeldForTorch = true
            }
            // enableTorch can silently lose the race with a settling HAL; confirm it stuck.
            scheduleVerifyTorchRestored()
            // Apply stored camera-level controls (exposure/zoom/focus) to the backend.
            // CameraX binding is asynchronous; retry in a background coroutine until ready.
            lifecycleScope.launch(Dispatchers.IO) {
                var attempts = 0
                while (attempts < 40) {
                    val b = backend
                    if (b == null) break
                    try {
                        if (b.ready) {
                            launchMain { try { applyStored(b) } catch (_: Exception) {} }
                            break
                        }
                    } catch (_: Exception) {}
                    attempts++
                    try { kotlinx.coroutines.delay(200) } catch (_: Exception) { break }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "startCamera failed", e)
            stopCamera()
        }
    }

    /** True once the CameraX backend has delivered an analysis frame (i.e. the session configured —
     *  some HALs bind without ever configuring, which produces no frames at all). */
    private suspend fun waitForCameraXFrame(): Boolean {
        val b = backend
        if (b !is CameraXCapture) return true
        var waited = 0L
        // A refused open never produces a frame; no point sitting out the whole grace period.
        while (!b.hasProducedFrame && !b.accessBlocked && waited < CAMERAX_FRAME_GRACE_MS) {
            kotlinx.coroutines.delay(100)
            waited += 100
        }
        return b.hasProducedFrame
    }

    /**
     * Retries the camera after Android refused it ([CameraXCapture.accessBlocked]). A viewer that
     * stays connected (Home Assistant's RTSP feed) never asks again on its own. One retry is queued
     * at a time; a retry that is refused again queues the next.
     */
    private fun scheduleCameraAccessRetry() {
        if (cameraAccessRetryJob?.isActive == true) return
        cameraAccessRetryJob = lifecycleScope.launch(Dispatchers.Main) {
            kotlinx.coroutines.delay(CAMERA_ACCESS_RETRY_MS)
            cameraAccessRetryJob = null   // so a refused retry can queue the next one
            if (!captureRunning && hasActiveClients()) debouncedStartCamera()
        }
    }

    private fun startCamera1Backend(want: Size) {
        // Camera1 → GL pipe → surface encoder (true 1920×1080 on legacy HALs).
        val cap = Camera1Capture(camera1IndexForSelectedOrFacing(frontFacing), want.width, want.height)
        val pipe = newPipe(Size(cap.chosenW, cap.chosenH))
        cap.start(pipe.surfaceTexture)
        // Checked per frame, like the CameraX analyzer, so an MJPEG viewer joining later is
        // served by this session instead of needing a restart.
        cap.setPreviewFrameCallback { nv21 ->
            mjpegStreamingEncoder?.takeIf { it.hasClients() }?.processNv21Frame(nv21, cap.chosenW, cap.chosenH)
            motionMonitor?.takeIf { it.enabled }?.processNv21Frame(nv21, cap.chosenW, cap.chosenH)
        }
        runningWithEncoderSurface = true   // newPipe always binds the encoder
        runningPreviewProvider = null      // the phone preview is CameraX-only
        backend = cap
        Log.i(TAG, "stream ${camId()} api=camera1 ${cap.chosenW}x${cap.chosenH}")
        notifyScreenModeIfChanged()
    }

    private fun startCameraXBackend(want: Size) {
        // CameraX → ImageAnalysis YUV → encoders + optional Preview on the phone.
        val h264 = h264StreamingEncoder
        var h264SurfaceProvider: Preview.SurfaceProvider? = null
        val encoderKey = encoderSurfaceKey()

        if (h264 != null && wantsEncoderSurface()) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(this)
            val fps = prefs.getString("stream_fps", "30")?.toIntOrNull() ?: 30
            val fpsCoerced = fps.coerceIn(1, 60)
            fun newEncoder(size: Size) = H264HardwareEncoder(
                size.width,
                size.height,
                fpsCoerced,
                mainBitrate(size.width, size.height),
                true // useSurface = true
            ) { d, k, pts -> h264.broadcastH264(d, k, pts) }

            // Encode in the picture's shape (portrait when the camera image is upright portrait).
            // If the encoder rejects that size, fall back to the byte-buffer YUV path, which
            // rotates in software (never to a landscape surface frame, which would make a
            // 90°/270° stream look horizontal). This runs on every camera start, so a rejected
            // size is remembered and must never take MJPEG and snapshots down with it.
            val frame = surfaceEncoderSize(want)
            val enc = try {
                newEncoder(frame)
            } catch (e: Exception) {
                Log.w(TAG, "H.264 encoder rejected ${frame.width}x${frame.height}; falling back to software YUV: ${e.message}")
                encoderSurfaceFailedKey = encoderKey
                null
            }

            if (enc != null) {
                h264.setEncoder(enc)
                streamingServerHelper?.resetH264Wait()

                // Route CameraX frames through a GL pipe so mirror can be applied
                // without restarting the camera (the pipe reads mirror on each frame).
                val pipe = CameraGlPipe(enc.inputSurface!!, enc.width, enc.height, fpsCoerced, standardBuffer = true).also {
                    it.encoderFeed = ::encoderFeedWanted
                    it.mirror = readMirrorPref()
                    it.rotation = quantizedRotation(readRotatePref())
                    it.cropAspect = readFrameAspect()
                    it.start()
                    cameraXGlPipe = it
                    attachScreenOutput(it)
                }

                h264SurfaceProvider = Preview.SurfaceProvider { request ->
                    val surface = pipe.inputSurface
                    if (surface != null && surface.isValid) {
                        // Render at the resolution CameraX negotiated rather than the pipe's
                        // placeholder buffer size, so the selected resolution is what gets captured.
                        pipe.setCameraBufferSize(request.resolution.width, request.resolution.height)
                        Log.i(TAG, "Providing CameraX H.264 surface via GL pipe (${request.resolution}, mirror=${pipe.mirror})")
                        enc.hasSurfaceBeenProvided = true
                        request.provideSurface(surface, ContextCompat.getMainExecutor(this)) { result ->
                            Log.i(TAG, "CameraX H.264 surface released by CameraX (result code: ${result.resultCode})")
                        }
                    } else {
                        request.willNotProvideSurface()
                    }
                }
            } else {
                h264.setEncoder(null)
            }
        } else if (h264 != null) {
            // Fall back to YUV mode immediately (previous method)
            h264.setEncoder(null)
        }

        // The encoder surface takes the camera output the screen preview would need (see
        // screenPreviewSuppressed), so the preview only rides along when it isn't bound.
        val showScreenPreview = h264SurfaceProvider == null && currentSurfaceProvider != null
        runningWithEncoderSurface = h264SurfaceProvider != null
        runningPreviewProvider = if (showScreenPreview) currentSurfaceProvider else null
        backend = CameraXCapture(
            this, this, frontFacing, selectedCameraId, want,
            if (showScreenPreview) currentSurfaceProvider else null,
            h264SurfaceProvider,
            onEncoderSurfaceFallback = {
                Log.i(TAG, "CameraX SurfaceProvider fallback triggered: switching H.264 to software YUV mode")
                h264?.setEncoder(null)
                if (runningWithEncoderSurface) {
                    // Don't ask this lens and size for the encoder surface again (that would
                    // restart into the same failure on every viewer change), and let the screen
                    // go back to CameraX's own preview. Posted: we're inside startCamera() here.
                    encoderSurfaceFailedKey = encoderKey
                    runningWithEncoderSurface = false
                    notifyScreenModeIfChanged()
                }
            }
        ) { img ->
            try {
                // Motion detection reads the luma plane without disturbing the encoders' buffers.
                motionMonitor?.processFrame(img)
                cameraXGlPipe?.let { pipe ->
                    pipe.frameWidth = img.width; pipe.frameHeight = img.height
                }
                val recording = localRecorder?.isRecording == true || recordingNeeded
                val activeEncoders = encoders.filter { it.hasClients() }
                if (recording && h264StreamingEncoder != null) {
                    h264StreamingEncoder?.processFrame(img)
                    activeEncoders.filter { it != h264StreamingEncoder }.forEach { it.processFrame(img) }
                } else if (activeEncoders.isNotEmpty()) {
                    activeEncoders.forEach { it.processFrame(img) }
                }
            } catch (e: OutOfMemoryError) {
                Log.e(TAG, "ImageAnalysis OOM — dropping frame: ${e.message}")
                DeviceMemoryHelper.updateMemoryPressure(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
                try { System.gc() } catch (_: Exception) {}
            } finally {
                img.close()
            }
        }.also {
            // Cache the stored zoom/pan/focus first: start() applies them as it binds, instead of
            // clearing the crop and letting the full view show until applyStored() runs.
            try { applyStoredControls(it) } catch (_: Exception) {}
            it.start()
        }
        Log.i(TAG, "stream ${camId()} api=camerax encoderSurface=$runningWithEncoderSurface")
        notifyScreenModeIfChanged()
    }

    private fun stopCamera() {
        // Single choke point for every on-demand release path (last viewer left, preview hidden,
        // stream reconfigured). The torch-off handler clears the flag before calling in, so it is
        // the one caller that can still close a torch-held session.
        if (cameraHeldForTorch) return
        safeStopRecording()
        cameraCloseStartTime = System.currentTimeMillis()
        backend?.stop(); backend = null
        val closeDuration = System.currentTimeMillis() - cameraCloseStartTime
        if (closeDuration > 1000) {
            Log.w(TAG, "Camera close took ${closeDuration}ms — HAL is slow to release resources")
        }
        stopSubStream()   // detach it from the GL pipe while the pipe is still running
        cameraXGlPipe?.stop(); cameraXGlPipe = null
        glPipe?.stop(); glPipe = null
        encoders.forEach { it.stop() }
        // A restart keeps an active motion event going: waking the screen on motion re-binds the
        // camera on some phones, and ending the event there turned the screen straight back off.
        // It still ends if the camera comes back and sees no motion, or never comes back at all.
        motionMonitor?.let { monitor ->
            monitor.onCameraRestart()
            if (monitor.detector.active) {
                motionExpireJob?.cancel()
                motionExpireJob = lifecycleScope.launch(Dispatchers.IO) {
                    kotlinx.coroutines.delay(MotionMonitor.RESTART_HOLD_MS + 1_000L)
                    motionMonitor?.expireIfIdle()
                }
            }
        }
        captureRunning = false
        runningNeedsFrames = false
        runningWithEncoderSurface = false
        runningPreviewProvider = null
        if (!hasActiveClients()) releaseStreamingWakeLock()
    }

    // ---------------- RTSP sub stream ----------------

    /**
     * Runs the RTSP sub stream's own small encoder while a /live/sub viewer is connected and the
     * H.264 picture goes through a GL pipe, which then draws every frame into it too. Without a
     * pipe (byte-buffer capture: front camera, LIMITED devices) the sub stream carries the main
     * encoder's frames instead.
     */
    private fun updateSubStream() {
        val rtsp = rtspServer ?: return
        val h264 = h264StreamingEncoder ?: return
        val pipe = cameraXGlPipe ?: glPipe
        if (pipe == null || !rtsp.hasSubVideoClients()) {
            stopSubStream()
            return
        }
        if (subEncoder != null) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val shortSide = prefs.getString(RtspServer.PREF_SUB_SIZE, null)?.toIntOrNull() ?: RtspServer.DEFAULT_SUB_SIZE
        val fps = (prefs.getString(RtspServer.PREF_SUB_FPS, null)?.toIntOrNull() ?: RtspServer.DEFAULT_SUB_FPS).coerceIn(1, 60)
        val kbps = prefs.getString(RtspServer.PREF_SUB_BITRATE, null)?.toIntOrNull() ?: RtspServer.DEFAULT_SUB_BITRATE_KBPS
        val bitrate = H264HardwareEncoder.clampBitrate(kbps * 1000L)
        val (w, h) = CameraGlPipe.scaledFrame(pipe.width, pipe.height, shortSide)
        val enc = try {
            H264HardwareEncoder(w, h, fps, bitrate, true, RtspServer.SUB_KEYFRAME_INTERVAL_SEC) { d, k, pts ->
                rtsp.onVideoFrame(d, k, pts, RtspStream.SUB)
            }
        } catch (e: Exception) {
            Log.w(TAG, "RTSP sub stream encoder ${w}x$h failed, sub stream carries the main stream: ${e.message}")
            return
        }
        subEncoder = enc
        // Switch the sub stream's source: viewers wait for the new encoder's first keyframe.
        h264.subStreamEncoded = true
        rtsp.resyncVideo(RtspStream.SUB)
        if (!pipe.setSecondaryOutput(enc.inputSurface, w, h, fps)) {
            Log.w(TAG, "RTSP sub stream could not be attached to the GL pipe, sub stream carries the main stream")
            stopSubStream()
            return
        }
        enc.requestKeyFrame()
        Log.i(TAG, "RTSP sub stream ${w}x$h @${fps}fps ${bitrate / 1000}kbps")
    }

    private fun stopSubStream() {
        val enc = subEncoder ?: return
        subEncoder = null
        h264StreamingEncoder?.subStreamEncoded = false
        rtspServer?.resyncVideo(RtspStream.SUB)
        h264StreamingEncoder?.h264HardwareEncoder?.requestKeyFrame()
        (cameraXGlPipe ?: glPipe)?.setSecondaryOutput(null)
        enc.stop()
    }

    private fun readMirrorPref(): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val id = camId()
        if (id == null) return false
        val phys = id.substringAfter(':', id)
        return when {
            prefs.contains("mirror_$id") -> prefs.getString("mirror_$id", null)?.toBoolean() ?: false
            prefs.contains("mirror_$phys") -> prefs.getString("mirror_$phys", null)?.toBoolean() ?: false
            else -> false
        }
    }

    /** Per-camera rotate= knob (token then physical id fallback). Consumers apply their own
     *  quantisation: the byte-buffer H.264 encoder snaps to 90° (YUV rotate cost) and the GL pipe
     *  only acts on 90° multiples. Returns the raw stored angle. */
    private fun readRotatePref(): Int {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val id = camId() ?: return 0
        val phys = id.substringAfter(':', id)
        return when {
            prefs.contains("camera_rotate_$id") -> prefs.getInt("camera_rotate_$id", 0)
            prefs.contains("camera_rotate_$phys") -> prefs.getInt("camera_rotate_$phys", 0)
            else -> 0
        }
    }

    /**
     * The surface encoder's frame follows the picture's shape (rotate= and the frame shape), so a
     * change that resizes it needs a new encoder (the byte-buffer encoder resizes itself per
     * frame). Applies to both the CameraX and Camera1 GL pipes. Not while recording: restarting
     * the camera would end the recording.
     */
    private fun restartIfSurfaceEncoderSizeChanged() {
        val current = h264StreamingEncoder?.h264HardwareEncoder ?: return
        val camera1Pipe = glPipe
        val pipe = cameraXGlPipe ?: camera1Pipe
        if (pipe == null || localRecorder?.isRecording == true) return
        val cameraSize = if (camera1Pipe != null && camera1Pipe.frameWidth > 0 && camera1Pipe.frameHeight > 0) {
            Size(camera1Pipe.frameWidth, camera1Pipe.frameHeight)
        } else {
            desiredSize()
        }
        val target = surfaceEncoderSize(cameraSize)
        if (target.width != current.width || target.height != current.height) debouncedStartCamera()
    }

    /** Quantise a rotation to the nearest 90°, matching the H.264 byte-buffer encoder's snapping
     *  (the raw value is persisted verbatim for the MJPEG pipeline, which rotates arbitrary angles). */
    private fun quantizedRotation(angle: Int): Int {
        val norm = ((angle % 360) + 360) % 360
        return ((norm + 45) / 90 * 90) % 360
    }

    /** Surface-mode encoder + GL pipe, used by Camera1 H.264. [cameraSize] is the size Camera1
     *  produces; the encoder is sized to the picture's shape after the manual rotate= control. */
    private fun newPipe(cameraSize: Size): CameraGlPipe {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val fps = prefs.getString("stream_fps", "30")?.toIntOrNull() ?: 30
        val fpsCoerced = fps.coerceIn(1, 60)
        val frame = surfaceEncoderSize(cameraSize)
        val enc = H264HardwareEncoder(frame.width, frame.height, fpsCoerced, mainBitrate(frame.width, frame.height), true) { d, k, pts -> h264StreamingEncoder?.broadcastH264(d, k, pts) }
        h264StreamingEncoder?.setEncoder(enc)
        streamingServerHelper?.resetH264Wait()
        return CameraGlPipe(enc.inputSurface!!, frame.width, frame.height, fpsCoerced).also {
            it.encoderFeed = ::encoderFeedWanted
            it.mirror = readMirrorPref()
            it.rotation = quantizedRotation(readRotatePref())
            it.cropAspect = readFrameAspect()
            it.start()
            // Camera1 renders at [cameraSize]; the pipe crops and turns that frame into [frame].
            it.setCameraBufferSize(cameraSize.width, cameraSize.height)
            glPipe = it
            attachScreenOutput(it)
        }
    }

    private fun applyStored(b: CaptureBackend) {
        val p = PreferenceManager.getDefaultSharedPreferences(this)
        // The torch is device-level, not per-camera, so it is restored here rather than with the
        // per-camera controls (and never before the camera has started).
        if (p.getString(PREF_CAMERA_TORCH, "off") == "on") {
            b.setTorch(true)
            // The active lens may not own the flash unit (ultra-wide/depth); anchor the torch to
            // the flash-capable rear camera instead so a lens switch never strands the state.
            if (!b.hasFlashUnit) setDeviceTorch(true)
        }
        applyStoredControls(b)
    }

    /**
     * Per-camera exposure, zoom, focus and pan. Also called on a CameraX backend before it
     * starts: the values are only cached then, and the backend applies them right after it
     * binds, so the first frames already have the zoom and pan crop. Without that, a restart
     * shows the full, unzoomed view until [applyStored] catches up.
     */
    private fun applyStoredControls(b: CaptureBackend) {
        val p = PreferenceManager.getDefaultSharedPreferences(this)
        val id = camId()
        val phys = id.substringAfter(':', id)
        // Prefer token-specific prefs, fallback to physical id prefs
        val exposure = when {
            p.contains("exposure_$id") -> p.getString("exposure_$id", null)
            p.contains("exposure_$phys") -> p.getString("exposure_$phys", null)
            else -> null
        }
        exposure?.toIntOrNull()?.let { b.setExposure(it) }

        val zoom = when {
            p.contains("zoom_$id") -> p.getString("zoom_$id", null)
            p.contains("zoom_$phys") -> p.getString("zoom_$phys", null)
            else -> null
        }
        zoom?.toFloatOrNull()?.let { b.setZoom(it) }

        val focus = when {
            p.contains("focus_$id") -> p.getString("focus_$id", null)
            p.contains("focus_$phys") -> p.getString("focus_$phys", null)
            else -> null
        }
        focus?.toFloatOrNull()?.let { b.setManualFocus(it) }

        applyImageTuning(b)
        applyPan(b)
    }

    /** Stored noise reduction and sharpening for the current camera, pushed to [b]. */
    private fun applyImageTuning(b: CaptureBackend) {
        val p = PreferenceManager.getDefaultSharedPreferences(this)
        val id = camId()
        b.setImageTuning(
            CameraTuning.read(p, CameraTuning.NOISE_REDUCTION_PREFIX, id),
            CameraTuning.read(p, CameraTuning.SHARPENING_PREFIX, id),
        )
    }

    /** Per-camera pan as "x,y" in viewer directions (token then physical id fallback); (0, 0) if unset. */
    private fun readPanPref(): Pair<Float, Float> {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val id = camId()
        val phys = id.substringAfter(':', id)
        val raw = when {
            prefs.contains("pan_$id") -> prefs.getString("pan_$id", null)
            prefs.contains("pan_$phys") -> prefs.getString("pan_$phys", null)
            else -> null
        } ?: return 0f to 0f
        val parts = raw.split(',')
        val x = parts.getOrNull(0)?.toFloatOrNull()?.takeIf { it.isFinite() } ?: 0f
        val y = parts.getOrNull(1)?.toFloatOrNull()?.takeIf { it.isFinite() } ?: 0f
        return x.coerceIn(-1f, 1f) to y.coerceIn(-1f, 1f)
    }

    /** Sends the stored pan to [b], converted from the viewer's directions to the sensor's axes. */
    private fun applyPan(b: CaptureBackend?) {
        b ?: return
        val (vx, vy) = readPanPref()
        val (sx, sy) = viewerPanToSensor(vx, vy, quantizedRotation(readRotatePref()), readMirrorPref())
        b.setPan(sx, sy)
    }

    /** Rear camera id that owns the flash unit (usually the main lens). Auxiliary rear lenses on
     *  multi-camera phones often report no flash unit, yet physically share this one. */
    private fun flashAnchorCameraId(): String? = try {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        cm.cameraIdList.firstOrNull { id ->
            try {
                val ch = cm.getCameraCharacteristics(id)
                ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    ch.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_FRONT
            } catch (_: Exception) { false }
        }
    } catch (_: Exception) { null }

    /**
     * Torch through [CameraManager.setTorchMode] — works with NO camera session open, so it keeps
     * the LED lit while a flash-less lens (ultra-wide/depth) is streaming or while the camera
     * restarts between lens switches. Returns false if the platform rejected it.
     */
    private fun setDeviceTorch(on: Boolean): Boolean {
        deviceTorchOn = try {
            val id = flashAnchorCameraId() ?: return false
            (getSystemService(Context.CAMERA_SERVICE) as CameraManager).setTorchMode(id, on)
            on
        } catch (e: Exception) {
            // Releasing the device torch while the camera session owns the flash
            // is expected to fail with CAMERA_IN_USE — not a real error.
            val msg = e.message ?: ""
            if (!( !on && msg.contains("CAMERA_IN_USE"))) {
                Log.w(TAG, "device torch($on): $msg")
            }
            false
        }
        return deviceTorchOn
    }

    /**
     * Going idle (last viewer left, no on-phone preview)? Hand the torch to the device channel
     * BEFORE/AS the streaming session closes: [CameraManager.setTorchMode] needs no camera open,
     * so a page reload or preview-off no longer takes the LED down with the session. The post-start
     * verifier ([scheduleVerifyTorchRestored]) reclaims it for the next stream.
     */
    private fun bridgeTorchAcrossIdle() {
        if (hasActiveClients() || currentSurfaceProvider != null) return
        if (PreferenceManager.getDefaultSharedPreferences(this)
                .getString(PREF_CAMERA_TORCH, "off") != "on") return
        setDeviceTorch(true)
    }

    /**
     * Torch restoration is best-effort at start time — enableTorch can fail while the HAL is still
     * settling after a bind, and opening any camera can strip a device-channel torch. Re-check
     * briefly and re-apply until it sticks, the user toggles it off, or the camera stops again.
     */
    private fun scheduleVerifyTorchRestored() {
        if (PreferenceManager.getDefaultSharedPreferences(this)
                .getString(PREF_CAMERA_TORCH, "off") != "on") {
            if (deviceTorchOn) setDeviceTorch(false)
            return
        }
        torchVerifyJob?.cancel()
        torchVerifyJob = lifecycleScope.launch(Dispatchers.Main) {
            // enableTorch reports failure ASYNC via its future (which flips getTorch() back to
            // false), so the state must survive several consecutive checks before it is trusted.
            var confirmed = 0
            repeat(16) {
                kotlinx.coroutines.delay(250)
                if (!captureRunning) return@launch
                val b = backend
                when (PreferenceManager.getDefaultSharedPreferences(this@StreamingService)
                        .getString(PREF_CAMERA_TORCH, "off")) {
                    "on" -> if (b?.hasFlashUnit == true) {
                        if (b.getTorch()) {
                            confirmed++
                            if (confirmed == 1) {
                                // Session owns the LED now; drop any lingering device-channel
                                // claim so the two mechanisms can't fight over one flash unit.
                                if (deviceTorchOn) setDeviceTorch(false)
                            } else if (confirmed >= 4) {
                                return@launch
                            }
                        } else {
                            confirmed = 0
                            b.setTorch(true)
                        }
                    } else {
                        // Device channel has no queryable state; re-arm through the settle window
                        // in case the framework stripped it while a camera was opening.
                        confirmed++
                        setDeviceTorch(true)
                        if (confirmed >= 8) return@launch
                    }
                    "off" -> {
                        if (deviceTorchOn) setDeviceTorch(false)
                        return@launch
                    }
                    else -> return@launch
                }
            }
        }
    }

    // ---------------- snapshot (full resolution) ----------------

    /**
     * Full-resolution JPEG into RAM. [cameraId] is a Camera2 id ("0","1",…) or "front"/"back".
     *  - already live on that camera → video snapshot (takePicture during the stream, no interruption).
     *  - other camera, or camera off → start it (even with no live viewers), capture, then restore the
     *    original stream / stop (single HAL: one camera open at a time).
     * The whole pipeline is bounded by [SNAPSHOT_DEADLINE_MS] so a request can never hang the caller.
     * A stale photo is never served: a failed capture only falls back to the last capture if that
     * capture is still fresh ([SNAPSHOT_CACHE_MAX_AGE_MS]).
     */
    fun snapshot(cameraId: String): ByteArray? {
        synchronized(snapLock) {
            snapshotInProgress = true
            try {
                val deadline = System.currentTimeMillis() + SNAPSHOT_DEADLINE_MS
                val target = resolveCamera(cameraId) ?: (frontFacing to selectedCameraId)
                val targetFront = target.first
                val targetCameraId = target.second
                val key = if (targetFront) "front" else "back"
                // Android is refusing the camera and a retry is queued: opening it again for this
                // snapshot would only be refused too (and Home Assistant asks every few seconds).
                if (cameraAccessRetryJob?.isActive == true) return freshCached(key)
                val hadViewers = hasActiveClients() || currentSurfaceProvider != null
                val prefs = PreferenceManager.getDefaultSharedPreferences(this)
                // "stream": the frame the camera is already producing for the stream (same size and
                // look as the stream); "max": a full-resolution still from the HAL.
                val matchStream = prefs.getString("snapshot_res_${targetCameraId ?: key}", "max") == "stream"

                // Falls back to a full still when no usable stream frame turns up in time.
                fun shootFrom(b: CaptureBackend): ByteArray? =
                    (if (matchStream) streamFrameJpeg(b, key, deadline) else null)
                        ?: captureFrom(b, key, deadline)

                // Switch to the target camera, capture, then restore the original stream / stop.
                fun captureViaRebind(): ByteArray? {
                    val orig = frontFacing
                    val origCameraId = selectedCameraId
                    selectCamera(targetFront, targetCameraId)
                    switchAndWait(force = true, deadline)   // starts the camera even with no live viewers
                    val jpeg = backend?.let { shootFrom(it) }
                    frontFacing = orig
                    selectedCameraId = origCameraId
                    launchMain {
                        if (hadViewers) startCamera() else {
                            stopCamera()
                            // The snapshot's temporary session may have stripped the idle torch.
                            bridgeTorchAcrossIdle()
                        }
                    }
                    return jpeg ?: freshCached(key)
                }

                val sameCamera = targetFront == frontFacing && targetCameraId == selectedCameraId
                // A viewer joining or leaving restarts the live camera, leaving [backend] null for a
                // few seconds. Wait that out and shoot from the restarted session: a rebind here
                // would restart the camera twice more (once to capture, once to restore) and cut
                // every viewer's feed each time.
                if (sameCamera) awaitCameraRestart(deadline)
                val live = backend
                if (live != null && sameCamera) {
                    if (matchStream) {
                        // Cheapest first: the JPEG just sent to MJPEG viewers. Only trusted while
                        // fresh, since with no MJPEG viewers nothing is being encoded.
                        mjpegStreamingEncoder?.lastFrameFresh(SNAPSHOT_STREAM_FRESH_MS)?.let { return it }
                    }
                    // A CameraX backend bound but delivering no analysis frames can't take a still
                    // either (ImageCapture shares the same dead session). Give a fresh bind a moment
                    // for its first frame (healthy devices frame within ~1s); if none ever arrives the
                    // session is broken — remember it and rebind via startCamera() so it falls back to
                    // Camera1 before capturing.
                    if (live is CameraXCapture && !live.hasProducedFrame) {
                        if (isCamera2Unusable(prefs)) {
                            // Known-broken camera: go straight to Camera1, no grace wait.
                            return captureViaRebind()
                        }
                        var waited = 0L
                        while (!live.hasProducedFrame && !live.accessBlocked && backend === live &&
                            waited < CAMERAX_FRAME_GRACE_MS && System.currentTimeMillis() < deadline) {
                            try { Thread.sleep(100) } catch (_: Exception) {}
                            waited += 100
                        }
                        // Android refused the camera: Camera2 isn't at fault and a rebind would be
                        // refused too.
                        if (live.accessBlocked) return freshCached(key)
                        var now = backend
                        if (now == null) { awaitCameraRestart(deadline); now = backend }
                        if (live.hasProducedFrame || (now != null && now !== live)) {
                            // Framing, or a restart swapped in a newer session: shoot from the
                            // current backend.
                            return shootFrom(now ?: live) ?: freshCached(key)
                        }
                        // Ran out of request time before the grace period did: that says nothing
                        // about Camera2, so don't flag the camera or force a rebind.
                        if (waited < CAMERAX_FRAME_GRACE_MS) return freshCached(key)
                        markCamera2Unusable(prefs)
                        return captureViaRebind()
                    }
                    return shootFrom(live) ?: freshCached(key)
                }
                return captureViaRebind()
            } finally {
                snapshotInProgress = false
            }
        }
    }

    /**
     * Blocks (bounded by [deadlineMs]) while a camera restart is pending or running and no backend
     * is up yet. Returns at once when the camera is simply idle, so a snapshot with nothing
     * streaming still goes on to open the camera itself.
     */
    private fun awaitCameraRestart(deadlineMs: Long) {
        while (backend == null && (cameraMutex.isLocked || pendingStartJob?.isActive == true) &&
            System.currentTimeMillis() < deadlineMs) {
            try { Thread.sleep(100) } catch (_: Exception) { return }
        }
    }

    /** Last good capture for [key], but only if it is still fresh enough to count as "now". */
    private fun freshCached(key: String): ByteArray? =
        snapCache[key]?.takeIf { System.currentTimeMillis() - it.atMs <= SNAPSHOT_CACHE_MAX_AGE_MS }?.jpeg

    /** camera= argument. Accepts "front"/"back"/"toggle" or a Camera2 id ("0","1",…). */
    private fun resolveCamera(value: String): Pair<Boolean, String?>? = when {
        value.equals("front", true) -> true to firstCameraIdForFacing(true)
        value.equals("back", true) -> false to firstCameraIdForFacing(false)
        value.equals("toggle", true) -> {
            val front = !frontFacing
            front to firstCameraIdForFacing(front)
        }
        else -> try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val token = parseCameraToken(value)

            // If the logical ID is not in the camera list, it might be a physical ID
            // Try to find which logical camera it belongs to
            val actualLogicalId = if (cm.cameraIdList.contains(token.logicalId)) {
                token.logicalId
            } else {
                // Search for the logical camera that has this physical ID
                cm.cameraIdList.firstOrNull { logicalId ->
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            cm.getCameraCharacteristics(logicalId).physicalCameraIds.contains(token.logicalId)
                        } else false
                    } catch (_: Throwable) { false }
                } ?: token.logicalId
            }

            if (cm.cameraIdList.contains(actualLogicalId)) {
                val ch = cm.getCameraCharacteristics(actualLogicalId)
                val actualPhysicalId = if (token.physicalId != null) {
                    token.physicalId
                } else if (actualLogicalId != token.logicalId) {
                    // The original value was a physical ID, use it as the physical ID
                    token.logicalId
                } else {
                    null
                }

                val hasPhysicalCameraIds = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    ch.physicalCameraIds.contains(actualPhysicalId)
                if (actualPhysicalId != null && !hasPhysicalCameraIds) {
                    null
                } else if (!canProduceImages(cm, ch, actualPhysicalId)) {
                    // Depth/mono helper sensor: hidden from the lens list, refuse it here too.
                    null
                } else {
                    // On older devices, the physical camera is also a top-level camera ID;
                    // use it directly so CameraX can open it without physical-camera routing.
                    val finalCameraId = if (actualPhysicalId != null && cm.cameraIdList.contains(actualPhysicalId)) {
                        actualPhysicalId
                    } else if (actualPhysicalId != null) {
                        "$actualLogicalId:$actualPhysicalId"
                    } else {
                        actualLogicalId
                    }
                    when (ch.get(CameraCharacteristics.LENS_FACING)) {
                        CameraCharacteristics.LENS_FACING_FRONT -> true to finalCameraId
                        CameraCharacteristics.LENS_FACING_BACK -> false to finalCameraId
                        else -> null
                    }
                }
            } else {
                null
            }
        } catch (_: Throwable) { null }
    }

    /**
     * "Match stream" snapshot: the newest frame [live] has already delivered, rendered exactly as
     * MJPEG viewers see it (stream size, rotate, scale, contrast, mirror). No HAL still request, so
     * the stream is never disturbed. A session that just started gets [SNAPSHOT_SETTLE_MS] for
     * auto-exposure first. Null if no usable frame arrives within [SNAPSHOT_STREAM_WAIT_MS].
     */
    private fun streamFrameJpeg(live: CaptureBackend, key: String, deadlineMs: Long): ByteArray? {
        val renderer = mjpegStreamingEncoder ?: return null
        val until = minOf(deadlineMs, System.currentTimeMillis() + SNAPSHOT_STREAM_WAIT_MS)
        while (backend === live) {
            val first = live.firstFrameAtMs
            val frame = if (first > 0L) live.latestFrame(SNAPSHOT_STREAM_FRESH_MS) else null
            if (frame != null && frame.atMs - first >= SNAPSHOT_SETTLE_MS) {
                return try {
                    renderer.renderJpeg(frame.nv21, frame.width, frame.height).also {
                        snapCache[key] = CachedSnapshot(it, System.currentTimeMillis())
                    }
                } catch (e: OutOfMemoryError) {
                    Log.e(TAG, "stream snapshot OOM")
                    null
                } catch (e: Exception) {
                    Log.e(TAG, "stream snapshot: ${e.message}")
                    null
                }
            }
            if (System.currentTimeMillis() >= until) break
            try { Thread.sleep(50) } catch (_: Exception) { break }
        }
        Log.w(TAG, "No usable stream frame for snapshot; taking a full still instead")
        return null
    }

    /** Take one still from [b] (the backend autofocuses internally). Blocks the caller on a latch. */
    private fun captureFrom(b: CaptureBackend, key: String, deadlineMs: Long): ByteArray? {
        // A capture can fail transiently (camera mid-restart, another still's restore rebind still
        // running, HAL briefly busy). Retry cheaply until the deadline rather than giving up on the
        // first miss, and always capture from the CURRENT backend — a restart/fallback can swap it
        // mid-snapshot, and a stale released instance can only fail.
        var result: ByteArray? = null
        while (System.currentTimeMillis() < deadlineMs) {
            val target = backend ?: b
            val latch = CountDownLatch(1)
            val out = arrayOfNulls<ByteArray>(1)
            launchMain { target.captureStill { out[0] = it; latch.countDown() } }
            val remaining = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(100L)
            try { latch.await(remaining, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
            result = out[0]?.let { rotateSnapshot(it, readRotatePref(), readFrameAspect()) }
            if (result != null) break
            try { Thread.sleep(150) } catch (_: Exception) {}
        }
        result?.let {
            val maxSize = DeviceMemoryHelper.maxSnapshotBytes(this@StreamingService)
            if (it.size <= maxSize) {
                snapCache[key] = CachedSnapshot(it, System.currentTimeMillis())
            } else {
                Log.w(TAG, "Snapshot too large to cache (${it.size} bytes > $maxSize), skipping cache")
            }
        }
        return result
    }

    /**
     * Turn a still's pixels by the manual rotate= setting, then cut it to the frame shape
     * ([aspect], null for the full picture) around its centre. EXIF is not touched, so the image
     * carries no orientation tag telling a viewer to rotate it on top of the manual angle.
     */
    private fun rotateSnapshot(jpeg: ByteArray, degrees: Int, aspect: Double?): ByteArray {
        val angle = ((degrees % 360) + 360) % 360
        if (angle == 0 && aspect == null) return jpeg
        return try {
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
            try {
                val matrix = Matrix().apply { postRotate(angle.toFloat()) }
                val turned = if (angle == 0) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
                // The still is already turned here, so the crop is measured with no rotation.
                val crop = FrameCrop.region(turned.width, turned.height, 0, aspect)
                val rotated = if (crop.width == turned.width && crop.height == turned.height) turned else
                    Bitmap.createBitmap(turned, crop.x, crop.y, crop.width, crop.height).also {
                        if (turned !== bmp && it !== turned) turned.recycle()
                    }
                try {
                    if (rotated === bmp) return jpeg
                    val out = ByteArrayOutputStream(jpeg.size)
                    try {
                        rotated.compress(Bitmap.CompressFormat.JPEG, 95, out)
                        out.toByteArray()
                    } finally { out.close() }
                } finally { if (rotated !== bmp) rotated.recycle() }
            } finally { bmp.recycle() }
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "snapshot rotate OOM")
            try { System.gc() } catch (_: Exception) {}
            jpeg
        } catch (e: Exception) {
            Log.e(TAG, "snapshot rotate: ${e.message}")
            jpeg
        }
    }

    /** Restart the camera on the new facing and wait until the backend is bound + 3A converges. */
    private fun switchAndWait(force: Boolean, deadlineMs: Long) {
        val l = CountDownLatch(1); launchMain { startCamera(force); l.countDown() }
        try { l.await((deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L), TimeUnit.MILLISECONDS) } catch (_: Exception) {}
        var n = 0; while (n < 40 && backend?.ready != true && System.currentTimeMillis() < deadlineMs) {
            try { Thread.sleep(100) } catch (_: Exception) {}; n++
        }
        // Let auto AE/AWB converge on the fresh camera. The front sensor is far slower in low light
        // (under-converged = blue/dark), so give it longer; the back locks quickly. Never exceed the deadline.
        val convergeMs = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
        if (convergeMs > 0) {
            try { Thread.sleep(minOf(convergeMs, if (frontFacing) 2500 else 700)) } catch (_: Exception) {}
        }
    }

    // ---------------- controls ----------------

    /**
     * GET /?<key>=<value> (proxied as /api/video/control):
     *   torch=on|off|toggle   focus_distance=<0..1|-1>
     *   exposure=<ev>   zoom=<ratio>
     *   camera=<id>|front|back|toggle   resolution=WxH   api=auto|camerax|camera1
     */
    /** Last accepted client timestamp per control key. */
    private val controlTimestamps = HashMap<String, Long>()

    /** True unless [ts] is older-or-equal to the last one accepted for [key] (0 = no ordering info). */
    private fun acceptControl(key: String, ts: Long): Boolean {
        if (ts == 0L) return true
        if (ts <= (controlTimestamps[key] ?: 0L)) return false
        controlTimestamps[key] = ts
        return true
    }

    // Synchronized so the timestamp check and the (async) dispatch stay ordered per request.
    @Synchronized
    private fun handleRemoteControl(key: String, value: String, ts: Long = 0L) {
        if (!acceptControl(key, ts)) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        // Use the stored camera preference key when persisting per-camera settings so
        // reads from getStreamSettings() (which uses the saved `camera_id`) match.
        val storedCameraPref = prefs.getString(PREF_CAMERA_ID, null)
        val id = storedCameraPref ?: camId()
        // physical id fallback (if id is "logical:physical" this extracts physical)
        val physicalId = id?.substringAfter(':', id ?: "") ?: ""
        when (key) {
            "torch" -> {
                val current = backend?.getTorch()
                    ?: (prefs.getString(PREF_CAMERA_TORCH, "off") == "on")
                val next = when (value.lowercase()) {
                    "on" -> true
                    "off" -> false
                    "toggle" -> !current
                    else -> return
                }
                // Persist before opening the camera: applyStored() reads this pref while the
                // backend is being set up, which is what makes the torch survive the camera
                // restarts that happen every time a stream starts or stops.
                prefs.edit().putString(PREF_CAMERA_TORCH, if (next) "on" else "off").apply()
                launchMain {
                    if (next && !captureRunning) {
                        // Nothing is streaming, so there is no backend to talk to. Open the camera
                        // just for the torch and record that this session is ours to close.
                        cameraHeldForTorch = true
                        startCamera(force = true)
                    }
                    backend?.setTorch(next)
                    // The active lens may not own the flash unit (ultra-wide/depth) — drive the
                    // torch through the flash-capable rear camera instead so it still lights.
                    // On "off" always clear the device channel too: a lens switch can have moved
                    // the torch between mechanisms.
                    if (backend?.hasFlashUnit != true || !next) setDeviceTorch(next)
                    if (!next && cameraHeldForTorch) {
                        cameraHeldForTorch = false
                        if (!hasActiveClients() && currentSurfaceProvider == null) stopCamera()
                    }
                }
            }
            "exposure" -> {
                val ev = value.toIntOrNull() ?: return
                prefs.edit().putString("exposure_$id", ev.toString()).apply()
                if (physicalId.isNotBlank() && physicalId != id) prefs.edit().putString("exposure_$physicalId", ev.toString()).apply()
                launchMain { backend?.setExposure(ev) }
            }
            "zoom" -> {
                val z = value.toFloatOrNull() ?: return
                val zStr = String.format(Locale.US, "%.1f", z)
                prefs.edit().putString("zoom_$id", zStr).apply()
                if (physicalId.isNotBlank() && physicalId != id) prefs.edit().putString("zoom_$physicalId", zStr).apply()
                launchMain { backend?.setZoom(z) }
            }
            "pan" -> {
                // "x,y" in -1..1 on the picture as viewers see it: +x right, +y down
                val parts = value.split(',')
                val x = parts.getOrNull(0)?.trim()?.toFloatOrNull()?.takeIf { it.isFinite() } ?: return
                val y = parts.getOrNull(1)?.trim()?.toFloatOrNull()?.takeIf { it.isFinite() } ?: return
                val pStr = String.format(Locale.US, "%.3f,%.3f", x.coerceIn(-1f, 1f), y.coerceIn(-1f, 1f))
                prefs.edit().putString("pan_$id", pStr).apply()
                if (physicalId.isNotBlank() && physicalId != id) prefs.edit().putString("pan_$physicalId", pStr).apply()
                launchMain { applyPan(backend) }
            }
            "focus_distance" -> {
                val f = value.toFloatOrNull() ?: return
                if (f < 0f) {
                    prefs.edit().remove("focus_$id").apply()
                    if (physicalId.isNotBlank() && physicalId != id) prefs.edit().remove("focus_$physicalId").apply()
                } else {
                    prefs.edit().putString("focus_$id", f.coerceIn(0f, 1f).toString()).apply()
                    if (physicalId.isNotBlank() && physicalId != id) prefs.edit().putString("focus_$physicalId", f.coerceIn(0f, 1f).toString()).apply()
                }
                launchMain { backend?.setManualFocus(f) }
            }
            "snapshot_res" -> {
                if (value == "max" || value == "stream") {
                    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
                    val sid = camId()
                    if (sid != null) {
                        prefs.edit().putString("snapshot_res_$sid", value).apply()
                        val phys = sid.substringAfter(':', sid)
                        if (phys.isNotBlank() && phys != sid) prefs.edit().putString("snapshot_res_$phys", value).apply()
                    }
                }
            }
            "camera" -> {
                val keepTorchOn = backend?.getTorch() == true
                val target = resolveCamera(value) ?: return
                selectCamera(target.first, target.second)
                // Save the original value (e.g. "1:3") so the dropdown can match it;
                // selectedCameraId may be the bare physical ID (e.g. "3") used by CameraX.
                // Persist the canonical camera id (what camId() will return) so per-camera
                // preferences are stored/loaded under the same key format.
                prefs.edit()
                    .putString(PREF_CAMERA_ID, camId())
                    .apply()
                launchMain {
                    if (captureRunning) {
                        debouncedStartCamera(force = true)
                        if (keepTorchOn) backend?.setTorch(true)
                    }
                }
            }
            "resolution" -> {
                when {
                    value in listOf("low", "medium", "high") -> {
                        // A preset only takes effect when no explicit size is selected, so clear
                        // any saved WxH; otherwise desiredSize() would keep using the old size.
                        prefs.edit()
                            .putString("camera_resolution", value)
                            .putString("stream_res", "auto")
                            .apply()
                        debouncedStartCamera()
                    }
                    value == "auto" || value == "max" -> {
                        prefs.edit().putString("stream_res", "auto").apply()
                        debouncedStartCamera()
                    }
                    else -> {
                        val m = Regex("^(\\d+)x(\\d+)$").find(value) ?: return
                        val w = m.groupValues[1].toIntOrNull()
                        val h = m.groupValues[2].toIntOrNull()
                        if (w == null || h == null || w <= 0 || h <= 0) return
                        // Store the normalised size the stream will actually use, so /info.json
                        // reports exactly what the user selected.
                        prefs.edit().putString("stream_res", "${w}x${h}").apply()
                        debouncedStartCamera()
                    }
                }
            }
            // RTSP sub stream and audio settings. The RTSP server reads them when a viewer
            // connects, so a change applies to the next connection (as the old Settings screen did).
            "rtsp_audio" -> {
                if (value.equals("true", true) || value.equals("false", true)) {
                    prefs.edit().putBoolean(RtspServer.PREF_AUDIO, value.toBoolean()).apply()
                }
            }
            "rtsp_sub_size" -> {
                val n = value.toIntOrNull()
                if (n != null && n in listOf(240, 360, 480, 720)) {
                    prefs.edit().putString(RtspServer.PREF_SUB_SIZE, n.toString()).apply()
                }
            }
            "rtsp_sub_fps" -> {
                val n = value.toIntOrNull()
                if (n != null && n in listOf(10, 15, 20, 30)) {
                    prefs.edit().putString(RtspServer.PREF_SUB_FPS, n.toString()).apply()
                }
            }
            "rtsp_sub_bitrate" -> {
                val n = value.toIntOrNull()
                if (n != null && n in listOf(300, 500, 800, 1200, 2000)) {
                    prefs.edit().putString(RtspServer.PREF_SUB_BITRATE, n.toString()).apply()
                }
            }
            "rotate" -> {
                val angle = value.toIntOrNull() ?: return
                // normalize to 0..359
                val norm = ((angle % 360) + 360) % 360
                // Persist rotate per-camera
                prefs.edit().putInt("camera_rotate_$id", norm).apply()
                if (physicalId.isNotBlank() && physicalId != id) prefs.edit().putInt("camera_rotate_$physicalId", norm).apply()
                // H.264 only supports 90° steps (the raw value is persisted verbatim for the MJPEG
                // pipeline, which rotates arbitrary angles). Apply the quantised value live to the
                // surface-mode GL pipes so they snap to the same steps the byte-buffer encoder uses.
                val q = quantizedRotation(norm)
                glPipe?.rotation = q
                cameraXGlPipe?.rotation = q
                // The pan is stored in viewer directions, so a turn changes which sensor edge it
                // points at.
                launchMain { applyPan(backend) }
                restartIfSurfaceEncoderSizeChanged()
            }
            "frame_shape" -> {
                if (value !in FrameCrop.SHAPES) return
                prefs.edit().putString("${FrameCrop.PREF_PREFIX}$id", value).apply()
                if (physicalId.isNotBlank() && physicalId != id) prefs.edit().putString("${FrameCrop.PREF_PREFIX}$physicalId", value).apply()
                val aspect = FrameCrop.aspect(value)
                // The GL pipes crop live; MJPEG and the byte-buffer encoder read the pref per frame.
                glPipe?.cropAspect = aspect
                cameraXGlPipe?.cropAspect = aspect
                restartIfSurfaceEncoderSizeChanged()
            }
            "scale" -> {
                // Persist scale per-camera (string like "1.0")
                prefs.edit().putString("stream_scale_$id", value).apply()
                if (physicalId.isNotBlank() && physicalId != id) prefs.edit().putString("stream_scale_$physicalId", value).apply()
            }
            "contrast" -> {
                // Persist contrast per-camera
                prefs.edit().putString("camera_contrast_$id", value).apply()
                if (physicalId.isNotBlank() && physicalId != id) prefs.edit().putString("camera_contrast_$physicalId", value).apply()
            }
            "mirror" -> {
                if (value in listOf("true", "false")) {
                    prefs.edit().putString("mirror_$id", value).apply()
                    if (physicalId.isNotBlank() && physicalId != id) prefs.edit().putString("mirror_$physicalId", value).apply()
                    val enabled = value == "true"
                    glPipe?.mirror = enabled
                    cameraXGlPipe?.mirror = enabled
                    launchMain { applyPan(backend) }   // a flip swaps left and right
                }
            }
            "api" -> {
                if (value in listOf("auto", "camerax", "camera1")) {
                    prefs.edit().putString("capture_api", value).apply()
                    // Explicitly choosing CameraX again re-tests every camera (clears the remembered
                    // per-camera "Camera2 session never configures" flags).
                    if (value != "camera1") clearCamera2Unusable(prefs)
                    debouncedStartCamera()
                }
            }
            MotionMonitor.PREF_ENABLED -> {
                val enabled = when (value.lowercase()) {
                    "true", "on", "1" -> true
                    "false", "off", "0" -> false
                    else -> return
                }
                prefs.edit().putBoolean(MotionMonitor.PREF_ENABLED, enabled).apply()
                motionMonitor?.onSettingsChanged()
                // The still bitrate only applies while motion detection is on.
                applyMainBitrate()
                if (!enabled) {
                    // Turning motion detection off also ends any motion clip immediately.
                    motionStopJob?.cancel()
                    motionStopJob = null
                    val recorder = localRecorder
                    if (recorder?.isRecording == true && recorder.trigger == LocalRecorder.Trigger.MOTION) {
                        lifecycleScope.launch(Dispatchers.IO) { stopRecording() }
                    }
                }
                launchMain {
                    if (enabled) {
                        if (captureRunning) debouncedStartCamera() else startCameraIfNeeded()
                    } else if (localRecorder?.isRecording != true &&
                        !encoders.any { it.hasClients() } && currentSurfaceProvider == null) {
                        // Motion was the only frame consumer: release the camera again.
                        stopCamera()
                        bridgeTorchAcrossIdle()
                    }
                }
            }
            StreamBitrate.PREF_QUALITY -> {
                if (!StreamBitrate.isQualityValue(value)) return
                prefs.edit().putString(StreamBitrate.PREF_QUALITY, value).apply()
                applyMainBitrate()
            }
            StreamBitrate.PREF_STILL -> {
                if (!StreamBitrate.isStillValue(value)) return
                prefs.edit().putString(StreamBitrate.PREF_STILL, value).apply()
                applyMainBitrate()
            }
            "noise_reduction", "sharpening" -> {
                if (value !in CameraTuning.CHOICES) return
                val prefix = if (key == "noise_reduction") CameraTuning.NOISE_REDUCTION_PREFIX else CameraTuning.SHARPENING_PREFIX
                prefs.edit().putString("$prefix$id", value).apply()
                if (physicalId.isNotBlank() && physicalId != id) prefs.edit().putString("$prefix$physicalId", value).apply()
                launchMain { backend?.let { applyImageTuning(it) } }
            }
            MotionMonitor.PREF_WAKE_SCREEN -> {
                val wake = when (value.lowercase()) {
                    "true", "on", "1" -> true
                    "false", "off", "0" -> false
                    else -> return
                }
                // MainActivity listens for this key and blacks out or restores the screen.
                prefs.edit().putBoolean(MotionMonitor.PREF_WAKE_SCREEN, wake).apply()
            }
            MotionMonitor.PREF_RECORD -> {
                val record = when (value.lowercase()) {
                    "true", "on", "1" -> true
                    "false", "off", "0" -> false
                    else -> return
                }
                prefs.edit().putBoolean(MotionMonitor.PREF_RECORD, record).apply()
                if (record) {
                    // Motion already in progress gets a clip right away instead of waiting for the
                    // next trigger.
                    if (motionEnabled() && motionMonitor?.detector?.active == true) {
                        lifecycleScope.launch(Dispatchers.IO) { startMotionRecordingIfNeeded() }
                    }
                } else {
                    // Switching to events only ends any motion clip now. Manual recordings stay.
                    motionStopJob?.cancel()
                    motionStopJob = null
                    val recorder = localRecorder
                    if (recorder?.isRecording == true && recorder.trigger == LocalRecorder.Trigger.MOTION) {
                        lifecycleScope.launch(Dispatchers.IO) { stopRecording() }
                    }
                }
            }
            MotionMonitor.PREF_SENSITIVITY -> {
                val sensitivity = value.toIntOrNull()?.coerceIn(1, 10) ?: return
                prefs.edit().putString(MotionMonitor.PREF_SENSITIVITY, sensitivity.toString()).apply()
            }
            MotionMonitor.PREF_STOP_DELAY -> {
                val delay = value.toIntOrNull()?.coerceIn(0, MotionMonitor.MAX_STOP_DELAY) ?: return
                prefs.edit().putString(MotionMonitor.PREF_STOP_DELAY, delay.toString()).apply()
            }
            RecordingsHelper.PREF_RETENTION_DAYS -> {
                // Saving the pref fires retentionPrefListener, which runs the purge right away.
                val days = RecordingsHelper.parseRetentionDays(value) ?: return
                prefs.edit().putString(RecordingsHelper.PREF_RETENTION_DAYS, days.toString()).apply()
            }
        }

        // Delegate to encoders for codec-specific controls
        encoders.forEach { encoder ->
            if (encoder.handleRemoteControl(key, value)) {
                return // Command was handled by an encoder
            }
        }
    }


    // ---------------- local recording ----------------

    fun startRecording(trigger: LocalRecorder.Trigger = LocalRecorder.Trigger.MANUAL): RecordingResponse {
        synchronized(recordingLock) {
            if (localRecorder?.isRecording == true) return Triple(false, "409 Conflict",
                """{"error":"already_recording","message":"Recording is already in progress","uri":"${localRecorder?.recordingLocation() ?: ""}"}"""
            )

            // Make the camera deliver frames and initialize the H.264 encoder even with no viewers
            // connected; cleared once localRecorder takes over (or the start fails).
            recordingNeeded = true

            // Ensure camera and H.264 encoder are started on demand. Motion detection counts as an
            // active client, so checking hasActiveClients() alone would skip the restart needed to
            // create the H.264 encoder for a motion-triggered recording.
            var enc = h264StreamingEncoder?.h264HardwareEncoder
            if (!captureRunning || enc == null) {
                val latch = CountDownLatch(1)
                launchMain {
                    startCamera(force = true)
                    latch.countDown()
                }
                try { latch.await(3, TimeUnit.SECONDS) } catch (_: Exception) {}
            }

            var attempts = 0
            while (enc == null && attempts < 100) {
                try { Thread.sleep(100) } catch (_: Exception) {}
                enc = h264StreamingEncoder?.h264HardwareEncoder
                attempts++
            }

            if (enc == null) {
                recordingNeeded = false
                restoreNoViewerCameraState()
                return Triple(false, "503 Service Unavailable",
                    """{"error":"no_encoder","message":"Failed to initialize H.264 encoder"}"""
                )
            }

            return try {
                val recorder = LocalRecorder(this, enc.width, enc.height, trigger)
                recorder.start()
                enc.onRecordFrame = { bytes, isKey, pts -> recorder.feedFrame(bytes, isKey, pts) }
                // Any recording runs at the full stream quality, even while nothing moves.
                enc.setBitrate(mainBitrate(enc.width, enc.height, still = false))
                enc.requestKeyFrame()
                localRecorder = recorder
                recordingNeeded = false
                Triple(true, "201 Created", recorder.statusJson())
            } catch (e: Exception) {
                Log.e(TAG, "startRecording failed", e)
                recordingNeeded = false
                restoreNoViewerCameraState()
                Triple(false, "500 Internal Server Error",
                    """{"error":"start_failed","message":"${e.message?.replace("\"", "'") ?: "unknown error"}"}"""
                )
            }
        }
    }

    fun stopRecording(): RecordingResponse {
        synchronized(recordingLock) {
            val recorder = localRecorder ?: return Triple(false, "409 Conflict",
                """{"error":"not_recording","message":"No recording is in progress"}"""
            )
            return try {
                if (recorder.trigger == LocalRecorder.Trigger.MOTION) {
                    motionStopJob?.cancel()
                    motionStopJob = null
                }
                h264StreamingEncoder?.h264HardwareEncoder?.onRecordFrame = null
                val finalStatus = recorder.statusJson()
                recorder.stop()
                localRecorder = null
                applyMainBitrate()

                // If no remote network streaming clients are connected, update camera state
                if (!encoders.any { it.hasClients() }) {
                    restoreNoViewerCameraState()
                }
                Triple(true, "200 OK", finalStatus)
            } catch (e: Exception) {
                Log.e(TAG, "stopRecording failed", e)
                localRecorder = null
                Triple(false, "500 Internal Server Error",
                    """{"error":"stop_failed","message":"${e.message?.replace("\"", "'") ?: "unknown error"}"}"""
                )
            }
        }
    }

    fun getRecordingStatus(): String {
        return localRecorder?.statusJson()
            ?: """{"recording":false}"""
    }

    /** Motion true starts a motion clip; motion false schedules the auto-stop after the set delay. */
    private fun handleMotionRecording(active: Boolean) {
        if (active) {
            motionStopJob?.cancel()
            motionStopJob = null
            lifecycleScope.launch(Dispatchers.IO) { startMotionRecordingIfNeeded() }
        } else {
            scheduleMotionRecordingStop()
        }
    }

    private fun motionRecordsClips(): Boolean = motionMonitor?.recordClips == true

    private fun startMotionRecordingIfNeeded() {
        // Events-only mode: ONVIF and the relay already got the motion event, so the phone itself
        // records nothing.
        if (!motionEnabled() || !motionRecordsClips() || localRecorder?.isRecording == true) return
        val (ok, status, body) = startRecording(LocalRecorder.Trigger.MOTION)
        if (!ok) {
            Log.w(TAG, "Motion recording failed to start: $status $body")
            return
        }
        // Motion detection or clip recording may have been turned off, or motion cleared, while
        // the camera/encoder was starting. In all cases the clip should not linger.
        if (!motionEnabled() || !motionRecordsClips()) {
            stopRecording()
        } else if (motionMonitor?.detector?.active != true) {
            scheduleMotionRecordingStop()
        }
    }

    private fun scheduleMotionRecordingStop() {
        val recorder = localRecorder
        if (recorder?.isRecording != true || recorder.trigger != LocalRecorder.Trigger.MOTION) return
        motionStopJob?.cancel()
        val delaySec = motionMonitor?.stopDelaySeconds ?: MotionMonitor.DEFAULT_STOP_DELAY
        motionStopJob = lifecycleScope.launch(Dispatchers.IO) {
            if (delaySec > 0) kotlinx.coroutines.delay(delaySec * 1000L)
            val current = localRecorder
            if (current?.isRecording == true &&
                current.trigger == LocalRecorder.Trigger.MOTION &&
                motionMonitor?.detector?.active != true) {
                stopRecording()
            }
        }
    }

    /**
     * Bring the camera back to the no-viewer baseline: fully stop it when nothing else needs it,
     * or keep/restart it in preview-only mode when the on-phone preview surface is attached.
     * Does nothing while network streaming clients are still connected.
     */
    private fun restoreNoViewerCameraState() {
        if (encoders.any { it.hasClients() }) return
        // Motion detection needs the camera to keep delivering frames with no viewer connected.
        // Stopping here (e.g. after a motion clip auto-stops) would end detection until the next
        // client connects, so leave the running pipeline alone.
        if (motionEnabled()) return
        launchMain {
            if (currentSurfaceProvider != null) {
                debouncedStartCamera()
            } else {
                stopCamera()
            }
        }
    }

    /** Safely stops any active recording (used in stopCamera/onDestroy safety nets). */
    private fun safeStopRecording() {
        try {
            h264StreamingEncoder?.h264HardwareEncoder?.onRecordFrame = null
            localRecorder?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "safeStopRecording: ${e.message}")
        } finally {
            localRecorder = null
        }
    }

    private fun generateRandomPassword(): String {
        val r = SecureRandom()
        val all = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        return (1..12).map { all[r.nextInt(all.length)] }.joinToString("")
    }
}
