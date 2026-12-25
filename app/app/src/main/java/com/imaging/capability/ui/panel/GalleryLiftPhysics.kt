package com.imaging.capability.ui.panel

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.tanh

/**
 * Render-only pose of one photo cell in the gallery grid. Pure Kotlin (no Android/Compose types),
 * so the whole feel can be exercised on a plain JVM with injected timestamps.
 *
 * The photo is never reshaped: there is a single [scale] shared by both axes and it is always
 * `1 + LIFT_SCALE_GAIN * lift`. Offsets, lift and roll are all bounded to the design ranges, so a
 * violent flick can never tear a cell away from its grid slot.
 */
internal data class CellMotionPose(
    val offsetXDp: Float = 0f,
    val offsetYDp: Float = 0f,
    val scale: Float = 1f,
    val tiltDegrees: Float = 0f,
    val lift: Float = 0f,
    val elevationDp: Float = 0f,
    val zIndex: Float = 0f,
) {
    companion object {
        val Rest = CellMotionPose()
    }
}

/**
 * Spring state for one gallery cell. Nothing here allocates: [step] only touches float primitives.
 *
 * While [isActive] the cell tracks its magnetic target with a quick, lightly under-damped spring
 * (38 rad/s, zeta 0.86). After the finger leaves the cell (or lifts) the target becomes zero and
 * the same state, including its instantaneous velocity, rebounds with a springier 32 rad/s,
 * zeta 0.72 spring. Position, lift and roll are independent damped harmonic oscillators; all use
 * the same closed-form parameters for every axis. A rebound keeps zIndex 1 until every channel
 * plus its velocity has fallen under the sub-visible rest gates, then the controller drops it.
 */
internal class CellLiftSpring {
    var offsetXDp = 0f
        private set
    var offsetYDp = 0f
        private set
    var lift = 0f
        private set
    var tiltDegrees = 0f
        private set

    var velocityXDpS = 0f
        private set
    var velocityYDpS = 0f
        private set
    var liftVelocity = 0f
        private set
    var tiltVelocityDegS = 0f
        private set

    var isActive = false
        private set

    private var targetOffsetXDp = 0f
    private var targetOffsetYDp = 0f
    private var targetLift = 0f
    private var targetTiltDegrees = 0f

    internal fun activate() {
        isActive = true
    }

    /** Stop tracking the finger. Instantaneous position and velocity stay continuous. */
    internal fun release() {
        isActive = false
        targetOffsetXDp = 0f
        targetOffsetYDp = 0f
        targetLift = 0f
        targetTiltDegrees = 0f
    }

    internal fun setTargets(offsetXDp: Float, offsetYDp: Float, lift: Float, tiltDegrees: Float) {
        targetOffsetXDp = offsetXDp
        targetOffsetYDp = offsetYDp
        targetLift = lift
        targetTiltDegrees = tiltDegrees
    }

