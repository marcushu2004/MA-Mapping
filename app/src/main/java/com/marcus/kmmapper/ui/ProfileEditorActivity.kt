package com.marcus.kmmapper.ui

import android.content.DialogInterface
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.marcus.kmmapper.R
import com.marcus.kmmapper.core.BackendMode
import com.marcus.kmmapper.core.Control
import com.marcus.kmmapper.core.ControlType
import com.marcus.kmmapper.core.KeyMap
import com.marcus.kmmapper.core.MapperCore
import com.marcus.kmmapper.core.PermissionState
import com.marcus.kmmapper.core.Profile
import com.marcus.kmmapper.core.ProfileStore
import com.marcus.kmmapper.databinding.ActivityProfileEditorBinding
import com.marcus.kmmapper.service.MappingForegroundService
import com.marcus.kmmapper.service.OverlayService

class ProfileEditorActivity : AppCompatActivity() {

    private lateinit var b: ActivityProfileEditorBinding
    private var profile: Profile? = null
    private var pkg: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityProfileEditorBinding.inflate(layoutInflater)
        setContentView(b.root)

        pkg = intent.getStringExtra(EXTRA_PACKAGE).orEmpty()
        if (pkg.isEmpty()) {
            finish()
            return
        }
        val loaded = ProfileStore.load(this, pkg)
        if (loaded == null) {
            Toast.makeText(this, "配置不存在", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        profile = loaded
        b.toolbar.title = loaded.appLabel.ifEmpty { pkg }
        b.toolbar.setNavigationOnClickListener { confirmExit() }

        b.toolbar.inflateMenu(R.menu.menu_editor)
        b.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_orientation) {
                val p = profile
                if (p != null) {
                    p.landscape = !p.landscape
                    applyOrientation(p.landscape)
                }
                true
            } else {
                false
            }
        }

        b.canvas.profile = loaded
        applyOrientation(loaded.landscape)
        b.canvas.onChanged = { /* geometry already written back */ }
        b.canvas.onSelected = { refreshSelection() }

        b.btnAddKey.setOnClickListener {
            addControl(
                Control(
                    id = loaded.nextId(), type = ControlType.KEY, label = "按键",
                    nx = 0.42f, ny = 0.62f, radius = 0.055f,
                    // Start unbound: a silent SPACE default used to make "one key bound" look
                    // like "two keys bound" and hid the fact that binding had worked at all.
                    keys = mutableListOf()
                )
            )
        }
        b.btnAddStick.setOnClickListener {
            addControl(
                Control(
                    id = loaded.nextId(), type = ControlType.JOYSTICK, label = "WASD",
                    nx = 0.14f, ny = 0.74f, radius = 0.13f,
                    keys = mutableListOf(
                        KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_S,
                        KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_D
                    )
                )
            )
        }
        b.btnAddLook.setOnClickListener {
            addControl(
                Control(
                    id = loaded.nextId(), type = ControlType.MOUSE_LOOK, label = "视角",
                    nx = 0.72f, ny = 0.40f, radius = 0.30f
                )
            )
        }
        b.btnAddMouse.setOnClickListener {
            addControl(
                Control(
                    id = loaded.nextId(), type = ControlType.MOUSE_BUTTON, label = "开火",
                    nx = 0.88f, ny = 0.78f, radius = 0.06f, mouseButton = 0
                )
            )
        }

        b.btnBindKeys.setOnClickListener { bindSelected() }
        b.btnTapMode.setOnClickListener { cycleTapMode() }
        b.btnDelete.setOnClickListener {
            b.canvas.removeSelected()
            refreshSelection()
        }
        b.btnSave.setOnClickListener { save(true) }
        b.btnTemplate.setOnClickListener { resetToTemplate() }
        b.btnTest.setOnClickListener { testRun() }
        b.btnParams.setOnClickListener { openParams() }

