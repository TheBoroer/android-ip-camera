package com.github.digitallyrefined.androidipcamera.helpers

/**
 * A live camera backend feeding the H.264 encoder, plus a full-resolution still and basic controls.
 *  - CameraXCapture  — the global/modern default (works across phones; ImageAnalysis + ImageCapture).
 *  - Camera1Capture  — legacy fallback reaching 1920×1080 on old HALs where CameraX caps at 720p.
 * The service auto-picks one by hardware level (or a manual override) and talks to it through here.
 */
interface CaptureBackend {
    val width: Int
    val height: Int
    val ready: Boolean get() = true        // CameraX overrides (async bind); Camera1 is ready after start()
    /** Full-resolution JPEG; concurrent with the live stream where the hardware allows. */
    fun captureStill(onJpeg: (ByteArray?) -> Unit)
    /**
     * True only when THIS camera can drive the flash unit. Auxiliary lenses (ultra-wide, depth)
     * report no flash unit on many multi-lens phones — the caller must then route the torch
     * through a flash-capable camera instead of assuming setTorch() did anything.
     */
    val hasFlashUnit: Boolean get() = true
    fun getTorch(): Boolean
    fun setTorch(on: Boolean)
    fun setExposure(ev: Int)
    fun setZoom(ratio: Float)
    /**
     * Moves the zoomed view off-centre. [x] and [y] are in -1f..1f along the sensor's own axes
     * (unrotated, unmirrored): 0 keeps the view centred, ±1 pushes it to that edge of the full
     * field of view. Has no visible effect at or below 1x zoom. Backends that can't move the crop
     * window (Camera1, or HALs with CENTER_ONLY cropping) ignore it.
     */
    fun setPan(x: Float, y: Float) {}
    fun triggerAutoFocus()
    /**
     * Manual focus. [distance] in 0f..1f is a normalized fixed focus distance
     * (0f = far/infinity, 1f = nearest). A negative value returns the camera to
     * continuous autofocus. Backends apply this on a best-effort basis.
     */
    fun setManualFocus(distance: Float)
    /**
     * Camera-side noise reduction and sharpening (see [CameraTuning]): each a setting from
     * [CameraTuning.CHOICES]; [CameraTuning.DEFAULT] leaves the camera's own choice. Modes the lens
     * doesn't list are skipped. Applied live. Backends without these controls (Camera1) ignore it.
     */
    fun setImageTuning(noiseReduction: String, sharpening: String) {}
    /** Wall-clock time of this session's first live frame, or 0 if none has arrived yet. */
    val firstFrameAtMs: Long get() = 0L
    /**
     * A private copy of the newest live frame the camera has already delivered, if it is no older
     * than [maxAgeMs]. Lets a snapshot reuse the running stream instead of asking the HAL for a still.
     */
    fun latestFrame(maxAgeMs: Long): LiveFrame? = null
    fun stop()
}

/** One raw NV21 frame from the live stream, as delivered by the camera (no rotation or mirroring). */
class LiveFrame(val nv21: ByteArray, val width: Int, val height: Int, val atMs: Long)