    /**
     * One semi-implicit step with `hSeconds <= 0.0015`; stable for both spring parameter sets.
     *
     * While [isActive], the cell tracks the finger with a taut linear magnetic spring. Once
     * released, horizontal/vertical offset and roll switch to a nonlinear Duffing rubber-band
     * restoring force (`k * (1 + beta * (r / rRef)^2)`) paired with core settle damping:
     * - Far stretch produces a brisk, snappy rubber-band whip back toward center (faster zero
     *   crossing for deeper pulls).
     * - Passing through zero carries a clear elastic recoil on the opposite side before
     *   progressive core damping settles it smoothly in ~1.5 cycles without endless ringing.
     *
     * Because the cubic potential is strictly convex and damping is strictly positive, total
     * mechanical energy decreases monotonically on every substep.
     */
    internal fun step(hSeconds: Float) {
        if (isActive) {
            val stiffness = OMEGA_ACTIVE * OMEGA_ACTIVE
            val damping = 2f * ZETA_ACTIVE * OMEGA_ACTIVE

            val ax = stiffness * (targetOffsetXDp - offsetXDp) - damping * velocityXDpS
            val ay = stiffness * (targetOffsetYDp - offsetYDp) - damping * velocityYDpS
            val aLift = stiffness * (targetLift - lift) - damping * liftVelocity
            val aTilt = stiffness * (targetTiltDegrees - tiltDegrees) - damping * tiltVelocityDegS
            velocityXDpS += ax * hSeconds
            offsetXDp += velocityXDpS * hSeconds
            velocityYDpS += ay * hSeconds
            offsetYDp += velocityYDpS * hSeconds
            liftVelocity += aLift * hSeconds
            lift += liftVelocity * hSeconds
            tiltVelocityDegS += aTilt * hSeconds
            tiltDegrees += tiltVelocityDegS * hSeconds
            return
        }

        // Nonlinear Duffing rubber-band rebound for translation (coupled radial stretch r^2).
        val r2 = offsetXDp * offsetXDp + offsetYDp * offsetYDp
        val normR2 = (r2 / (REBOUND_REF_DP * REBOUND_REF_DP)).coerceAtMost(MAX_HARDENING_RATIO)
        val hardening = 1f + REBOUND_CUBIC_BETA * normR2
        val coreBoost = REBOUND_ZETA_CORE_BOOST * exp(-r2 / (REBOUND_CORE_DP * REBOUND_CORE_DP))
        val zetaXY = REBOUND_ZETA_BASE + coreBoost
        val kXY = OMEGA_REBOUND * OMEGA_REBOUND * hardening
        val dXY = 2f * zetaXY * OMEGA_REBOUND

        val ax = -kXY * offsetXDp - dXY * velocityXDpS
        val ay = -kXY * offsetYDp - dXY * velocityYDpS
        velocityXDpS += ax * hSeconds
        offsetXDp += velocityXDpS * hSeconds
        velocityYDpS += ay * hSeconds
        offsetYDp += velocityYDpS * hSeconds

        // Lift returns crisply with gentle elastic settle (clamped at 0 in toPose for elevation).
        val kLift = OMEGA_LIFT_REBOUND * OMEGA_LIFT_REBOUND
        val dLift = 2f * ZETA_LIFT_REBOUND * OMEGA_LIFT_REBOUND
        val aLift = -kLift * lift - dLift * liftVelocity
        liftVelocity += aLift * hSeconds
        lift += liftVelocity * hSeconds

        // Roll shares the rubber-band nonlinearity so the tile whips & counter-leans organically.
        val tNorm2 = ((tiltDegrees * tiltDegrees) / (REBOUND_TILT_REF_DEG * REBOUND_TILT_REF_DEG))
            .coerceAtMost(MAX_HARDENING_RATIO)
        val kTilt = OMEGA_REBOUND * OMEGA_REBOUND * (1f + REBOUND_TILT_BETA * tNorm2)
        val dTilt = 2f * (REBOUND_ZETA_BASE + 0.08f) * OMEGA_REBOUND
        val aTilt = -kTilt * tiltDegrees - dTilt * tiltVelocityDegS
        tiltVelocityDegS += aTilt * hSeconds
        tiltDegrees += tiltVelocityDegS * hSeconds
    }

    /**
     * Clamp only the render-visible envelope. The internal oscillator is allowed a tiny physical
     * overshoot, while the photo keeps lift in [0, 1], offsets within +/-MAX_TUG_DP and roll
     * within +/-MAX_ROLL_DEG. Lift undershoot is clamped at zero so elevation never goes negative.
     */
    internal fun toPose(): CellMotionPose {
        if (!isActive && isAtRest()) return CellMotionPose.Rest
        val visibleLift = lift.coerceIn(0f, 1f)
        return CellMotionPose(
            offsetXDp = offsetXDp.coerceIn(-MAX_TUG_DP, MAX_TUG_DP),
            offsetYDp = offsetYDp.coerceIn(-MAX_TUG_DP, MAX_TUG_DP),
            scale = 1f + LIFT_SCALE_GAIN * visibleLift,
            tiltDegrees = tiltDegrees.coerceIn(-MAX_ROLL_DEG, MAX_ROLL_DEG),
            lift = visibleLift,
            elevationDp = LIFT_ELEVATION_DP * visibleLift,
            zIndex = if (isActive) Z_ACTIVE else Z_REBOUND,
        )
    }

