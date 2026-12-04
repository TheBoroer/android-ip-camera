package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Date

class RecordingsHelperTest {
    @Test
    fun `accepts plain recording file names`() {
        assertTrue(RecordingsHelper.isValidFileName("ipcam_20260821_093000.mp4"))
        assertTrue(RecordingsHelper.isValidFileName("clip (1).mp4"))
        assertTrue(RecordingsHelper.isValidFileName("a+b&c.mp4"))
    }

    @Test
    fun `rejects path traversal and separators`() {
        assertFalse(RecordingsHelper.isValidFileName("../secret.txt"))
        assertFalse(RecordingsHelper.isValidFileName("foo/bar.mp4"))
        assertFalse(RecordingsHelper.isValidFileName("foo\\bar.mp4"))
        assertFalse(RecordingsHelper.isValidFileName("/etc/passwd"))
        assertFalse(RecordingsHelper.isValidFileName(".."))
        assertFalse(RecordingsHelper.isValidFileName("."))
    }

    @Test
    fun `rejects blank names and control characters`() {
        assertFalse(RecordingsHelper.isValidFileName(""))
        assertFalse(RecordingsHelper.isValidFileName("   "))
        assertFalse(RecordingsHelper.isValidFileName("bad\u0000name.mp4"))
        assertFalse(RecordingsHelper.isValidFileName("bad\r\nInjected-Header: 1"))
    }

    @Test
    fun `normalizes nested recording paths`() {
        assertEquals("", RecordingsHelper.normalizeRelativePath(null))
        assertEquals("", RecordingsHelper.normalizeRelativePath(""))
        assertEquals("2026", RecordingsHelper.normalizeRelativePath("2026"))
        assertEquals("2026/11/09", RecordingsHelper.normalizeRelativePath("2026/11/09"))
        assertEquals("2026/11/09", RecordingsHelper.normalizeRelativePath("2026/11/09/"))
        assertEquals("2026/11/09/clip.mp4", RecordingsHelper.normalizeRelativePath("2026/11/09/clip.mp4"))
    }

    @Test
    fun `rejects unsafe relative paths`() {
        assertNull(RecordingsHelper.normalizeRelativePath("/2026/11/09"))
        assertNull(RecordingsHelper.normalizeRelativePath("../secret.mp4"))
        assertNull(RecordingsHelper.normalizeRelativePath("2026/../../secret.mp4"))
        assertNull(RecordingsHelper.normalizeRelativePath("2026\\11\\09\\clip.mp4"))
        assertNull(RecordingsHelper.normalizeRelativePath("2026/11/09/bad\u0000name.mp4"))
    }

    @Test
    fun `parses retention days`() {
        assertEquals(0, RecordingsHelper.parseRetentionDays("0"))
        assertEquals(30, RecordingsHelper.parseRetentionDays(" 30 "))
        assertEquals(3650, RecordingsHelper.parseRetentionDays("3650"))
        assertNull(RecordingsHelper.parseRetentionDays(null))
        assertNull(RecordingsHelper.parseRetentionDays(""))
        assertNull(RecordingsHelper.parseRetentionDays("-1"))
        assertNull(RecordingsHelper.parseRetentionDays("3651"))
        assertNull(RecordingsHelper.parseRetentionDays("7 days"))
    }

    private fun localDate(year: Int, month: Int, day: Int, hour: Int = 12): Date =
        Calendar.getInstance().apply {
            clear()
            set(year, month - 1, day, hour, 0)
        }.time

    @Test
    fun `retention cutoff keeps the last N days`() {
        // 30 days before Nov 17: the Oct 18 folder is kept, Oct 17 and older go.
        assertEquals("20261018", RecordingsHelper.retentionCutoff(localDate(2026, 11, 17), 30))
        assertEquals("20261116", RecordingsHelper.retentionCutoff(localDate(2026, 11, 17, 0), 1))
    }

    @Test
    fun `retention cutoff crosses month and year boundaries`() {
        assertEquals("20261225", RecordingsHelper.retentionCutoff(localDate(2027, 1, 1), 7))
        assertEquals("20280229", RecordingsHelper.retentionCutoff(localDate(2028, 3, 1), 1))
    }
}
