package com.imaging.capability.ui.panel

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM checks for [GalleryCellMotionController] and [CellLiftSpring]. No Android, Compose,
 * clock or frame dispatcher is involved: tests inject positions (dp) and uptime (ms).
 */
class GalleryLiftFeelTest {
    private val frameMs = 8L

    private fun assertRest(controller: GalleryCellMotionController, cellId: Long) {
        assertEquals(CellMotionPose.Rest, controller.poseFor(cellId))
        assertFalse("no frames may be requested when everything is Rest", controller.hasRunningAnimations)
    }

    private fun assertPoseEnvelope(pose: CellMotionPose) {
        assertTrue("offsetX finite/bounded", pose.offsetXDp.isFinite() && abs(pose.offsetXDp) <= CellLiftSpring.MAX_TUG_DP + 1e-4f)
        assertTrue("offsetY finite/bounded", pose.offsetYDp.isFinite() && abs(pose.offsetYDp) <= CellLiftSpring.MAX_TUG_DP + 1e-4f)
        assertTrue("lift finite/bounded", pose.lift.isFinite() && pose.lift in 0f..1f)
        assertTrue("tilt finite/bounded", pose.tiltDegrees.isFinite() && abs(pose.tiltDegrees) <= CellLiftSpring.MAX_ROLL_DEG + 1e-4f)
        assertEquals("conformal one-axis scale", 1f + 0.06f * pose.lift, pose.scale, 1e-6f)
        assertEquals("elevation follows lift", 10f * pose.lift, pose.elevationDp, 1e-5f)
        assertTrue("scale stays in design range", pose.scale in 1f..1.06f)
    }

    /** Swipe steadily for [durationMs] inside one hovered cell. */
    private fun dragRight(
        controller: GalleryCellMotionController,
        cellId: Long,
        anchorX: Float,
        startMs: Long,
        durationMs: Long,
        speedDpS: Float = 1200f,
    ): Long {
        var t = startMs
        val frames = durationMs / frameMs
        for (i in 1..frames) {
            t = startMs + i * frameMs
            val x = anchorX + speedDpS * (t - startMs) / 1000f
            controller.move(cellId, x, 100f, t)
        }
        return t
    }

    @Test
    fun horizontalDragLiftsTheCellAndTugsRollsInGestureDirectionWithBoundedTarget() {
        for (sign in intArrayOf(-1, 1)) {
            val c = GalleryCellMotionController()
            c.begin(1L, 100f, 100f, 0L)
            assertEquals(1L, c.activeCellId)
            assertTrue(c.snapshotActiveIds().contains(1L))
            var t = 0L
            for (i in 1..10) {
                t = i * frameMs
                c.move(1L, 100f + sign * 1200f * t / 1000f, 100f, t)
            }
            val pose = c.poseFor(1L)
            if (sign > 0) {
                assertTrue("right swipe should tug photo right, was ${pose.offsetXDp}", pose.offsetXDp > 3f)
                assertTrue("right swipe should roll clockwise, was ${pose.tiltDegrees}", pose.tiltDegrees > 1f)
            } else {
                assertTrue("left swipe should tug photo left, was ${pose.offsetXDp}", pose.offsetXDp < -3f)
                assertTrue("left swipe should roll counter-clockwise, was ${pose.tiltDegrees}", pose.tiltDegrees < -1f)
            }
            assertTrue("cell itself lifts, was ${pose.lift}", pose.lift in 0.5f..1f)
            assertEquals(CellLiftSpring.Z_ACTIVE, pose.zIndex, 0f)
            assertPoseEnvelope(pose)
        }

        // A violent travel/velocity saturates the rubber band near MAX_TUG_DP but never crosses it.
        val extreme = GalleryCellMotionController()
        extreme.begin(9L, 0f, 0f, 0L)
        var t = 0L
        for (i in 1..20) {
            t = i * frameMs
            extreme.move(9L, 100000f, -100000f, t)
        }
        val bounded = extreme.poseFor(9L)
        assertTrue("tug should reach near its ceiling", abs(bounded.offsetXDp) > CellLiftSpring.MAX_TUG_DP * 0.9f)
        assertTrue(abs(bounded.offsetXDp) <= CellLiftSpring.MAX_TUG_DP + 1e-4f)
        assertTrue(abs(bounded.offsetYDp) <= CellLiftSpring.MAX_TUG_DP + 1e-4f)
        assertTrue(abs(bounded.tiltDegrees) <= CellLiftSpring.MAX_ROLL_DEG + 1e-4f)
        assertPoseEnvelope(bounded)
    }

