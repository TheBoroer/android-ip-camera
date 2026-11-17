package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class YuvRotationTest {

    @Test
    fun `quarter turn is clockwise, left column becomes top row`() {
        // 4x2 NV21: Y rows [1 2 3 4] and [5 6 7 8], then two chroma pairs (V,U).
        val src = bytes(1, 2, 3, 4, 5, 6, 7, 8, 10, 11, 20, 21)
        val dst = ByteArray(src.size)

        YuvRotation.rotateSemiPlanar(src, 4, 2, 90, false, dst)

        // 2x4 result: rows [5 1] [6 2] [7 3] [8 4]; chroma pairs stacked, order kept.
        assertArrayEquals(bytes(5, 1, 6, 2, 7, 3, 8, 4, 10, 11, 20, 21), dst)
    }

    @Test
    fun `mirror flips the source before turning`() {
        val src = bytes(1, 2, 3, 4, 5, 6, 7, 8, 10, 11, 20, 21)
        val dst = ByteArray(src.size)

        YuvRotation.rotateSemiPlanar(src, 4, 2, 90, true, dst)

        // Mirrored source rows [4 3 2 1] [8 7 6 5], then turned clockwise.
        assertArrayEquals(bytes(8, 4, 7, 3, 6, 2, 5, 1, 20, 21, 10, 11), dst)
    }

    @Test
    fun `semi-planar matches reference for every turn and mirror`() {
        for ((w, h) in SIZES) for (rotation in TURNS) for (mirror in listOf(false, true)) {
            val src = randomFrame(w, h)
            val dst = ByteArray(src.size)
            YuvRotation.rotateSemiPlanar(src, w, h, rotation, mirror, dst)
            assertArrayEquals("${w}x$h rot=$rotation mirror=$mirror", reference(src, w, h, rotation, mirror, planar = false), dst)
        }
    }

    @Test
    fun `planar matches reference for every turn and mirror`() {
        for ((w, h) in SIZES) for (rotation in TURNS) for (mirror in listOf(false, true)) {
            val src = randomFrame(w, h)
            val dst = ByteArray(src.size)
            YuvRotation.rotatePlanar(src, w, h, rotation, mirror, dst)
            assertArrayEquals("${w}x$h rot=$rotation mirror=$mirror", reference(src, w, h, rotation, mirror, planar = true), dst)
        }
    }

    @Test
    fun `four quarter turns give back the original frame`() {
        val (w, h) = 70 to 38
        val src = randomFrame(w, h)
        var cur = src
        var cw = w
        var ch = h
        repeat(4) {
            val next = ByteArray(src.size)
            YuvRotation.rotateSemiPlanar(cur, cw, ch, 90, false, next)
            cur = next
            cw = ch.also { ch = cw }
        }
        assertArrayEquals(src, cur)
    }

    @Test
    fun `angles are normalized`() {
        val (w, h) = 6 to 4
        val src = randomFrame(w, h)
        val a = ByteArray(src.size)
        val b = ByteArray(src.size)
        YuvRotation.rotateSemiPlanar(src, w, h, -90, false, a)
        YuvRotation.rotateSemiPlanar(src, w, h, 270, false, b)
        assertArrayEquals(b, a)
        YuvRotation.rotateSemiPlanar(src, w, h, 450, false, a)
        YuvRotation.rotateSemiPlanar(src, w, h, 90, false, b)
        assertArrayEquals(b, a)
    }

    @Test
    fun `only quarter turns are accepted`() {
        assertTrue(YuvRotation.isQuarterTurn(270))
        assertTrue(YuvRotation.isQuarterTurn(-90))
        assertFalse(YuvRotation.isQuarterTurn(45))
        assertTrue(YuvRotation.swapsSides(90))
        assertFalse(YuvRotation.swapsSides(180))
        val src = randomFrame(4, 2)
        try {
            YuvRotation.rotateSemiPlanar(src, 4, 2, 45, false, ByteArray(src.size))
            throw AssertionError("45 degrees should be rejected")
        } catch (_: IllegalArgumentException) {
        }
    }

    /**
     * Independent forward mapping: send every source pixel to where a clockwise turn (after an
     * optional left-right mirror) puts it, rather than looking sources up like the code under test.
     */
    private fun reference(src: ByteArray, w: Int, h: Int, rotation: Int, mirror: Boolean, planar: Boolean): ByteArray {
        val turn = ((rotation % 360) + 360) % 360
        val out = ByteArray(src.size)
        fun plane(srcOff: Int, pw: Int, ph: Int, bpp: Int) {
            val dw = if (turn == 90 || turn == 270) ph else pw
            for (y in 0 until ph) for (x in 0 until pw) {
                val mx = if (mirror) pw - 1 - x else x
                val (ox, oy) = when (turn) {
                    90 -> (ph - 1 - y) to mx
                    180 -> (pw - 1 - mx) to (ph - 1 - y)
                    270 -> y to (pw - 1 - mx)
                    else -> mx to y
                }
                for (b in 0 until bpp) out[srcOff + (oy * dw + ox) * bpp + b] = src[srcOff + (y * pw + x) * bpp + b]
            }
        }
        val ySize = w * h
        plane(0, w, h, 1)
        if (planar) {
            plane(ySize, w / 2, h / 2, 1)
            plane(ySize + (w / 2) * (h / 2), w / 2, h / 2, 1)
        } else {
            plane(ySize, w / 2, h / 2, 2)
        }
        return out
    }

    private fun randomFrame(w: Int, h: Int): ByteArray =
        Random(w * 31 + h).nextBytes(w * h + 2 * (w / 2) * (h / 2))

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private companion object {
        val TURNS = listOf(0, 90, 180, 270)
        // Small frames, plus ones bigger than a tile and not a multiple of it.
        val SIZES = listOf(2 to 2, 4 to 2, 6 to 4, 70 to 38, 96 to 64)
    }
}