    internal fun isReleasedAtRest(): Boolean = !isActive && isAtRest()

    private fun isAtRest(): Boolean =
        abs(offsetXDp) <= REST_OFFSET_DP && abs(offsetYDp) <= REST_OFFSET_DP &&
            abs(lift) <= REST_LIFT && abs(tiltDegrees) <= REST_TILT_DEG &&
            abs(velocityXDpS) <= REST_SPEED_DP_S && abs(velocityYDpS) <= REST_SPEED_DP_S &&
            abs(liftVelocity) <= REST_LIFT_RATE && abs(tiltVelocityDegS) <= REST_TILT_RATE_DEG_S

    companion object {
        // Bounded rubber-band target: 14.5 * tanh(signal / 23) dp.
        const val MAX_TUG_DP = 14.5f
        const val TUG_SOFT_SCALE_DP = 23f
        const val DRAG_TUG_GAIN = 0.46f
        const val VELOCITY_TUG_GAIN = 0.013f

        // Direction-aware lean: up to 5.2 degrees, proportional to horizontal velocity.
        const val MAX_ROLL_DEG = 5.2f
        const val ROLL_FULL_SPEED_DP_S = 820f

        // Tracking spring while the finger owns the cell, and nonlinear Duffing rubber-band rebound.
        const val OMEGA_ACTIVE = 40f
        const val ZETA_ACTIVE = 0.85f
        const val OMEGA_REBOUND = 28f
        const val ZETA_REBOUND = 0.52f
        const val REBOUND_ZETA_BASE = ZETA_REBOUND
        const val REBOUND_ZETA_CORE_BOOST = 0.20f
        const val REBOUND_CORE_DP = 2.5f
        const val REBOUND_CUBIC_BETA = 1.05f
        const val REBOUND_REF_DP = 8.5f
        const val REBOUND_TILT_BETA = 0.85f
        const val REBOUND_TILT_REF_DEG = 3.2f
        const val MAX_HARDENING_RATIO = 3.5f
        const val OMEGA_LIFT_REBOUND = 30f
        const val ZETA_LIFT_REBOUND = 0.70f

        // Strictly conformal lift: one scale for both axes, ten dp of elevation at full lift.
        const val LIFT_SCALE_GAIN = 0.06f
        const val LIFT_ELEVATION_DP = 10f
        const val Z_ACTIVE = 2f
        const val Z_REBOUND = 1f

        // Sub-visible rest gates. Crossing them at a frame boundary cannot produce a visible snap.
        const val REST_OFFSET_DP = 0.05f
        const val REST_LIFT = 0.002f
        const val REST_TILT_DEG = 0.02f
        const val REST_SPEED_DP_S = 0.6f
        const val REST_LIFT_RATE = 0.03f
        const val REST_TILT_RATE_DEG_S = 0.3f
    }
}

/**
 * Pure-Kotlin physics for gallery cell multi-select. One finger owns at most one [activeCellId];
 * every cell the finger has just swept through stays in [cells] as a released spring until it has
 * completely rebounded to [CellMotionPose.Rest]. A fast A -> B -> C swipe therefore leaves A and B
 * rippling home independently while C lifts under the finger.
 *
 * Time is pointer uptime in milliseconds. Every advance integrates at most
 * [MAX_CATCH_UP_MS] in substeps of at most [MAX_SUBSTEP_MS] ms; dropped frames can lengthen the
 * settle but can never explode the springs or trigger an unbounded catch-up burst. Stepping only
 * mutates float fields, so a frame with no cell changes allocates nothing.
 */
internal class GalleryCellMotionController {
    var activeCellId: Long? = null
        private set

    /** Cells that are lifting or still visibly rebounding. Bounded to [MAX_RETAINED_CELLS]. */
    val cells: LinkedHashMap<Long, CellLiftSpring> = LinkedHashMap()

    /** Shared low-pass finger velocity, used by every cell for tug and roll targets. */
    var velocityXDpS = 0f
        private set
    var velocityYDpS = 0f
        private set

