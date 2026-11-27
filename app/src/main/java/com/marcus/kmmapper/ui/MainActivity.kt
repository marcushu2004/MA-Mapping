package com.marcus.kmmapper.ui

import android.content.DialogInterface
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.PopupMenu
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.marcus.kmmapper.BuildConfig
import com.marcus.kmmapper.R
import com.marcus.kmmapper.core.BackendMode
import com.marcus.kmmapper.core.InstalledApp
import com.marcus.kmmapper.core.InstalledApps
import com.marcus.kmmapper.core.MapperCore
import com.marcus.kmmapper.core.PermissionState
import com.marcus.kmmapper.core.Profile
import com.marcus.kmmapper.core.ProfileStore
import com.marcus.kmmapper.databinding.ActivityMainBinding
import com.marcus.kmmapper.input.ShizukuBackend
import com.marcus.kmmapper.service.MappingForegroundService
import com.marcus.kmmapper.service.OverlayService
import com.marcus.kmmapper.service.EditorOverlayService
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity(), Shizuku.OnRequestPermissionResultListener {

    private lateinit var b: ActivityMainBinding
    private lateinit var adapter: AppListAdapter

    private var apps: List<InstalledApp> = emptyList()
    private val iconCache = HashMap<String, Drawable?>()
    private var configured: MutableSet<String> = mutableSetOf()
    private var filter = FILTER_GAMES
    private var query = ""

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refreshMappingCard()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapperCore.init(this)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        adapter = AppListAdapter(
            iconLoader = { app -> iconOf(app) },
            onClick = { app -> openEditor(app) },
            onLongClick = { app, anchor -> showAppMenu(app, anchor) }
        )
        b.rvApps.layoutManager = LinearLayoutManager(this)
        b.rvApps.adapter = adapter

        b.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim().orEmpty()
                applyFilter()
            }
        })

        b.chipFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            filter = when (checkedIds.firstOrNull()) {
                R.id.chipAll -> FILTER_ALL
                R.id.chipProfiles -> FILTER_PROFILES
                else -> FILTER_GAMES
            }
            applyFilter()
        }

        b.statusShizuku.setOnClickListener { onShizukuClick() }
        b.statusOverlay.setOnClickListener { requestOverlayPermission() }
        b.statusAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        b.btnMappingToggle.setOnClickListener { stopMapping() }

        runCatching { Shizuku.addRequestPermissionResultListener(this) }
        loadApps()
        handler.post(ticker)
        handleDebugStart()
    }

    /**
     * Debug entry points must also work when the activity is already alive, otherwise
     * `am start ... --es debug_open_editor <pkg>` is swallowed by the top-most instance.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDebugStart()
    }

    /**
     * Debug builds only: lets adb start a session without hunting the list item on screen
     * (`am start -n com.marcus.kmmapper/.ui.MainActivity --es debug_start_package <pkg>`).
     */
    private fun handleDebugStart() {
        if (!BuildConfig.DEBUG) return

        // Debug-only: `am start ... --es debug_open_editor <pkg>` opens the in-game overlay editor
        // straight away, so the panel can be driven from adb without a running session or game.
        val editorPkg = intent?.getStringExtra(EXTRA_DEBUG_EDITOR)
        if (!editorPkg.isNullOrEmpty()) {
            handler.postDelayed({ EditorOverlayService.show(this, editorPkg) }, 600L)
            return
        }

        val pkg = intent?.getStringExtra(EXTRA_DEBUG_START) ?: return
        handler.postDelayed({
            val app = apps.firstOrNull { it.packageName == pkg }
                ?: InstalledApps.load(this).firstOrNull { it.packageName == pkg }
            if (app == null) toast("调试入口：未找到 $pkg") else startMapping(app, launch = false)
        }, 600L)
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
        refreshConfigured()
        refreshMappingCard()
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        runCatching { Shizuku.removeRequestPermissionResultListener(this) }
        super.onDestroy()
    }

    override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
        if (requestCode == ShizukuBackend.PERMISSION_REQUEST_CODE) {
            refreshPermissions()
            if (grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                toast("Shizuku 授权成功")
            } else {
                toast("Shizuku 授权被拒绝")
            }
        }
    }

    // region data

    private fun loadApps() {
        Thread {
            val loaded = runCatching { InstalledApps.load(this) }.getOrDefault(emptyList())
            runOnUiThread {
                apps = loaded
                applyFilter()
            }
        }.start()
    }

    private fun refreshConfigured() {
        configured = ProfileStore.list(this).map { it.packageName }.toMutableSet()
        adapter.setConfigured(configured)
        applyFilter()
    }

    private fun applyFilter() {
        var list = when (filter) {
            FILTER_ALL -> apps
            FILTER_PROFILES -> apps.filter { configured.contains(it.packageName) }
            else -> apps.filter { it.isGame }
        }
        if (query.isNotEmpty()) {
            list = list.filter {
                it.label.contains(query, true) || it.packageName.contains(query, true)
            }
        }
        if (filter == FILTER_GAMES && query.isEmpty() && list.isEmpty()) {
            b.tvFooter.text = getString(R.string.no_games)
        }
        adapter.submitList(list)
    }

    private fun iconOf(app: InstalledApp): Drawable? {
        if (iconCache.containsKey(app.packageName)) return iconCache[app.packageName]
        val d = runCatching { packageManager.getApplicationIcon(app.packageName) }.getOrNull()
        iconCache[app.packageName] = d
        return d
    }

    // endregion

    // region permissions

    private fun refreshPermissions() {
        val sz = MapperCore.shizuku()
        val alive = sz?.isShizukuAlive() == true
        val granted = sz?.hasPermission() == true
        b.tvShizuku.text = when {
            !alive -> "未运行"
            granted -> "已授权"
            else -> "待授权"
        }
        b.tvShizuku.setTextColor(
            when {
                granted -> COLOR_OK
                alive -> COLOR_WARN
                else -> COLOR_BAD
            }
        )

        val overlay = PermissionState.canDrawOverlays(this)
        b.tvOverlay.text = if (overlay) "已授权" else "未授权"
        b.tvOverlay.setTextColor(if (overlay) COLOR_OK else COLOR_WARN)

        val acc = PermissionState.accessibilityEnabled(this)
        b.tvAccessibility.text = if (acc) "已启用" else "未启用"
        b.tvAccessibility.setTextColor(if (acc) COLOR_OK else COLOR_BAD)
    }

    private fun onShizukuClick() {
        val sz = MapperCore.shizuku() ?: return
        when {
            !sz.isShizukuAlive() -> AlertDialog.Builder(this)
                .setTitle("Shizuku 未运行")
                .setMessage(
                    "键鼠捕获与多点触控注入需要提权。请任选一种方式启动 Shizuku：\n\n" +
                        "1) 无线调试（Android 11+，无需电脑）：开发者选项 → 无线调试 → 配对，然后在 Shizuku 内启动；\n" +
                        "2) USB 连接电脑后通过 adb 启动：adb shell sh /sdcard/Android/data/moe.shizuku.privileged.api/start.sh\n\n" +
                        "Shizuku 启动后回到本页点击重新授权。"
                )
                .setPositiveButton("打开 Shizuku") { _: DialogInterface, _: Int ->
                    val i = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                    if (i != null) startActivity(i) else toast("未安装 Shizuku")
                }
                .setNegativeButton("重新检测", null)
                .show()

            !sz.hasPermission() -> sz.requestPermission(ShizukuBackend.PERMISSION_REQUEST_CODE)

            else -> {
                Thread {
                    val dump = sz.dumpDevices()
                    runOnUiThread {
                        AlertDialog.Builder(this)
                            .setTitle("Shizuku 已就绪")
                            .setMessage(dump.take(2000))
                            .setPositiveButton("知道了", null)
                            .show()
                    }
                }.start()
            }
        }
    }

    private fun requestOverlayPermission() {
        if (PermissionState.canDrawOverlays(this)) {
            toast("悬浮窗权限已授权")
            return
        }
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        }.onFailure { toast("无法打开悬浮窗设置") }
    }

    // endregion

    // region mapping

    private fun openEditor(app: InstalledApp) {
        var profile = ProfileStore.load(this, app.packageName)
        if (profile == null) {
            val (w, h) = MapperCore.screenSize(this)
            val created = Profile.template(app.packageName, app.label, w, h)
            created.landscape = isLandscapeApp(app.packageName)
            profile = created
            ProfileStore.save(this, created)
        } else if (profile.appLabel.isEmpty()) {
            profile.appLabel = app.label
            ProfileStore.save(this, profile)
        }
        startActivity(
            Intent(this, ProfileEditorActivity::class.java)
                .putExtra(ProfileEditorActivity.EXTRA_PACKAGE, app.packageName)
        )
    }

    /**
     * A brand new profile is authored against the orientation the game actually declares. FPS
     * titles are almost always landscape and editing them on a portrait canvas put every control
     * in the wrong place once the game rotated.
     */
    private fun isLandscapeApp(pkg: String): Boolean {
        val orientation = runCatching {
            val component = packageManager.getLaunchIntentForPackage(pkg)?.component
            if (component == null) {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            } else {
                @Suppress("DEPRECATION")
                packageManager.getActivityInfo(component, 0).screenOrientation
            }
        }.getOrDefault(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
        return orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE ||
            orientation == ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE ||
            orientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE ||
            orientation == ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
    }

    private fun showAppMenu(app: InstalledApp, anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "启动游戏并映射")
        popup.menu.add(0, 2, 1, "编辑映射布局")
        popup.menu.add(0, 3, 2, "只启动应用")
        if (configured.contains(app.packageName)) {
            popup.menu.add(0, 4, 3, "删除映射配置")
        }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> startMapping(app, launch = true)
                2 -> openEditor(app)
                3 -> launchApp(app)
                4 -> confirmDeleteProfile(app)
            }
            true
        }
        popup.show()
    }

    private fun confirmDeleteProfile(app: InstalledApp) {
        AlertDialog.Builder(this)
            .setTitle("删除映射")
            .setMessage("将删除「${app.label}」的映射配置，此操作不可恢复。")
            .setPositiveButton("删除") { _: DialogInterface, _: Int ->
                ProfileStore.delete(this, app.packageName)
                refreshConfigured()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startMapping(app: InstalledApp, launch: Boolean) {
        val profile = ProfileStore.load(this, app.packageName)
        if (profile == null) {
            toast("请先编辑并保存映射布局")
            return
        }
        if (!MapperCore.start(this, profile, BackendMode.AUTO)) {
            AlertDialog.Builder(this)
                .setTitle("没有可用的输入后端")
                .setMessage(
                    "键鼠映射需要以下任一条件：\n\n" +
                        "· Shizuku 已运行并授予权限（推荐，可捕获键鼠并注入多点触控）\n" +
                        "· 无障碍服务已启用（降级模式，仅支持点按）\n\n" +
                        "请先在顶部状态栏完成授权。"
                )
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        MappingForegroundService.start(this, "映射中：${app.label}", app.packageName)
        if (PermissionState.canDrawOverlays(this)) OverlayService.show(this)
        if (launch) launchApp(app)
        refreshMappingCard()
    }

    private fun stopMapping() {
        MapperCore.stop(this)
        MappingForegroundService.stop(this)
        OverlayService.hide(this)
        EditorOverlayService.hide(this)
        refreshMappingCard()
    }

    private fun launchApp(app: InstalledApp) {
        val i = packageManager.getLaunchIntentForPackage(app.packageName)
        if (i == null) {
            toast("无法启动 ${app.label}")
        } else {
            startActivity(i)
        }
    }

    private fun refreshMappingCard() {
        val running = MapperCore.isRunning()
        val profile = MapperCore.activeProfile
        if (running && profile != null) {
            b.tvMappingTitle.text = "映射中：${profile.appLabel.ifEmpty { profile.packageName }}"
            val backend = MapperCore.backend?.displayName ?: "-"
            b.tvMappingStatus.text = "$backend · ${MapperCore.lastStatus}"
            b.btnMappingToggle.visibility = View.VISIBLE
        } else {
            b.tvMappingTitle.text = getString(R.string.mapping_stopped)
            b.tvMappingStatus.text = "长按应用可启动映射"
            b.btnMappingToggle.visibility = View.GONE
        }
        val captured = MapperCore.eventCount
        b.tvFooter.text = if (running) {
            "已捕获 $captured 个键鼠事件 · ${MapperCore.lastStatus}"
        } else {
            "未开始捕获"
        }
    }

    // endregion

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        /** Debug-only: am start ... --es debug_start_package &lt;pkg&gt; starts a session directly. */
        const val EXTRA_DEBUG_START = "debug_start_package"

        /** Debug-only: am start ... --es debug_open_editor &lt;pkg&gt; opens the overlay editor. */
        const val EXTRA_DEBUG_EDITOR = "debug_open_editor"
        private const val FILTER_GAMES = 0
        private const val FILTER_ALL = 1
        private const val FILTER_PROFILES = 2
        private const val COLOR_OK = 0xFF35C08A.toInt()
        private const val COLOR_WARN = 0xFFFFC24B.toInt()
        private const val COLOR_BAD = 0xFFFF6B6B.toInt()
    }
}