    @Test
    fun verticalDragTugsAlongVerticalAxisAndKeepsOneUniformScale() {
        for (sign in intArrayOf(-1, 1)) {
            val c = GalleryCellMotionController()
            c.begin(3L, 100f, 100f, 0L)
            var t = 0L
            for (i in 1..13) {
                t = i * frameMs
                val y = 100f + sign * 900f * t / 1000f
                c.move(3L, 100f, y, t)
                if (i > 8) assertPoseEnvelope(c.poseFor(3L))
            }
            val pose = c.poseFor(3L)
            assertTrue("vertical tug must follow finger, was ${pose.offsetYDp} for sign $sign", sign * pose.offsetYDp > 3f)
            assertTrue("vertical tug must stay modest, was ${pose.offsetYDp}", abs(pose.offsetYDp) <= CellLiftSpring.MAX_TUG_DP + 1e-4f)
            assertTrue("pure vertical motion must not roll, was ${pose.tiltDegrees}", abs(pose.tiltDegrees) < 1e-3f)
            assertTrue("pure vertical motion keeps lateral offset at zero, was ${pose.offsetXDp}", abs(pose.offsetXDp) < 1e-3f)
            assertTrue("lift is positive while held", pose.lift > 0.5f)
            // One scale is applied to both axes; it is never an anisotropic stretch.
            assertEquals(1f + 0.06f * pose.lift, pose.scale, 1e-6f)
            assertPoseEnvelope(pose)
        }
    }

