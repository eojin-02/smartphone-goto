package com.skygoto

import com.skygoto.core.data.DngUploadWorker
import com.skygoto.core.data.UploadServer
import com.skygoto.core.data.DngApi
import com.skygoto.core.vision.RawStarProbe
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
import java.util.concurrent.atomic.AtomicBoolean

/** Foreground-only sensor test, independent of mount and simulated sessions. */
class RawCameraActivity : Activity() {
    private val manager by lazy { getSystemService(CameraManager::class.java) }
    private lateinit var finder: Viewfinder
    override fun onBackPressed() {
        if (!finder.dismiss()) super.onBackPressed()
    }
    private lateinit var preview: SurfaceView
    private lateinit var info: TextView
    private lateinit var status: TextView
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var iso: EditText
    private lateinit var seconds: EditText
    private lateinit var count: EditText
    private lateinit var options: CameraOptions
    private val prior by lazy { ShotSettings.read(this) }
    private lateinit var saveButton: Button
    private lateinit var resetButton: Button
    private var demoMode = false
    private var active: CameraRun? = null
    private var resumed = false
    private var wasExtended = false
    private var asked = false
    private lateinit var frameTest: CheckBox
    private lateinit var burstTest: CheckBox
    private lateinit var autoUpload: CheckBox
    private lateinit var starTest: CheckBox
    private lateinit var nrTest: CheckBox
    private val traces = mutableListOf<String>()

