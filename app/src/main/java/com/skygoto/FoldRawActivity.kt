package com.skygoto

import android.app.Activity
import com.skygoto.core.data.DngUploadWorker
import android.content.ContentValues
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.view.Surface
import android.view.WindowManager
import android.widget.*
import com.google.gson.GsonBuilder
import java.nio.ByteBuffer
import java.util.concurrent.Executor

/** Firmware-specific sequential capture. Never send packed RAW10 through the DNG uploader. */
class FoldRawActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var shutter: Button
    private lateinit var uploadOption: CheckBox
    private val inputs = mutableListOf<android.view.View>()
    private var active: Shot? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 130, 44, 100)
        }
        setContentView(ScrollView(this).apply { addView(box) })
        fun label(value: String) = TextView(this).apply {
            text = value
            textSize = 17f
            setPadding(0, 24, 0, 24)
            box.addView(this)
        }
        label("폴드6 · 50M RAW10 + JPEG\n8160 × 6120 · 자동 WB · 순차 촬영")
        label("노출 시간 (초) · 10초 초과는 실험용")
        val numeric = android.text.InputType.TYPE_CLASS_NUMBER
        fun field(initial: String, type: Int) = EditText(this).apply {
            inputType = type
            setText(initial)
            setSelectAllOnFocus(true)
            inputs.add(this)
            box.addView(this)
        }
        val seconds = field("0.033333333", numeric or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val choices = listOf("1/30초" to "0.033333333", "1초" to "1", "5초" to "5", "10초" to "10",
            "30초" to "30", "60초" to "60", "120초" to "120", "210초" to "210")
        for (row in choices.chunked(4)) {
            val presets = LinearLayout(this)
            for ((name, value) in row) {
                val choice = Button(this).apply {
                    text = name
                    setPadding(0, 0, 0, 0)
                    setOnClickListener { seconds.setText(value); seconds.error = null }
                }
                inputs.add(choice)
                presets.addView(choice, LinearLayout.LayoutParams(0, -2, 1f))
            }
            box.addView(presets)
        }
        val range = runCatching {
            getSystemService(CameraManager::class.java)!!.getCameraCharacteristics("0")[
                CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE]
        }.getOrNull()
        val minIso = range?.lower ?: 50
        val maxIso = range?.upper ?: 50
        label("ISO · $minIso ~ $maxIso")
        val gain = field("50", numeric)
        label("미리보기 없이 촬영합니다. 장노출은 어두운 곳에서 폰을 고정하세요.\nDownload/SkyGoTo/50M")
        val dng = CheckBox(this).apply {
            text = "DNG 추가 저장 (실험용 · 약 100MB 추가)"
            isChecked = true
            inputs.add(this)
            box.addView(this)
        }
        label("촬영 장수 · 1~20장 · DNG 포함 시 장당 약 180MB")
        val count = field("1", numeric)
        val upload = CheckBox(this).apply {
            text = "전체 촬영 완료 후 DNG만 서버 전송\n${com.skygoto.core.data.UploadServer.current(context)}"
            isChecked = DngUploadWorker.prefs(context).getBoolean("enabled", false)
            inputs.add(this)
            box.addView(this)
        }
        uploadOption = upload
        dng.setOnCheckedChangeListener { _, checked ->
            if (!checked) upload.isChecked = false
            upload.isEnabled = checked
        }
        shutter = Button(this).apply {
            text = "50M 촬영 시작"
            setOnClickListener {
                active?.let { it.cancel(); return@setOnClickListener }
                if (Build.MODEL != "SM-F956N") return@setOnClickListener
                val ns = FoldExposure.parse(seconds.text.toString())
                if (ns == null) {
                    seconds.error = "0.0001~210초를 입력하세요 (소수점 이하 최대 9자리)."
                    seconds.requestFocus()
                    return@setOnClickListener
                }
                val iso = gain.text.toString().toIntOrNull()
                if (iso == null || iso !in minIso..maxIso) {
                    gain.error = "ISO $minIso~$maxIso 사이 정수를 입력하세요."
                    gain.requestFocus()
                    return@setOnClickListener
                }
                val total = count.text.toString().toIntOrNull()
                if (total == null || total !in 1..20) {
                    count.error = "1~20장을 입력하세요."
                    return@setOnClickListener
                }
                val needed = total * (if (dng.isChecked) 190L else 90L) + 250L
                if (Environment.getExternalStorageDirectory().usableSpace < needed * 1_000_000L) {
                    status.text = "저장 공간 부족 · 약 ${needed}MB 필요"
                    return@setOnClickListener
                }
                inputs.forEach { it.isEnabled = false }
                text = "촬영 중단"
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val shot = Shot(ns, iso, dng.isChecked, total, upload.isChecked)
                active = shot
                shot.start()
            }
            box.addView(this)
        }
        status = label("촬영 대기").apply { setTextIsSelectable(true) }
        box.addView(Button(this).apply {
            text = "일반 카메라로 돌아가기"
            setOnClickListener { finish() }
        })
    }

    override fun onPause() {
        active?.cancel()
        super.onPause()
    }

    private inner class Shot(val exposure: Long, val requestedIso: Int, val saveDng: Boolean, val total: Int, val upload: Boolean) {
        val files = mutableListOf<Long>()
        val destination = com.skygoto.core.data.UploadServer.current(applicationContext)
        var saved = 0
        @Volatile var cancelled = false
        lateinit var nextShot: () -> Unit
        val thread = HandlerThread("FoldRaw10").apply { start() }
        val h = Handler(thread.looper)
        val readers = mutableListOf<ImageReader>()
        var camera: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var raw: Image? = null
        var jpeg: Image? = null
        var result: TotalCaptureResult? = null
        var done = false
        var phase = "카메라 연결"
        var previews = 0
        val manager = getSystemService(CameraManager::class.java)!!
        var submitted = 0L
        var elapsed = 0L
        val timeout = Runnable {
            end("$phase 시간 초과 · 준비 $previews · RAW ${raw != null} · JPEG ${jpeg != null} · 결과 ${result != null}")
        }
        val tick = object : Runnable {
            override fun run() {
                if (done) return
                val ms = SystemClock.elapsedRealtime() - submitted
                val left = (exposure / 1_000_000 - ms + 999) / 1000
                stage(if (left > 0) "예상 잔여 ${left}초 · ISO $requestedIso"
                    else "촬영 결과 대기 · 요청 후 ${ms / 1000}초")
                h.postDelayed(this, 1000)
            }
        }
        val w = 8160
        val height = 6120
        fun stage(value: String) {
            phase = value
            runOnUiThread { if (active === this) status.text = "${saved + 1}/$total · $value" }
        }
        fun guard(action: () -> Unit) {
            if (done) return
            try { action() } catch (e: Exception) {
                val cause = e.cause ?: e
                end("$phase 실패 · ${cause.javaClass.simpleName} ${cause.message.orEmpty()}")
            } catch (e: LinkageError) { end("삼성 출력 API 사용 불가 · ${e.message}") }
        }
        fun cancel() { cancelled = true; h.post { end("촬영 중단") } }
        fun end(message: String) {
            if (done) return
            done = true
            h.removeCallbacks(tick)
            h.removeCallbacks(timeout)
            runCatching { session?.close() }
            runCatching { camera?.close() }
            raw?.close()
            jpeg?.close()
            readers.forEach { it.close() }
            thread.quitSafely()
            runOnUiThread {
                if (active === this) {
                    active = null
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    inputs.forEach { it.isEnabled = true }
                    shutter.isEnabled = true
                    shutter.text = "50M 촬영 시작"
                    uploadOption.isEnabled = saveDng
                    status.text = "원본 $saved/$total · DNG ${files.size}장\n$message"
                }
            }
        }

        @android.annotation.SuppressLint("MissingPermission")
        fun start() {
            h.postDelayed(timeout, 45000)
            h.post { guard {
                stage("카메라 #0 연결")
                manager.openCamera("0", object : CameraDevice.StateCallback() {
                    override fun onDisconnected(d: CameraDevice) { d.close(); end("카메라 연결 끊김") }
                    override fun onError(d: CameraDevice, error: Int) { d.close(); end("$phase · 카메라 오류 $error") }
                    override fun onOpened(d: CameraDevice) {
                        if (done) { d.close(); return }
                        camera = d
                        guard { configure(d) }
                    }
                }, h)
            } }
        }

        fun samsung(surface: Surface, option: Int): OutputConfiguration {
            val int = Integer.TYPE
            val factory = OutputConfiguration::class.java.getMethod(
                "semCreateOutputConfiguration", int, Surface::class.java, int, int)
            return factory.invoke(null, -1, surface, 0, option) as OutputConfiguration
        }

        fun request(d: CameraDevice, template: Int) = d.createCaptureRequest(template).apply {
            val prefix = "samsung.android.control."
            fun key(name: String) = CaptureRequest.Key(prefix + name, IntArray::class.java)
            set(key("shootingMode"), intArrayOf(40))
            set(key("ssmShotMode"), intArrayOf(2))
            set(key("capturePhysicalId"), intArrayOf(56))
            set(CaptureRequest.Key(prefix + "samsungCamera", ByteArray::class.java), byteArrayOf(1))
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            // Keep the proven 8-frame session warm-up independent of the still exposure.
            val still = template == CameraDevice.TEMPLATE_STILL_CAPTURE
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, if (still) exposure else 33_333_333L)
            set(CaptureRequest.SENSOR_SENSITIVITY, if (still) requestedIso else 50)
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        }

        fun configure(d: CameraDevice) {
            stage("삼성 50M 출력 구성")
            fun reader(format: Int, preview: Boolean = false): ImageReader {
                val output = ImageReader.newInstance(if (preview) 1920 else w, if (preview) 1440 else height,
                    format, if (preview) 2 else 1)
                readers.add(output)
                output.setOnImageAvailableListener({ src -> guard {
                    if (preview) src.acquireLatestImage()?.close()
                    else {
                        val img = src.acquireNextImage() ?: return@guard
                        if (format == ImageFormat.RAW10) raw = img else jpeg = img
                        saveIfReady()
                    }
                } }, h)
                return output
            }
            val sensor = reader(ImageFormat.RAW10)
            val photo = reader(ImageFormat.JPEG)
            val view = reader(ImageFormat.YUV_420_888, true)
            val outputs = listOf(samsung(sensor.surface, 2), samsung(photo.surface, 2), samsung(view.surface, 1))
            stage("삼성 촬영 세션 생성")
            val preview = request(d, CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(view.surface) }.build()
            val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs,
                Executor { h.post(it) }, object : CameraCaptureSession.StateCallback() {
                    override fun onConfigureFailed(s: CameraCaptureSession) { s.close(); end("삼성 50M 출력 구성 거부") }
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (done) { s.close(); return }
                        session = s
                        guard {
                            stage("미리보기 8프레임 준비")
                            s.setRepeatingRequest(preview, object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) {
                                    if (done || ++previews != 8) return
                                    guard {
                                        stage("RAW10 · JPEG · 센서 결과 수신")
                                        val shot = request(d, CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                            addTarget(sensor.surface)
                                            addTarget(photo.surface)
                                        }.build()
                                        nextShot = {
                                            if (cancelled) end("촬영 중단")
                                            else submit(cs, shot)
                                        }
                                        nextShot()
                                    }
                                }
                            }, h)
                        }
                    }
                })
            config.sessionParameters = preview
            d.createCaptureSession(config)
        }

        fun submit(cs: CameraCaptureSession, shot: CaptureRequest) {
            submitted = SystemClock.elapsedRealtime()
            h.removeCallbacks(timeout)
            h.postDelayed(timeout, 45_000L + exposure / 1_000_000)
            h.post(tick)
            cs.capture(shot, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(c: CameraCaptureSession, req: CaptureRequest, t: TotalCaptureResult) =
                    guard { result = t; saveIfReady() }
                override fun onCaptureFailed(c: CameraCaptureSession, req: CaptureRequest, f: CaptureFailure) =
                    end("50M 촬영 실패 · ${f.reason}")
            }, h)
        }

        fun saveIfReady() {
            val a = raw ?: return
            val b = jpeg ?: return
            val t = result ?: return
            h.removeCallbacks(tick)
            elapsed = SystemClock.elapsedRealtime() - submitted
            stage("50M 데이터 검사")
            check(a.timestamp == b.timestamp && a.timestamp == t[CaptureResult.SENSOR_TIMESTAMP]) {
                "시간 불일치 · RAW ${a.timestamp} JPEG ${b.timestamp} 센서 ${t[CaptureResult.SENSOR_TIMESTAMP]}"
            }
            check(a.format == ImageFormat.RAW10 && a.width == w && a.height == height)
            check(b.format == ImageFormat.JPEG && b.width == w && b.height == height)
            val plane = a.planes.single()
            val data = plane.buffer.duplicate()
            val stride = plane.rowStride
            val bytes = data.remaining()
            val stats = Raw10Check.validate(data, w, height, stride)
            val jpg = b.planes.single().buffer.duplicate()
            val id = "Sky50_${System.currentTimeMillis()}"
            val c = manager.getCameraCharacteristics("0")
            val transform = t[CaptureResult.COLOR_CORRECTION_TRANSFORM]
            val gains = t[CaptureResult.COLOR_CORRECTION_GAINS]
            val actual = t[CaptureResult.SENSOR_EXPOSURE_TIME]
            val iso = t[CaptureResult.SENSOR_SENSITIVITY]
            val matched = FoldExposure.matches(exposure, actual)
            val meta = linkedMapOf<String, Any?>(
                "id" to id, "device" to Build.MODEL, "firmware" to Build.DISPLAY,
                "cameraId" to "0", "width" to w, "height" to height, "format" to a.format,
                "rowStride" to stride, "pixelStride" to plane.pixelStride, "bytes" to bytes,
                "packedRowBytes" to w * 5 / 4, "sampleRange" to stats, "packingMax" to 1023,
                "timestampNs" to a.timestamp, "jpegTimestampNs" to b.timestamp,
                "sensorTimestampNs" to t[CaptureResult.SENSOR_TIMESTAMP],
                "exposureNs" to actual, "iso" to iso, "requestedExposureNs" to exposure, "requestedIso" to requestedIso,
                "captureElapsedMs" to elapsed, "exposureWithinOnePercent" to matched,
                "frameDurationNs" to t[CaptureResult.SENSOR_FRAME_DURATION],
                "cfa" to c[CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT],
                "rawBinningFactorUsed" to t[CaptureResult.SENSOR_RAW_BINNING_FACTOR_USED],
                "dynamicBlackLevel" to t[CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL],
                "dynamicWhiteLevel" to t[CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL],
                "neutralColorPoint" to t[CaptureResult.SENSOR_NEUTRAL_COLOR_POINT]?.map { it.toString() },
                "gains" to gains?.let { listOf(it.red, it.greenEven, it.greenOdd, it.blue) },
                "colorTransform" to transform?.let { m -> List(3) { y -> List(3) { x -> m.getElement(x,y).toString() } } }
            )
            val json = GsonBuilder().serializeNulls().setPrettyPrinting().create().toJson(meta)
            stage("원본 · JPEG · JSON 저장")
            val cr = contentResolver
            val pending = mutableListOf<Uri>()
            fun store(ext: String, mime: String, size: Int, writer: (java.io.OutputStream) -> Unit): Uri {
                val values = ContentValues().apply {
                    put("_display_name", "$id.$ext")
                    put("relative_path", "Download/SkyGoTo/50M")
                    put("mime_type", mime)
                    put("is_pending", 1)
                }
                val uri = checkNotNull(cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
                pending.add(uri)
                checkNotNull(cr.openOutputStream(uri)).use(writer)
                check(cr.openFileDescriptor(uri, "r")?.use { it.statSize } == size.toLong()) { "$ext 길이 오류" }
                return uri
            }
            fun write(ext: String, mime: String, source: ByteBuffer) =
                store(ext, mime, source.remaining()) { stream ->
                    val buf = ByteArray(65536)
                    while (source.hasRemaining()) {
                        val len = minOf(source.remaining(), buf.size)
                        source.get(buf, 0, len)
                        stream.write(buf, 0, len)
                    }
                }
            try {
                write("raw10", "application/octet-stream", data.duplicate())
                val uri = write("jpg", "image/jpeg", jpg)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                checkNotNull(cr.openInputStream(uri)).use { BitmapFactory.decodeStream(it, null, bounds) }
                check(bounds.outWidth == w && bounds.outHeight == height) { "JPEG ${bounds.outWidth}×${bounds.outHeight}" }
                write("json", "application/json", ByteBuffer.wrap(json.toByteArray()))
                for (file in pending) check(cr.update(file, ContentValues().apply { put("is_pending", 0) }, null, null) == 1)
            } catch (e: Exception) {
                pending.forEach { runCatching { cr.delete(it, null, null) } }
                throw e
            }
            // A failed optional export must never roll back the three original files.
            saved++
            pending.clear()
            val export = if (!saveDng) "" else try {
                stage("원본 저장 완료 · DNG 변환 중")
                val uri = store("dng", "image/x-adobe-dng", FoldDng.SIZE) { out ->
                    FoldDng.write(out, data, stride, iso, actual,
                        t[CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL],
                        t[CaptureResult.SENSOR_NEUTRAL_COLOR_POINT]?.map { it.toDouble() }?.toDoubleArray())
                }
                check(cr.update(uri, ContentValues().apply { put("is_pending", 0) }, null, null) == 1)
                files.add(android.content.ContentUris.parseId(uri))
                "\nDNG 추가 저장 완료 · GBRG"
            } catch (e: Exception) {
                pending.forEach { runCatching { cr.delete(it, null, null) } }
                "\nDNG 저장 실패 · 원본 유지 · ${e.message}"
            }
            a.close()
            b.close()
            raw = null
            jpeg = null
            result = null
            if (saveDng && files.size != saved) return end("$id$export · 연속촬영 중단")
            if (cancelled) return end("촬영 중단")
            if (saved < total) {
                h.post { guard { nextShot() } }
                return
            }
            val transfer = if (!upload) "" else runCatching {
                check(files.size == total)
                DngUploadWorker.enqueue(applicationContext, files.toLongArray(), downloads = true, destination = destination)
                "\nDNG 전송 요청 · 일반 카메라 설정에서 최근 RAW 업로드 상태 확인"
            }.getOrElse { "\n업로드 등록 실패 · ${it.message}" }
            end("저장 완료 · $id$export$transfer\n8160×6120 · $bytes bytes · stride $stride\n마지막 행 포함 검사 통과 · ${stats.first()}~${stats.last()}\n요청 ${exposure / 1e9}초 · ISO $requestedIso\n보고 ${actual?.div(1e9) ?: "미확인"}초 · ISO ${iso ?: "미확인"}\n수신 ${elapsed}ms · ${if (matched) "노출 오차 1% 이내" else "노출 불일치 또는 미확인"}")
        }
    }
}

