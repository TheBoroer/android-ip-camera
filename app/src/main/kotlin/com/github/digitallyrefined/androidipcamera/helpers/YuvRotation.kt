package com.github.digitallyrefined.androidipcamera.helpers

/**
 * Turns and mirrors YUV 4:2:0 frames held in plain byte arrays. Both the MJPEG encoder and the
 * H.264 byte-buffer encoder use this, so every stream turns the same way, and neither has to go
 * through a Bitmap.
 *
 * Rotation is clockwise in quarter turns, matching Matrix.postRotate and the GL pipe. [mirror]
 * flips the source left-right before it is turned, the same order the web UI's controls assume.
 */
object YuvRotation {
    // Copy in square tiles so the column-wise reads of a quarter turn stay in cache.
    private const val TILE = 32

    /** True when [rotation] (any integer degrees) is a whole number of quarter turns. */
    fun isQuarterTurn(rotation: Int): Boolean = normalize(rotation) % 90 == 0

    /** True when a quarter turn of [rotation] swaps the frame's width and height. */
    fun swapsSides(rotation: Int): Boolean = normalize(rotation).let { it == 90 || it == 270 }

    /**
     * Rotate an NV21 or NV12 frame (a full Y plane followed by interleaved chroma pairs) of
     * [width] x [height] into [dst]. The pair order is kept, so NV21 stays NV21. When the rotation
     * swaps sides, [dst] holds a [height] x [width] frame.
     */
    fun rotateSemiPlanar(src: ByteArray, width: Int, height: Int, rotation: Int, mirror: Boolean, dst: ByteArray) {
        val turn = checkedTurn(rotation)
        val ySize = width * height
        val frameSize = ySize + 2 * (width / 2) * (height / 2)
        checkSizes(src, dst, frameSize)
        if (turn == 0 && !mirror) { System.arraycopy(src, 0, dst, 0, frameSize); return }
        rotatePlane(src, 0, width, height, turn, mirror, dst, 0, 1)
        rotatePlane(src, ySize, width / 2, height / 2, turn, mirror, dst, ySize, 2)
    }

    /**
     * Rotate an I420 frame (a full Y plane, then the U plane, then the V plane) of
     * [width] x [height] into [dst].
     */
    fun rotatePlanar(src: ByteArray, width: Int, height: Int, rotation: Int, mirror: Boolean, dst: ByteArray) {
        val turn = checkedTurn(rotation)
        val ySize = width * height
        val cSize = (width / 2) * (height / 2)
        val frameSize = ySize + 2 * cSize
        checkSizes(src, dst, frameSize)
        if (turn == 0 && !mirror) { System.arraycopy(src, 0, dst, 0, frameSize); return }
        rotatePlane(src, 0, width, height, turn, mirror, dst, 0, 1)
        rotatePlane(src, ySize, width / 2, height / 2, turn, mirror, dst, ySize, 1)
        rotatePlane(src, ySize + cSize, width / 2, height / 2, turn, mirror, dst, ySize + cSize, 1)
    }

    /**
     * Rotate one plane of [sw] x [sh] pixels, each [bytesPerPixel] wide, from [src] at [srcOff]
     * into [dst] at [dstOff]. The source position of each output pixel is a linear function of
     * the output column and row, so the loop just walks the source with two fixed steps.
     */
    private fun rotatePlane(
        src: ByteArray, srcOff: Int, sw: Int, sh: Int,
        turn: Int, mirror: Boolean,
        dst: ByteArray, dstOff: Int, bytesPerPixel: Int
    ) {
        val swap = turn == 90 || turn == 270
        val dw = if (swap) sh else sw
        val dh = if (swap) sw else sh
        val origin = sourceIndex(0, 0, sw, sh, turn, mirror)
        val stepX = sourceIndex(1, 0, sw, sh, turn, mirror) - origin
        val stepY = sourceIndex(0, 1, sw, sh, turn, mirror) - origin

        var by = 0
        while (by < dh) {
            val yEnd = minOf(by + TILE, dh)
            var bx = 0
            while (bx < dw) {
                val xEnd = minOf(bx + TILE, dw)
                for (dy in by until yEnd) {
                    val s = origin + dy * stepY + bx * stepX
                    val d = dy * dw + bx
                    if (bytesPerPixel == 1) {
                        var si = srcOff + s
                        var di = dstOff + d
                        for (dx in bx until xEnd) {
                            dst[di] = src[si]
                            si += stepX
                            di++
                        }
                    } else {
                        var si = srcOff + s * 2
                        var di = dstOff + d * 2
                        val step = stepX * 2
                        for (dx in bx until xEnd) {
                            dst[di] = src[si]
                            dst[di + 1] = src[si + 1]
                            si += step
                            di += 2
                        }
                    }
                }
                bx += TILE
            }
            by += TILE
        }
    }

    /** Index, in pixels, of the source pixel that lands on output pixel ([dx], [dy]). */
    private fun sourceIndex(dx: Int, dy: Int, sw: Int, sh: Int, turn: Int, mirror: Boolean): Int {
        var sx: Int
        val sy: Int
        when (turn) {
            90 -> { sx = dy; sy = sh - 1 - dx }
            180 -> { sx = sw - 1 - dx; sy = sh - 1 - dy }
            270 -> { sx = sw - 1 - dy; sy = dx }
            else -> { sx = dx; sy = dy }
        }
        if (mirror) sx = sw - 1 - sx
        return sy * sw + sx
    }

    private fun normalize(rotation: Int): Int = ((rotation % 360) + 360) % 360

    private fun checkedTurn(rotation: Int): Int {
        val turn = normalize(rotation)
        require(turn % 90 == 0) { "rotation must be a multiple of 90, got $rotation" }
        return turn
    }

    private fun checkSizes(src: ByteArray, dst: ByteArray, frameSize: Int) {
        require(src.size >= frameSize) { "source holds ${src.size} bytes, frame needs $frameSize" }
        require(dst.size >= frameSize) { "destination holds ${dst.size} bytes, frame needs $frameSize" }
    }
}
