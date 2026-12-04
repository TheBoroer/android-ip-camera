package com.github.digitallyrefined.androidipcamera.helpers

import android.content.SharedPreferences

/**
 * Per-camera noise reduction and sharpening, done by the camera itself (Camera2
 * NOISE_REDUCTION_MODE and EDGE_MODE) before the picture reaches any output, so the phone's
 * screen, MJPEG, H.264, recordings and snapshots all get it.
 *
 * A setting is [DEFAULT] (leave the camera's own choice, usually fast) or one of [MODES]. The
 * Camera2 values are the same for both: OFF = 0, FAST = 1, HIGH_QUALITY = 2. Sharpening is what
 * Camera2 calls edge enhancement; it makes grain more visible, so turning it down with noise
 * reduction up gives the smoothest picture.
 */
object CameraTuning {
    const val NOISE_REDUCTION_PREFIX = "noise_reduction_"
    const val SHARPENING_PREFIX = "sharpening_"
    const val DEFAULT = "default"

    /** Index = Camera2 mode value. */
    val MODES = listOf("off", "fast", "high")
    val CHOICES = listOf(DEFAULT) + MODES

    /** Camera2 mode for a setting, or null for [DEFAULT] (and anything unknown). */
    fun camera2Mode(setting: String?): Int? = MODES.indexOf(setting).takeIf { it >= 0 }

    /** Settings a camera supports, from its available Camera2 modes (other modes are dropped). */
    fun settingsFor(available: IntArray?): List<String>? =
        available?.asIterable()?.mapNotNull { MODES.getOrNull(it) }?.distinct()

    /** Stored setting for [camId] (its token, then the physical id after ':'), or [DEFAULT]. */
    fun read(prefs: SharedPreferences, prefix: String, camId: String?): String {
        if (camId == null) return DEFAULT
        val physical = camId.substringAfter(':', camId)
        val raw = listOf(camId, physical)
            .firstNotNullOfOrNull { key -> prefs.getString("$prefix$key", null) }
        return raw?.takeIf { it in CHOICES } ?: DEFAULT
    }
}
