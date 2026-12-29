package com.skygoto

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.media.Image
import android.media.ImageReader
import android.os.*
import android.provider.MediaStore
import android.view.*
import android.widget.*
import com.skygoto.core.ai.ModelInput
import com.skygoto.core.vision.Bayer
import com.skygoto.core.vision.Packed
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/** RAW_SENSOR → [R, G1, G2, B]. close() 전에 불러야 한다. */
fun Image.packRggb(c: CameraCharacteristics): Packed {
    val plane = planes[0]
    check(plane.pixelStride == 2) { "16비트 RAW가 아님" }
    val pattern = checkNotNull(c[CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN]) { "블랙 레벨 없음" }
    return Bayer.pack(
        plane.buffer.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer(), width, height, plane.rowStride / 2,
        checkNotNull(c[CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT]) { "CFA 정보 없음" },
        IntArray(4) { pattern.getOffsetForIndex(it % 2, it / 2) },
        checkNotNull(c[CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL]) { "화이트 레벨 없음" },
    )
}

/** Foreground-only sensor test, independent of mount and simulated sessions. */
class RawCameraActivity : Activity() {
    private val manager by lazy { getSystemService(CameraManager::class.java) }
    private lateinit var preview: SurfaceView
    private lateinit var info: TextView
    private lateinit var status: TextView
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var iso: EditText
    private lateinit var seconds: EditText
    private lateinit var count: EditText
    private var active: CameraRun? = null
    private var resumed = false
    private var asked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        fun label(s: String) = TextView(this).apply {
            text = s
            textSize = 16f
            panel.addView(this)
        }
        fun field(title: String, initial: String) = EditText(this).apply {
            label(title)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(initial)
            panel.addView(this)
        }
        fun button(s: String, action: () -> Unit) = Button(this).apply {
            text = s
            setOnClickListener { action() }
            panel.addView(this)
        }
        button("← 천체 목록") { finish() }
        info = label("후면 카메라 확인 중")
        preview = SurfaceView(this)
        panel.addView(preview, -1, (240 * resources.displayMetrics.density).toInt())
        status = label("화면을 벗어나면 연속 촬영이 종료됩니다.")
        iso = field("ISO", "800")
        seconds = field("노출 시간 (초)", "10")
        count = field("촬영 장수 (1~100)", "1")
        start = button("RAW 촬영 시작") { active?.begin() }
        stop = button("현재 사진 저장 후 중지") {
            active?.stopping?.set(true)
            stop.isEnabled = false
        }
        controls(false, false)
        button("카메라 다시 연결") { closeRun(); asked = false; connect() }
        preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) = connect()
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, height: Int) {}
            override fun surfaceDestroyed(h: SurfaceHolder) = closeRun()
        })
        setContentView(ScrollView(this).apply { addView(panel) })
    }

    private fun controls(ready: Boolean, busy: Boolean) {
        start.isEnabled = ready && !busy
        stop.isEnabled = busy
        listOf(iso, seconds, count).forEach { it.isEnabled = !busy }
        if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onResume() { super.onResume(); resumed = true; connect() }
    override fun onPause() { resumed = false; closeRun(); super.onPause() }
    private fun closeRun() {
        active?.close()
        active = null
        controls(false, false)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 7) connect()
    }

    private fun connect() {
        if (!resumed || active != null || !preview.holder.surface.isValid) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            info.text = "카메라 권한이 필요합니다. 허용 후 다시 연결하세요."
            if (!asked) { asked = true; requestPermissions(arrayOf(Manifest.permission.CAMERA), 7) }
            return
        }
        try {
            for (id in manager.cameraIdList) {
                val c = manager.getCameraCharacteristics(id)
                if (c[CameraCharacteristics.LENS_FACING] != CameraCharacteristics.LENS_FACING_BACK) continue
                val caps = c[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES] ?: continue
                if (CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW !in caps ||
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR !in caps) continue
                val map = c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP] ?: continue
                val raw = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height } ?: continue
                val size = map.getOutputSizes(SurfaceHolder::class.java)?.filter { it.width <= 1920 && it.height <= 1080 }
                    ?.maxByOrNull { it.width * it.height } ?: continue
                val sensitivity = c[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE] ?: continue
                val times = c[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE] ?: continue
                val maxTime = minOf(times.upper, c[CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION] ?: times.upper)
                info.text = "후면 #$id · RAW $raw · ISO $sensitivity\n노출 ${times.lower / 1e9} ~ ${maxTime / 1e9}초"
                iso.setText(sensitivity.clamp(800).toString())
                seconds.setText(java.math.BigDecimal.valueOf(10_000_000_000L.coerceIn(times.lower, maxTime), 9)
                    .stripTrailingZeros().toPlainString())
                preview.holder.setFixedSize(size.width, size.height)
                preview.layoutParams = LinearLayout.LayoutParams((preview.layoutParams.height * size.height) / size.width,
                    preview.layoutParams.height).apply { gravity = Gravity.CENTER_HORIZONTAL }
                val run = CameraRun(c, raw, sensitivity, times.lower..maxTime)
                active = run
                manager.openCamera(id, run.callback, run.handler)
                return
            }
            info.text = "RAW와 수동 노출을 함께 지원하는 후면 카메라가 없습니다. 실제 기기에서 확인하세요."
        } catch (e: Exception) { closeRun(); status.text = "연결 실패: ${e.message}" }
    }

    private inner class CameraRun(val c: CameraCharacteristics, raw: android.util.Size,
        val sensitivity: android.util.Range<Int>, val times: LongRange) {
        val reader = ImageReader.newInstance(raw.width, raw.height, ImageFormat.RAW_SENSOR, 2)
        val thread = HandlerThread("DngCapture").apply { start() }
        val handler = Handler(thread.looper)
        val stopping = AtomicBoolean()
        @Volatile var closed = false
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var image: Image? = null
        var metadata: TotalCaptureResult? = null
        var saved = 0
        var total = 0
        var exposure = 0L
        var gain = 0
        val timeout = Runnable { fail("촬영 응답 시간 초과") }

        fun ui(action: () -> Unit) = runOnUiThread { if (active === this && !closed) action() }
        fun fail(message: String) = ui { status.text = message; closeRun() }
        fun close() {
            closed = true
            handler.post {
                handler.removeCallbacks(timeout)
                session?.close()
                device?.close()
                image?.close()
                reader.close()
                thread.quitSafely()
            }
        }

        val callback = object : CameraDevice.StateCallback() {
            override fun onDisconnected(camera: CameraDevice) { camera.close(); fail("카메라 연결 끊김") }
            override fun onError(camera: CameraDevice, error: Int) { camera.close(); fail("카메라 오류 $error") }
            override fun onOpened(camera: CameraDevice) {
                if (closed) { camera.close(); return }
                device = camera
                try {
                    val surface = preview.holder.surface
                    reader.setOnImageAvailableListener({ source ->
                        if (!closed) try {
                            val next = source.acquireNextImage() ?: return@setOnImageAvailableListener
                            image?.close()
                            image = next
                            saveIfReady()
                        } catch (e: Exception) { fail("RAW 수신 실패: ${e.message}") }
                    }, handler)
                    camera.createCaptureSession(listOf(surface, reader.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigureFailed(s: CameraCaptureSession) = fail("미리보기와 RAW 동시 설정 실패")
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (closed) { s.close(); return }
                            session = s
                            try {
                                val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                                request.addTarget(surface)
                                s.setRepeatingRequest(request.build(), null, handler)
                                ui { controls(true, false); status.text = "저장 위치 · Pictures/SkyGoTo" }
                            } catch (e: Exception) { fail("미리보기 실패: ${e.message}") }
                        }
                    }, handler)
                } catch (e: Exception) { fail("카메라 설정 실패: ${e.message}") }
            }
        }
        fun begin() {
            val g = iso.text.toString().toIntOrNull()
            val n = count.text.toString().toIntOrNull()
            val ns = seconds.text.toString().replace(',', '.').toDoubleOrNull()?.times(1e9)?.toLong()
            if (g == null || !sensitivity.contains(g) || n == null || n !in 1..100 || ns == null || ns !in times) {
                status.text = "지원 범위 안의 ISO, 노출 시간과 1~100 사이의 장수를 입력하세요."
                return
            }
            controls(true, true)
            stopping.set(false)
            handler.post {
                gain = g
                exposure = ns
                total = n
                saved = 0
                capture()
            }
        }

        fun capture() {
            if (closed) return
            try {
                ui { status.text = "촬영 중 ${saved + 1}/$total · 화면을 유지하세요." }
                val request = checkNotNull(device).createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                request.addTarget(reader.surface)
                request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                request.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
                request.set(CaptureRequest.SENSOR_SENSITIVITY, gain)
                handler.postDelayed(timeout, exposure / 1_000_000 + 20000)
                checkNotNull(session).capture(request.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                        metadata = result
                        saveIfReady()
                    }
                    override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) =
                        fail("촬영 실패 · ${failure.reason}")
                }, handler)
            } catch (e: Exception) { fail("촬영 실패: ${e.message}") }
        }

        fun saveIfReady() {
            if (closed) return
            val pic = image ?: return
            val result = metadata ?: return
            handler.removeCallbacks(timeout)
            image = null
            metadata = null
            val name = "Sky_${System.currentTimeMillis()}_${saved + 1}.dng"
            var channels = ""
            try {
                pic.use {
                    check(it.timestamp == result[CaptureResult.SENSOR_TIMESTAMP]) { "센서 시간 불일치" }
                    val data = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, name)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/SkyGoTo")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val uri = checkNotNull(contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, data))
                    try {
                        DngCreator(c, result).use { creator ->
                            checkNotNull(contentResolver.openOutputStream(uri)).use { out -> creator.writeImage(out, pic) }
                        }
                        data.clear()
                        data.put(MediaStore.Images.Media.IS_PENDING, 0)
                        check(contentResolver.update(uri, data, null, null) == 1)
                    } catch (e: Exception) {
                        contentResolver.delete(uri, null, null)
                        throw e
                    }
                    // 마지막 장만: 패킹이 이 기기에서 맞는지 눈으로 확인하는 값. 실패해도 DNG는 이미 저장됐다
                    if (saved + 1 == total || stopping.get()) channels = runCatching {
                        val p = it.packRggb(c)
                        val n = p.width * p.height
                        listOf("R", "G1", "G2", "B").withIndex().joinToString(" ", "\n채널 중앙값 ") { (i, ch) ->
                            "%s %.4f".format(ch, ModelInput.median(p.values.copyOfRange(i * n, (i + 1) * n)))
                        }
                    }.getOrElse { e -> "\n패킹 확인 실패: ${e.message}" }
                }
                saved++
                if (saved < total && !stopping.get()) capture()
                else ui {
                    controls(true, false)
                    status.text = "$saved/$total 저장 완료 · Pictures/SkyGoTo/$name\n실제 ISO ${result[CaptureResult.SENSOR_SENSITIVITY]} · ${result[CaptureResult.SENSOR_EXPOSURE_TIME]?.div(1e9)}초$channels"
                }
            } catch (e: Exception) { fail("DNG 저장 실패: ${e.message}") }
        }
    }
}