        refreshSelection()
    }

    // region controls

    /**
     * Author against the same shape the game uses. The editor locks its own orientation to the
     * target game's and lets the canvas fill the window: forcing a 16:9 frame inside a portrait
     * window used to leave a few pixels of canvas and made the editor unusable.
     */
    private fun applyOrientation(landscape: Boolean) {
        b.canvas.landscape = landscape
        b.canvas.matchFrame = true
        (b.canvas.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.gravity = Gravity.CENTER
            b.canvas.layoutParams = lp
        }
        val wanted = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        if (requestedOrientation != wanted) requestedOrientation = wanted
        b.toolbar.menu.findItem(R.id.action_orientation)?.title = getString(
            if (landscape) R.string.editor_orientation_landscape
            else R.string.editor_orientation_portrait
        )
        b.canvas.requestLayout()
    }

    private fun addControl(c: Control) {
        b.canvas.addControl(c)
        refreshSelection()
    }

    private fun selected(): Control? {
        val p = profile ?: return null
        val i = b.canvas.selectedIndex
        return if (i in p.controls.indices) p.controls[i] else null
    }

    private fun refreshSelection() {
        val c = selected()
        b.tvSelected.text = when {
            c == null -> "未选中控件 · 点选或点右上角新增"
            else -> {
                val kind = when (c.type) {
                    ControlType.KEY -> "按键"
                    ControlType.JOYSTICK -> "摇杆"
                    ControlType.MOUSE_LOOK -> "视角"
                    ControlType.MOUSE_BUTTON -> "鼠标键"
                }
                val bound = bindingSummary(c)
                val suffix = if (bound.isEmpty()) " · 未绑定" else " · 绑定: $bound"
                "#${b.canvas.selectedIndex + 1} $kind · ${c.label}$suffix"
            }
        }
        b.btnTapMode.text = when (c?.tapMode ?: 0) {
            1 -> "模式: 单击"
            2 -> "模式: 连点"
            else -> "模式: 长按"
        }
        b.btnBindKeys.isEnabled = c != null && c.type != ControlType.MOUSE_LOOK
        b.btnTapMode.isEnabled = c != null && c.type != ControlType.MOUSE_LOOK
        b.btnDelete.isEnabled = c != null
        b.canvas.invalidate()
    }

    /** Human readable summary of what the control is currently bound to. */
    private fun bindingSummary(c: Control): String {
        if (c.type == ControlType.MOUSE_LOOK) return "鼠标移动"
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
        return names.joinToString("+")
    }

    private fun cycleTapMode() {
        val c = selected() ?: return
        c.tapMode = (c.tapMode + 1) % 3
        refreshSelection()
    }

    private fun bindSelected() {
        val c = selected() ?: return
        when (c.type) {
            ControlType.JOYSTICK -> bindJoystick(c)
            ControlType.KEY, ControlType.MOUSE_BUTTON -> bindButtonLike(c)
            ControlType.MOUSE_LOOK -> Unit
        }
    }

    private fun bindJoystick(c: Control) {
        val names = arrayOf("上", "下", "左", "右", "冲刺(按住加速)")
        AlertDialog.Builder(this)
            .setTitle("绑定方向键")
            .setItems(names) { _: DialogInterface, which: Int ->
                val current = c.keys.getOrNull(which) ?: 0
                pickKey(current) { picked ->
                    while (c.keys.size <= which) c.keys.add(0)
                    c.keys[which] = picked
                    refreshSelection()
                }
            }
            .show()
    }

    private fun bindButtonLike(c: Control) {
        val options = arrayOf("键盘按键", "鼠标左键", "鼠标右键", "鼠标中键")
        AlertDialog.Builder(this)
            .setTitle("绑定来源")
            .setItems(options) { _: DialogInterface, which: Int ->
                when (which) {
                    0 -> pickKeysMulti(c)
                    1 -> {
                        c.mouseButton = 0; refreshSelection()
                    }

                    2 -> {
                        c.mouseButton = 1; refreshSelection()
                    }

                    else -> {
                        c.mouseButton = 2; refreshSelection()
                    }
                }
            }
            .show()
    }

    private fun pickKeysMulti(c: Control) {
        val keys = KeyMap.PICKABLE_KEYS
        val labels = keys.map { KeyMap.label(it) }.toTypedArray()
        val checked = BooleanArray(keys.size) { keys[it] in c.keys }
        AlertDialog.Builder(this)
            .setTitle("选择触发按键")
            .setMultiChoiceItems(labels, checked) { _: DialogInterface, which: Int, isChecked: Boolean ->
                checked[which] = isChecked
            }
            .setPositiveButton("确定") { _: DialogInterface, _: Int ->
                val picked = keys.filterIndexed { i, _ -> checked[i] }
                c.keys.clear()
                c.keys.addAll(picked)
                refreshSelection()
                Toast.makeText(
                    this,
                    if (picked.isEmpty()) "已清空绑定"
                    else "已绑定 " + picked.joinToString("+") { KeyMap.label(it) },
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun pickKey(current: Int, onPicked: (Int) -> Unit) {
        val keys = KeyMap.PICKABLE_KEYS
        val labels = keys.map { KeyMap.label(it) }.toTypedArray()
        val index = keys.indexOf(current)
        AlertDialog.Builder(this)
            .setTitle("选择按键")
            .setSingleChoiceItems(labels, index) { d: DialogInterface, which: Int ->
                onPicked(keys[which])
                d.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // endregion

    // region parameters

    /** Sliders live in a bottom sheet so the canvas keeps the screen height. */
    private fun openParams() {
        val p = profile ?: return
        val sheet = EditorParamsSheet()
        sheet.profile = p
        sheet.show(supportFragmentManager, "params")
    }

    // endregion

    // region actions

    private fun save(showToast: Boolean) {
        val p = profile ?: return
        if (b.canvas.width > 0 && b.canvas.height > 0) {
            p.baseWidth = b.canvas.width
            p.baseHeight = b.canvas.height
        }
        ProfileStore.save(this, p)
        if (showToast) Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
    }

    private fun resetToTemplate() {
        val p = profile ?: return
        AlertDialog.Builder(this)
            .setTitle("恢复 FPS 模板")
            .setMessage("将用默认的 WASD 摇杆 + 视角区 + 开火/瞄准/跳跃/换弹 布局覆盖当前控件。")
            .setPositiveButton("覆盖") { _: DialogInterface, _: Int ->
                val w = if (b.canvas.width > 0) b.canvas.width else p.baseWidth
                val h = if (b.canvas.height > 0) b.canvas.height else p.baseHeight
                val t = Profile.template(p.packageName, p.appLabel, w, h)
                p.controls.clear()
                p.controls.addAll(t.copyDeep().controls)
                b.canvas.selectedIndex = -1
                b.canvas.invalidate()
                refreshSelection()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun testRun() {
        val p = profile ?: return
        save(false)
        if (!MapperCore.start(this, p, BackendMode.AUTO)) {
            AlertDialog.Builder(this)
                .setTitle("没有可用的输入后端")
                .setMessage("请先在主页授予 Shizuku 权限，或启用无障碍服务。")
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        MappingForegroundService.start(this, "映射中：${p.appLabel}")
        if (PermissionState.canDrawOverlays(this)) OverlayService.show(this)
        val i = packageManager.getLaunchIntentForPackage(p.packageName)
        if (i != null) startActivity(i) else Toast.makeText(this, "应用未安装或不可启动", Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun confirmExit() {
        AlertDialog.Builder(this)
            .setTitle("保存修改？")
            .setMessage("离开前是否保存当前布局？")
            .setPositiveButton("保存") { _: DialogInterface, _: Int ->
                save(true)
                finish()
            }
            .setNegativeButton("不保存") { _: DialogInterface, _: Int -> finish() }
            .show()
    }

    // endregion

    companion object {
        const val EXTRA_PACKAGE = "package"
    }
}
