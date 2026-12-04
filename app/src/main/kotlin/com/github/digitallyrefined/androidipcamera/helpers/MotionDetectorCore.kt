package com.github.digitallyrefined.androidipcamera.helpers

import kotlin.math.abs

/**
 * Pure-JVM frame-difference motion detector working on a coarse luma grid.
 *
 * Each sampled frame is reduced to [GRID_W]×[GRID_H] block averages and compared against a slowly
 * adapting background. A cell counts as changed when it differs by more than the sensitivity's
 * threshold after removing the frame-wide brightness shift (so auto-exposure drift is ignored).
 * Motion starts after [startFrames] consecutive positive frames and ends [holdMs] after the last.
 * Lighting changes re-seed the background instead of counting as motion: a jump in overall
 * brightness of more than [LIGHTING_JUMP] (e.g. an off-frame TV cutting between scenes, a lamp)
 * or a change covering most of the frame. Detection then pauses for [LIGHTING_HOLD_FRAMES].
 * For [warmupMs] after the first frame (and after every [reset] or [restart]) the background just follows the
 * scene, because a freshly opened camera spends a few seconds settling exposure, white balance
 * and focus, and that settling looks like motion.
 */
class MotionDetectorCore(
    private val sensitivity: () -> Int = { 5 },      // 1 (least) .. 10 (most sensitive)
    private val holdMs: Long = 8_000L,
    private val startFrames: Int = 2,
    private val warmupMs: Long = 0L,
    private val onMotion: (Boolean) -> Unit,
) {
    companion object {
        const val GRID_W = 48
        const val GRID_H = 27
        private const val CELLS = GRID_W * GRID_H
        private const val LIGHTING_CHANGE_FRACTION = 0.5
        /** Relative jump in mean brightness treated as a lighting change (tuned on TV-lit footage). */
        private const val LIGHTING_JUMP = 0.35
        private const val LIGHTING_HOLD_FRAMES = 5
        private const val BG_ALPHA = 0.05
    }

    private val bg = DoubleArray(CELLS)
    private val cur = DoubleArray(CELLS)
    private var seeded = false
    private var seededAtMs = 0L
    private var positives = 0
    private var lastPositiveMs = 0L
    private var cooldown = 0

    @Volatile var active = false
        private set
    /** Fraction of grid cells that changed on the last evaluated frame (diagnostics / UI). */
    @Volatile var lastChangedFraction = 0.0
        private set

    fun reset() {
        seeded = false; positives = 0
        if (active) { active = false; onMotion(false) }
    }

    /**
     * The camera restarted (new session, so the scene is re-learned and warm-up starts again), but
     * whatever was moving is probably still there. An active event is kept and its hold starts when
     * the warm-up ends, so it lasts [warmupMs] + [holdMs] past the restart unless motion is seen
     * again by then.
     */
    fun restart(nowMs: Long) {
        seeded = false; positives = 0; cooldown = 0
        if (active) lastPositiveMs = maxOf(lastPositiveMs, nowMs + warmupMs)
    }

    /**
     * Ends an active event whose hold has run out. Frames normally do this; this covers a camera
     * that stopped delivering them (closed, or refused by Android) in the middle of an event.
     */
    fun expireIfIdle(nowMs: Long) = endIfIdle(nowMs)

    /**
     * Evaluate one frame. [luma] is read as unsigned bytes at index `y * rowStride + x * pixelStride`.
     */
    fun process(luma: (Int) -> Int, width: Int, height: Int, rowStride: Int, pixelStride: Int, nowMs: Long) {
        if (width < GRID_W || height < GRID_H) return
        // Block averages over a sparse 4×4 sample per cell — plenty for motion and cheap at 1080p.
        val cw = width / GRID_W; val ch = height / GRID_H
        for (gy in 0 until GRID_H) for (gx in 0 until GRID_W) {
            var sum = 0
            for (sy in 0 until 4) {
                val y = gy * ch + (sy * ch) / 4 + ch / 8
                val row = y * rowStride
                for (sx in 0 until 4) {
                    val x = gx * cw + (sx * cw) / 4 + cw / 8
                    sum += luma(row + x * pixelStride)
                }
            }
            cur[gy * GRID_W + gx] = sum / 16.0
        }
        evaluate(nowMs)
    }

    /** Variant for tests/callers that already have a grid of [GRID_W]×[GRID_H] luma values. */
    fun processGrid(grid: DoubleArray, nowMs: Long) {
        require(grid.size == CELLS)
        grid.copyInto(cur)
        evaluate(nowMs)
    }

    private fun evaluate(nowMs: Long) {
        if (!seeded) { cur.copyInto(bg); seeded = true; seededAtMs = nowMs; return }
        // Still warming up: track the scene instead of judging it. A clock that went backwards
        // (negative elapsed) ends the warm-up rather than stalling detection until it catches up.
        if (nowMs - seededAtMs in 0 until warmupMs) {
            cur.copyInto(bg); lastChangedFraction = 0.0
            return
        }
        var shift = 0.0
        var bgMean = 0.0
        for (i in 0 until CELLS) { shift += cur[i] - bg[i]; bgMean += bg[i] }
        shift /= CELLS; bgMean /= CELLS
        val s = sensitivity().coerceIn(1, 10)
        val threshold = 34.0 - s * 2.6            // luma delta per cell: ~31 (s=1) .. 8 (s=10)
        val areaFraction = 0.04 / s               // share of the frame: 4% (s=1) .. 0.4% (s=10)
        var changed = 0
        for (i in 0 until CELLS) if (abs(cur[i] - bg[i] - shift) > threshold) changed++
        val fraction = changed.toDouble() / CELLS
        lastChangedFraction = fraction

        if (fraction > LIGHTING_CHANGE_FRACTION || abs(shift) / maxOf(bgMean, 10.0) > LIGHTING_JUMP) {
            // Lighting change (TV scene cut, lamp, camera moved): re-seed, don't call it motion.
            cur.copyInto(bg); positives = 0; cooldown = LIGHTING_HOLD_FRAMES
            endIfIdle(nowMs)
            return
        }
        // Adapt slowly toward the current frame so gradual light changes fade into the background.
        for (i in 0 until CELLS) bg[i] += (cur[i] - bg[i]) * BG_ALPHA
        if (cooldown > 0) { cooldown--; endIfIdle(nowMs); return }

        if (fraction >= areaFraction) {
            positives++
            if (positives >= startFrames) {
                lastPositiveMs = nowMs
                if (!active) { active = true; onMotion(true) }
            }
        } else {
            positives = 0
            endIfIdle(nowMs)
        }
    }

    private fun endIfIdle(nowMs: Long) {
        if (active && nowMs - lastPositiveMs >= holdMs) { active = false; onMotion(false) }
    }
}
