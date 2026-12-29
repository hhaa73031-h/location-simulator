package app.locationsimulator

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point as ScreenPoint
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.atan2
import kotlin.math.hypot

internal data class StickDirection(val bearing: Double, val strength: Double)

internal class FloatingPlaybackControls(
    service: Context,
    onPauseToggle: (Boolean) -> Unit,
    onManual: () -> Unit,
    onSpeed: () -> Unit,
    onStop: () -> Unit,
    onClose: () -> Unit,
    onDirection: (StickDirection?) -> Unit
) {
    private val context = if (Build.VERSION.SDK_INT >= 30) {
        val display = service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        service.createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
    } else service
    private val window = context.getSystemService(WindowManager::class.java)
    private val params = WindowManager.LayoutParams(
        dp(236), WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
    ).apply {
        // Drag deltas and window coordinates both use the physical left edge.
        @Suppress("RtlHardcoded")
        gravity = Gravity.TOP or Gravity.LEFT
        x = dp(12)
        y = dp(64)
        setTitle("定位模拟悬浮窗")
    }
    private val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(4), dp(4), dp(4), dp(4))
        background = surface(0xff173a31.toInt(), 16)
    }
    private val header = LinearLayout(context)
    private val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var collapsed = false
    private var paused = false
    private var available = ScreenPoint()
    private val title = button("定位模拟  ▾") { toggle() }.apply {
        contentDescription = "收起悬浮窗，可拖动标题移动"
        setOnTouchListener(DragHeader())
    }
    private val status = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = 14f
        gravity = Gravity.CENTER
        setPadding(dp(4), dp(4), dp(4), dp(4))
    }
    private val pad = JoystickPad(context, onDirection)
    private val pause = button("暂停") { onPauseToggle(paused) }
    private val manual = button("切换到摇杆") { onManual() }
    private val speed = button("步行 5 km/h") { onSpeed() }.apply {
        contentDescription = "切换摇杆速度，步行 5 公里每小时"
    }

    init {
        panel.addView(header)
        header.addView(title, LinearLayout.LayoutParams(0, dp(48), 1f))
        header.addView(button("×", onClose).apply { contentDescription = "关闭悬浮窗" },
            LinearLayout.LayoutParams(dp(48), dp(48)))
        panel.addView(body)
        body.addView(status)
        body.addView(pad, LinearLayout.LayoutParams(dp(120), dp(120)).apply { gravity = Gravity.CENTER })
        body.addView(pause)
        body.addView(manual)
        body.addView(LinearLayout(context).apply {
            addView(speed, LinearLayout.LayoutParams(0, -2, 1f))
            addView(button("停止模拟", onStop), LinearLayout.LayoutParams(0, -2, 1f))
        })
        panel.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                panel.post { fitToScreen() }
            }
        }
    }

    fun show(playback: Playback) {
        available = screenSize()
        render(playback)
        window.addView(panel, params)
    }

    fun render(playback: Playback) {
        paused = playback.paused
        val preset = playback.stickSpeed
        showLabel(status, playback.label)
        showLabel(pause, if (paused) "继续" else "暂停")
        visible(pause, playback.canPause)
        visible(manual, preset == null)
        visible(speed, preset != null)
        visible(pad, preset != null)
        if (preset != null) {
            val label = "${preset.label} ${preset.kmh.toInt()} km/h"
            if (showLabel(speed, label)) speed.contentDescription = "切换摇杆速度，当前$label"
        }
    }

    fun close() {
        pad.release()
        if (panel.isAttachedToWindow) runCatching { window.removeViewImmediate(panel) }
    }

    fun fitToScreen() {
        available = screenSize()
        if (panel.isAttachedToWindow) moveWindow(params.x, params.y)
    }

    private fun toggle() {
        collapsed = !collapsed
        if (collapsed) pad.release()
        body.visibility = if (collapsed) View.GONE else View.VISIBLE
        title.text = if (collapsed) "展开" else "定位模拟  ▾"
        title.contentDescription = if (collapsed) "展开悬浮窗，可拖动标题移动" else "收起悬浮窗，可拖动标题移动"
        params.width = dp(if (collapsed) 124 else 236)
        moveWindow(params.x, params.y, resize = true)
    }

    @Suppress("DEPRECATION")
    private fun screenSize(): ScreenPoint =
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = window.currentWindowMetrics
            val bars = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            ScreenPoint(metrics.bounds.width() - bars.left - bars.right, metrics.bounds.height() - bars.top - bars.bottom)
        } else ScreenPoint().also { window.defaultDisplay.getSize(it) }

    private fun moveWindow(left: Int, top: Int, resize: Boolean = false) {
        val x = left.coerceIn(0, (available.x - params.width).coerceAtLeast(0))
        val y = top.coerceIn(0, (available.y - panel.height).coerceAtLeast(0))
        if (!resize && x == params.x && y == params.y) return
        params.x = x
        params.y = y
        if (panel.isAttachedToWindow) runCatching { window.updateViewLayout(panel, params) }
    }

    private inner class DragHeader : View.OnTouchListener {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var startX = 0f
        private var startY = 0f
        private var originX = 0
        private var originY = 0
        private var moved = false

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    originX = params.x
                    originY = params.y
                    moved = false
                    view.isPressed = true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    if (!moved && hypot(dx, dy) > slop) {
                        moved = true
                        view.isPressed = false
                    }
                    if (moved) moveWindow(originX + dx.toInt(), originY + dy.toInt())
                }
                MotionEvent.ACTION_UP -> {
                    view.isPressed = false
                    if (!moved) view.performClick()
                }
                MotionEvent.ACTION_CANCEL -> view.isPressed = false
            }
            return true
        }
    }

    private fun button(label: String, click: () -> Unit) = Button(context).apply {
        text = label
        isAllCaps = false
        minimumWidth = 0
        minWidth = 0
        minimumHeight = dp(48)
        setPadding(dp(5), dp(4), dp(5), dp(4))
        setTextColor(Color.WHITE)
        setOnClickListener { click() }
        val color = android.content.res.ColorStateList.valueOf(0x335ce6af)
        background = android.graphics.drawable.RippleDrawable(color, null, surface(Color.WHITE, 10))
    }

    private fun surface(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density + .5f).toInt()
}

