package com.marcus.kmmapper.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import com.marcus.kmmapper.core.Control
import com.marcus.kmmapper.core.ControlType
import com.marcus.kmmapper.core.KeyMap
import com.marcus.kmmapper.core.MapperCore
import com.marcus.kmmapper.core.Profile
import com.marcus.kmmapper.core.ProfileStore
import com.marcus.kmmapper.databinding.OverlayEditorBinding

/**
 * In-game layout editor drawn as a system overlay.
 *
 * The activity editor can only approximate the game's shape. This window sits on top of the
 * running game, so a control dropped here lands on the very same spot on the real screen. It is
 * opened from the pencil button that [OverlayService] shows while mapping is running.
 */
class EditorOverlayService : android.app.Service() {

    private var wm: WindowManager? = null
    private var b: OverlayEditorBinding? = null
    private var profile: Profile? = null

    /** The window is sized in real screen pixels, so it has to be re-laid-out after a rotation. */
    private var winParams: WindowManager.LayoutParams? = null
    private var screenWatcher: android.content.ComponentCallbacks? = null

    /** Joystick direction slot being captured (0..3), -1 when not capturing. */
    private var captureSlot = -1
    private var capturing = false

    /** Guards against a double close: the panel can be dismissed from a button, the back key
     *  and a volume-key fallback, and a second close would try to remove an already gone view. */
    private var closing = false