internal object Raw10Check {
    fun validate(buffer: ByteBuffer, width: Int, height: Int, stride: Int): List<Int> {
        require(width > 0 && width % 4 == 0 && height > 0)
        val packed = width / 4 * 5
        require(stride >= packed && buffer.remaining().toLong() == stride.toLong() * height) {
            "RAW10 길이 불일치 · ${buffer.remaining()} bytes, stride $stride"
        }
        val row = ByteArray(packed)
        val src = buffer.duplicate()
        var low = 1023
        var high = 0
        for (y in 0 until height) {
            src.position(buffer.position() + y * stride)
            src.get(row)
            var seen = false
            for (i in row.indices step 5) {
                val bits = row[i + 4].toInt()
                for (k in 0..3) {
                    val v = ((row[i+k].toInt() and 255) shl 2) or ((bits ushr (2*k)) and 3)
                    if (v != 0) seen = true
                    low = minOf(low, v)
                    high = maxOf(high, v)
                }
            }
            check(seen) { "RAW10 ${y+1}행 전체 0 · 불완전한 프레임" }
        }
        return listOf(low, high)
    }
}

internal object FoldExposure {
    fun parse(text: String): Long? {
        val value = text.trim().replace(',', '.')
        if (!Regex("""[0-9]{0,3}(?:[.][0-9]{1,9})?""").matches(value)) return null
        return value.toBigDecimalOrNull()?.movePointRight(9)?.toLong()
            ?.takeIf { it in 100_000L..210_000_000_000L }
    }

    fun matches(request: Long, actual: Long?) =
        actual != null && actual in (request - request / 100)..(request + request / 100)
}
