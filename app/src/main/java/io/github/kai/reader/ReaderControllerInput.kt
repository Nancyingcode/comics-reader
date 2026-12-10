package io.github.kai.reader

import android.hardware.input.InputManager
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Window
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalContext
import kotlin.math.abs
import kotlin.math.sign

internal class ReaderControllerInput(private val step: (direction: Int, turnPage: Boolean) -> Unit) :
    InputManager.InputDeviceListener {
    private var horizontalLatch = 0
    private var activeStick: Int? = null
    var scrollSpeed by mutableFloatStateOf(0f)
        private set

    fun reset() {
        horizontalLatch = 0
        activeStick = null
        scrollSpeed = 0f
    }

    override fun onInputDeviceAdded(deviceId: Int) = Unit
    override fun onInputDeviceChanged(deviceId: Int) = Unit
    override fun onInputDeviceRemoved(deviceId: Int) {
        if (activeStick == deviceId) reset()
    }

    fun key(event: KeyEvent): Boolean {
        val controller = event.isFromSource(InputDevice.SOURCE_GAMEPAD) || event.isFromSource(InputDevice.SOURCE_DPAD) ||
            event.isFromSource(InputDevice.SOURCE_JOYSTICK)
        if (!controller) return false
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP -> -1
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN -> 1
            else -> return false
        }
        val turnPage = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        if (event.action == KeyEvent.ACTION_DOWN && (!turnPage || event.repeatCount == 0)) step(direction, turnPage)
        return true
    }

    fun motion(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK)) return false
        if (event.actionMasked == MotionEvent.ACTION_CANCEL && activeStick == event.deviceId) {
            reset()
            return true
        }
        if (event.actionMasked != MotionEvent.ACTION_MOVE) return false
        val x = strongestAxis(event, MotionEvent.AXIS_X, MotionEvent.AXIS_Z, MotionEvent.AXIS_HAT_X)
        val y = strongestAxis(event, MotionEvent.AXIS_Y, MotionEvent.AXIS_RZ, MotionEvent.AXIS_HAT_Y)
        if (abs(x) <= STICK_DEAD_ZONE && abs(y) <= STICK_DEAD_ZONE) {
            if (event.deviceId != activeStick) return false
            reset()
            return true
        }
        if (activeStick != event.deviceId) reset()
        activeStick = event.deviceId
        updateStick(x, y)
        return true
    }

    internal fun updateStick(x: Float, y: Float) {
        // 同方向横推要先回中才能再次翻页，避免持续持杆或轻微抖动重复触发。
        if (abs(x) <= STICK_DEAD_ZONE) horizontalLatch = 0
        if (abs(x) > abs(y)) {
            scrollSpeed = 0f
            val direction = x.sign.toInt()
            if (abs(x) >= 0.65f && direction != horizontalLatch) {
                horizontalLatch = direction
                step(direction, true)
            }
        } else {
            scrollSpeed = y.sign * ((abs(y) - STICK_DEAD_ZONE) / (1f - STICK_DEAD_ZONE)).coerceIn(0f, 1f)
        }
    }

    private fun strongestAxis(event: MotionEvent, primary: Int, secondary: Int, hat: Int): Float {
        val a = event.getAxisValue(primary)
        val b = event.getAxisValue(secondary)
        val stick = if (abs(a) >= abs(b)) a else b
        val dpad = event.getAxisValue(hat)
        return if (abs(stick) >= abs(dpad)) stick else dpad
    }
}

private const val STICK_DEAD_ZONE = 0.22f

@Composable
internal fun ReaderControllerBinding(
    window: Window,
    listState: LazyListState,
    heightPx: Int,
    onManualInput: () -> Unit,
    step: (Int, Boolean) -> Unit,
) {
    val context = LocalContext.current
    val currentStep by rememberUpdatedState(step)
    val reportManualInput by rememberUpdatedState(onManualInput)
    val controller = remember(listState) {
        ReaderControllerInput { direction, turnPage ->
            reportManualInput()
            currentStep(direction, turnPage)
        }
    }
    DisposableEffect(controller, window) {
        val inputs = context.getSystemService(InputManager::class.java)
        inputs?.registerInputDeviceListener(controller, null)
        val original = window.callback
        // 在焦点导航之前接收方向事件，其余按键、射线点击和滚轮继续走系统分发。
        val callback = object : Window.Callback by original {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean =
                controller.key(event) || original.dispatchKeyEvent(event)

            override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
                if (!controller.motion(event)) return original.dispatchGenericMotionEvent(event)
                if (controller.scrollSpeed != 0f) reportManualInput()
                return true
            }

            override fun onWindowFocusChanged(hasFocus: Boolean) {
                if (!hasFocus) controller.reset()
                original.onWindowFocusChanged(hasFocus)
            }
        }
        window.callback = callback
        onDispose {
            if (window.callback === callback) window.callback = original
            inputs?.unregisterInputDeviceListener(controller)
            controller.reset()
        }
    }
    val scrolling by remember(controller) {
        derivedStateOf {
            when {
                controller.scrollSpeed > 0f -> listState.canScrollForward
                controller.scrollSpeed < 0f -> listState.canScrollBackward
                else -> false
            }
        }
    }
    LaunchedEffect(controller, scrolling) {
        if (!scrolling) return@LaunchedEffect
        listState.scroll {
            var previous = withFrameNanos { it }
            while (controller.scrollSpeed != 0f) {
                withFrameNanos { now ->
                    // 用视口高度计速，恢复渲染后的第一帧也不会跨过大段漫画。
                    val seconds = (now - previous).coerceAtMost(50_000_000L) / 1_000_000_000f
                    scrollBy(controller.scrollSpeed * heightPx * seconds)
                    previous = now
                }
            }
        }
    }
}
