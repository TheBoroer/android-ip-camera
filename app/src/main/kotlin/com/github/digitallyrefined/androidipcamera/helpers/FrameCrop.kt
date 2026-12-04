package com.github.digitallyrefined.androidipcamera.helpers

import android.content.SharedPreferences
import kotlin.math.roundToInt

/**
 * The per-camera "frame shape" control: trims the picture to a fixed shape (square, 4:3, ...)
 * around its centre. Zoom and pan choose the part of the scene; the shape crops that zoomed view.
 *
 * Shapes are measured on the picture as viewers see it, after the rotate= control. Every output
 * crops the same centred region of the camera frame: the H.264 GL pipe (stream, recordings, sub
 * stream, phone screen), the byte-buffer H.264 encoder, MJPEG, snapshots and motion detection.
 */
object FrameCrop {
    const val PREF_PREFIX = "frame_shape_"
    const val FULL = "full"
    val SHAPES = listOf(FULL, "1:1", "4:3", "3:4", "16:9", "9:16")

    /** A part of a frame, in the frame's own pixels. */
    data class Region(val x: Int, val y: Int, val width: Int, val height: Int)

    /** Width over height of [shape] ("w:h"), or null for the full picture or an unknown value. */
    fun aspect(shape: String?): Double? {
        if (shape == null || shape == FULL || shape !in SHAPES) return null
        val (w, h) = shape.split(':').map { it.toDouble() }
        return w / h
    }

    /** The stored shape for [camId] (its token, then the physical id), or [FULL]. */
    fun readShape(prefs: SharedPreferences, camId: String?): String {
        if (camId == null) return FULL
        val phys = camId.substringAfter(':', camId)
        val stored = when {
            prefs.contains("$PREF_PREFIX$camId") -> prefs.getString("$PREF_PREFIX$camId", null)
            prefs.contains("$PREF_PREFIX$phys") -> prefs.getString("$PREF_PREFIX$phys", null)
            else -> null
        }
        return stored?.takeIf { it in SHAPES } ?: FULL
    }

    fun readAspect(prefs: SharedPreferences, camId: String?): Double? = aspect(readShape(prefs, camId))

    /** The per-camera rotate= angle (token, then physical id), as the encoders read it. */
    fun readRotation(prefs: SharedPreferences, camId: String?): Int {
        if (camId == null) return 0
        val phys = camId.substringAfter(':', camId)
        return when {
            prefs.contains("camera_rotate_$camId") -> prefs.getInt("camera_rotate_$camId", 0)
            prefs.contains("camera_rotate_$phys") -> prefs.getInt("camera_rotate_$phys", 0)
            else -> 0
        }
    }

    /**
     * The centred part of a [width]x[height] camera frame (in its own, unturned orientation) that
     * shows as [aspect] once the picture is turned clockwise by [rotation] (snapped to 90°, like the
     * encoders do). Offsets and sizes are even, because YUV420 chroma covers 2x2 pixels and encoders
     * want even sizes. The whole frame when [aspect] is null.
     */
    fun region(width: Int, height: Int, rotation: Int, aspect: Double?): Region {
        val whole = Region(0, 0, width, height)
        if (aspect == null || aspect <= 0.0 || width < 2 || height < 2) return whole
        val norm = ((rotation % 360) + 360) % 360
        val sideways = ((norm + 45) / 90) % 2 == 1
        // A picture turned on its side shows the frame's height across, so the frame itself
        // needs the inverse shape.
        val frameAspect = if (sideways) 1.0 / aspect else aspect
        val maxW = width - width % 2
        val maxH = height - height % 2
        val w: Int
        val h: Int
        if (width.toDouble() / height > frameAspect) {
            h = maxH
            w = even(height * frameAspect).coerceIn(2, maxW)
        } else {
            w = maxW
            h = even(width / frameAspect).coerceIn(2, maxH)
        }
        if (w == maxW && h == maxH) return whole
        return Region(evenFloor((width - w) / 2), evenFloor((height - h) / 2), w, h)
    }

    /**
     * Copies [r] out of an NV21 (or NV12) frame of [width]x[height] into [dst], which must hold
     * r.width * r.height * 3 / 2 bytes. [r] must have even offsets and sizes (see [region]).
     */
    fun cropSemiPlanar(src: ByteArray, width: Int, height: Int, r: Region, dst: ByteArray) {
        require(r.x % 2 == 0 && r.y % 2 == 0 && r.width % 2 == 0 && r.height % 2 == 0) { "odd crop $r" }
        require(r.x + r.width <= width && r.y + r.height <= height) { "crop $r outside ${width}x$height" }
        require(dst.size >= r.width * r.height * 3 / 2) { "crop buffer too small" }
        var o = 0
        for (row in 0 until r.height) {
            System.arraycopy(src, (r.y + row) * width + r.x, dst, o, r.width)
            o += r.width
        }
        // Interleaved chroma: one row of pairs per two luma rows, same byte width as a luma row.
        val chroma = width * height
        for (row in 0 until r.height / 2) {
            System.arraycopy(src, chroma + (r.y / 2 + row) * width + r.x, dst, o, r.width)
            o += r.width
        }
    }

    private fun even(v: Double): Int = (v / 2).roundToInt() * 2
    private fun evenFloor(v: Int): Int = v - v % 2
}
