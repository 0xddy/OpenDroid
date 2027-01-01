package io.opendroid.app.ui

import android.content.pm.ActivityInfo
import android.view.KeyEvent
import kotlin.math.abs

/**
 * The guest virtual panel has a fixed natural orientation (typically portrait, e.g. 720×1600),
 * and Android inside the guest rotates landscape games within that panel itself. Locking the host
 * Activity to the panel's natural orientation prevents Android from double-rotating and squishing
 * the SurfaceView when the user turns the phone sideways for a landscape game.
 */
internal fun hostOrientationForGuestDisplay(guestWidth: Int, guestHeight: Int): Int =
    if (guestWidth > 0 && guestHeight > 0 && guestWidth > guestHeight) {
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    } else {
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }

internal fun guestDisplayAspectRatio(guestWidth: Int, guestHeight: Int): Float? =
    if (guestWidth > 0 && guestHeight > 0) {
        guestWidth.toFloat() / guestHeight.toFloat()
    } else {
        null
    }

/**
 * Persisted preferences governing fullscreen display & inside-outside interaction.
 */
data class DisplayPreferences(
    val edgeHandleEnabled: Boolean = true,
    val avoidCutout: Boolean = false,
    val keepScreenOn: Boolean = true,
    val edgeHandleOnRight: Boolean = true,
    val edgeHandleYFraction: Float = 0.50f,
    val seenFullscreenGuide: Boolean = false,
)

/**
 * Monotonic request emitted when MainActivity wants OpenDroidRoot to jump directly into
 * an instance's fullscreen display (e.g. from notification tap or debug launch).
 */
data class DisplayOpenRequest(
    val instanceId: String,
    val nonce: Long,
)

/**
 * Routes hardware volume keys from MainActivity.dispatchKeyEvent directly to the active
 * fullscreen guest while ContainerDisplayScreen is on screen.
 */
object GuestKeyRouter {
    @Volatile
    var handler: ((KeyEvent) -> Boolean)? = null

    private val GUEST_PASSTHROUGH_KEYS = setOf(
        KeyEvent.KEYCODE_VOLUME_UP,
        KeyEvent.KEYCODE_VOLUME_DOWN,
        KeyEvent.KEYCODE_VOLUME_MUTE,
    )

    fun isGuestVolumeKey(keyCode: Int): Boolean = keyCode in GUEST_PASSTHROUGH_KEYS
}

enum class DisplayGestureOutcome {
    /** Forward this motion event normally to the guest touchscreen. */
    FORWARD_TO_GUEST,

    /** Gesture consumed; swallow further events until pointer lift (already cancelled guest touch). */
    SWALLOW,

    /** Three-finger quick tap recognized -> open control overlay / minimize. */
    THREE_FINGER_TAP,

    /** Two-finger downward swipe from top region -> expand guest notification shade. */
    TWO_FINGER_TOP_SWIPE_DOWN,
}

data class TouchPointerSample(
    val id: Int,
    val x: Float,
    val y: Float,
)

/**
 * Pure, unit-testable multi-finger gesture recognizer layered cleanly in front of guest touch forwarding:
 * - Single-finger input & standard pinch/scroll go straight to the guest with zero latency.
 * - Three-finger quick tap (< 400ms, small drift) -> invokes OpenDroid control overlay.
 * - Two-finger downward swipe starting in the top 28% of the screen -> expands guest notification
 *   shade via `cmd statusbar expand-notifications` without conflicting with host top-edge swipes.
 *
 * Whenever a host-level gesture triggers, the caller sends `TouchAction.CANCEL` once to the guest
 * so no stuck touch contacts remain inside guest apps.
 */