    private var tracking = false
    private var activeAnchorXDp = 0f
    private var activeAnchorYDp = 0f
    private var pointerXDp = 0f
    private var pointerYDp = 0f
    private var lastSampleXDp = 0f
    private var lastSampleYDp = 0f
    private var lastSampleMs = 0L
    private var lastUpdateMs = 0L
    private var clockStarted = false

    val hasRunningAnimations: Boolean
        get() = cells.isNotEmpty()

    /**
     * Start a long-press or an immediate horizontal range swipe on [cellId]. [xDp]/[yDp] are the
     * cell-entry anchor: every later tug target is measured relative to this exact pointer point.
     */
    fun begin(cellId: Long, xDp: Float, yDp: Float, atMs: Long, animationsEnabled: Boolean = true) {
        if (!animationsEnabled) {
            tracking = true
            snapAllMotion(atMs)
            pointerXDp = xDp
            pointerYDp = yDp
            lastSampleXDp = xDp
            lastSampleYDp = yDp
            lastSampleMs = atMs
            return
        }
        advanceTo(atMs)
        val previous = activeCellId
        if (previous != null) releaseCell(previous)
        velocityXDpS = 0f
        velocityYDpS = 0f
        activeCellId = cellId
        activeAnchorXDp = xDp
        activeAnchorYDp = yDp
        pointerXDp = xDp
        pointerYDp = yDp
        lastSampleXDp = xDp
        lastSampleYDp = yDp
        lastSampleMs = atMs
        tracking = true
        if (!clockStarted) {
            lastUpdateMs = atMs
            clockStarted = true
        }
        activateCell(cellId)
        refreshActiveTargets()
    }

    /**
     * Feed one pointer position. [pointerSample] is true only for a real finger event that should
     * update the velocity estimator; the edge auto-scroll re-hit passes false and reuses the held
     * pointer. Entering a different cell releases the old one into rebound immediately and seeds
     * the new cell with the already-filtered velocity, so it starts lifting in the swipe direction
     * on the very next frame. A null hover (gap or outside the grid) gently releases the active
     * cell without activating anything else.
     */
    fun move(
        hoveredCellId: Long?,
        xDp: Float,
        yDp: Float,
        atMs: Long,
        pointerSample: Boolean = true,
        animationsEnabled: Boolean = true,
    ) {
        if (!animationsEnabled) {
            snapAllMotion(atMs)
            if (atMs >= lastSampleMs) {
                pointerXDp = xDp
                pointerYDp = yDp
                if (pointerSample) {
                    lastSampleXDp = xDp
                    lastSampleYDp = yDp
                    lastSampleMs = atMs
                }
            }
            return
        }
        advanceTo(atMs)
        if (pointerSample) samplePointer(xDp, yDp, atMs) else {
            pointerXDp = xDp
            pointerYDp = yDp
        }
        val current = activeCellId
        if (hoveredCellId == null) {
            if (current != null) {
                releaseCell(current)
                activeCellId = null
            }
        } else if (hoveredCellId != current) {
            if (current != null) releaseCell(current)
            activeCellId = hoveredCellId
            activeAnchorXDp = xDp
            activeAnchorYDp = yDp
            activateCell(hoveredCellId)
        } else {
            // Same cell: keep its entry anchor, only refresh the target from the new sample.
            activateCell(hoveredCellId)
        }
        refreshActiveTargets()
    }

    /**
     * Frame-loop advance. Keeps released cells rippling even after the finger has lifted; a
     * controller with nothing running does no work and requests no further frames.
     */
    fun advance(atMs: Long, animationsEnabled: Boolean = true) {
        if (!animationsEnabled) {
            snapAllMotion(atMs)
            return
        }
        if (tracking) {
            val id = activeCellId
            if (id != null && !cells.containsKey(id)) {
                // The system turned animations back on mid-gesture: restart the active cell.
                activateCell(id)
                refreshActiveTargets()
            }
        }
        advanceTo(atMs)
    }