    private fun configureServer(summary: TextView) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40,20,40,20) }
        val current = UploadServer.current(this)
        val url = EditText(this).apply {
            hint = "HTTPS 서버 주소"
            setSingleLine()
            setText(if (current == UploadServer.LOCAL) UploadServer.REMOTE else current)
            box.addView(this)
        }
        val secret = EditText(this).apply {
            hint = "접속 키 · 비우면 같은 주소의 저장 키 사용"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            box.addView(this)
        }
        val note = TextView(this).apply {
            text = "현재 · $current\n키만 입력하세요. 저장하면 이후 촬영에 적용됩니다. 기존 전송은 원래 주소를 유지합니다."
            box.addView(this)
        }
        val dialog = android.app.AlertDialog.Builder(this).setTitle("DNG 서버 설정")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("저장 및 확인", null).setNeutralButton("USB 로컬", null)
            .setNegativeButton("닫기", null).show()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val save = dialog.getButton(-1)
        val local = dialog.getButton(-3)
        fun applyServer(usb: Boolean) {
            val base = if (usb) UploadServer.LOCAL else try { UploadServer.address(url.text.toString()) }
                catch (e: IllegalArgumentException) { url.error = e.message; return }
            val token = if (usb) "" else secret.text.toString().trim()
            save.isEnabled = false
            local.isEnabled = false
            note.text = "서버 설정 저장 중"
            Thread {
                val result = try {
                    UploadServer.save(applicationContext, base, token)
                    if (usb) "USB 로컬 저장 완료" else {
                        runOnUiThread { note.text = "저장 완료 · 테스트 결과 조회 중" }
                        val state = UploadServer.client(applicationContext, base).checkServer()
                        if (state == "done") "HTTPS 연결 성공 · done" else "서버 응답 · $state"
                    }
                } catch (e: DngApi.HttpError) {
                    when (e.code) {
                        401, 403 -> "인증 실패 · 접속 키 확인"
                        404 -> "테스트 세션을 찾을 수 없습니다."
                        else -> "HTTP ${e.code}"
                    }
                } catch (e: javax.net.ssl.SSLException) { "TLS 실패 · 인증서와 서버 주소 확인" }
                catch (e: java.io.IOException) { "연결 실패 · 네트워크와 주소 확인" }
                catch (e: IllegalArgumentException) { "주소와 접속 키 형식 확인" }
                catch (e: Exception) { "접속 키를 다시 입력하거나 서버 설정을 확인하세요." }
                runOnUiThread {
                    summary.text = "전송 대상 · ${UploadServer.current(this)}"
                    secret.text.clear()
                    note.text = result
                    save.isEnabled = true
                    local.isEnabled = true
                }
            }.start()
        }
        save.setOnClickListener { applyServer(false) }
        local.setOnClickListener { applyServer(true) }
    }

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
        panel.setBackgroundColor(0xff0c1626.toInt())
        button("← 천체 목록") { finish() }
        info = label("후면 카메라 확인 중")
        preview = SurfaceView(this)

        status = TextView(this).apply { text = "카메라 연결 중" }
        iso = field("ISO", "800")
        seconds = field("노출 시간 (초)", "10")
        count = field("촬영 장수 (1~100)", prior?.frames?.toString() ?: "1")
        prior?.let { iso.setText(it.iso.toString()); seconds.setText(it.seconds.toString()) }
        options = CameraOptions(panel)
        if (Build.MODEL == "SM-F956N") {
            options.onFold50 = {
                if (stop.isEnabled) notifyCapture("연속 촬영 완료 후 열어주세요.")
                else if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
                    notifyCapture("카메라 권한을 먼저 허용하세요.")
                else if (resumed) {
                    finder.dismiss()
                    startActivity(android.content.Intent(this, FoldRawActivity::class.java))
                }
            }
        }
        options.onFormat = { closeRun(); connect() }
        options.onChange = { active?.refresh() }
        val uploads = DngUploadWorker.prefs(this)
        val server = label("전송 대상 · ${UploadServer.current(this)}")
        button("RAW 서버 설정 · 접속 확인") { configureServer(server) }
        autoUpload = CheckBox(this).apply {
            text = "촬영 완료 후 DNG 자동 업로드 (데이터 사용 주의)"
            isChecked = uploads.getBoolean("enabled", false)
            setOnCheckedChangeListener { _, enabled -> uploads.edit().putBoolean("enabled", enabled).apply() }
            panel.addView(this)
        }
        button("최근 RAW 업로드 상태") {
            val id = uploads.getString("last", null)
            if (id == null) notifyCapture("아직 업로드한 촬영이 없습니다.")
            else {
                val state = uploads.getString(id, "전송 대기") ?: ""
                val dialog = android.app.AlertDialog.Builder(this).setTitle("최근 RAW 업로드")
                    .setMessage("$state\n$id\n${uploads.getString("server:$id", UploadServer.LOCAL)}\n전송이 끝날 때까지 원본을 유지하세요.")
                    .setPositiveButton("닫기", null)
                if (!state.startsWith("업로드 완료")) dialog.setNeutralButton("다시 요청") { _, _ ->
                    val ids = uploads.getString("photos", "")!!.split(",").mapNotNull { it.toLongOrNull() }
                    if (ids.isNotEmpty()) runCatching { DngUploadWorker.enqueue(this, ids.toLongArray(), id) }
                        .onSuccess { notifyCapture("이미 대기 중인 작업은 유지됩니다.") }
                        .onFailure { notifyCapture("업로드 등록 실패") }
                }
                dialog.show()
            }
        }
        label("관측 탭의 가상 촬영에는 노출, ISO, 장수, 타이머가 적용됩니다.")
        saveButton = button("설정 저장") {
            val config = readSettings()
            if (config != null) {
                config.save(this)
                android.app.AlertDialog.Builder(this).setTitle("촬영 설정 저장 완료")
                    .setMessage("가상 촬영 · " + config.summary(true) + "\n" + options.describe())
                    .setPositiveButton("확인", null).show()
            }
        }
        resetButton = button("설정 초기화") {
            ShotSettings.prefs(this).edit().clear().apply()
            recreate()
        }
        start = Button(this).apply {
            setOnClickListener { active?.begin() ?: notifyCapture("카메라를 다시 연결하세요") }
        }
        stop = button("촬영 중지 (버스트는 미저장분 취소)") {
            active?.let { run ->
                run.stopping.set(true)
                run.handler.post {
                    if (!run.closed && run.burst && run.inFlight) {
                        runCatching { run.session?.abortCaptures() }
                        run.fail("버스트 중지 · 이미 저장된 파일 유지 · 설정에서 다시 연결하세요")
                    }
                }
            }
            stop.isEnabled = false
        }
        stop.visibility = View.GONE
        val developer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val developerToggle = Button(this).apply {
            text = "개발자 설정 ▸"
            panel.addView(this)
        }
        developerToggle.setOnClickListener {
            val expand = developer.visibility != View.VISIBLE
            developer.visibility = if (expand) View.VISIBLE else View.GONE
            developerToggle.text = if (expand) "개발자 설정 ▾" else "개발자 설정 ▸"
        }
        panel.addView(developer)
        fun devButton(title: String, action: () -> Unit) = Button(this).apply {
            text = title
            setOnClickListener { action() }
            developer.addView(this)
        }
        devButton("카메라 사양 진단") { CameraDiagnostics.show(this, manager, active?.device?.id) }
        devButton("최근 연속 촬영 진단") {
            val report = traces.joinToString("\n\n").ifEmpty { "아직 촬영 기록이 없습니다." }
            android.app.AlertDialog.Builder(this).setTitle("최근 촬영 · 단위 ms")
                .setMessage(report).setPositiveButton("닫기", null)
                .setNeutralButton("복사") { _, _ ->
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("SkyTiming", report))
                }.show()
        }
        starTest = CheckBox(this).apply {
            text = "RAW 별 후보 및 이동량 진단 (촬영 지연 가능)"
            developer.addView(this)
        }
        nrTest = CheckBox(this).apply {
            text = "장노출 노이즈 감소 끄기 (NR OFF)"
            isEnabled = false
            developer.addView(this)
        }
        frameTest = CheckBox(this).apply {
            text = "프레임 시간 직접 지정 (노출 + 1ms)"
            developer.addView(this)
        }
        burstTest = CheckBox(this).apply {
            text = "버스트 연사 (RAW 2~100장 · 1초 이상)"
            developer.addView(this)
        }
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            devButton("SkyGoTo Lab 열기") {
                if (stop.isEnabled) notifyCapture("촬영 완료 후 열어주세요.")
                else startActivity(android.content.Intent().setClassName(this, "com.skygoto.ExposureLab"))
            }
        }
        finder = Viewfinder(this, preview, panel, options, listOf(iso, seconds, count), status, start, stop)
        controls(false, false)
        button("카메라 다시 연결") { closeRun(); asked = false; connect() }
        preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) = connect()
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, height: Int) {}
            override fun surfaceDestroyed(h: SurfaceHolder) = closeRun()
        })
        setContentView(finder.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
    }

    private fun readSettings(): ShotSettings? {
        val config = ShotSettings(seconds.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.0,
            iso.text.toString().toIntOrNull() ?: 0, count.text.toString().toIntOrNull() ?: 0,
            options.delay(), options.labels())
        val cam = active
        if (!config.valid() || (!demoMode && (cam == null || !cam.sensitivity.contains(config.iso) ||
                (config.seconds * 1e9).toLong() !in cam.times))) {
            Toast.makeText(this, "노출·ISO 지원 범위와 장수(1~100)를 확인하세요.", Toast.LENGTH_LONG).show()
            return null
        }
        return config
    }

    private fun notifyCapture(message: String) {
        status.text = message
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun controls(ready: Boolean, busy: Boolean) {
        finder.state(ready, busy)
        val raw = ready && !busy && active?.output?.jpeg == false
        starTest.isEnabled = raw
        autoUpload.isEnabled = raw
        burstTest.isEnabled = raw
        frameTest.isEnabled = raw && active?.canSetFrame == true
        if (ready && !busy) {
            if (!burstTest.isEnabled) burstTest.isChecked = false
            if (!frameTest.isEnabled) frameTest.isChecked = false
        }
        nrTest.isEnabled = ready && !busy && active?.canDisableNr == true
        start.text = if (busy) "촬영 중" else "촬영 시작"
        saveButton.isEnabled = !busy && (ready || demoMode)
        resetButton.isEnabled = !busy
        options.enable(ready && !busy)
        if (!busy && options.ready) options.allowFormat()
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
            status.text = "설정에서 카메라 권한을 허용하세요"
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
                if (map.getOutputSizes(ImageFormat.RAW_SENSOR).isNullOrEmpty()) continue
                val size = map.getOutputSizes(SurfaceHolder::class.java)?.filter { it.width <= 1920 && it.height <= 1080 }
                    ?.maxByOrNull { it.width * it.height } ?: continue
                val sensitivity = c[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE] ?: continue
                val times = c[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE] ?: continue
                val advertised = minOf(times.upper, c[CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION] ?: times.upper)
                val first = !options.ready
                val output = options.configure(c, map)
                // Only this RAW configuration was tested beyond the reported range.
                val extended = android.os.Build.MODEL == "SM-F956N" && id == "0" &&
                    !output.jpeg && output.size.width == 4080 && output.size.height == 3060
                if (first || (extended && !wasExtended)) {
                    burstTest.isChecked = extended
                    nrTest.isChecked = extended
                    frameTest.isChecked = false
                }
                if (!extended && wasExtended) nrTest.isChecked = false
                wasExtended = extended
                val maxTime = if (extended) maxOf(advertised, 210_000_000_000L) else advertised
                info.text = "후면 #$id · $output · ISO $sensitivity\n노출 ${times.lower / 1e9} ~ ${maxTime / 1e9}초" +
                    if (extended) " · RAW 장노출" else ""
                if (first) iso.setText(sensitivity.clamp(prior?.iso ?: 800).toString())
                val previous = if (first) prior?.seconds ?: 0.15
                    else seconds.text.toString().replace(',', '.').toDoubleOrNull() ?: 0.15
                val adjusted = (previous * 1e9).toLong().coerceIn(times.lower, maxTime)
                if (previous > maxTime / 1e9) Toast.makeText(this, "현재 형식의 최대 노출 ${maxTime / 1e9}초로 조정했습니다.", Toast.LENGTH_LONG).show()
                seconds.setText(java.math.BigDecimal.valueOf(adjusted, 9)
                    .stripTrailingZeros().toPlainString())
                preview.holder.setFixedSize(size.width, size.height)
                val rotated = (c[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90) % 180 != 0
                finder.resize(if (rotated) size.height.toFloat()/size.width else size.width.toFloat()/size.height)
                finder.limits = listOf(sensitivity.lower.toDouble() to sensitivity.upper.toDouble(),
                    times.lower / 1e9 to maxTime / 1e9, 1.0 to 100.0)
                val run = CameraRun(c, output, sensitivity, times.lower..maxTime)
                active = run
                manager.openCamera(id, run.callback, run.handler)
                return
            }
            demoMode = true
            saveButton.isEnabled = true
            if (prior == null) count.setText("18")
            options.demo()
            finder.update()
            status.text = "설정 체험 모드 · 실기 촬영 미지원"
            iso.isEnabled = true; seconds.isEnabled = true; count.isEnabled = true
            info.text = "RAW와 수동 노출을 함께 지원하는 후면 카메라가 없습니다. 실제 기기에서 확인하세요."
        } catch (e: Exception) { closeRun(); status.text = "연결 실패: ${e.message}" }
    }

    private inner class CameraRun(val c: CameraCharacteristics, val output: Output,
        val sensitivity: android.util.Range<Int>, val times: LongRange) {
        val reader = ImageReader.newInstance(output.size.width, output.size.height, output.format, if (output.jpeg) 2 else 3)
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
        var settings = options.values()
        fun refresh() {
            val current = options.values()
            handler.post {
                if (closed) return@post
                val cam = device ?: return@post
                val stream = session ?: return@post
                try {
                    val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    b.addTarget(preview.holder.surface)
                    current.applyTo(b, c)
                    stream.setRepeatingRequest(b.build(), null, handler)
                    if (current.focus == CaptureRequest.CONTROL_AF_MODE_AUTO) {
                        b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                        stream.capture(b.build(), null, handler)
                    }
                } catch (e: Exception) { fail("미리보기 설정 실패: ${e.message}") }
            }
        }
        val canDisableNr = c[CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES]
            ?.contains(CaptureRequest.NOISE_REDUCTION_MODE_OFF) == true &&
            CaptureRequest.NOISE_REDUCTION_MODE in c.availableCaptureRequestKeys
        val canSetFrame = CaptureRequest.SENSOR_FRAME_DURATION in c.availableCaptureRequestKeys
        var frameNs: Long? = null
        var burst = false
        var inFlight = false
        var uploadRaw = false
        private var uploadBase = UploadServer.LOCAL
        val savedIds = mutableListOf<Long>()
        var starProbe: RawStarProbe? = null
        var anyMismatch = false
        // Both callbacks run on the camera handler. Never assume which stream arrives first.
        val photos = mutableMapOf<Long, Pair<Image, Long>>()
        val results = mutableMapOf<Int, Pair<TotalCaptureResult, Long>>()
        val starts = mutableMapOf<Int, Long>()
        var disableNr = false
        var sent = 0L
        var startedMs: Long? = null
        var imageMs: Long? = null
        var resultMs: Long? = null
        var previousEndNs: Long? = null
        fun elapsed() = SystemClock.elapsedRealtime() - sent
        fun trace(line: String) {
            android.util.Log.i("SkyTiming", line)
            ui { traces.add(line) }
        }
        var deadline = 0L
        val tick = object : Runnable {
            override fun run() {
                if (closed) return
                val left = (deadline - android.os.SystemClock.elapsedRealtime() + 999) / 1000
                val label = if (burst) "버스트 · 남은 시간 약 ${((exposure / 1_000_000 * total - elapsed() + 999) / 1000).coerceAtLeast(0)}초"
                    else if (left > 0) "예상 잔여 ${left}초" else "카메라 응답 대기 +${(elapsed() - exposure / 1_000_000).coerceAtLeast(0) / 1000}초"
                val line = "${saved + 1}/$total · $label" + if (stopping.get()) " · 저장 후 중지" else ""
                ui { status.text = line }
                handler.postDelayed(this, 1000)
            }
        }
        val timeout = Runnable {
            fail("촬영 시간 초과 · 저장 $saved/$total · 대기 이미지 ${photos.size} · 결과 ${results.size}")
        }

        fun ui(action: () -> Unit) = runOnUiThread { if (active === this && !closed) action() }
        fun fail(message: String) = ui {
            if (sent > 0 && saved < total) {
                val line = "${saved + 1}/$total · $message · 시작 $startedMs · 결과 $resultMs · 이미지 $imageMs"
                traces.add(line)
                android.util.Log.w("SkyTiming", line)
            }
            notifyCapture(message)
            closeRun()
        }
        fun close() {
            closed = true
            handler.post {
                handler.removeCallbacks(timeout)
                handler.removeCallbacks(tick)
                session?.close()
                device?.close()
                image?.close()
                photos.values.forEach { it.first.close() }
                photos.clear()
                results.clear()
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
                    reader.setOnImageAvailableListener({ drain() }, handler)
                    camera.createCaptureSession(listOf(surface, reader.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigureFailed(s: CameraCaptureSession) = fail("이 해상도에서 미리보기 불가 · 다른 해상도를 선택하세요")
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (closed) { s.close(); return }
                            session = s
                            try {
                                val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                                request.addTarget(surface)
                                s.setRepeatingRequest(request.build(), null, handler)
                                ui { refresh(); controls(true, false); status.text = "저장 위치 · Pictures/SkyGoTo" }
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
            val inspectStars = !output.jpeg && starTest.isChecked
            val upload = !output.jpeg && autoUpload.isChecked
            val destination = UploadServer.current(applicationContext)
            val useBurst = burstTest.isChecked && !output.jpeg && n >= 2 && ns >= 1_000_000_000L
            val forceFrame = frameTest.isChecked && canSetFrame && !output.jpeg
            if (forceFrame && ns < 1_000_000_000L) {
                notifyCapture("프레임 시간 직접 지정은 RAW 1초 이상에서만 가능합니다.")
                return
            }
            val config = readSettings() ?: return
            config.save(this@RawCameraActivity)
            status.text = "촬영 요청 준비 중…"
            controls(true, true)
            stopping.set(false)
            traces.clear()
            val off = canDisableNr && nrTest.isChecked && ns >= 1_000_000_000L
            val selected = options.values()
            val delay = options.delay()
            handler.post {
                gain = g
                exposure = ns
                total = n
                saved = 0
                starProbe = if (inspectStars) RawStarProbe() else null
                savedIds.clear()
                uploadRaw = upload
                uploadBase = destination
                burst = useBurst
                frameNs = if (forceFrame) ns + 1_000_000L else null
                anyMismatch = false
                disableNr = off
                previousEndNs = null
                trace("$output · ${ns / 1_000_000}ms × $n · ISO $g · NR ${if (off) "OFF 요청" else "기본"}")
                trace("${if (burst) "버스트 · 첫 요청부터 누적" else "순차 · 장별 요청 기준"} · 프레임 요청 ${frameNs?.div(1_000_000) ?: "자동"}")
                settings = selected
                countdown(delay)
            }
        }

        fun countdown(left: Int) {
            if (closed) return
            if (stopping.get()) {
                ui { controls(true, false); status.text = "타이머 취소됨" }
            } else if (left == 0) capture()
            else {
                ui { status.text = "촬영까지 ${left}초"; start.text = "${left}초 후 촬영" }
                handler.postDelayed({ countdown(left - 1) }, 1000)
            }
        }

        fun capture() {
            if (closed) return
            try {
                ui { start.text = "촬영 중"; status.text = "촬영 중 ${saved + 1}/$total · 화면을 유지하세요." }
                val request = checkNotNull(device).createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                request.addTarget(reader.surface)
                settings.applyTo(request, c)
                if (output.jpeg) {
                    request.set(CaptureRequest.JPEG_ORIENTATION, c[CameraCharacteristics.SENSOR_ORIENTATION] ?: 0)
                    request.set(CaptureRequest.JPEG_QUALITY, 98.toByte())
                }
                request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                request.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
                request.set(CaptureRequest.SENSOR_SENSITIVITY, gain)
                if (exposure >= 1_000_000_000L) {
                    if (saved == 0) session?.stopRepeating()
                    if (disableNr) request.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                }
                frameNs?.let { request.set(CaptureRequest.SENSOR_FRAME_DURATION, it) }
                val requests = (saved until (if (burst) total else saved + 1)).map { index ->
                    request.setTag(index)
                    request.build()
                }
                starts.clear()
                inFlight = true
                startedMs = null
                imageMs = null
                resultMs = null
                sent = SystemClock.elapsedRealtime()
                if (exposure >= 1_000_000_000L) {
                    deadline = sent + exposure / 1_000_000
                    handler.post(tick)
                }
                armTimeout()
                val callback = object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, timestamp: Long, frameNumber: Long) {
                        starts[r.tag as Int] = elapsed()
                    }
                    override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                        if (closed || !inFlight) return
                        results[r.tag as Int] = result to elapsed()
                        drain()
                    }
                    override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) =
                        fail("촬영 실패 · ${failure.reason} · 실험 옵션을 해제하고 다시 연결하세요")
                }
                val stream = checkNotNull(session)
                if (burst) stream.captureBurst(requests, callback, handler)
                else stream.capture(requests.single(), callback, handler)
            } catch (e: Exception) { fail("촬영 실패: ${e.message}") }
        }

        fun armTimeout() {
            handler.removeCallbacks(timeout)
            // Allow the observed ~3x cadence, including on subsequent sequential frames.
            handler.postDelayed(timeout, 3 * (exposure / 1_000_000) + 35_000)
        }

        fun drain() {
            while (!closed && inFlight) {
                // A callback may fire while all reader slots are occupied. Retry after
                // each saved pair, without waiting for another image notification.
                try {
                    while (photos.size < reader.maxImages) {
                        val next = reader.acquireNextImage() ?: break
                        if (photos.containsKey(next.timestamp)) {
                            next.close()
                            return fail("중복 이미지 타임스탬프")
                        }
                        photos[next.timestamp] = next to elapsed()
                    }
                } catch (e: Exception) {
                    return fail("사진 수신 실패: ${e.message}")
                }
                val index = saved
                val (result, received) = results[index] ?: return
                val stamp = result[CaptureResult.SENSOR_TIMESTAMP] ?: return fail("센서 시간 누락")
                val (pic, arrived) = photos.remove(stamp) ?: return
                results.remove(index)
                startedMs = starts.remove(index)
                resultMs = received
                imageMs = arrived
                image = pic
                metadata = result
                saveIfReady()
                if (!burst || saved == index) return
            }
        }

        fun saveIfReady() {
            if (closed) return
            val pic = image ?: return
            val result = metadata ?: return
            val saveStart = elapsed()
            handler.removeCallbacks(tick)
            handler.removeCallbacks(timeout)
            image = null
            metadata = null
            ui { status.text = "사진 저장 중 · ${saved + 1}/$total" }
            val name = "Sky_${System.currentTimeMillis()}_${saved + 1}." + if (output.jpeg) "jpg" else "dng"
            try {
                var analysisMs = 0L
                var analysis = ""
                pic.use {
                    check(it.timestamp == result[CaptureResult.SENSOR_TIMESTAMP]) { "센서 시간 불일치" }
                    val data = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, name)
                        put(MediaStore.Images.Media.MIME_TYPE, if (output.jpeg) "image/jpeg" else "image/x-adobe-dng")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/SkyGoTo")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val uri = checkNotNull(contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, data))
                    try {
                        if (output.jpeg) {
                            val buffer = pic.planes[0].buffer
                            checkNotNull(contentResolver.openOutputStream(uri)).use { out ->
                                val bytes = ByteArray(65536)
                                while (buffer.hasRemaining()) {
                                    val len = minOf(bytes.size, buffer.remaining())
                                    buffer.get(bytes, 0, len)
                                    out.write(bytes, 0, len)
                                }
                            }
                        } else DngCreator(c, result).use { creator ->
                            checkNotNull(contentResolver.openOutputStream(uri)).use { out -> creator.writeImage(out, pic) }
                        }
                        data.clear()
                        data.put(MediaStore.Images.Media.IS_PENDING, 0)
                        check(contentResolver.update(uri, data, null, null) == 1)
                        finder.rememberPhoto(uri)
                        if (uploadRaw) savedIds.add(android.content.ContentUris.parseId(uri))
                    } catch (e: Exception) {
                        contentResolver.delete(uri, null, null)
                        throw e
                    }
                    starProbe?.let { probe ->
                        val before = elapsed()
                        val summary = try {
                            val plane = pic.planes[0]
                            val buffer = plane.buffer.duplicate().apply { rewind() }
                            probe.inspect(saved + 1, buffer, pic.width, pic.height, plane.rowStride,
                                plane.pixelStride, exposure / 1e9, gain)
                        } catch (e: Exception) {
                            "별 진단 실패 · ${e.javaClass.simpleName}"
                        }
                        analysisMs = elapsed() - before
                        analysis = "\n$summary · 분석 ${analysisMs}ms"
                    }
                }
                saved++
                val reported = result[CaptureResult.SENSOR_EXPOSURE_TIME]
                val done = elapsed()
                val stamp = result[CaptureResult.SENSOR_TIMESTAMP]
                // Compare sensor timestamps only with each other, never with callback arrival times.
                val lastEnd = previousEndNs
                val gap = if (stamp != null && lastEnd != null) (stamp - lastEnd) / 1_000_000 else null
                previousEndNs = if (stamp != null && reported != null) stamp + reported else null
                trace("$saved/$total · 노출 ${reported?.div(1_000_000) ?: "-"} · NR ${result[CaptureResult.NOISE_REDUCTION_MODE] ?: "-"}" +
                    "\n프레임 보고 ${result[CaptureResult.SENSOR_FRAME_DURATION]?.div(1e6) ?: "-"} · ISO ${result[CaptureResult.SENSOR_SENSITIVITY]}" +
                    "\n요청 후 시작 콜백 ${startedMs ?: "-"} · 결과 $resultMs · 이미지 $imageMs" +
                    "\n저장 ${done - saveStart - analysisMs} · ${if (burst) "누적" else "전체"} $done · 이전 노출 종료 후 간격 ${gap ?: "-"}$analysis")
                val mismatch = exposure >= 1_000_000_000L &&
                    (reported == null || kotlin.math.abs(reported - exposure) > exposure / 100)
                anyMismatch = anyMismatch || mismatch
                if (burst && saved < total) {
                    if (mismatch) {
                        inFlight = false
                        runCatching { session?.abortCaptures() }
                        return fail("노출 불일치 · $saved/$total 저장 후 중지 · 설정에서 다시 연결하세요")
                    }
                    armTimeout()
                    handler.post(tick)
                    return
                }
                inFlight = false
                if (!burst && !mismatch && saved < total && !stopping.get()) capture()
                else {
                    val uploadNote = when {
                        !uploadRaw -> ""
                        saved != total || anyMismatch -> "\n미완료 촬영 · 업로드 생략"
                        else -> runCatching {
                            DngUploadWorker.enqueue(applicationContext, savedIds.toLongArray(), destination = uploadBase)
                            "\nRAW 업로드 요청 · 설정에서 상태 확인"
                        }.getOrDefault("\n업로드 등록 실패 · 원본 저장됨")
                    }
                    ui {
                        if (exposure >= 1_000_000_000L) refresh()
                        controls(true, false)
                        val detail = if (reported == null) "미확인" else "${reported / 1e9}초"
                        notifyCapture("요청 ${exposure / 1e9}초 · 보고 $detail · ISO ${result[CaptureResult.SENSOR_SENSITIVITY]}\n" +
                            (if (anyMismatch) "노출 확인 필요 · " else "") + "$saved/$total 저장 완료 · Pictures/SkyGoTo/$name$uploadNote")
                    }
                }
            } catch (e: Exception) {
                inFlight = false
                fail("사진 저장 실패 · $saved/$total 저장 완료: ${e.message}")
            }
        }
    }
}
