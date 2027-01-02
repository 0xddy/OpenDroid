package io.opendroid.app.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.opendroid.engine.api.TouchAction
import io.opendroid.engine.api.TouchContact
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun ImmersiveDisplayEffect(
    keepScreenOn: Boolean,
    lockOrientation: Int,
) {
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(view, keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    DisposableEffect(view, lifecycleOwner, lockOrientation) {
        val activity = view.context.findActivity()
        val window = activity?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        val prevCutoutMode = window?.attributes?.layoutInDisplayCutoutMode
        val prevOrientation = activity?.requestedOrientation

        fun applyImmersive() {
            if (activity != null && activity.requestedOrientation != lockOrientation) {
                activity.requestedOrientation = lockOrientation
            }
            window?.let { w ->
                val attrs = w.attributes
                attrs.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                w.attributes = attrs
            }
            controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsetsCompat.Type.systemBars())
        }

        applyImmersive()
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                applyImmersive()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller?.show(WindowInsetsCompat.Type.systemBars())
            if (window != null && prevCutoutMode != null) {
                val attrs = window.attributes
                attrs.layoutInDisplayCutoutMode = prevCutoutMode
                window.attributes = attrs
            }
            if (activity != null && prevOrientation != null) {
                activity.requestedOrientation = prevOrientation
            }
        }
    }
}

internal fun captureSurfaceSnapshot(view: SurfaceView?, onDone: (Bitmap?) -> Unit) {
    if (view == null || view.width <= 1 || view.height <= 1 || !view.holder.surface.isValid) {
        onDone(null)
        return
    }
    val completed = AtomicBoolean(false)
    val handler = Handler(Looper.getMainLooper())
    val bmp = Bitmap.createBitmap(
        (view.width / 2).coerceAtLeast(1),
        (view.height / 2).coerceAtLeast(1),
        Bitmap.Config.ARGB_8888,
    )
    val finish: (Bitmap?) -> Unit = { resultBmp ->
        if (completed.compareAndSet(false, true)) {
            if (resultBmp == null && !bmp.isRecycled) bmp.recycle()
            onDone(resultBmp)
        }
    }
    handler.postDelayed({ finish(null) }, 350L)
    runCatching {
        PixelCopy.request(
            view,
            bmp,
            { result -> finish(if (result == PixelCopy.SUCCESS) bmp else null) },
            handler,
        )
    }.onFailure { finish(null) }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@SuppressLint("ClickableViewAccessibility")
@Composable
internal fun ContainerSurfaceView(
    onViewReady: (SurfaceView) -> Unit,
    onSurfaceReady: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onTouch: (TouchAction, Int, List<TouchContact>) -> Unit,
    onThreeFingerTap: () -> Unit,
    onTwoFingerTopSwipeDown: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val viewReadyCb by rememberUpdatedState(onViewReady)
    val readyCb by rememberUpdatedState(onSurfaceReady)
    val destroyedCb by rememberUpdatedState(onSurfaceDestroyed)
    val touchCb by rememberUpdatedState(onTouch)
    val threeFingerCb by rememberUpdatedState(onThreeFingerTap)
    val twoFingerTopCb by rememberUpdatedState(onTwoFingerTopSwipeDown)

    AndroidView(
        factory = { ctx ->
            val tracker = DisplayGestureTracker(density = ctx.resources.displayMetrics.density)
            SurfaceView(ctx).apply {
                viewReadyCb(this)
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) = readyCb(holder.surface)
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                    override fun surfaceDestroyed(holder: SurfaceHolder) = destroyedCb()
                })
                setOnTouchListener { view, event ->
                    val w = view.width
                    val h = view.height
                    if (w <= 0 || h <= 0) return@setOnTouchListener true

                    val samples = List(event.pointerCount) { idx ->
                        TouchPointerSample(
                            id = event.getPointerId(idx),
                            x = event.getX(idx),
                            y = event.getY(idx),
                        )
                    }
                    val contacts = samples.map { s ->
                        TouchContact(
                            id = s.id,
                            normalizedX = (s.x / w.toFloat()).coerceIn(0f, 1f),
                            normalizedY = (s.y / h.toFloat()).coerceIn(0f, 1f),
                        )
                    }

                    when (tracker.onEvent(event.actionMasked, event.eventTime, h, samples)) {
                        DisplayGestureOutcome.TWO_FINGER_TOP_SWIPE_DOWN -> {
                            touchCb(TouchAction.CANCEL, 0, contacts)
                            twoFingerTopCb()
                        }

                        DisplayGestureOutcome.THREE_FINGER_TAP -> {
                            touchCb(TouchAction.CANCEL, 0, contacts)
                            threeFingerCb()
                        }

                        DisplayGestureOutcome.SWALLOW -> Unit

                        DisplayGestureOutcome.FORWARD_TO_GUEST -> {
                            val action = when (event.actionMasked) {
                                MotionEvent.ACTION_DOWN -> TouchAction.DOWN
                                MotionEvent.ACTION_UP -> TouchAction.UP
                                MotionEvent.ACTION_MOVE -> TouchAction.MOVE
                                MotionEvent.ACTION_CANCEL -> TouchAction.CANCEL
                                MotionEvent.ACTION_POINTER_DOWN -> TouchAction.POINTER_DOWN
                                MotionEvent.ACTION_POINTER_UP -> TouchAction.POINTER_UP
                                else -> null
                            }
                            if (action != null) {
                                touchCb(action, event.actionIndex, contacts)
                            }
                        }
                    }
                    true
                }
            }
        },
        modifier = modifier,
    )
}