    /**
     * End the drag. Both commit and cancel keep the current instantaneous state and let it spring
     * smoothly home; neither adds an extra outward throw. Cancellation is explicitly no different
     * in motion: it simply avoids any release flourish by never adding velocity here. When
     * [animationsEnabled] is false every cell is Rest immediately and no frame is requested.
     */
    @Suppress("UNUSED_PARAMETER")
    fun end(atMs: Long, commit: Boolean, animationsEnabled: Boolean = true) {
        if (!animationsEnabled) {
            tracking = false
            snapAllMotion(atMs)
            return
        }
        advanceTo(atMs)
        val id = activeCellId
        if (id != null) {
            releaseCell(id)
            activeCellId = null
        }
        tracking = false
        velocityXDpS = 0f
        velocityYDpS = 0f
    }

    fun poseFor(cellId: Long): CellMotionPose = cells[cellId]?.toPose() ?: CellMotionPose.Rest

    fun snapshotActiveIds(): Set<Long> = cells.keys.toSet()

    fun clear() {
        cells.clear()
        activeCellId = null
        tracking = false
        velocityXDpS = 0f
        velocityYDpS = 0f
        activeAnchorXDp = 0f
        activeAnchorYDp = 0f
        pointerXDp = 0f
        pointerYDp = 0f
        lastSampleXDp = 0f
        lastSampleYDp = 0f
        lastSampleMs = 0L
        lastUpdateMs = 0L
        clockStarted = false
    }

    private fun snapAllMotion(atMs: Long) {
        cells.clear()
        activeCellId = null
        velocityXDpS = 0f
        velocityYDpS = 0f
        if (!clockStarted) {
            lastUpdateMs = atMs
            clockStarted = true
        } else if (atMs > lastUpdateMs) {
            lastUpdateMs = atMs
        }
    }

    private fun samplePointer(xDp: Float, yDp: Float, atMs: Long) {
        if (atMs < lastSampleMs) return
        pointerXDp = xDp
        pointerYDp = yDp
        val dtMs = atMs - lastSampleMs
        if (dtMs == 0L) {
            // Equal timestamps never divide by zero; keep continuity for the next real sample.
            lastSampleXDp = xDp
            lastSampleYDp = yDp
            return
        }
        val dtSeconds = dtMs * MS_TO_S
        val rawX = ((xDp - lastSampleXDp) / dtSeconds).coerceIn(-MAX_RAW_SPEED_DP_S, MAX_RAW_SPEED_DP_S)
        val rawY = ((yDp - lastSampleYDp) / dtSeconds).coerceIn(-MAX_RAW_SPEED_DP_S, MAX_RAW_SPEED_DP_S)
        val alpha = 1f - exp(-dtSeconds / TRACK_TAU_S)
        velocityXDpS += (rawX - velocityXDpS) * alpha
        velocityYDpS += (rawY - velocityYDpS) * alpha
        lastSampleXDp = xDp
        lastSampleYDp = yDp
        lastSampleMs = atMs
    }

    private fun advanceTo(atMs: Long) {
        if (!clockStarted) {
            lastUpdateMs = atMs
            clockStarted = true
            return
        }
        val rawDtMs = atMs - lastUpdateMs
        if (rawDtMs <= 0L) return
        val rawDt = rawDtMs.toFloat()
        // "gap" is time since the last real pointer sample; idle attenuation starts after the hold.
        val gapBefore = if (tracking) (lastUpdateMs - lastSampleMs).coerceAtLeast(0L).toFloat() else 0f
        if (cells.isEmpty()) {
            if (tracking) decayVelocity(gapBefore, gapBefore + rawDt)
            lastUpdateMs = atMs
            return
        }
        val budgetMs = minOf(rawDt, MAX_CATCH_UP_MS)
        if (tracking && rawDt > budgetMs) {
            // The dropped tail of a very long frame still counts as idle time for the finger.
            decayVelocity(gapBefore + budgetMs, gapBefore + rawDt)
        }
        var remaining = budgetMs
        var elapsed = 0f
        while (remaining > 0f) {
            val hMs = minOf(remaining, MAX_SUBSTEP_MS)
            if (tracking) decayVelocity(gapBefore + elapsed, gapBefore + elapsed + hMs)
            refreshActiveTargets()
            stepCells(hMs * MS_TO_S)
            elapsed += hMs
            remaining -= hMs
        }
        lastUpdateMs = atMs
        pruneRestingCells()
    }

