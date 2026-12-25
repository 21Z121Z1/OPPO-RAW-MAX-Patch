package com.imaging.capability.ui.panel

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM checks for the exit-ownership rules used by SeamlessHostActivity.
 *
 * They do not claim to exercise Choreographer, KIT or a ROM: they pin the decisions that stop the
 * app from previewing without real landing pixels and from reopening an activity that already
 * issued its finish.
 */
class PickerReturnPolicyTest {
    private val target = Any()
    private val snapshot = Any()

    @Test
    fun previewIsArmedOnlyWhenBothTargetAndCapturedSnapshotExist() {
        assertTrue(PickerReturnPolicy.canArmPreview(target, snapshot))
        assertFalse("rotation/resize or missing PixelCopy result", PickerReturnPolicy.canArmPreview(target, null))
        assertFalse("live source + unavailable", PickerReturnPolicy.canArmPreview(null, snapshot))
        assertFalse(PickerReturnPolicy.canArmPreview(null, null))
    }

    @Test
    fun liveLocalCloseAcceptsReopenTap() {
        assertTrue(PickerReturnPolicy.acceptsReopenGesture(closingLocally = true, delivered = false, closePrepared = false, finishing = false))
    }

    @Test
    fun deliveredResultCannotBeCancelledBySourceTap() {
        assertFalse(PickerReturnPolicy.acceptsReopenGesture(closingLocally = true, delivered = true, closePrepared = false, finishing = false))
    }

    @Test
    fun closeAlreadyHandedToSuperFinishRejectsReopen() {
        // finishLocalTransition(): closePrepared=true, super.finish() -> framework may already report finishing.
        assertFalse(PickerReturnPolicy.acceptsReopenGesture(closingLocally = true, delivered = false, closePrepared = true, finishing = false))
        assertFalse(PickerReturnPolicy.acceptsReopenGesture(closingLocally = true, delivered = false, closePrepared = true, finishing = true))
        assertFalse(PickerReturnPolicy.acceptsReopenGesture(closingLocally = true, delivered = false, closePrepared = false, finishing = true))
    }

    @Test
    fun sourcePlusRestoreWaitsForWhicheverOwnerIsStillLanding() {
        assertTrue(PickerReturnPolicy.shouldRestoreSourcePlus(closingKit = false, localInFlight = false))
        assertFalse("KIT native close still landing", PickerReturnPolicy.shouldRestoreSourcePlus(closingKit = true, localInFlight = false))
        assertFalse("app-local return still settling to source", PickerReturnPolicy.shouldRestoreSourcePlus(closingKit = false, localInFlight = true))
        assertFalse(PickerReturnPolicy.shouldRestoreSourcePlus(closingKit = true, localInFlight = true))
    }

    @Test
    fun previewAndNativeOwnedStatesNeverEnterLocalReopen() {
        assertFalse("still dragging / rebounding", PickerReturnPolicy.acceptsReopenGesture(closingLocally = false, delivered = false, closePrepared = false, finishing = false))
        assertFalse("native close prepared", PickerReturnPolicy.acceptsReopenGesture(closingLocally = false, delivered = false, closePrepared = true, finishing = false))
    }

    // ---------------------------------------------------------------------------------------------
    // Same-window gallery picker contract (GalleryWindowState in StudioSpaceOverlay.kt).
    // Pure JVM checks: no Activity, Choreographer, bridge or Android framework is touched.
    // ---------------------------------------------------------------------------------------------

    @Test
    fun closingGallerySwallowsSecondBackAndNeverExitsToMainActivity() {
        val opened = GalleryWindowState().onOpen()
        assertTrue(opened.handlesBack)
        val closing = opened.onBack()
        assertEquals(GalleryWindowPhase.CLOSING, closing.phase)
        assertTrue(closing.isClosing)
        assertTrue("closing morph still owns Back", closing.handlesBack)
        val secondBack = closing.onBack()
        assertEquals("second Back during closing is swallowed", closing, secondBack)
        assertTrue(secondBack.handlesBack)
        assertTrue(secondBack.isClosing)
    }

    @Test
    fun plusReversesClosingGalleryBeforeDelivery() {
        val closing = GalleryWindowState().onOpen().onBack()
        assertFalse(closing.delivered)
        assertTrue(closing.canReopenFromPlus())
        val reopened = closing.onPlusTapped()
        assertEquals(GalleryWindowPhase.OPEN, reopened.phase)
        assertFalse(reopened.delivered)
        assertFalse(reopened.isClosing)
        assertTrue(reopened.handlesBack)
        assertFalse("an open gallery is not a reversible collapse", reopened.canReopenFromPlus())
    }

    @Test
    fun deliveredGalleryCollapseRejectsPlusReopenAndStillSwallowsBack() {
        val delivered = GalleryWindowState().onOpen().onDelivered()
        assertTrue(delivered.isClosing)
        assertTrue(delivered.delivered)
        assertFalse(delivered.canReopenFromPlus())
        assertEquals("+ cannot reverse a delivered collapse", delivered, delivered.onPlusTapped())
        assertTrue("collapse still owns Back until landed", delivered.handlesBack)
        assertEquals(delivered, delivered.onBack())
        assertEquals(delivered, delivered.onOpen())
        val closed = delivered.onClosed()
        assertEquals(GalleryWindowPhase.CLOSED, closed.phase)
        assertFalse(closed.delivered)
        assertFalse(closed.handlesBack)
        assertFalse(closed.canReopenFromPlus())
    }

    @Test
    fun idleGalleryNeitherClaimsBackNorAllowsReopen() {
        val idle = GalleryWindowState()
        assertFalse(idle.isVisible)
        assertFalse(idle.handlesBack)
        assertFalse(idle.canReopenFromPlus())
        assertEquals(idle, idle.onPlusTapped())
        assertEquals(idle, idle.onBack())
        assertEquals(idle, idle.onDelivered())
        assertEquals(GalleryWindowPhase.OPEN, idle.onOpen().phase)
    }
}
