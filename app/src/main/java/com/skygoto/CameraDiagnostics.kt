package com.skygoto

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Build
import android.util.Size
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

/** Read-only report. A listed output alone does not guarantee a preview + still session. */
internal object CameraDiagnostics {
    fun show(activity: Activity, manager: CameraManager, current: String?) {
        val padding = (20 * activity.resources.displayMetrics.density).toInt()
        val body = TextView(activity).apply {
            setPadding(padding, padding, padding, padding)
            textSize = 15f
            setTextIsSelectable(true)
            text = "후면 카메라를 확인하고 있어요…"
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("카메라 사양 진단")
            .setView(ScrollView(activity).apply { addView(body) })
            .setPositiveButton("닫기", null)
            .setNeutralButton("결과 복사", null)
            .show()
        val copy = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        copy.isEnabled = false
        copy.setOnClickListener {
            activity.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("SkyGoTo Camera2", body.text.toString()))
            Toast.makeText(activity, "진단 결과를 복사했습니다", Toast.LENGTH_SHORT).show()
        }
        Thread({
            val report = runCatching { report(manager, current) }
                .getOrElse { "조회 실패 · ${it.message ?: it.javaClass.simpleName}" }
            activity.runOnUiThread {
                if (!activity.isDestroyed && !activity.isFinishing && dialog.isShowing) {
                    body.text = report
                    copy.isEnabled = true
                }
            }
        }, "CameraDiagnostics").start()
    }

    private fun report(manager: CameraManager, current: String?): String {
        val publicIds = manager.cameraIdList.toList()
        val ids = publicIds.toMutableList()
        val details = StringBuilder()
        val hits = linkedMapOf("JPEG" to mutableListOf<String>(), "RAW" to mutableListOf<String>())
        var errors = 0
        var cameras = 0
        var index = 0
        while (index < ids.size) {
            val id = ids[index++]
            try {
                val c = manager.getCameraCharacteristics(id)
                if (c[C.LENS_FACING] != C.LENS_FACING_BACK) continue
                cameras++
                val physical = c.physicalCameraIds.sorted()
                physical.forEach { if (it !in ids) ids.add(it) }
                val caps = c[C.REQUEST_AVAILABLE_CAPABILITIES] ?: intArrayOf()
                val ultra = Build.VERSION.SDK_INT >= 31 &&
                    C.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR in caps
                with(details) {
                    appendLine("\n━━ 후면 #$id " + when {
                        id == current -> "· 사용 중"
                        id !in publicIds -> "· 물리 렌즈 (단독 ID 아님)"
                        else -> "· 공개 ID"
                    })
                    if (physical.isNotEmpty()) appendLine("연결된 물리 ID · ${physical.joinToString()}")
                    appendLine("초점거리 · ${c[C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.joinToString() ?: "—"} mm")
                    appendLine("센서 · ${c[C.SENSOR_INFO_PHYSICAL_SIZE] ?: "—"} mm")
                    appendLine("일반 픽셀 배열 · ${c[C.SENSOR_INFO_PIXEL_ARRAY_SIZE] ?: "—"}")
                    appendLine("ISO · ${c[C.SENSOR_INFO_SENSITIVITY_RANGE] ?: "—"}")
                    c[C.SENSOR_INFO_EXPOSURE_TIME_RANGE]?.let {
                        appendLine("노출 · ${it.lower / 1e9} ~ ${it.upper / 1e9}초")
                    }
                    appendLine("수동 노출 · ${C.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps}")
                    appendLine("최대 디지털 줌 · ${c[C.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM] ?: "—"}×")
                    appendLine("초고해상도 센서 선언 · ${if (ultra) "있음" else "없음"}")
                    val normal = c[C.SCALER_STREAM_CONFIGURATION_MAP]
                    val full = if (Build.VERSION.SDK_INT >= 31) {
                        c[C.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION]?.let { appendLine("최대 픽셀 배열 · $it") }
                        c[C.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION]
                    } else null
                    for ((mode, map) in listOf("일반" to normal, "최대 해상도" to full)) {
                        appendLine("\n[$mode 모드]")
                        if (map == null) {
                            appendLine(if (mode != "일반" && Build.VERSION.SDK_INT < 31) "Android 12 이상 필요" else "목록 미제공")
                            continue
                        }
                        for ((name, fmt) in listOf("JPEG" to ImageFormat.JPEG, "RAW" to ImageFormat.RAW_SENSOR)) {
                            try {
                                val sizes = outputs(map, fmt)
                                for (mp in listOf(24, 50)) {
                                    val match = sizes.firstOrNull { Output(fmt, it).near(mp) }
                                    if (match != null) hits.getValue(name).add("${mp}M · #$id $mode $match")
                                }
                                appendLine("$name · " + (sizes.firstOrNull()?.let { "최대 " + display(it) } ?: "목록 없음"))
                                if (sizes.size > 1) appendLine(sizes.drop(1).joinToString("  /  ") { display(it) })
                            } catch (e: Exception) {
                                errors++
                                appendLine("$name 조회 실패 · ${e.javaClass.simpleName}")
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                errors++
                details.appendLine("\n#$id 조회 실패 · ${e.javaClass.simpleName}")
            }
        }
        return buildString {
            appendLine("${Build.MODEL} · Android ${Build.VERSION.RELEASE} · 후면 ID ${cameras}개")
            appendLine("24M / 50M 후보 (화소 수 ±5%)")
            for ((name, list) in hits) appendLine("$name · " + if (list.isEmpty()) "조회된 후보 없음" else list.joinToString("\n"))
            if (errors > 0) appendLine("일부 조회 실패 ${errors}건 · 아래 상세 내용 확인")
            appendLine("\nCamera2가 공개한 목록입니다. 실제 촬영 및 미리보기 동시 사용 가능 여부는 별도 확인이 필요합니다.")
            append(details)
        }
    }

    private fun outputs(map: StreamConfigurationMap, format: Int): List<Size> {
        if (format !in map.outputFormats) return emptyList()
        return (map.getOutputSizes(format).orEmpty().toList() +
            map.getHighResolutionOutputSizes(format).orEmpty().toList())
            .distinct().sortedByDescending { it.width.toLong() * it.height }
    }

    private fun display(s: Size) = String.format(Locale.ROOT, "%.1fM (%d×%d)",
        s.width.toLong() * s.height / 1e6, s.width, s.height)
}
