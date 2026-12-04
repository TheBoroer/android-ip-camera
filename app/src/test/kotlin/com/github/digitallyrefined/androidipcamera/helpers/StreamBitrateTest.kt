package com.github.digitallyrefined.androidipcamera.helpers

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamBitrateTest {
    @Test
    fun `auto scales with the frame size`() {
        assertEquals(6_998_400L, StreamBitrate.autoBps(1080, 1080))
        assertEquals(12_441_600L, StreamBitrate.autoBps(1920, 1080))
        assertEquals(6_998_400L, StreamBitrate.targetBps(1080, 1080, null, null, still = false))
    }

    @Test
    fun `a fixed quality ignores the frame size`() {
        assertEquals(3_000_000L, StreamBitrate.targetBps(1080, 1080, 3_000, null, still = false))
        assertEquals(3_000_000L, StreamBitrate.targetBps(1920, 1080, 3_000, null, still = false))
    }

    @Test
    fun `still rate applies only while still`() {
        assertEquals(1_000_000L, StreamBitrate.targetBps(1080, 1080, 4_000, 1_000, still = true))
        assertEquals(4_000_000L, StreamBitrate.targetBps(1080, 1080, 4_000, 1_000, still = false))
        // Off: still makes no difference.
        assertEquals(4_000_000L, StreamBitrate.targetBps(1080, 1080, 4_000, null, still = true))
        // Auto quality with a still rate.
        assertEquals(500_000L, StreamBitrate.targetBps(1080, 1080, null, 500, still = true))
    }

    @Test
    fun `still rate never raises the bitrate`() {
        assertEquals(1_000_000L, StreamBitrate.targetBps(1080, 1080, 1_000, 2_000, still = true))
        // Auto at a small size is below 2 Mbps: 640x360 is about 1.4 Mbps.
        assertEquals(1_382_400L, StreamBitrate.targetBps(640, 360, null, 2_000, still = true))
    }

    @Test
    fun `only offered values are accepted`() {
        assertTrue(StreamBitrate.isQualityValue("auto"))
        assertTrue(StreamBitrate.isQualityValue("3000"))
        assertFalse(StreamBitrate.isQualityValue("3001"))
        assertFalse(StreamBitrate.isQualityValue("off"))
        assertFalse(StreamBitrate.isQualityValue(""))
        assertTrue(StreamBitrate.isStillValue("off"))
        assertTrue(StreamBitrate.isStillValue("700"))
        assertFalse(StreamBitrate.isStillValue("auto"))
        assertFalse(StreamBitrate.isStillValue("12000"))
        assertNull(StreamBitrate.parseQuality("auto"))
        assertNull(StreamBitrate.parseStill(null))
    }

    @Test
    fun `settings read back from prefs, unknown values fall back`() {
        val prefs = MapPrefs()
        assertEquals("auto", StreamBitrate.qualitySetting(prefs))
        assertEquals("off", StreamBitrate.stillSetting(prefs))
        prefs.values[StreamBitrate.PREF_QUALITY] = "2000"
        prefs.values[StreamBitrate.PREF_STILL] = "500"
        assertEquals("2000", StreamBitrate.qualitySetting(prefs))
        assertEquals(500, StreamBitrate.stillRate(prefs))
        prefs.values[StreamBitrate.PREF_QUALITY] = "999999"
        assertEquals("auto", StreamBitrate.qualitySetting(prefs))
    }
}

class CameraTuningTest {
    @Test
    fun `settings map to camera2 modes`() {
        assertEquals(0, CameraTuning.camera2Mode("off"))
        assertEquals(1, CameraTuning.camera2Mode("fast"))
        assertEquals(2, CameraTuning.camera2Mode("high"))
        assertNull(CameraTuning.camera2Mode("default"))
        assertNull(CameraTuning.camera2Mode("max"))
        assertNull(CameraTuning.camera2Mode(null))
    }

    @Test
    fun `available modes become settings, extra camera2 modes dropped`() {
        assertEquals(listOf("off", "fast", "high"), CameraTuning.settingsFor(intArrayOf(0, 1, 2)))
        // 3 (minimal) and 4 (zero shutter lag) have no setting here.
        assertEquals(listOf("fast", "high"), CameraTuning.settingsFor(intArrayOf(1, 2, 3, 4)))
        assertNull(CameraTuning.settingsFor(null))
    }

    @Test
    fun `reads the camera token first, then its physical id`() {
        val prefs = MapPrefs()
        assertEquals("default", CameraTuning.read(prefs, CameraTuning.NOISE_REDUCTION_PREFIX, "0"))
        prefs.values["noise_reduction_2"] = "high"
        assertEquals("high", CameraTuning.read(prefs, CameraTuning.NOISE_REDUCTION_PREFIX, "0:2"))
        prefs.values["noise_reduction_0:2"] = "off"
        assertEquals("off", CameraTuning.read(prefs, CameraTuning.NOISE_REDUCTION_PREFIX, "0:2"))
        prefs.values["sharpening_0"] = "bogus"
        assertEquals("default", CameraTuning.read(prefs, CameraTuning.SHARPENING_PREFIX, "0"))
        assertEquals("default", CameraTuning.read(prefs, CameraTuning.SHARPENING_PREFIX, null))
    }
}

/** Read-only in-memory prefs: just enough for helpers that look up strings. */
internal class MapPrefs : SharedPreferences {
    val values = mutableMapOf<String, Any?>()
    override fun getAll(): MutableMap<String, *> = values
    override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        values[key] as? MutableSet<String> ?: defValues
    override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
    override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
    override fun contains(key: String?): Boolean = values.containsKey(key)
    override fun edit(): SharedPreferences.Editor = throw UnsupportedOperationException()
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
}
