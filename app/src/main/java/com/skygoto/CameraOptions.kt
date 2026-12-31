package com.skygoto

import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CaptureRequest as R
import android.hardware.camera2.params.StreamConfigurationMap
import android.util.Size
import android.view.View
import android.widget.*
import kotlin.math.roundToInt

internal data class Output(val format: Int, val size: Size) {
    val jpeg get() = format == ImageFormat.JPEG
    val mp get() = size.width.toLong() * size.height / 1e6
    fun near(n: Int) = kotlin.math.abs(mp - n) <= n * 0.05
    override fun toString() = (if (jpeg) "JPEG" else "RAW") + " · %.1fM · %s".format(mp, size)
}

internal class CameraOptions(private val panel: LinearLayout) {
    private val ctx = panel.context
    private val rows = mutableListOf<Spinner>()
    private fun row(title: String): Spinner {
        panel.addView(TextView(ctx).apply { text = title; setTextColor(0xff91caff.toInt()) })
        return Spinner(ctx).also { rows.add(it); panel.addView(it, -1, (48 * ctx.resources.displayMetrics.density).toInt()) }
    }
    private val saved = ShotSettings.read(ctx)?.options.orEmpty()
    fun labels() = rows.map { it.selectedItem?.toString().orEmpty() }
    fun describe(): String {
        val v = labels()
        return "${v[0]} · ${v[1]} · WB ${v[2]} · 초점 ${v[4]}" +
            if (v[4] == "수동") " ${v[5]}" else ""
    }
    // This menu action opens a dedicated Samsung session. It is never an Output.
    var onFold50: (() -> Unit)? = null
    private var foldMenuIndex = -1
    var display: () -> Unit = {}
    fun items(i: Int) = (0 until rows[i].count).map { rows[i].getItemAtPosition(it).toString() }
    fun position(i: Int) = rows[i].selectedItemPosition.coerceAtLeast(0)
    fun select(i: Int, n: Int) {
        if (i == 0 && n >= 0 && n == foldMenuIndex) {
            onFold50?.invoke()
            return
        }
        if (n in 0 until rows[i].count) rows[i].setSelection(n)
    }
    fun ratioAt(i: Int) = ratios.getOrNull(i) ?: (i + 1).coerceAtLeast(1).toFloat()
    private val quality = row("파일 형식 · 해상도")
    private val zoom = row("배율")
    private val wb = row("화이트밸런스")
    private val timer = row("첫 촬영 타이머")
    private val focus = row("초점")
    private val distance = row("수동 초점 · 0은 무한대 방향")
    private val note = TextView(ctx).also { panel.addView(it) }
    private var outputs = listOf<Output>()
    private var colors = listOf<Int>()
    private var modes = listOf<Int>()
    private var distances = listOf<Float>()
    private var ratios = listOf<Float>()
    private val delays = listOf(0, 2, 3, 5, 10, 30)
    var index = 0
    var ready = false
    var onFormat: () -> Unit = {}
    var onChange: () -> Unit = {}
    private fun outputIndex(menu: Int) =
        if (foldMenuIndex >= 0 && menu > foldMenuIndex) menu - 1 else menu