    @Test
    fun leavingCellImmediatelyReboundsItWhileNewCellLiftsAndRapidRippleEventuallyPrunes() {
        // A directly released spring is genuinely elastic & nonlinear (rubber-band rebound):
        // an 8 dp stretch snaps across zero with a clear tactile recoil, and a deeper 12 dp stretch
        // crosses zero disproportionately faster than a gentle 4 dp pull (Duffing cubic hardening).
        fun measureRebound(stretchDp: Float): Pair<Int, Float> {
            val s = CellLiftSpring()
            s.activate()
            s.setTargets(stretchDp, 0f, 1f, 0f)
            repeat(180) { s.step(0.0015f) }
            s.release()
            var zeroStep = -1
            var undershoot = 0f
            for (step in 1..400) {
                s.step(0.0015f)
                if (zeroStep < 0 && s.offsetXDp <= 0f) zeroStep = step
                undershoot = minOf(undershoot, s.offsetXDp)
            }
            assertTrue("spring for $stretchDp dp must settle", s.isReleasedAtRest())
            return zeroStep to undershoot
        }
        val (smallZero, smallOver) = measureRebound(4f)
        val (midZero, midOver) = measureRebound(8f)
        val (bigZero, bigOver) = measureRebound(12f)
        assertTrue("8dp rubber-band rebound should visibly overshoot zero, was $midOver", midOver < -0.5f)
        assertTrue("8dp rebound stays controlled, was $midOver", midOver > -2.5f)
        assertTrue("deeper 12dp stretch must snap back faster than gentle 4dp pull ($bigZero vs $smallZero)",
            bigZero in 1 until smallZero - 12)
        assertTrue("deeper 12dp stretch carries stronger relative rubber-band recoil ($bigOver vs $smallOver)",
            abs(bigOver) / 12f > abs(smallOver) / 4f + 0.05f)
        assertTrue("mid stretch sits strictly between small and large ($smallZero > $midZero > $bigZero)",
            midZero in (bigZero + 1) until smallZero)

        val c = GalleryCellMotionController()
        c.begin(10L, 50f, 100f, 0L)
        var t = dragRight(c, 10L, 50f, 0L, 64L)

        // Finger crosses into B: old cell starts rebounding right now, new cell activates.
        t += frameMs
        c.advance(t)
        val heldA = c.poseFor(10L)
        assertTrue("A should already be dragged right, was ${heldA.offsetXDp}", heldA.offsetXDp > 4f)
        assertEquals(CellLiftSpring.Z_ACTIVE, heldA.zIndex, 0f)
        c.move(11L, 300f, 100f, t)
        val releasedA = c.poseFor(10L)
        assertEquals("leaving a cell drops it below the active layer", CellLiftSpring.Z_REBOUND, releasedA.zIndex, 0f)
        assertEquals("release is continuous in position", heldA.offsetXDp, releasedA.offsetXDp, 0f)
        assertEquals("release is continuous in lift", heldA.lift, releasedA.lift, 0f)
        assertEquals(11L, c.activeCellId)
        assertEquals(CellLiftSpring.Z_ACTIVE, c.poseFor(11L).zIndex, 0f)

        // A frame later B is visibly lifting and leaning in the still-rightward swipe direction.
        c.advance(t + frameMs)
        val liftedB = c.poseFor(11L)
        assertTrue("B lifts as soon as it becomes active, was ${liftedB.lift}", liftedB.lift > 0.02f)
        assertTrue("B inherits finger velocity and tugs right, was ${liftedB.offsetXDp}", liftedB.offsetXDp > 0.05f)
        assertTrue("B leans in swipe direction, was ${liftedB.tiltDegrees}", liftedB.tiltDegrees > 0f)
        assertPoseEnvelope(liftedB)
        assertTrue("A is still returning a frame later", c.poseFor(10L).zIndex == CellLiftSpring.Z_REBOUND)

        // Continue the fast A -> B -> C stroke while A is still mid-rebound.
        t = dragRight(c, 11L, 300f, t, 32L)
        t += frameMs
        c.move(12L, 500f, 100f, t)
        val idsDuringStroke = c.snapshotActiveIds()
        assertEquals("A, B rebound while C is active", setOf(10L, 11L, 12L), idsDuringStroke)
        assertEquals(12L, c.activeCellId)
        assertEquals(CellLiftSpring.Z_REBOUND, c.poseFor(10L).zIndex, 0f)
        assertEquals(CellLiftSpring.Z_REBOUND, c.poseFor(11L).zIndex, 0f)
        assertEquals(CellLiftSpring.Z_ACTIVE, c.poseFor(12L).zIndex, 0f)
        val cAfterFrame = t + frameMs
        c.advance(cAfterFrame)
        val liftedC = c.poseFor(12L)
        assertTrue("C lifts under the finger", liftedC.lift > 0.02f)
        assertTrue("C tugs in gesture direction", liftedC.offsetXDp > 0f)
        assertPoseEnvelope(liftedC)

        // Releasing the finger lets every remaining ripple finish, even with no more pointer events.
        c.end(cAfterFrame, commit = true)
        var now = cAfterFrame
        var maxX = 0f
        var minX = 0f
        while (now < cAfterFrame + 1200L && c.hasRunningAnimations) {
            now += frameMs
            c.advance(now)
            val a = c.poseFor(10L)
            if (a != CellMotionPose.Rest) {
                assertPoseEnvelope(a)
                assertEquals(CellLiftSpring.Z_REBOUND, a.zIndex, 0f)
                maxX = maxOf(maxX, a.offsetXDp)
                minX = minOf(minX, a.offsetXDp)
            }
        }
        assertFalse("all ripples must settle and be pruned", c.hasRunningAnimations)
        assertTrue(c.cells.isEmpty())
        assertTrue(c.snapshotActiveIds().isEmpty())
        assertRest(c, 10L)
        assertRest(c, 11L)
        assertRest(c, 12L)
        assertTrue("A's elastic return should have crossed zero, range $minX..$maxX", minX < 0f && maxX > 0f)
    }

