package com.marcus.kmmapper.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.marcus.kmmapper.core.ControlType
import com.marcus.kmmapper.core.MapperCore

/**
 * Draws a translucent hint of the active layout so the player can see where the touch points
 * landed, plus a small draggable knob that opens the layout editor on the live screen.
 *
 * The hint layer itself stays non interactive (touches pass through to the game); only the knob
 * is touchable, which is why the previous build looked "invisible and untappable".
 */
class OverlayService : android.app.Service() {

    private var wm: WindowManager? = null
    private var view: OverlayView? = null
    private var knob: View? = null
    private var knobParams: WindowManager.LayoutParams? = null
    private val handler = Handler(Looper.getMainLooper())

    /** The hint layer must follow the engine, so it repaints while the session is alive. */
    private val repaint = object : Runnable {
        override fun run() {
            view?.invalidate()
            handler.postDelayed(this, 250L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        this.wm = wm

        // Use the same pixel size the engine maps against; MATCH_PARENT minus insets used to
        // shrink the layer by the cutout, which offset every drawn circle from its real touch area.
        val (sw, sh) = MapperCore.screenSize(this)

        val params = WindowManager.LayoutParams(
            if (sw > 0) sw else WindowManager.LayoutParams.MATCH_PARENT,
            if (sh > 0) sh else WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        params.x = 0
        params.y = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Cover the full display (cutout included) so overlay coordinates match the engine.
            params.fitInsetsTypes = 0
        }

        val v = OverlayView(this)
        view = v
        runCatching { wm.addView(v, params) }
        addKnob(wm)
        handler.post(repaint)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        knob?.let { k -> runCatching { wm?.removeView(k) } }
        knob = null
        view?.let { v -> runCatching { wm?.removeView(v) } }
        view = null
        super.onDestroy()
    }

    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    private fun addKnob(wm: WindowManager) {
        val size = (48 * resources.displayMetrics.density).toInt()
        val tv = TextView(this).apply {
            text = "映射"
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#CC1F6FEB"))
                setStroke((2 * resources.displayMetrics.density).toInt(), Color.parseColor("#CC35C08A"))
            }
        }
        val p = WindowManager.LayoutParams(
            size,
            size,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        p.gravity = Gravity.TOP or Gravity.END
        p.x = (12 * resources.displayMetrics.density).toInt()
        p.y = (110 * resources.displayMetrics.density).toInt()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) p.fitInsetsTypes = 0

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragged = false
        val touchSlop = (8 * resources.displayMetrics.density)

        tv.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = p.x
                    startY = p.y
                    dragged = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragged && (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop)) {
                        dragged = true
                    }
                    if (dragged) {
                        // Dragging right means a smaller END margin, hence the minus.
                        p.x = (startX - dx).toInt()
                        p.y = (startY + dy).toInt()
                        runCatching { wm.updateViewLayout(tv, p) }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!dragged) openEditor()
                    true
                }

                else -> false
            }
        }
        knob = tv
        knobParams = p
        runCatching { wm.addView(tv, p) }
    }

    /** Jump straight into the live layout editor (the overlay hint hides itself meanwhile). */
    private fun openEditor() {
        val pkg = MapperCore.activeProfile?.packageName
        EditorOverlayService.show(this, pkg)
        hide(this)
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private class OverlayView(ctx: Context) : View(ctx) {

        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.parseColor("#8035C08A")
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#1A2E7DF6")
        }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CCFFFFFF")
            textSize = 26f
            textAlign = Paint.Align.CENTER
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val engine = MapperCore.engine ?: return
            val profile = engine.profile
            // Draw against the engine's own coordinate space, not this view's bounds: the two can
            // differ by the cutout inset and that mismatch made markers land beside their hit area.
            val w = if (engine.screenW > 0) engine.screenW else width
            val h = if (engine.screenH > 0) engine.screenH else height
            if (w <= 0 || h <= 0) return
            val wf = w.toFloat()
            val hf = h.toFloat()
            for (c in profile.controls) {
                val cx = c.nx * wf
                val cy = c.ny * hf
                val r = c.radiusPx(w, h)
                if (c.type == ControlType.MOUSE_LOOK) {
                    canvas.drawRect(RectF(cx - r, cy - r, cx + r, cy + r), fill)
                    canvas.drawRect(RectF(cx - r, cy - r, cx + r, cy + r), stroke)
                } else {
                    canvas.drawCircle(cx, cy, r, fill)
                    canvas.drawCircle(cx, cy, r, stroke)
                }
                if (c.label.isNotEmpty()) {
                    canvas.drawText(c.label, cx, cy + text.textSize / 3f, text)
                }
            }
        }
    }

    companion object {
        fun show(ctx: Context) {
            runCatching { ctx.startService(Intent(ctx, OverlayService::class.java)) }
        }

        fun hide(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, OverlayService::class.java)) }
        }
    }
}
