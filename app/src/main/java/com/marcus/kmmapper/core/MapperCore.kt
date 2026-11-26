package com.marcus.kmmapper.core

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import com.marcus.kmmapper.engine.MappingEngine
import com.marcus.kmmapper.input.AccessibilityBackend
import com.marcus.kmmapper.input.InputBackend
import com.marcus.kmmapper.input.ShizukuBackend

enum class BackendMode { AUTO, SHIZUKU, ACCESSIBILITY }

/**
 * Process wide holder for the capture backend and the mapping engine.
 * Kept as a singleton so the foreground service, the overlay and the UI all see one state.
 */
object MapperCore {

    /** bit 1 = grab the physical mouse (hides the pointer, blocks native clicks). */
    private const val GRAB_MOUSE = 1

    private var appCtx: Context? = null

    @Volatile
    private var shizukuBackend: ShizukuBackend? = null

    @Volatile
    private var accessibilityBackend: AccessibilityBackend? = null

    @Volatile
    var backend: InputBackend? = null
        private set

    @Volatile
    var engine: MappingEngine? = null
        private set

    @Volatile
    var activeProfile: Profile? = null
        private set

    @Volatile
    var eventCount: Long = 0L
        private set

    @Volatile
    var lastStatus: String = ""
        private set

    @Volatile
    var activeMode: BackendMode = BackendMode.AUTO
        private set

    var onStatus: ((String) -> Unit)? = null
    var onRunningChanged: ((Boolean) -> Unit)? = null

    /**
     * Fired when a session that already reported "running" turns out to be dead (no readable
     * input device after the Shizuku bind, or the shell service dropped). Owners should tear the
     * session down and tell the player instead of leaving a zombie mapping behind.
     */
    var onFatal: ((String) -> Unit)? = null

    private var screenWatcher: ComponentCallbacks? = null

    fun init(ctx: Context) {
        if (appCtx == null) {
            val app = ctx.applicationContext
            appCtx = app
            shizukuBackend = ShizukuBackend(app)
            accessibilityBackend = AccessibilityBackend(app)
        }
    }

    fun shizuku(): ShizukuBackend? {
        return shizukuBackend
    }

    fun accessibility(): AccessibilityBackend? = accessibilityBackend

    fun isRunning(): Boolean = engine != null

    /**
     * Display size in the current orientation. getRealMetrics keeps reporting the natural
     * portrait size on several Android 11+ builds, which pushed landscape games' touch points off
     * screen, so the window metrics API is preferred.
     */
    fun screenSize(ctx: Context): Pair<Int, Int> {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            if (bounds.width() > 0 && bounds.height() > 0) {
                return bounds.width() to bounds.height()
            }
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return dm.widthPixels to dm.heightPixels
    }

    /** Games flip orientation after launch; keep the engine's resolution in sync. */
    private fun watchOrientation() {
        val ctx = appCtx ?: return
        if (screenWatcher != null) return
        val cb = object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                val engine = engine ?: return
                val (w, h) = screenSize(ctx)
                engine.updateScreen(w, h)
            }

            override fun onLowMemory() = Unit
        }
        screenWatcher = cb
        ctx.registerComponentCallbacks(cb)
    }

    private fun unwatchOrientation() {
        val cb = screenWatcher ?: return
        screenWatcher = null
        runCatching { appCtx?.unregisterComponentCallbacks(cb) }
    }

    /**
     * Starts mapping. Returns false only when no usable backend exists; Shizuku binding itself
     * is asynchronous and reports progress through [onStatus].
     */
    fun start(ctx: Context, profile: Profile, mode: BackendMode): Boolean {
        init(ctx)
        stop(ctx)

        val chosen: InputBackend = when (mode) {
            BackendMode.SHIZUKU -> shizukuBackend ?: return false
            BackendMode.ACCESSIBILITY -> accessibilityBackend ?: return false
            BackendMode.AUTO -> {
                val sz = shizukuBackend
                if (sz != null && sz.isAvailable()) sz
                else accessibilityBackend ?: return false
            }
        }

        val (w, h) = screenSize(ctx)
        backend = chosen
        activeMode = mode
        activeProfile = profile
        eventCount = 0L

        // Take the physical mouse exclusively: Android stops drawing the hardware pointer and
        // the game stops receiving native clicks that fight with our injected touches. The
        // keyboard is left alone so typing still reaches text fields outside the game.
        chosen.setGrabMask(GRAB_MOUSE)

        val eng = MappingEngine(chosen, profile, w, h)
        eng.callback = object : MappingEngine.Callback {
            override fun onLog(msg: String) = publish(msg)
        }
        engine = eng

        // start() only reports whether the backend could be launched; the Shizuku bind resolves
        // later. Route that late failure back to the session owner instead of leaving it running.
        chosen.onCaptureFailed = { msg ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (engine === eng) {
                    publish(msg)
                    onFatal?.invoke(msg)
                }
            }
        }

        val ok = chosen.start(
            { raw ->
                eventCount++
                engine?.onRawEvent(raw)
            },
            { status -> publish(status) }
        )
        if (!ok) {
            chosen.onCaptureFailed = null
            engine = null
            backend = null
            activeProfile = null
            onRunningChanged?.invoke(false)
            return false
        }
        eng.start()
        watchOrientation()
        onRunningChanged?.invoke(true)
        return true
    }

    fun stop(ctx: Context?) {
        unwatchOrientation()
        backend?.onCaptureFailed = null
        engine?.stop()
        engine = null
        backend?.stop()
        backend = null
        activeProfile = null
        onRunningChanged?.invoke(false)
    }

    fun clearPointers() {
        runCatching { backend?.clearPointers() }
    }

    /**
     * Temporarily gives the physical mouse back to the system, e.g. while the in-game layout
     * editor is open, then takes it again when layout editing finishes.
     */
    fun setPointerGrab(enabled: Boolean) {
        runCatching { backend?.setGrabMask(if (enabled) GRAB_MOUSE else 0) }
    }

    /** Per device capture report for the diagnostics screen. */
    fun deviceReport(): String = runCatching { backend?.dumpDevices() ?: "" }.getOrDefault("")

    fun publish(msg: String) {
        android.util.Log.d("KMMapperStatus", msg)
        lastStatus = msg
        onStatus?.invoke(msg)
    }
}
