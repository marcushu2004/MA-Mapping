package com.marcus.kmmapper.input

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import androidx.annotation.WorkerThread
import com.marcus.kmmapper.BuildConfig
import rikka.shizuku.Shizuku

/** A raw keyboard / mouse event coming from the capture layer. */
data class RawInputEvent(
    val type: Int,
    val code: Int,
    val value: Int,
    val deviceName: String
)

/**
 * Abstraction over "where do keyboard/mouse events come from" and
 * "where do synthetic touches go".
 */
interface InputBackend {
    val id: String
    val displayName: String

    /**
     * Invoked when the capture session dies *after* [start] already returned true - a late
     * Shizuku bind that finds no readable device, or a service that drops mid session. Without
     * this the UI kept claiming "mapping" while no key or mouse event could ever arrive.
     */
    var onCaptureFailed: ((String) -> Unit)?

    fun isAvailable(): Boolean

    /** Starts capture. [onEvent] is invoked from a background thread. */
    fun start(onEvent: (RawInputEvent) -> Unit, onStatus: (String) -> Unit): Boolean

    fun stop()

    /** Batch pointer update. Coordinates are absolute screen pixels. */
    fun setPointers(ids: IntArray, downs: BooleanArray, xs: FloatArray, ys: FloatArray)

    fun clearPointers()

    /** Drop every held pointer / key without ending the capture session. */
    fun resetInput() = clearPointers()

    /**
     * bit 1 = take the physical mouse exclusively (hides the OS pointer, keeps the game from
     * seeing native clicks), bit 2 = same for the keyboard.
     */
    fun setGrabMask(mask: Int) = Unit

    /** Human readable per-device dump for diagnostics. */
    @WorkerThread
    fun dumpDevices(): String = ""
}

/**
 * Backend built on Shizuku: a user service running with the shell uid reads evdev and
 * injects InputEvents. This is the only backend that can both capture global keyboard/mouse
 * input and synthesize multi-touch, so it is the primary path.
 */
class ShizukuBackend(private val ctx: Context) : InputBackend {

    override val id: String = "shizuku"
    override val displayName: String = "Shizuku (ADB/Shell)"

    override var onCaptureFailed: ((String) -> Unit)? = null

    @Volatile
    private var service: IShellInput? = null

    @Volatile
    private var eventListener: ((RawInputEvent) -> Unit)? = null

    @Volatile
    private var statusListener: ((String) -> Unit)? = null

    @Volatile
    var lastStatus: String = "未连接"
        private set

    /** Persisted across (re)binds so a late connection still gets the requested exclusivity. */
    @Volatile
    private var grabMask: Int = 1

