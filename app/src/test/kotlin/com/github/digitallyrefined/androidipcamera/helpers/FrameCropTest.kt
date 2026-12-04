package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FrameCropTest {
    @Test
    fun `parses shapes and ignores unknown values`() {
        assertNull(FrameCrop.aspect("full"))
        assertNull(FrameCrop.aspect(null))
        assertNull(FrameCrop.aspect("2:1"))
        assertNull(FrameCrop.aspect("abc"))
        assertEquals(1.0, FrameCrop.aspect("1:1")!!, 1e-9)
        assertEquals(16.0 / 9, FrameCrop.aspect("16:9")!!, 1e-9)
        assertEquals(3.0 / 4, FrameCrop.aspect("3:4")!!, 1e-9)
    }

    @Test
    fun `full picture keeps the whole frame`() {
        assertEquals(FrameCrop.Region(0, 0, 1920, 1080), FrameCrop.region(1920, 1080, 0, null))
        // Already the requested shape.
        assertEquals(FrameCrop.Region(0, 0, 1920, 1080), FrameCrop.region(1920, 1080, 0, 16.0 / 9))
    }

    @Test
    fun `square from a landscape frame keeps the middle`() {
        assertEquals(FrameCrop.Region(420, 0, 1080, 1080), FrameCrop.region(1920, 1080, 0, 1.0))
    }

    @Test
    fun `square from a portrait frame keeps the middle`() {
        assertEquals(FrameCrop.Region(0, 420, 1080, 1080), FrameCrop.region(1080, 1920, 0, 1.0))
    }

    @Test
    fun `shape is measured after the rotate control`() {
        // 1920x1080 turned 90 degrees shows as 1080 wide by 1920 tall, so a 4:3 picture is 1080
        // by 810 on screen. The viewer's height runs along the frame's width, so the frame keeps
        // 810 of its 1920 columns and all 1080 rows.
        val r = FrameCrop.region(1920, 1080, 90, 4.0 / 3)
        assertEquals(FrameCrop.Region(554, 0, 810, 1080), r)
        // Same at 270, and an odd angle snaps to the nearest quarter turn.
        assertEquals(r, FrameCrop.region(1920, 1080, 270, 4.0 / 3))
        assertEquals(r, FrameCrop.region(1920, 1080, 100, 4.0 / 3))
        // Upright 4:3 from 16:9 trims the sides instead.
        assertEquals(FrameCrop.Region(240, 0, 1440, 1080), FrameCrop.region(1920, 1080, 180, 4.0 / 3))
    }

    @Test
    fun `tall shapes from a landscape frame`() {
        assertEquals(FrameCrop.Region(656, 0, 608, 1080), FrameCrop.region(1920, 1080, 0, 9.0 / 16))
    }

    @Test
    fun `offsets and sizes are always even`() {
        for (w in listOf(640, 642, 1280, 1920, 1080, 720)) for (h in listOf(480, 360, 1080, 1920, 1440)) {
            for (rot in listOf(0, 90, 180, 270)) for (shape in FrameCrop.SHAPES) {
                val r = FrameCrop.region(w, h, rot, FrameCrop.aspect(shape))
                assertEquals(0, r.x % 2); assertEquals(0, r.y % 2)
                assertEquals(0, r.width % 2); assertEquals(0, r.height % 2)
                assert(r.x + r.width <= w && r.y + r.height <= h) { "$r outside ${w}x$h" }
            }
        }
    }

    @Test
    fun `crops an NV21 frame`() {
        // 4x4 frame: luma values 0..15 row by row, chroma rows [100,101,102,103] and [104..107].
        val w = 4; val h = 4
        val src = ByteArray(w * h * 3 / 2) { i -> if (i < w * h) i.toByte() else (100 + i - w * h).toByte() }
        val r = FrameCrop.Region(2, 0, 2, 4)
        val dst = ByteArray(r.width * r.height * 3 / 2)
        FrameCrop.cropSemiPlanar(src, w, h, r, dst)
        val expected = byteArrayOf(
            2, 3, 6, 7, 10, 11, 14, 15,   // right half of each luma row
            102, 103, 106, 107,           // matching chroma pairs
        )
        assertArrayEquals(expected, dst)
    }
}