    /** Timestamp of the last volume-down press, used by the two-press emergency exit. */
    private var lastVolumeDownAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (b == null) attach(intent)
        return START_NOT_STICKY
    }

    private fun attach(intent: Intent?) {
        closing = false
        val p = loadProfile(intent)
        if (p == null) {
            Toast.makeText(this, "没有可编辑的配置", Toast.LENGTH_SHORT).show()
            stopSelf()
            return
        }
        profile = p

        val binding = OverlayEditorBinding.inflate(LayoutInflater.from(this))
        b = binding

        // The overlay has to cover the *real* screen: the exact pixel bounds the engine injects
        // into. MATCH_PARENT on a TYPE_APPLICATION_OVERLAY window is kept off the cutout area and
        // off the gesture inset on Android 11+, which is why controls ended up locked inside a
        // smaller frame than the game picture they were supposed to sit on.
        // MATCH_PARENT + fitInsetsTypes = 0: the window then follows the display through
        // rotation. A pinned pixel size was taken from the service context, which on this phone
        // reports the natural orientation, so after the game rotated the canvas covered only a
        // strip of the screen - reported as "controls are stuck inside a small frame while the
        // game's own buttons sit outside it".
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            // Focusable on purpose: the window has to receive the physical key that gets bound.
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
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
            // No automatic shrinking of the window to fit system bars / cutout.
            params.fitInsetsTypes = 0
            params.fitInsetsSides = 0
        }
        winParams = params

        binding.canvas.profile = p
        binding.canvas.landscape = p.landscape
        // The overlay *is* the screen, so no 16:9 letterboxing here.
        binding.canvas.matchFrame = true
        binding.canvas.onSelected = { refreshState() }
        binding.tvTitle.text = "悬浮编辑 · ${p.appLabel.ifEmpty { p.packageName }}"

        // Keep every key on the root view: children must not swallow the key we want to bind.
        binding.root.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        binding.root.isFocusableInTouchMode = true
        binding.root.requestFocus()
        binding.root.setOnKeyListener { _, keyCode, event ->
            val down = event.action == KeyEvent.ACTION_DOWN
            when {
                capturing && down -> {
                    applyCapturedKey(keyCode)
                    true
                }

                // A consumed back key is the difference between "the panel closes" and "the user
                // is locked inside a full screen overlay": this window sits above the game and
                // nothing below it can finish us, so back has to close the editor itself.
                keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP -> {
                    if (capturing) cancelCapture() else dismiss(save = true)
                    true
                }

                // Emergency exit that works even when no button on screen can be reached.
                keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && down -> {
                    val now = System.currentTimeMillis()
                    if (now - lastVolumeDownAt < 700L) {
                        dismiss(save = false)
                    } else {
                        lastVolumeDownAt = now
                        toast("再按一次音量下退出编辑")
                    }
                    true
                }

                else -> false
            }
        }

        bindActions(binding, p)

        // The hint overlay would double-draw the very controls being edited.
        OverlayService.hide(this)

        runCatching { wm?.addView(binding.root, params) }.onFailure {
            Toast.makeText(this, "悬浮窗添加失败，请检查悬浮窗权限", Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }

        // Editing needs a real pointer back: the game session holds the mouse exclusively.
        MapperCore.setPointerGrab(false)

        setupBars(binding)
        bindPanelDrag(binding)
        watchScreenSize()
        refreshState()

        // Diagnostics for "the buttons are there but the screen does not react": the real on-screen
        // rectangle of every bar tells whether a control ended up outside the display.
        binding.root.post {
            Log.i(
                TAG,
                "attached root=${binding.root.width}x${binding.root.height} " +
                    "win=${params.width}x${params.height} " +
                    "topBar=${locOf(binding.topBar)} btnDone=${locOf(binding.btnDone)} " +
                    "btnExit=${locOf(binding.btnExit)} btnExpand=${locOf(binding.btnExpand)} " +
                    "bottomBar=${locOf(binding.bottomBar)}"
            )
        }
    }

    /**
     * Toolbars avoid the status bar and the gesture area, the canvas does not: a control may sit
     * right under the notch in the game, so the canvas has to keep the full screen height.
     */
    private fun setupBars(binding: OverlayEditorBinding) {
        binding.root.setOnApplyWindowInsetsListener { _, insets ->
            var top = 0
            var bottom = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val i = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars() or
                        android.view.WindowInsets.Type.displayCutout()
                )
                top = i.top
                bottom = i.bottom
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            // Overlay windows sometimes report zero insets even while the bars are on screen.
            if (top <= 0) top = systemBarSize("status_bar_height")
            if (bottom <= 0) bottom = systemBarSize("navigation_bar_height")

            val lp = binding.topBar.layoutParams as ViewGroup.MarginLayoutParams
            if (lp.topMargin != top + dp(2)) {
                lp.topMargin = top + dp(2)
                binding.topBar.layoutParams = lp
            }
            val bp = binding.bottomBar.layoutParams as ViewGroup.MarginLayoutParams
            if (bp.bottomMargin != bottom + dp(4)) {
                bp.bottomMargin = bottom + dp(4)
                binding.bottomBar.layoutParams = bp

                val ep = binding.btnExpand.layoutParams as ViewGroup.MarginLayoutParams
                ep.bottomMargin = bottom + dp(10)
                ep.rightMargin = dp(10)
                binding.btnExpand.layoutParams = ep

                val hp = binding.tvHint.layoutParams as ViewGroup.MarginLayoutParams
                hp.bottomMargin = bottom + dp(10)
                binding.tvHint.layoutParams = hp
            }
            insets
        }
        binding.root.requestApplyInsets()

        // Starts collapsed: the game picture has to stay readable while placing controls.
        binding.bottomBar.visibility = android.view.View.GONE
        binding.btnExpand.visibility = android.view.View.VISIBLE
        binding.btnExpand.setOnClickListener {
            // Back to the default (docked at the bottom) position every time it is opened.
            binding.bottomBar.translationX = 0f
            binding.bottomBar.translationY = 0f
            binding.bottomBar.visibility = android.view.View.VISIBLE
            binding.btnExpand.visibility = android.view.View.GONE
            binding.tvHint.visibility = android.view.View.GONE
        }
        binding.btnCollapse.setOnClickListener {
            binding.bottomBar.visibility = android.view.View.GONE
            binding.btnExpand.visibility = android.view.View.VISIBLE
            binding.tvHint.visibility = android.view.View.VISIBLE
        }
    }

    /**
     * The tool panel is docked at the bottom by default, which is exactly where the game draws
     * its own buttons while a layout is being edited. Dragging the handle lifts it anywhere on
     * screen so the area being edited can be inspected.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun bindPanelDrag(binding: OverlayEditorBinding) {
        val root = binding.root
        val bar = binding.bottomBar
        var startRawX = 0f
        var startRawY = 0f
        var originX = 0f
        var originY = 0f
        var dragging = false
        binding.dragHandle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    startRawX = e.rawX
                    startRawY = e.rawY
                    originX = bar.x
                    originY = bar.y
                    dragging = true
                    true
                }

                android.view.MotionEvent.ACTION_MOVE -> {
                    if (!dragging) return@setOnTouchListener false
                    val maxX = (root.width - bar.width).coerceAtLeast(0).toFloat()
                    val maxY = (root.height - bar.height).coerceAtLeast(0).toFloat()
                    bar.x = (originX + (e.rawX - startRawX)).coerceIn(0f, maxX)
                    bar.y = (originY + (e.rawY - startRawY)).coerceIn(0f, maxY)
                    true
                }

                else -> {
                    dragging = false
                    true
                }
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** On-screen rectangle of a view, for the attach diagnostics log. */
    private fun locOf(v: android.view.View): String {
        val l = IntArray(2)
        v.getLocationOnScreen(l)
        return "[${l[0]},${l[1]}]-[${l[0] + v.width},${l[1] + v.height}]" +
            (if (v.visibility == android.view.View.VISIBLE) "" else "(${v.visibility})")
    }

    private fun systemBarSize(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(24)
    }

    /** Resize the window with the screen: it must stay pixel-identical to the injection frame. */
    private fun watchScreenSize() {
        if (screenWatcher != null) return
        val cb = object : android.content.ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
                val params = winParams ?: return
                val (w, h) = MapperCore.screenSize(this@EditorOverlayService)
                if (params.width == w && params.height == h) return
                params.width = w
                params.height = h
                val root = b?.root ?: return
                runCatching { wm?.updateViewLayout(root, params) }
            }

            override fun onLowMemory() = Unit
        }
        screenWatcher = cb
        registerComponentCallbacks(cb)
    }

    private fun loadProfile(intent: Intent?): Profile? {
        val pkg = intent?.getStringExtra(EXTRA_PACKAGE).orEmpty()
        if (pkg.isNotEmpty()) {
            ProfileStore.load(this, pkg)?.let { return it }
        }
        return MapperCore.activeProfile
    }

    private fun bindActions(binding: OverlayEditorBinding, p: Profile) {
        binding.btnAddKey.setOnClickListener {
            add(Control(id = p.nextId(), type = ControlType.KEY, label = "按键", keys = mutableListOf()))
        }
        binding.btnAddStick.setOnClickListener {
            add(
                Control(
                    id = p.nextId(), type = ControlType.JOYSTICK, label = "WASD",
                    nx = 0.14f, ny = 0.74f, radius = 0.13f,
                    keys = mutableListOf(
                        KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_S,
                        KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_D
                    )
                )
            )
        }
        binding.btnAddLook.setOnClickListener {
            add(
                Control(
                    id = p.nextId(), type = ControlType.MOUSE_LOOK, label = "视角",
                    nx = 0.72f, ny = 0.40f, radius = 0.30f
                )
            )
        }
        binding.btnAddMouse.setOnClickListener {
            add(
                Control(
                    id = p.nextId(), type = ControlType.MOUSE_BUTTON, label = "开火",
                    nx = 0.88f, ny = 0.78f, radius = 0.06f, mouseButton = 0
                )
            )
        }

        binding.btnBind.setOnClickListener { openBindPanel() }
        binding.btnMode.setOnClickListener { cycleTapMode() }
        binding.btnDel.setOnClickListener {
            binding.canvas.removeSelected()
            refreshState()
        }
        binding.btnSave.setOnClickListener {
            if (save()) toast("已保存")
        }
        binding.btnDone.setOnClickListener { dismiss(save = true) }
        // Closes without writing, for the case where the layout was opened by accident.
        binding.btnExit.setOnClickListener { dismiss(save = false) }

        binding.btnCapture.setOnClickListener {
            startCapture(captureSlot)
        }
        binding.btnMouseLeft.setOnClickListener { bindMouse(0) }
        binding.btnMouseRight.setOnClickListener { bindMouse(1) }
        binding.btnMouseMiddle.setOnClickListener { bindMouse(2) }
        binding.btnBindCancel.setOnClickListener { hideBindPanel() }

        binding.btnJoyUp.setOnClickListener { startCapture(0) }
        binding.btnJoyDown.setOnClickListener { startCapture(1) }
        binding.btnJoyLeft.setOnClickListener { startCapture(2) }
        binding.btnJoyRight.setOnClickListener { startCapture(3) }
    }

    // region binding

    private fun openBindPanel() {
        val c = selected()
        val binding = b ?: return
        if (c == null) {
            toast("先点选一个控件")
            return
        }
        if (c.type == ControlType.MOUSE_LOOK) {
            toast("视角区固定使用鼠标移动")
            return
        }
        binding.joyRow.visibility =
            if (c.type == ControlType.JOYSTICK) android.view.View.VISIBLE else android.view.View.GONE
        binding.bindPanel.visibility = android.view.View.VISIBLE
    }

    private fun hideBindPanel() {
        b?.bindPanel?.visibility = android.view.View.GONE
        capturing = false
        captureSlot = -1
    }

    /** Waits for the next physical key press and binds it to the selected control. */
    private fun startCapture(slot: Int) {
        val c = selected() ?: return
        if (c.type == ControlType.MOUSE_LOOK) return
        capturing = true
        captureSlot = if (c.type == ControlType.JOYSTICK) slot else -1
        b?.btnCapture?.text = "请按键盘按键…"
        b?.root?.requestFocus()
        toast("请按下要绑定的按键")
    }

    private fun cancelCapture() {
        capturing = false
        captureSlot = -1
        b?.btnCapture?.text = "键盘按键"
        b?.bindPanel?.visibility = android.view.View.GONE
    }

    private fun applyCapturedKey(keyCode: Int) {
        val c = selected() ?: return
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            cancelCapture()
            return
        }
        if (c.type == ControlType.JOYSTICK) {
            val slot = captureSlot
            if (slot in 0..3) {
                while (c.keys.size <= slot) c.keys.add(0)
                c.keys[slot] = keyCode
            }
        } else {
            c.keys.clear()
            c.keys.add(keyCode)
            c.mouseButton = -1
        }
        val label = KeyMap.label(keyCode)
        cancelCapture()
        refreshState()
        toast("已绑定 $label")
    }

    private fun bindMouse(button: Int) {
        val c = selected() ?: return
        if (c.type == ControlType.MOUSE_LOOK || c.type == ControlType.JOYSTICK) {
            toast("该控件不支持鼠标键")
            return
        }
        c.mouseButton = button
        c.keys.clear()
        hideBindPanel()
        refreshState()
    }

    // endregion

    // region state

    private fun selected(): Control? {
        val p = profile ?: return null
        val canvas = b?.canvas ?: return null
        val i = canvas.selectedIndex
        return if (i in p.controls.indices) p.controls[i] else null
    }

    private fun add(c: Control) {
        b?.canvas?.addControl(c)
        refreshState()
    }

    private fun cycleTapMode() {
        val c = selected() ?: return
        c.tapMode = (c.tapMode + 1) % 3
        refreshState()
    }

    private fun refreshState() {
        val binding = b ?: return
        val c = selected()
        binding.tvState.text = when {
            c == null -> "未选中"
            else -> "#${(binding.canvas.selectedIndex + 1)} ${bindingState(c)}"
        }
        binding.btnMode.text = when (c?.tapMode ?: 0) {
            1 -> "单击"
            2 -> "连点"
            else -> "长按"
        }
        binding.btnBind.isEnabled = c != null && c.type != ControlType.MOUSE_LOOK
        binding.btnMode.isEnabled = c != null && c.type != ControlType.MOUSE_LOOK
        binding.btnDel.isEnabled = c != null
        binding.canvas.invalidate()
    }

    private fun bindingState(c: Control): String {
        if (c.type == ControlType.MOUSE_LOOK) return "视角 · 鼠标移动"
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
        val bound = if (names.isEmpty()) "未绑定" else names.joinToString("+")
        return "${c.label} · $bound"
    }

    private fun save(): Boolean {
        val p = profile ?: return false
        val canvas = b?.canvas
        if (canvas != null && canvas.width > 0 && canvas.height > 0) {
            p.baseWidth = canvas.width
            p.baseHeight = canvas.height
        }
        return runCatching {
            ProfileStore.save(this, p)
            // Live session picks the edit up without a restart.
            MapperCore.engine?.updateProfile(p)
            true
        }.getOrElse {
            Log.w(TAG, "save failed", it)
            false
        }
    }

    /**
     * Single close path for every exit route (完成 / × / back key / volume-key fallback).
     *
     * The view is detached here and now instead of waiting for [onDestroy]: this window is a full
     * screen, touch blocking overlay, so if the service teardown is late or throws, the phone is
     * left with a screen nobody can touch. Detaching first makes the panel disappear even when
     * everything after it fails.
     */
    private fun dismiss(save: Boolean) {
        if (closing) return
        closing = true
        val binding = b
        Log.i(TAG, "dismiss save=$save")
        if (save) {
            val ok = this.save()
            if (!ok) toast("保存失败，配置未写入")
        }
        b = null
        capturing = false
        if (binding != null) {
            runCatching { binding.root.visibility = android.view.View.GONE }
            runCatching { wm?.removeViewImmediate(binding.root) }
                .onFailure { Log.w(TAG, "removeViewImmediate failed", it) }
        }
        runCatching { stopSelf() }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    // endregion

    @SuppressLint("ClickableViewAccessibility")
    override fun onDestroy() {
        b?.let { binding -> runCatching { wm?.removeView(binding.root) } }
        b = null
        screenWatcher?.let { cb -> runCatching { unregisterComponentCallbacks(cb) } }
        screenWatcher = null
        winParams = null
        // Hand the mouse back to the running game session.
        if (MapperCore.isRunning()) MapperCore.setPointerGrab(true)
        // Bring the passive hint layer back if a session is still running.
        if (MapperCore.isRunning()) OverlayService.show(this)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PACKAGE = "package"
        private const val TAG = "KMMapperEditor"

        fun show(ctx: Context, packageName: String?) {
            val i = Intent(ctx, EditorOverlayService::class.java)
            if (!packageName.isNullOrEmpty()) i.putExtra(EXTRA_PACKAGE, packageName)
            runCatching { ctx.startService(i) }
        }

        fun hide(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, EditorOverlayService::class.java)) }
        }
    }
}