    @Test
    fun commitAndCancelBothReboundSmoothlyFromZeroVelocityWithoutOutwardKick() {
        var commitTrajectory = FloatArray(0)
        for (commit in booleanArrayOf(false, true)) {
            val c = GalleryCellMotionController()
            c.begin(1L, 100f, 100f, 0L)
            var t = 0L
            // Pull right steadily, then hold still while the finger stays down so velocity decays.
            for (i in 1..15) {
                t = i * frameMs
                c.move(1L, 100f + 700f * t / 1000f, 100f, t)
            }
            while (t < 480L) {
                t += frameMs
                c.advance(t)
            }
            val before = c.poseFor(1L)
            assertTrue("held cell should sit displaced to the right, was ${before.offsetXDp}", before.offsetXDp > 5f)
            val springBefore = c.cells.getValue(1L)
            val vxBefore = springBefore.velocityXDpS
            assertTrue("velocity should have faded while resting, was $vxBefore", abs(vxBefore) < 5f)
            c.end(t, commit)
            assertEquals("end must not launch an extra throw", vxBefore, springBefore.velocityXDpS, 0f)
            val after = c.poseFor(1L)
            assertEquals("release continuous in X", before.offsetXDp, after.offsetXDp, 0f)
            assertEquals("release continuous in Y", before.offsetYDp, after.offsetYDp, 0f)
            assertEquals("release continuous in lift", before.lift, after.lift, 0f)
            assertEquals("release continuous in tilt", before.tiltDegrees, after.tiltDegrees, 0f)
            assertEquals("released cell returns in rebound layer", CellLiftSpring.Z_REBOUND, after.zIndex, 0f)
            assertTrue(c.hasRunningAnimations)

            val trajectory = ArrayList<Float>()
            var maxOutward = abs(after.offsetXDp)
            var settledAt = -1L
            for (i in 1..200) {
                val now = t + i * frameMs
                c.advance(now)
                val p = c.poseFor(1L)
                if (p == CellMotionPose.Rest) {
                    settledAt = now - t
                    break
                }
                assertPoseEnvelope(p)
                assertTrue("rebound must never fly out again: ${p.offsetXDp}", abs(p.offsetXDp) <= CellLiftSpring.MAX_TUG_DP)
                maxOutward = maxOf(maxOutward, abs(p.offsetXDp))
                trajectory.add(p.offsetXDp)
            }
            assertTrue("settle time $settledAt ms for commit=$commit", settledAt in 60L..600L)
            assertTrue("cancel/commit add no outward kick: $maxOutward vs ${after.offsetXDp}",
                maxOutward <= abs(after.offsetXDp) + 0.1f)
            assertRest(c, 1L)
            assertTrue(c.cells.isEmpty())
            if (commit) {
                // The two paths are the same physical spring; neither gets a special release throw.
                assertEquals(commitTrajectory.size, trajectory.size)
                for (i in trajectory.indices) assertEquals(commitTrajectory[i], trajectory[i], 0f)
            } else {
                commitTrajectory = trajectory.toFloatArray()
            }
        }
    }

    @Test
    fun fastReleaseKeepsInstantStateThenSettlesWithoutLeavingEnvelope() {
        val c = GalleryCellMotionController()
        c.begin(5L, 100f, 100f, 0L)
        val t = dragRight(c, 5L, 100f, 0L, 80L)
        val before = c.poseFor(5L)
        assertTrue(before.tiltDegrees > 1f)
        assertTrue(c.cells.getValue(5L).velocityXDpS > 0f)
        c.end(t, commit = false)
        val after = c.poseFor(5L)
        assertEquals(before.offsetXDp, after.offsetXDp, 0f)
        assertEquals(before.offsetYDp, after.offsetYDp, 0f)
        assertEquals(before.lift, after.lift, 0f)
        assertEquals(before.tiltDegrees, after.tiltDegrees, 0f)
        assertEquals(CellLiftSpring.Z_REBOUND, after.zIndex, 0f)
        var now = t
        var settled = -1L
        while (now < t + 1200L && c.hasRunningAnimations) {
            now += frameMs
            c.advance(now)
            val p = c.poseFor(5L)
            if (p == CellMotionPose.Rest) {
                settled = now - t
                break
            }
            assertPoseEnvelope(p)
            assertEquals(CellLiftSpring.Z_REBOUND, p.zIndex, 0f)
        }
        assertTrue("fast cancel must still settle promptly, took $settled ms", settled in 80L..600L)
        assertRest(c, 5L)
        assertTrue(c.snapshotActiveIds().isEmpty())
    }