    private val callback = object : IInputCallback.Stub() {
        override fun onRawEvent(deviceId: Int, deviceName: String?, type: Int, code: Int, value: Int) {
            eventListener?.invoke(RawInputEvent(type, code, value, deviceName ?: ""))
        }

        /**
         * Batched delivery. The engine only tracks state, so replaying the burst in order is
         * equivalent to per-event callbacks - at a fraction of the binder traffic.
         */
        override fun onRawEvents(
            deviceId: Int,
            deviceName: String?,
            types: IntArray?,
            codes: IntArray?,
            values: IntArray?
        ) {
            if (types == null || codes == null || values == null) return
            val l = eventListener ?: return
            val name = deviceName ?: ""
            val n = minOf(types.size, codes.size, values.size)
            for (i in 0 until n) {
                l(RawInputEvent(types[i], codes[i], values[i], name))
            }
        }

        override fun onLog(message: String?) {
            val msg = message ?: return
            Log.d(TAG, "[shell] $msg")
            statusListener?.invoke(msg)
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = IShellInput.Stub.asInterface(binder)
            service = svc
            try {
                svc?.setCallback(callback)
                svc?.setGrabMask(grabMask)
                val ok = svc?.startCapture("") ?: false
                if (ok) {
                    publish("已连接，正在捕获键鼠事件")
                } else {
                    publish("已连接，但未找到可读取的输入设备")
                    // Binding succeeded, capture did not: without this the session stayed
                    // "running" forever with raw=0 and the player got no hint at all.
                    onCaptureFailed?.invoke("键鼠捕获启动失败：没有可读取的输入设备（检查键鼠是否已接入、Shizuku 是否为 ADB 模式）")
                }
            } catch (t: Throwable) {
                publish("服务连接异常: ${t.message}")
                onCaptureFailed?.invoke("Shizuku 服务连接异常: ${t.message}")
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            publish("Shizuku 服务已断开")
            // A deliberate stop() clears `bound` first, so this only reports a real drop.
            val wasActive = bound
            bound = false
            if (wasActive) onCaptureFailed?.invoke("Shizuku 服务已断开，映射已停止")
        }
    }

    private var bound = false

    private fun publish(msg: String) {
        lastStatus = msg
        statusListener?.invoke(msg)
    }

    // region availability

    fun isShizukuAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (t: Throwable) {
        false
    }

    fun hasPermission(): Boolean = try {
        isShizukuAlive() && Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        false
    }

    fun requestPermission(requestCode: Int) {
        try {
            Shizuku.requestPermission(requestCode)
        } catch (t: Throwable) {
            publish("申请 Shizuku 权限失败: ${t.message}")
        }
    }

    override fun isAvailable(): Boolean = hasPermission()

    // endregion

    override fun start(onEvent: (RawInputEvent) -> Unit, onStatus: (String) -> Unit): Boolean {
        eventListener = onEvent
        statusListener = onStatus
        if (!isShizukuAlive()) {
            publish("Shizuku 未运行")
            return false
        }
        if (!hasPermission()) {
            publish("缺少 Shizuku 授权")
            return false
        }
        if (bound && service != null) {
            publish("已连接")
            return true
        }
        return try {
            val args = Shizuku.UserServiceArgs(
                ComponentName(ctx.packageName, ShellInputService::class.java.name)
            )
                .daemon(false)
                .processNameSuffix("input")
                .debuggable(BuildConfig.DEBUG)
                .version(SERVICE_VERSION)
            Shizuku.bindUserService(args, connection)
            bound = true
            publish("正在启动 Shell 服务…")
            true
        } catch (t: Throwable) {
            publish("绑定服务失败: ${t.message}")
            false
        }
    }

    override fun stop() {
        try {
            service?.clearPointers()
            service?.stopCapture()
            service?.destroy()
        } catch (t: Throwable) {
            // ignore
        }
        val wasBound = bound
        bound = false  // cleared before unbind so the disconnect callback is not treated as a drop
        if (wasBound) {
            try {
                val args = Shizuku.UserServiceArgs(
                    ComponentName(ctx.packageName, ShellInputService::class.java.name)
                )
                    .daemon(false)
                    .processNameSuffix("input")
                    .debuggable(BuildConfig.DEBUG)
                    .version(SERVICE_VERSION)
                Shizuku.unbindUserService(args, connection, true)
            } catch (t: Throwable) {
                Log.w(TAG, "unbind failed", t)
            }
        }
        service = null
        publish("已停止")
    }

    override fun setPointers(ids: IntArray, downs: BooleanArray, xs: FloatArray, ys: FloatArray) {
        try {
            service?.setPointers(ids, downs, xs, ys)
        } catch (t: Throwable) {
            // binder died
        }
    }

    override fun clearPointers() {
        try {
            service?.clearPointers()
        } catch (t: Throwable) {
            // ignore
        }
    }

    @WorkerThread
    override fun dumpDevices(): String = try {
        service?.listInputDevices() ?: "服务未连接"
    } catch (t: Throwable) {
        "读取失败: ${t.message}"
    }

    override fun resetInput() {
        try {
            service?.resetInput()
        } catch (t: Throwable) {
            // ignore
        }
    }

    override fun setGrabMask(mask: Int) {
        grabMask = mask
        try {
            service?.setGrabMask(mask)
        } catch (t: Throwable) {
            Log.w(TAG, "setGrabMask failed", t)
        }
    }

    companion object {
        private const val TAG = "ShizukuBackend"
        const val PERMISSION_REQUEST_CODE = 1001

        /** Bumped whenever the AIDL surface changes: Shizuku reuses a stale service process otherwise. */
        private val SERVICE_VERSION = BuildConfig.VERSION_CODE * 100 + 4
    }
}
