package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.util.Log
import androidx.camera.core.ImageProxy
import androidx.preference.PreferenceManager

/**
 * Runs frame-difference motion detection on the frames the streaming service already receives.
 *
 * This is deliberately not an encoder: it produces no video and is independent of the H.264
 * pipeline. When enabled it keeps the camera open (see StreamingService.hasActiveClients()) so
 * motion can be detected with no viewer connected. The resulting motion state is published to the
 * ONVIF server as motion events and used to start/stop motion-triggered recordings.
 */
class MotionMonitor(
    private val context: Context,
    private val onMotion: (Boolean) -> Unit,
) {
    companion object {
        const val PREF_ENABLED = "motion_detection_enabled"
        const val PREF_SENSITIVITY = "motion_sensitivity"
        const val PREF_STOP_DELAY = "motion_record_stop_delay"
        /** Whether motion also records clips on the phone. Off = events only (ONVIF / relay). */
        const val PREF_RECORD = "motion_record_clips"
        /**
         * Whether the phone's screen stays black and lights up only while there is motion (a
         * peephole camera). Off by default. See MainActivity.applyMotionWake.
         */
        const val PREF_WAKE_SCREEN = "motion_wake_screen"
        const val DEFAULT_SENSITIVITY = 5
        const val DEFAULT_STOP_DELAY = 10
        const val MAX_STOP_DELAY = 300
        private const val TAG = "MotionMonitor"
        private const val SAMPLE_INTERVAL_MS = 200L
        /**
         * Motion is ignored this long after the camera (re)starts. On the Samsung A50 exposure
         * settling fired false motion 2-5 s after each restart (screen off/on restarts the camera).
         */
        private const val CAMERA_WARMUP_MS = 6_000L
        /** A motion event ends this long after the last frame that showed motion. */
        const val HOLD_MS = 8_000L
        /** How long an active event outlives a camera restart when no new motion is seen. */
        const val RESTART_HOLD_MS = CAMERA_WARMUP_MS + HOLD_MS
    }

    private val prefs get() = PreferenceManager.getDefaultSharedPreferences(context)
    val detector = MotionDetectorCore(
        sensitivity = { prefs.getString(PREF_SENSITIVITY, "5")?.toIntOrNull() ?: DEFAULT_SENSITIVITY },
        holdMs = HOLD_MS,
        warmupMs = CAMERA_WARMUP_MS,
        onMotion = onMotion,
    )
    @Volatile private var lastSampleMs = 0L

    val enabled get() = prefs.getBoolean(PREF_ENABLED, false)

    /** Defaults to true so existing setups keep recording on motion as before. */
    val recordClips get() = prefs.getBoolean(PREF_RECORD, true)

    /** Seconds to keep recording after motion has cleared (0 = stop immediately). */
    val stopDelaySeconds: Int
        get() = (prefs.getString(PREF_STOP_DELAY, DEFAULT_STOP_DELAY.toString())?.toIntOrNull()
            ?: DEFAULT_STOP_DELAY).coerceIn(0, MAX_STOP_DELAY)

    @Synchronized
    fun processFrame(image: ImageProxy) {
        if (!enabled) return
        // Never let motion analysis take the camera pipeline down with it.
        try {
            val now = System.currentTimeMillis()
            if (now - lastSampleMs < SAMPLE_INTERVAL_MS) return
            lastSampleMs = now
            val plane = image.planes[0]
            // Absolute reads: the encoders may already have moved the buffer's position this frame.
            val buf = plane.buffer
            val limit = buf.limit()
            val crop = image.cropRect
            val shape = shapeRegion(crop.width(), crop.height())
            val offset = (crop.top + shape.y) * plane.rowStride + (crop.left + shape.x) * plane.pixelStride
            detector.process(
                { i -> val idx = offset + i; if (idx < limit) buf.get(idx).toInt() and 0xFF else 0 },
                shape.width, shape.height, plane.rowStride, plane.pixelStride, now
            )
        } catch (e: Exception) {
            Log.w(TAG, "motion frame skipped: ${e.message}")
        }
    }

    /** Camera1 path: NV21 preview frames (luma is the first width*height bytes). */
    @Synchronized
    fun processNv21Frame(nv21: ByteArray, width: Int, height: Int) {
        if (!enabled) return
        try {
            val now = System.currentTimeMillis()
            if (now - lastSampleMs < SAMPLE_INTERVAL_MS) return
            lastSampleMs = now
            val shape = shapeRegion(width, height)
            val offset = shape.y * width + shape.x
            detector.process({ i -> nv21[offset + i].toInt() and 0xFF }, shape.width, shape.height, width, 1, now)
        } catch (e: Exception) {
            Log.w(TAG, "motion frame skipped: ${e.message}")
        }
    }

    /**
     * The part of a [width]x[height] analysis frame that the stream keeps after the frame shape,
     * so motion outside the cropped picture is ignored. Centred like the stream's crop; the
     * analysis frame can have a different aspect than the stream, so the edges are approximate.
     */
    private fun shapeRegion(width: Int, height: Int): FrameCrop.Region {
        val p = prefs
        val camId = p.getString("camera_id", null)
        return FrameCrop.region(width, height, FrameCrop.readRotation(p, camId), FrameCrop.readAspect(p, camId))
    }

    /** Clears the background and ends an active motion event (e.g. motion turned off). */
    @Synchronized
    fun reset() {
        lastSampleMs = 0L
        detector.reset()
    }

    /**
     * The camera is being restarted. Unlike [reset] this keeps an active event going, so a restart
     * caused by the event itself (the screen waking on motion re-binds the camera on some phones)
     * doesn't end it after a second. Call [expireIfIdle] after [RESTART_HOLD_MS] in case frames never
     * resume.
     */
    @Synchronized
    fun onCameraRestart() {
        lastSampleMs = 0L
        detector.restart(System.currentTimeMillis())
    }

    /** Ends an active event that saw no motion for [HOLD_MS] (a camera that stopped sending frames). */
    @Synchronized
    fun expireIfIdle() {
        detector.expireIfIdle(System.currentTimeMillis())
    }

    /** Apply a live setting change: turning motion off also ends any active event. */
    fun onSettingsChanged() {
        if (!enabled) reset()
    }
}