private fun showLabel(view: TextView, text: String): Boolean {
    if (view.text.toString() == text) return false
    view.text = text
    return true
}

private fun visible(view: View, show: Boolean) {
    val visibility = if (show) View.VISIBLE else View.GONE
    if (view.visibility != visibility) view.visibility = visibility
}

private class JoystickPad(context: Context, private val onDirection: (StickDirection?) -> Unit) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var stickX = 0f
    private var stickY = 0f
    private var direction: StickDirection? = null

    init {
        contentDescription = "定位摇杆，按住并向方向拖动，松手停止移动"
    }

    override fun onDraw(canvas: Canvas) {
        val x = width / 2f
        val y = height / 2f
        val radius = minOf(x, y)
        paint.color = 0xff275447.toInt()
        canvas.drawCircle(x, y, radius * .96f, paint)
        paint.color = 0xff8db3a4.toInt()
        canvas.drawRect(x - radius * .72f, y - 1f, x + radius * .72f, y + 1f, paint)
        canvas.drawRect(x - 1f, y - radius * .72f, x + 1f, y + radius * .72f, paint)
        paint.color = 0xffa6e1c7.toInt()
        canvas.drawCircle(x + stickX * radius * .65f, y + stickY * radius * .65f, radius * .27f, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointer = event.getPointerId(0)
                aim(event.x, event.y)
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(pointer)
                if (index >= 0) aim(event.getX(index), event.getY(index)) else release()
            }
            MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == pointer) release()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> release()
        }
        return true
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible) release()
    }

    fun release() {
        pointer = MotionEvent.INVALID_POINTER_ID
        update(0f, 0f, null)
    }

    private fun aim(x: Float, y: Float) {
        val radius = minOf(width, height) / 2f
        if (radius <= 0f) return
        val dx = (x - width / 2f) / radius
        val dy = (y - height / 2f) / radius
        val distance = hypot(dx, dy)
        if (distance <= .15f) {
            update(0f, 0f, null)
            return
        }
        val scale = maxOf(distance, 1f)
        val bearing = (Math.toDegrees(atan2(dx.toDouble(), -dy.toDouble())) + 360.0) % 360.0
        val strength = ((distance - .15) / .7).coerceIn(0.0, 1.0)
        update(dx / scale, dy / scale, StickDirection(bearing, strength))
    }

    private fun update(x: Float, y: Float, current: StickDirection?) {
        if (stickX != x || stickY != y) {
            stickX = x
            stickY = y
            invalidate()
        }
        if (current != direction) {
            direction = current
            onDirection(current)
        }
    }
}