class DisplayGestureTracker(
    private val density: Float = 3f,
) {
    private val threeFingerDriftPx = 28f * density
    private val twoFingerSwipeDistancePx = 56f * density
    private val topZoneFraction = 0.28f

    private var swallowed = false

    // Three-finger tap tracking
    private var threeArmed = false
    private var threeStartMs = 0L
    private val threeStartX = FloatArray(3)
    private val threeStartY = FloatArray(3)

    // Two-finger top-down swipe tracking (guest notification shade)
    private var twoTopArmed = false
    private var twoStartMs = 0L
    private var twoStartAvgX = 0f
    private var twoStartAvgY = 0f

    fun reset() {
        swallowed = false
        threeArmed = false
        twoTopArmed = false
    }

    fun onEvent(
        actionMasked: Int,
        eventTimeMs: Long,
        viewHeightPx: Int,
        pointers: List<TouchPointerSample>,
    ): DisplayGestureOutcome {
        val count = pointers.size
        when (actionMasked) {
            ACTION_DOWN -> {
                swallowed = false
                threeArmed = false
                twoTopArmed = false
                return DisplayGestureOutcome.FORWARD_TO_GUEST
            }

            ACTION_POINTER_DOWN -> {
                if (swallowed) return DisplayGestureOutcome.SWALLOW
                when (count) {
                    2 -> {
                        if (viewHeightPx > 0) {
                            val avgX = (pointers[0].x + pointers[1].x) * 0.5f
                            val avgY = (pointers[0].y + pointers[1].y) * 0.5f
                            if (avgY <= viewHeightPx * topZoneFraction) {
                                twoTopArmed = true
                                twoStartMs = eventTimeMs
                                twoStartAvgX = avgX
                                twoStartAvgY = avgY
                            }
                        }
                    }

                    3 -> {
                        twoTopArmed = false
                        threeArmed = true
                        threeStartMs = eventTimeMs
                        for (i in 0 until 3) {
                            threeStartX[i] = pointers[i].x
                            threeStartY[i] = pointers[i].y
                        }
                    }

                    else -> {
                        threeArmed = false
                        twoTopArmed = false
                    }
                }
                return DisplayGestureOutcome.FORWARD_TO_GUEST
            }

            ACTION_MOVE -> {
                if (swallowed) return DisplayGestureOutcome.SWALLOW
                if (threeArmed) {
                    val checkCount = minOf(3, count)
                    for (i in 0 until checkCount) {
                        if (abs(pointers[i].x - threeStartX[i]) > threeFingerDriftPx ||
                            abs(pointers[i].y - threeStartY[i]) > threeFingerDriftPx
                        ) {
                            threeArmed = false
                            break
                        }
                    }
                }
                if (twoTopArmed && count == 2) {
                    val elapsed = eventTimeMs - twoStartMs
                    if (elapsed > TWO_FINGER_SWIPE_TIMEOUT_MS) {
                        twoTopArmed = false
                    } else {
                        val avgX = (pointers[0].x + pointers[1].x) * 0.5f
                        val avgY = (pointers[0].y + pointers[1].y) * 0.5f
                        val dx = avgX - twoStartAvgX
                        val dy = avgY - twoStartAvgY
                        if (dy >= twoFingerSwipeDistancePx && dy > abs(dx) * 1.4f) {
                            twoTopArmed = false
                            swallowed = true
                            return DisplayGestureOutcome.TWO_FINGER_TOP_SWIPE_DOWN
                        }
                    }
                }
                return DisplayGestureOutcome.FORWARD_TO_GUEST
            }

            ACTION_POINTER_UP -> {
                if (swallowed) return DisplayGestureOutcome.SWALLOW
                if (twoTopArmed && count <= 2) {
                    twoTopArmed = false
                }
                return DisplayGestureOutcome.FORWARD_TO_GUEST
            }

            ACTION_UP -> {
                val wasSwallowed = swallowed
                val triggerThree = !wasSwallowed && threeArmed && (eventTimeMs - threeStartMs) < THREE_FINGER_TAP_MAX_MS
                reset()
                return when {
                    wasSwallowed -> DisplayGestureOutcome.SWALLOW
                    triggerThree -> DisplayGestureOutcome.THREE_FINGER_TAP
                    else -> DisplayGestureOutcome.FORWARD_TO_GUEST
                }
            }

            ACTION_CANCEL -> {
                val wasSwallowed = swallowed
                reset()
                return if (wasSwallowed) DisplayGestureOutcome.SWALLOW else DisplayGestureOutcome.FORWARD_TO_GUEST
            }

            else -> return if (swallowed) DisplayGestureOutcome.SWALLOW else DisplayGestureOutcome.FORWARD_TO_GUEST
        }
    }

    companion object {
        // Mirrors android.view.MotionEvent actionMasked constants so tests run cleanly on JVM.
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        const val ACTION_MOVE = 2
        const val ACTION_CANCEL = 3
        const val ACTION_POINTER_DOWN = 5
        const val ACTION_POINTER_UP = 6

        private const val THREE_FINGER_TAP_MAX_MS = 400L
        private const val TWO_FINGER_SWIPE_TIMEOUT_MS = 650L
    }
}