    private fun Spinner.fill(items: List<String>, initial: Int = 0, change: (Int) -> Unit = {}) {
        onItemSelectedListener = null
        adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, items)
        val prior = saved.getOrNull(rows.indexOf(this))
        val selected = items.indexOfFirst { it == prior }.takeIf {
            it >= 0 && (this !== quality || it != foldMenuIndex)
        } ?: initial
        if (this === quality) index = outputIndex(selected)
        setSelection(selected)
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(p: AdapterView<*>?) {}
            override fun onItemSelected(p: AdapterView<*>?, v: View?, i: Int, id: Long) {
                if (i >= 0) { change(i); display() }
            }
        }
    }
    init {
        timer.fill(delays.map { if (it == 0) "꺼짐" else "$it 초" })
        note.text = "연결한 후면 카메라가 제공하는 설정만 활성화됩니다."
        enable(false)
    }
    fun demo() {
        if (ready) return
        quality.fill(listOf("24M · 예시", "50M · 예시"))
        zoom.fill(listOf("1×", "2×", "3×"))
        wb.fill(listOf("자동", "맑은 날", "흐린 날", "백열등"))
        focus.fill(listOf("자동", "수동")) { distance.isEnabled = it == 1 }
        distance.fill(listOf("무한대", "중간", "근거리"))
        rows.forEach { it.isEnabled = true }
        distance.isEnabled = focus.selectedItemPosition == 1
        note.text = "설정 화면 체험용 · 실제 촬영은 지원 기기에서 가능합니다."
    }
    fun allowFormat() { quality.isEnabled = quality.count > 1 }
    fun enable(value: Boolean) {
        rows.forEach { it.isEnabled = value && it.count > 1 }
        distance.isEnabled = value && manual()
    }
    private fun manual() = modes.getOrNull(focus.selectedItemPosition) == R.CONTROL_AF_MODE_OFF && distances.size > 1

    fun configure(c: C, map: StreamConfigurationMap): Output {
        if (!ready) {
            outputs = listOf(ImageFormat.RAW_SENSOR, ImageFormat.JPEG).flatMap { fmt ->
                (map.getOutputSizes(fmt).orEmpty().toList() + map.getHighResolutionOutputSizes(fmt).orEmpty().toList())
                    .distinct().map { Output(fmt, it) }.sortedByDescending { it.mp }
            }
            val menu = outputs.map { it.toString() }.toMutableList()
            if (onFold50 != null) {
                val raw = outputs.indexOfFirst { !it.jpeg }
                foldMenuIndex = if (raw < 0) menu.size else raw + 1
                menu.add(foldMenuIndex, "RAW · 50M · 8160×6120 (단일 촬영)")
            }
            val missing = listOf(24, 50).filter { n ->
                (n != 50 || foldMenuIndex < 0) && outputs.none { it.near(n) }
            }
            note.text = (if (missing.isEmpty()) "" else missing.joinToString(" · ") { "${it}M" } + " 일반 모드 목록에 없음\n") +
                "RAW는 원본 센서 데이터를 저장해 배율과 색감이 미리보기와 다를 수 있습니다. 적용된 사진은 JPEG를 선택하세요."
            quality.fill(menu) { choice ->
                if (choice == foldMenuIndex) {
                    // The settings spinner should show the previous format on return.
                    quality.setSelection(if (index >= foldMenuIndex) index + 1 else index)
                    onFold50?.invoke()
                } else {
                    val next = outputIndex(choice)
                    if (index != next) {
                        index = next
                        onFormat()
                    }
                }
            }
            val max = c[C.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM] ?: 1f
            ratios = (listOf(1f, 1.5f, 2f, 3f, 4f, 5f, 8f, 10f) + max).filter { it <= max }.distinct().sorted()
            zoom.fill(ratios.map { "$it ×" }) { onChange() }
            val names = mapOf(1 to "자동", 2 to "백열등", 3 to "형광등", 4 to "따뜻한 형광등",
                5 to "맑은 날", 6 to "흐린 날", 7 to "해질녘", 8 to "그늘")
            colors = names.keys.filter { it in (c[C.CONTROL_AWB_AVAILABLE_MODES] ?: intArrayOf()) }.ifEmpty { listOf(-1) }
            wb.fill(colors.map { names[it] ?: "기기 기본값" }) { onChange() }
            val af = c[C.CONTROL_AF_AVAILABLE_MODES] ?: intArrayOf()
            val limit = c[C.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f
            modes = buildList {
                if (R.CONTROL_AF_MODE_CONTINUOUS_PICTURE in af) add(R.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                else if (R.CONTROL_AF_MODE_AUTO in af) add(R.CONTROL_AF_MODE_AUTO)
                if (limit > 0 && R.CONTROL_AF_MODE_OFF in af) add(R.CONTROL_AF_MODE_OFF)
            }.ifEmpty { listOf(-1) }
            distances = if (limit > 0) (0..100).map { limit * it / 100f } else listOf(0f)
            distance.fill(distances.mapIndexed { i, d -> if (i == 0) "∞  무한대" else "$i%% · %.2f".format(d) }) { onChange() }
            focus.fill(modes.map { when(it) { -1 -> "고정 초점"; 0 -> "수동"; else -> "자동" } }) {
                distance.isEnabled = focus.isEnabled && manual() || modes.size == 1 && manual()
                onChange()
            }
            ready = true
        }
        return outputs[index]
    }
    fun delay() = delays[timer.selectedItemPosition]
    fun values() = Values(ratios[zoom.selectedItemPosition], colors[wb.selectedItemPosition],
        modes[focus.selectedItemPosition], distances[distance.selectedItemPosition])

    data class Values(val zoom: Float, val wb: Int, val focus: Int, val distance: Float) {
        fun applyTo(b: R.Builder, c: C) {
            c[C.SENSOR_INFO_ACTIVE_ARRAY_SIZE]?.let {
                val dx = ((it.width() - it.width() / zoom) / 2).roundToInt()
                val dy = ((it.height() - it.height() / zoom) / 2).roundToInt()
                b.set(R.SCALER_CROP_REGION, Rect(it.left + dx, it.top + dy, it.right - dx, it.bottom - dy))
            }
            if (wb >= 0) b.set(R.CONTROL_AWB_MODE, wb)
            if (focus >= 0) b.set(R.CONTROL_AF_MODE, focus)
            if (focus == R.CONTROL_AF_MODE_OFF) b.set(R.LENS_FOCUS_DISTANCE, distance)
        }
    }
}
