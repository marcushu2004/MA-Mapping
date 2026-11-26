package com.marcus.kmmapper.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.marcus.kmmapper.core.Profile
import com.marcus.kmmapper.databinding.SheetEditorParamsBinding

/**
 * Sensitivity / frame-rate panel. Lives in a bottom sheet so the editor canvas keeps the whole
 * screen height while the profile is being authored.
 */
class EditorParamsSheet : BottomSheetDialogFragment() {

    private var _b: SheetEditorParamsBinding? = null
    private val b: SheetEditorParamsBinding get() = _b!!

    var profile: Profile? = null
    var onChanged: (() -> Unit)? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _b = SheetEditorParamsBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val p = profile ?: return

        b.sliderSensX.value = p.mouseSensitivityX.coerceIn(0.1f, 6f)
        b.sliderSensY.value = p.mouseSensitivityY.coerceIn(0.1f, 6f)
        b.sliderAccel.value = p.mouseAccel.coerceIn(0f, 1f)
        b.sliderThreshold.value = p.lookWarpThreshold.coerceIn(0.3f, 1f)
        b.sliderFps.value = p.frameRate.coerceIn(60, 240).toFloat()
        b.swEightWay.isChecked = p.joystickEightWay
        b.swInvertY.isChecked = p.invertY
        b.swWarp.isChecked = p.lookWarpMode == 1
        render(p)

        b.sliderSensX.addOnChangeListener { _, v, _ ->
            p.mouseSensitivityX = v
            b.tvSensX.text = "鼠标灵敏度 X: ${fmt(v)}"
            onChanged?.invoke()
        }
        b.sliderSensY.addOnChangeListener { _, v, _ ->
            p.mouseSensitivityY = v
            b.tvSensY.text = "鼠标灵敏度 Y: ${fmt(v)}"
            onChanged?.invoke()
        }
        b.sliderAccel.addOnChangeListener { _, v, _ ->
            p.mouseAccel = v
            b.tvAccel.text = "加速强度: ${fmt(v)}"
            onChanged?.invoke()
        }
        b.sliderThreshold.addOnChangeListener { _, v, _ ->
            p.lookWarpThreshold = v
            b.tvThreshold.text = "视角回正阈值: ${(v * 100).toInt()}%"
            onChanged?.invoke()
        }
        b.sliderFps.addOnChangeListener { _, v, _ ->
            p.frameRate = v.toInt()
            b.tvFps.text = "映射帧率: ${v.toInt()} Hz"
            onChanged?.invoke()
        }
        b.swEightWay.setOnCheckedChangeListener { _, checked ->
            p.joystickEightWay = checked
            onChanged?.invoke()
        }
        b.swInvertY.setOnCheckedChangeListener { _, checked ->
            p.invertY = checked
            onChanged?.invoke()
        }
        b.swWarp.setOnCheckedChangeListener { _, checked ->
            p.lookWarpMode = if (checked) 1 else 0
            onChanged?.invoke()
        }
    }

    private fun render(p: Profile) {
        b.tvSensX.text = "鼠标灵敏度 X: ${fmt(p.mouseSensitivityX)}"
        b.tvSensY.text = "鼠标灵敏度 Y: ${fmt(p.mouseSensitivityY)}"
        b.tvAccel.text = "加速强度: ${fmt(p.mouseAccel)}"
        b.tvThreshold.text = "视角回正阈值: ${(p.lookWarpThreshold * 100).toInt()}%"
        b.tvFps.text = "映射帧率: ${p.frameRate} Hz"
    }

    private fun fmt(v: Float): String = String.format("%.2f", v)

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }
}