    @Test
    fun longFrameHitchesStayFiniteBoundedAndSettle() {
        // 128 ms frame while the finger is still holding the cell.
        val active = GalleryCellMotionController()
        active.begin(1L, 100f, 100f, 0L)
        var t = dragRight(active, 1L, 100f, 0L, 80L)
        active.advance(t + 128L)
        val after128 = active.poseFor(1L)
        assertPoseEnvelope(after128)
        assertEquals(CellLiftSpring.Z_ACTIVE, after128.zIndex, 0f)
        assertTrue(active.hasRunningAnimations)
        active.end(t + 128L, commit = true)
        var now = t + 128L
        while (now < t + 2000L && active.hasRunningAnimations) {
            now += frameMs
            active.advance(now)
            if (active.poseFor(1L) != CellMotionPose.Rest) assertPoseEnvelope(active.poseFor(1L))
        }
        assertFalse("128 ms frame must not prevent settling", active.hasRunningAnimations)
        assertRest(active, 1L)

        // 300 ms hitch beyond MAX_CATCH_UP_MS: still finite, bounded, no unbounded catch-up burst.
        val hitch = GalleryCellMotionController()
        hitch.begin(2L, 100f, 100f, 0L)
        t = dragRight(hitch, 2L, 100f, 0L, 80L)
        hitch.advance(t + 300L)
        val after300 = hitch.poseFor(2L)
        assertPoseEnvelope(after300)
        assertTrue("drop must leave the cell under the finger", after300.lift > 0.1f)
        assertTrue("idle velocity decays over the dropped tail", abs(hitch.velocityXDpS) < 1200f)
        hitch.end(t + 300L, commit = false)
        now = t + 300L
        while (now < t + 2400L && hitch.hasRunningAnimations) {
            now += frameMs
            hitch.advance(now)
            if (hitch.poseFor(2L) != CellMotionPose.Rest) assertPoseEnvelope(hitch.poseFor(2L))
        }
        assertFalse("300 ms frame must settle eventually", hitch.hasRunningAnimations)
        assertRest(hitch, 2L)

        // A 300 ms single frame that lands during rebound must also stay bounded and finish.
        val rebound = GalleryCellMotionController()
        rebound.begin(3L, 100f, 100f, 0L)
        t = dragRight(rebound, 3L, 100f, 0L, 80L)
        rebound.end(t, commit = true)
        rebound.advance(t + 300L)
        val reboundHitch = rebound.poseFor(3L)
        if (reboundHitch != CellMotionPose.Rest) {
            assertPoseEnvelope(reboundHitch)
            assertEquals(CellLiftSpring.Z_REBOUND, reboundHitch.zIndex, 0f)
        }
        now = t + 300L
        while (now < t + 2400L && rebound.hasRunningAnimations) {
            now += frameMs
            rebound.advance(now)
            if (rebound.poseFor(3L) != CellMotionPose.Rest) assertPoseEnvelope(rebound.poseFor(3L))
        }
        assertFalse(rebound.hasRunningAnimations)
        assertRest(rebound, 3L)
    }

    @Test
    fun disabledAnimationsSnapEveryCellToRestImmediatelyAndNeverRequestFrames() {
        val off = GalleryCellMotionController()
        off.begin(1L, 10f, 10f, 0L, animationsEnabled = false)
        assertRest(off, 1L)
        assertTrue(off.snapshotActiveIds().isEmpty())
        off.move(1L, 200f, 80f, 16L, animationsEnabled = false)
        assertRest(off, 1L)
        off.advance(24L, animationsEnabled = false)
        assertRest(off, 1L)
        off.end(100L, commit = true, animationsEnabled = false)
        assertRest(off, 1L)
        assertTrue(off.cells.isEmpty())

        // Animations switched off mid-flight: same instant Rest, no lingering rebound frames.
        val mid = GalleryCellMotionController()
        mid.begin(2L, 10f, 10f, 0L)
        mid.move(2L, 40f, 10f, 16L)
        mid.advance(32L)
        assertTrue("feedback was visibly moving before the switch", mid.poseFor(2L).lift > 0f)
        assertTrue(mid.hasRunningAnimations)
        mid.advance(40L, animationsEnabled = false)
        assertRest(mid, 2L)
        assertTrue(mid.cells.isEmpty())
        mid.advance(100L, animationsEnabled = false)
        assertRest(mid, 2L)

        val ending = GalleryCellMotionController()
        ending.begin(3L, 10f, 10f, 0L)
        ending.move(3L, 90f, 20f, 16L)
        ending.advance(32L)
        assertTrue(ending.hasRunningAnimations)
        ending.end(40L, commit = false, animationsEnabled = false)
        assertRest(ending, 3L)
        assertTrue(ending.snapshotActiveIds().isEmpty())
        ending.advance(500L)
        assertRest(ending, 3L)
    }
}