    /** Exponential idle attenuation for the part of [gapStartMs]..[gapEndMs] beyond the hold. */
    private fun decayVelocity(gapStartMs: Float, gapEndMs: Float) {
        if (gapEndMs <= IDLE_HOLD_MS) return
        val decayFrom = maxOf(gapStartMs, IDLE_HOLD_MS)
        val decayMs = gapEndMs - decayFrom
        if (decayMs <= 0f) return
        val decay = exp(-(decayMs * MS_TO_S) / IDLE_TAU_S)
        velocityXDpS *= decay
        velocityYDpS *= decay
    }

    private fun refreshActiveTargets() {
        val id = activeCellId ?: return
        val spring = cells[id] ?: return
        val dragXDp = pointerXDp - activeAnchorXDp
        val dragYDp = pointerYDp - activeAnchorYDp
        val targetX = tugTarget(dragXDp * CellLiftSpring.DRAG_TUG_GAIN +
            velocityXDpS * CellLiftSpring.VELOCITY_TUG_GAIN)
        val targetY = tugTarget(dragYDp * CellLiftSpring.DRAG_TUG_GAIN +
            velocityYDpS * CellLiftSpring.VELOCITY_TUG_GAIN)
        val targetTilt = CellLiftSpring.MAX_ROLL_DEG *
            (velocityXDpS / CellLiftSpring.ROLL_FULL_SPEED_DP_S).coerceIn(-1f, 1f)
        spring.setTargets(targetX, targetY, 1f, targetTilt)
    }

    private fun tugTarget(signal: Float): Float =
        (CellLiftSpring.MAX_TUG_DP.toDouble() *
            tanh((signal / CellLiftSpring.TUG_SOFT_SCALE_DP).toDouble())).toFloat()

    private fun stepCells(hSeconds: Float) {
        val iterator = cells.values.iterator()
        while (iterator.hasNext()) iterator.next().step(hSeconds)
    }

    private fun pruneRestingCells() {
        val iterator = cells.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.isReleasedAtRest()) iterator.remove()
        }
    }

    private fun activateCell(cellId: Long) {
        var spring = cells[cellId]
        if (spring == null) {
            if (cells.size >= MAX_RETAINED_CELLS) evictOneCell()
            spring = CellLiftSpring()
            cells[cellId] = spring
        }
        spring.activate()
    }

    /** Bound retained springs: drop the oldest released cell, falling back to the eldest entry. */
    private fun evictOneCell() {
        val iterator = cells.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!entry.value.isActive) {
                iterator.remove()
                return
            }
        }
        val eldest = cells.entries.iterator()
        if (eldest.hasNext()) {
            eldest.next()
            eldest.remove()
        }
    }

    private fun releaseCell(cellId: Long) {
        val spring = cells[cellId] ?: return
        spring.release()
        if (spring.isReleasedAtRest()) cells.remove(cellId)
    }

    companion object {
        const val TRACK_TAU_S = 0.032f
        const val IDLE_HOLD_MS = 48f
        const val IDLE_TAU_S = 0.045f

        // A dropped frame is integrated for at most 128 ms in <=1.5 ms steps for stiff cubic stability.
        const val MAX_CATCH_UP_MS = 128f
        const val MAX_SUBSTEP_MS = 1.5f

        // At most sixteen lifting/rebounding cells are retained; resting cells are pruned at once.
        const val MAX_RETAINED_CELLS = 16
        const val MAX_RAW_SPEED_DP_S = 6000f

        // Convenient aliases for callers that inspect the feel in one place.
        const val MAX_TUG_DP = CellLiftSpring.MAX_TUG_DP
        const val TUG_SOFT_SCALE_DP = CellLiftSpring.TUG_SOFT_SCALE_DP
        const val MAX_ROLL_DEG = CellLiftSpring.MAX_ROLL_DEG
        const val OMEGA_ACTIVE = CellLiftSpring.OMEGA_ACTIVE
        const val ZETA_ACTIVE = CellLiftSpring.ZETA_ACTIVE
        const val OMEGA_REBOUND = CellLiftSpring.OMEGA_REBOUND
        const val ZETA_REBOUND = CellLiftSpring.ZETA_REBOUND

        private const val MS_TO_S = 0.001f
    }
}
