package com.marcus.kmmapper.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.marcus.kmmapper.core.Control
import com.marcus.kmmapper.core.ControlType
import com.marcus.kmmapper.core.KeyMap
import com.marcus.kmmapper.core.Profile
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Direct manipulation canvas: drag a control to move it, drag its rim to resize it.
 * All positions are stored normalized so the profile survives any resolution change.
 */
class EditorCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var profile: Profile? = null
        set(value) {
            field = value
            invalidate()
        }

    var selectedIndex: Int = -1
        set(value) {
            field = value
            invalidate()
        }

    /** Landscape authoring frame, must match how the game actually draws itself. */
    var landscape: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
            invalidate()
        }

    /**
     * When true the canvas fills whatever space it is given instead of forcing a 16:9 frame.
     * The overlay editor sits on top of the real game screen, so it must use the true screen
     * bounds - squeezing it into 16:9 there would shift every control away from its touch point.
     */
    var matchFrame: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
            invalidate()
        }

    var onChanged: (() -> Unit)? = null
    var onSelected: ((Int) -> Unit)? = null

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#332E7DF6")
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.parseColor("#662E7DF6")
    }
    private val selFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#5535C08A")
    }
    private val selStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        color = Color.parseColor("#FF35C08A")
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#14FFFFFF")
        strokeWidth = 1f
    }

    private var dragging = -1
    private var resizing = false
    private var downX = 0f
    private var downY = 0f

    fun addControl(c: Control) {
        val p = profile ?: return
        p.controls.add(c)
        selectedIndex = p.controls.size - 1
        onSelected?.invoke(selectedIndex)
        invalidate()
        onChanged?.invoke()
    }

    fun removeSelected() {
        val p = profile ?: return
        if (selectedIndex in p.controls.indices) {
            p.controls.removeAt(selectedIndex)
            selectedIndex = -1
            invalidate()
            onChanged?.invoke()
        }
    }

    private fun centerOf(c: Control): Pair<Float, Float> =
        (c.nx * width) to (c.ny * height)

    private fun radiusOf(c: Control): Float = c.radius * min(width, height)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        if (!landscape || matchFrame || w <= 0 || h <= 0) {
            setMeasuredDimension(w, h)
            return
        }
        // Landscape games get a 16:9 authoring frame inside whatever the phone gives us, so a
        // layout drawn here lands on the same relative spot in game.
        val ratio = 16f / 9f
        var fw = w
        var fh = (w / ratio).toInt()
        if (fh > h) {
            fh = h
            fw = (h * ratio).toInt()
        }
        setMeasuredDimension(fw, fh)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // grid
        val stepX = width / 8f
        val stepY = height / if (landscape) 9f else 16f
        var x = stepX
        while (x < width) {
            canvas.drawLine(x, 0f, x, height.toFloat(), gridPaint)
            x += stepX
        }
        var y = stepY
        while (y < height) {
            canvas.drawLine(0f, y, width.toFloat(), y, gridPaint)
            y += stepY
        }

        val p = profile ?: return
        textPaint.textSize = min(width, height) * 0.026f
        p.controls.forEachIndexed { index, c ->
            val (cx, cy) = centerOf(c)
            val r = radiusOf(c)
            val selected = index == selectedIndex
            if (c.type == ControlType.MOUSE_LOOK) {
                val rect = RectF(cx - r, cy - r, cx + r, cy + r)
                canvas.drawRect(rect, if (selected) selFill else fillPaint)
                canvas.drawRect(rect, if (selected) selStroke else strokePaint)
            } else {
                canvas.drawCircle(cx, cy, r, if (selected) selFill else fillPaint)
                canvas.drawCircle(cx, cy, r, if (selected) selStroke else strokePaint)
            }
            canvas.drawText(c.label.ifEmpty { c.type.name }, cx, cy + textPaint.textSize / 3f, textPaint)
            val hint = bindingHint(c)
            if (hint.isNotEmpty()) {
                canvas.drawText(hint, cx, cy + r + textPaint.textSize * 1.4f, textPaint)
            }
        }
    }

    private fun bindingHint(c: Control): String = when (c.type) {
        ControlType.KEY, ControlType.MOUSE_BUTTON -> {
            val names = c.keys.filter { it != 0 }.map { KeyMap.label(it) }.toMutableList()
            if (c.mouseButton >= 0) {
                names.add(
                    when (c.mouseButton) {
                        0 -> "鼠标左"
                        1 -> "鼠标右"
                        else -> "鼠标中"
                    }
                )
            }
            names.joinToString("/")
        }

        ControlType.JOYSTICK -> c.keys.filter { it != 0 }.joinToString("") { KeyMap.label(it) }
        ControlType.MOUSE_LOOK -> "鼠标移动"
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val p = profile ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                val hit = hitTest(event.x, event.y)
                dragging = hit
                resizing = if (hit >= 0) {
                    val c = p.controls[hit]
                    val (cx, cy) = centerOf(c)
                    val d = hypot(event.x - cx, event.y - cy)
                    d > radiusOf(c) * 0.72f
                } else {
                    false
                }
                selectedIndex = hit
                onSelected?.invoke(hit)
                invalidate()
                return hit >= 0
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragging < 0 || dragging >= p.controls.size) return false
                val c = p.controls[dragging]
                if (resizing) {
                    val (cx, cy) = centerOf(c)
                    val d = hypot(event.x - cx, event.y - cy)
                    c.radius = (d / min(width, height).toFloat()).coerceIn(0.02f, 0.45f)
                } else {
                    // Full 0..1 range: on a full screen phone the game's own buttons sit right
                    // against the frame, so the editor must not keep controls off the edge.
                    c.nx = (event.x / width).coerceIn(0f, 1f)
                    c.ny = (event.y / height).coerceIn(0f, 1f)
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val moved = abs(event.x - downX) > 2f || abs(event.y - downY) > 2f
                dragging = -1
                resizing = false
                if (moved) onChanged?.invoke()
                invalidate()
                return true
            }
        }
        return false
    }

    private fun hitTest(x: Float, y: Float): Int {
        val p = profile ?: return -1
        var best = -1
        var bestDist = Float.MAX_VALUE
        p.controls.forEachIndexed { index, c ->
            val (cx, cy) = centerOf(c)
            val r = radiusOf(c)
            val d = hypot(x - cx, y - cy)
            // allow grabbing the rim for resize
            if (d <= r * 1.15f && d < bestDist) {
                best = index
                bestDist = d
            }
        }
        return best
    }
}
