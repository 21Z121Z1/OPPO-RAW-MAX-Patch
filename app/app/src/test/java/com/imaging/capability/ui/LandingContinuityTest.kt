package com.imaging.capability.ui

import com.imaging.capability.ui.components.SurfaceFrame
import com.imaging.capability.ui.components.SurfacePath
import com.imaging.capability.ui.components.previewFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LandingContinuityTest {
    private val full = SurfaceFrame(720f, 1584f, 1440f, 3168f, 0f, 1f)
    private val plus = SurfaceFrame(1286f, 2944f, 196f, 196f, 98f, 0f)

    private fun assertFrameNear(label: String, expected: SurfaceFrame, actual: SurfaceFrame,
                                geometryTol: Float, scaleTol: Float = .0005f) {
        assertEquals("$label cx", expected.cx, actual.cx, geometryTol)
        assertEquals("$label cy", expected.cy, actual.cy, geometryTol)
        assertEquals("$label width", expected.width, actual.width, geometryTol)
        assertEquals("$label height", expected.height, actual.height, geometryTol)
        assertEquals("$label corner", expected.corner, actual.corner, geometryTol)
        assertEquals("$label open", expected.open, actual.open, .00001f)
        assertEquals("$label sourceScale", expected.sourceScale, actual.sourceScale, scaleTol)
    }

    private fun close(from: SurfaceFrame, v: FloatArray = FloatArray(6)) =
        SurfacePath(from, plus, v, 3.5f, 1440f, 3168f)

    @Test fun reenterDuringCompressionHasNoSecondDipOrLastFrameJump() {
        val first = close(full)
        assertTrue("closing path must schedule the landing impulse", first.impactTimeNorm in .05f.. .9f)
        assertTrue("zero-release landing sits inside the momentum range", first.impactIntensity in .35f..1f)
        // Sample the rebound near its compression peak: shortly after the trigger the independent
        // sourceScale spring is below 1, but the pose itself has already moved on.
        val interruptions = listOf(first.impactTimeNorm + .02f, first.impactTimeNorm + .05f, first.impactTimeNorm + .09f)
        // Same clock with a non-zero release vector: re-entry during the landing pulse must keep
        // position/size/corner/open continuous too, not only sourceScale.
        val movingFirst = SurfacePath(full, plus,
            floatArrayOf(-600f, 500f, -900f, -1200f, 200f, 0f), 3.5f, 1440f, 3168f)
        for (interruption in interruptions) {
            assertTrue("interruption $interruption inside clock", interruption < .98f)
            val pressed = first.sample(interruption)
            assertTrue("landing pulse should be pressing at $interruption, got ${pressed.sourceScale}", pressed.sourceScale < 1f)
            assertTrue("pulse stays in physical range: ${pressed.sourceScale}", pressed.sourceScale in .925f..1.01f)
            val touch = previewFrame(pressed, .0001f, 128f, 12f, false, 1440f, 3168f, 3.5f)
            assertEquals("grabbing again must preserve the pressed control",
                pressed.sourceScale, touch.sourceScale, .0005f)
            // p -> 0+ of the preview must restore the anchored pose in every channel.
            assertFrameNear("pressed -> preview p=1e-4 at $interruption", pressed, touch,
                geometryTol = .10f, scaleTol = .0005f)
            val resumed = close(pressed)
            // t=0 is exact from; the new closing spring starts at the current sourceScale.
            assertFrameNear("resumed t=0 at $interruption", pressed, resumed.sample(0f), .001f)
            assertFrameNear("resumed t=1e-4 at $interruption", pressed, resumed.sample(.0001f), .05f)
            assertEquals("must be at rest before the exact-end shortcut", plus.sourceScale,
                resumed.sample(.9999f).sourceScale, .0005f)
            assertFrameNear("resumed t=.9999 at $interruption", plus, resumed.sample(.9999f), .05f)
            var minScale = 1f
            for (i in 0..480) {
                val frame = resumed.sample(i / 480f)
                val scale = frame.sourceScale
                minScale = minOf(minScale, scale)
                // Starting at .96-ish must never multiply a second landing dip below the absolute
                // head-room floor (~.935 for the strongest throw). Compound multiplication would
                // land near .96 * .96 = .92 or lower.
                assertTrue("landing pulse compounded to $scale at $interruption/$i", scale in .93f..1.0101f)
                assertTrue("non-finite geometry at $i/480", frame.cx.isFinite() && frame.cy.isFinite() &&
                    frame.width.isFinite() && frame.height.isFinite() && frame.corner.isFinite())
            }
            assertTrue("resumed close must rebound to 1, min=$minScale", minScale >= .93f)
            // Non-zero release momentum must also re-anchor on the rendered frame at the instant
            // of a second grab.
            val movingPressed = movingFirst.sample(interruption)
            assertTrue(movingPressed.cx.isFinite() && movingPressed.width.isFinite())
            assertTrue("moving landing also compresses", movingPressed.sourceScale < 1f)
            val movingTouch = previewFrame(movingPressed, .0001f, 96f, -24f, false, 1440f, 3168f, 3.5f)
            assertFrameNear("moving pressed -> preview at $interruption", movingPressed, movingTouch,
                geometryTol = .20f, scaleTol = .0005f)
            val movingResumed = SurfacePath(movingPressed, plus,
                floatArrayOf(-600f, 500f, -900f, -1200f, 200f, 0f), 3.5f, 1440f, 3168f)
            assertFrameNear("moving resumed t=0 at $interruption", movingPressed,
                movingResumed.sample(0f), .001f)
            for (i in 0..240) {
                val s = movingResumed.sample(i / 240f)
                assertTrue("moving resumed scale ${s.sourceScale}", s.sourceScale in .925f..1.01f)
                assertTrue("moving resumed finite", s.cx.isFinite() && s.cy.isFinite() && s.width.isFinite() && s.height.isFinite())
            }
        }
        // A fresh grab mid-animation resets the one-shot delivery latch, and a full closing path
        // hits its heaviest compression near the impulse arrival, not at a fixed old phase.
        var deepest = first.sample(0f)
        var deepestT = 0f
        for (i in 0..1800) {
            val t = i / 1800f
            val f = first.sample(t)
            if (f.sourceScale < deepest.sourceScale) { deepest = f; deepestT = t }
        }
        assertTrue("pulse must be visibly pressed: ${deepest.sourceScale}", deepest.sourceScale in .935f.. .975f)
        assertTrue("compression follows the impact trigger", deepestT >= first.impactTimeNorm && deepestT <= first.impactTimeNorm + .16f)
        assertFrameNear("deepest frame anchors preview", deepest,
            previewFrame(deepest, .0001f, 40f, -12f, false, 1440f, 3168f, 3.5f), geometryTol = .12f)
    }
}
