package io.opendroid.app.ui

import android.content.pm.ActivityInfo
import android.view.KeyEvent
import io.opendroid.app.computeRecommendedDisplaySize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayInteractionTest {

    @Test
    fun singleFingerTouchAlwaysForwardsToGuest() {
        val tracker = DisplayGestureTracker(density = 3f)
        val p0 = listOf(TouchPointerSample(0, 200f, 100f))
        assertEquals(
            DisplayGestureOutcome.FORWARD_TO_GUEST,
            tracker.onEvent(DisplayGestureTracker.ACTION_DOWN, 0L, 2400, p0),
        )
        assertEquals(
            DisplayGestureOutcome.FORWARD_TO_GUEST,
            tracker.onEvent(
                DisplayGestureTracker.ACTION_MOVE,
                80L,
                2400,
                listOf(TouchPointerSample(0, 200f, 450f)),
            ),
        )
        assertEquals(
            DisplayGestureOutcome.FORWARD_TO_GUEST,
            tracker.onEvent(
                DisplayGestureTracker.ACTION_UP,
                140L,
                2400,
                listOf(TouchPointerSample(0, 200f, 450f)),
            ),
        )
    }

    @Test
    fun threeFingerQuickTapTriggersControlOverlay() {
        val tracker = DisplayGestureTracker(density = 3f)
        val p1 = listOf(TouchPointerSample(0, 300f, 900f))
        val p2 = p1 + TouchPointerSample(1, 500f, 910f)
        val p3 = p2 + TouchPointerSample(2, 700f, 895f)

        assertEquals(DisplayGestureOutcome.FORWARD_TO_GUEST, tracker.onEvent(DisplayGestureTracker.ACTION_DOWN, 100L, 2400, p1))
        assertEquals(DisplayGestureOutcome.FORWARD_TO_GUEST, tracker.onEvent(DisplayGestureTracker.ACTION_POINTER_DOWN, 120L, 2400, p2))
        assertEquals(DisplayGestureOutcome.FORWARD_TO_GUEST, tracker.onEvent(DisplayGestureTracker.ACTION_POINTER_DOWN, 140L, 2400, p3))
        assertEquals(DisplayGestureOutcome.FORWARD_TO_GUEST, tracker.onEvent(DisplayGestureTracker.ACTION_POINTER_UP, 200L, 2400, p3))
        assertEquals(DisplayGestureOutcome.FORWARD_TO_GUEST, tracker.onEvent(DisplayGestureTracker.ACTION_POINTER_UP, 220L, 2400, p2))
        assertEquals(DisplayGestureOutcome.THREE_FINGER_TAP, tracker.onEvent(DisplayGestureTracker.ACTION_UP, 260L, 2400, p1))
    }

    @Test
    fun threeFingerSlowHoldOrLargeMoveDoesNotTriggerTap() {
        val tracker = DisplayGestureTracker(density = 3f)
        val p1 = listOf(TouchPointerSample(0, 300f, 900f))
        val p2 = p1 + TouchPointerSample(1, 500f, 900f)
        val p3 = p2 + TouchPointerSample(2, 700f, 900f)

        // Slow hold (> 400ms)
        tracker.onEvent(DisplayGestureTracker.ACTION_DOWN, 0L, 2400, p1)
        tracker.onEvent(DisplayGestureTracker.ACTION_POINTER_DOWN, 10L, 2400, p2)
        tracker.onEvent(DisplayGestureTracker.ACTION_POINTER_DOWN, 20L, 2400, p3)
        assertEquals(DisplayGestureOutcome.FORWARD_TO_GUEST, tracker.onEvent(DisplayGestureTracker.ACTION_UP, 500L, 2400, p1))

        // Large drag (> 28dp * 3 = 84px)
        tracker.onEvent(DisplayGestureTracker.ACTION_DOWN, 1000L, 2400, p1)
        tracker.onEvent(DisplayGestureTracker.ACTION_POINTER_DOWN, 1010L, 2400, p2)
        tracker.onEvent(DisplayGestureTracker.ACTION_POINTER_DOWN, 1020L, 2400, p3)
        val moved = listOf(
            TouchPointerSample(0, 300f, 1060f),
            TouchPointerSample(1, 500f, 1060f),
            TouchPointerSample(2, 700f, 1060f),
        )
        tracker.onEvent(DisplayGestureTracker.ACTION_MOVE, 1100L, 2400, moved)
        assertEquals(DisplayGestureOutcome.FORWARD_TO_GUEST, tracker.onEvent(DisplayGestureTracker.ACTION_UP, 1150L, 2400, moved.take(1)))
    }

    @Test
    fun twoFingerTopSwipeDownExpandsGuestShadeAndSwallowsRemainder() {
        val tracker = DisplayGestureTracker(density = 3f) // threshold = 56 * 3 = 168px
        val p1 = listOf(TouchPointerSample(0, 360f, 220f))
        val p2 = p1 + TouchPointerSample(1, 620f, 240f) // avgY = 230 <= 2400 * 0.28 (672)

        assertEquals(DisplayGestureOutcome.FORWARD_TO_GUEST, tracker.onEvent(DisplayGestureTracker.ACTION_DOWN, 0L, 2400, p1))
        assertEquals(DisplayGestureOutcome.FORWARD_TO_GUEST, tracker.onEvent(DisplayGestureTracker.ACTION_POINTER_DOWN, 20L, 2400, p2))

        val dragged = listOf(
            TouchPointerSample(0, 365f, 430f),
            TouchPointerSample(1, 625f, 440f),
        )
        assertEquals(
            DisplayGestureOutcome.TWO_FINGER_TOP_SWIPE_DOWN,
            tracker.onEvent(DisplayGestureTracker.ACTION_MOVE, 160L, 2400, dragged),
        )
        // Subsequent move & up in the same gesture must be swallowed without re-firing.
        assertEquals(DisplayGestureOutcome.SWALLOW, tracker.onEvent(DisplayGestureTracker.ACTION_MOVE, 200L, 2400, dragged))
        assertEquals(DisplayGestureOutcome.SWALLOW, tracker.onEvent(DisplayGestureTracker.ACTION_UP, 240L, 2400, dragged.take(1)))
    }

    @Test
    fun twoFingerSwipeInLowerAreaDoesNotTriggerGuestShade() {
        val tracker = DisplayGestureTracker(density = 3f)
        val p1 = listOf(TouchPointerSample(0, 360f, 1100f))
        val p2 = p1 + TouchPointerSample(1, 620f, 1120f) // avgY = 1110 > 672

        tracker.onEvent(DisplayGestureTracker.ACTION_DOWN, 0L, 2400, p1)
        tracker.onEvent(DisplayGestureTracker.ACTION_POINTER_DOWN, 20L, 2400, p2)
        val dragged = listOf(
            TouchPointerSample(0, 360f, 1400f),
            TouchPointerSample(1, 620f, 1420f),
        )
        assertEquals(
            DisplayGestureOutcome.FORWARD_TO_GUEST,
            tracker.onEvent(DisplayGestureTracker.ACTION_MOVE, 160L, 2400, dragged),
        )
    }

    @Test
    fun guestKeyRouterMatchesOnlyVolumeKeys() {
        assertTrue(GuestKeyRouter.isGuestVolumeKey(KeyEvent.KEYCODE_VOLUME_UP))
        assertTrue(GuestKeyRouter.isGuestVolumeKey(KeyEvent.KEYCODE_VOLUME_DOWN))
        assertTrue(GuestKeyRouter.isGuestVolumeKey(KeyEvent.KEYCODE_VOLUME_MUTE))
        assertFalse(GuestKeyRouter.isGuestVolumeKey(KeyEvent.KEYCODE_BACK))
        assertFalse(GuestKeyRouter.isGuestVolumeKey(KeyEvent.KEYCODE_POWER))
    }

    @Test
    fun recommendedDisplayPreservesTallPhoneFullscreenAspect() {
        // 20:9 phone (1080x2400) -> 720x1600
        val (w20, h20, dpi20) = computeRecommendedDisplaySize(1080, 2400)
        assertEquals(720, w20)
        assertEquals(1600, h20)
        assertEquals(320, dpi20)
        assertEquals(0, w20 % 8)
        assertEquals(0, h20 % 8)

        // Tall 21:9 phone (1080x2520) -> 720x1680 (no longer clamped at 1600)
        val (w21, h21, _) = computeRecommendedDisplaySize(1080, 2520)
        assertEquals(720, w21)
        assertEquals(1680, h21)
        assertEquals(0, h21 % 8)

        // Landscape input still normalizes to portrait shortSide x longSide
        val (wLand, hLand, _) = computeRecommendedDisplaySize(2400, 1080)
        assertEquals(720, wLand)
        assertEquals(1600, hLand)
    }

    @Test
    fun hostOrientationLocksToGuestNaturalOrientationAndAspect() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, hostOrientationForGuestDisplay(720, 1600))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, hostOrientationForGuestDisplay(1080, 2400))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, hostOrientationForGuestDisplay(0, 0))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, hostOrientationForGuestDisplay(1600, 720))

        assertEquals(0.45f, guestDisplayAspectRatio(720, 1600)!!, 0.0001f)
        assertEquals(1600f / 720f, guestDisplayAspectRatio(1600, 720)!!, 0.0001f)
        assertNull(guestDisplayAspectRatio(0, 1600))
        assertNull(guestDisplayAspectRatio(720, 0))
    }
}
