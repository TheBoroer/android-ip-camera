package com.github.digitallyrefined.androidipcamera.helpers

import android.content.SharedPreferences

/**
 * Target bitrate of the main H.264 stream (everything except the RTSP sub stream: viewers,
 * RTSP/ONVIF, recordings).
 *
 * "Stream quality" ([PREF_QUALITY]) is either [AUTO], which scales with the frame size
 * (w * h * 6 bits per second, about 7 Mbps at 1080x1080), or a fixed rate from [QUALITY_KBPS].
 *
 * "Bitrate when still" ([PREF_STILL]) is a lower rate used while motion detection sees nothing
 * moving. Phone encoders treat their target as the rate to spend, not a ceiling: a still but grainy
 * scene uses the whole target re-encoding sensor noise. Dropping the target between motion events
 * and raising it when motion starts makes the bitrate follow what is happening.
 */
object StreamBitrate {
    const val PREF_QUALITY = "stream_bitrate"
    const val PREF_STILL = "stream_still_bitrate"
    const val AUTO = "auto"
    const val OFF = "off"

    /** Fixed stream qualities offered, in kbps (besides [AUTO]). */
    val QUALITY_KBPS = listOf(12_000, 8_000, 6_000, 4_000, 3_000, 2_000, 1_500, 1_000)

    /** Rates offered for "bitrate when still", in kbps (besides [OFF]). */
    val STILL_KBPS = listOf(2_000, 1_500, 1_000, 700, 500)

    /** The [AUTO] rate for a [width]x[height] frame, before the encoder's own limits. */
    fun autoBps(width: Int, height: Int): Long = width.toLong() * height * 6

    /** A stored or requested stream quality: one of [QUALITY_KBPS], or null for [AUTO]. */
    fun parseQuality(raw: String?): Int? = raw?.trim()?.toIntOrNull()?.takeIf { it in QUALITY_KBPS }

    /** A stored or requested still rate: one of [STILL_KBPS], or null for [OFF]. */
    fun parseStill(raw: String?): Int? = raw?.trim()?.toIntOrNull()?.takeIf { it in STILL_KBPS }

    /** True when [raw] is a value the stream quality control accepts. */
    fun isQualityValue(raw: String): Boolean = raw == AUTO || parseQuality(raw) != null

    /** True when [raw] is a value the still bitrate control accepts. */
    fun isStillValue(raw: String): Boolean = raw == OFF || parseStill(raw) != null

    /**
     * Bits per second for a [width]x[height] stream. While [still], a set still rate applies, but
     * never above the full rate (a still rate can't raise the bitrate).
     */
    fun targetBps(width: Int, height: Int, qualityKbps: Int?, stillKbps: Int?, still: Boolean): Long {
        val full = qualityKbps?.let { it * 1000L } ?: autoBps(width, height)
        return if (still && stillKbps != null) minOf(full, stillKbps * 1000L) else full
    }

    fun quality(prefs: SharedPreferences): Int? = parseQuality(prefs.getString(PREF_QUALITY, null))

    fun stillRate(prefs: SharedPreferences): Int? = parseStill(prefs.getString(PREF_STILL, null))

    /** Value reported to the web UI: kbps as text, or [AUTO]. */
    fun qualitySetting(prefs: SharedPreferences): String = quality(prefs)?.toString() ?: AUTO

    /** Value reported to the web UI: kbps as text, or [OFF]. */
    fun stillSetting(prefs: SharedPreferences): String = stillRate(prefs)?.toString() ?: OFF
}
