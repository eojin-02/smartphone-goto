package com.skygoto

import android.app.Activity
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

/** Firmware-specific single shot. Never send packed RAW10 through the DNG uploader. */
class FoldRawActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var shutter: Button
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
        label("폴드6 · RAW10 50M + JPEG\n8160 × 6120   /   1/30초   /   ISO 50   /   자동 WB")
        label("실험 모드 · 화면에 미리보기가 표시되지 않습니다. 밝은 색상 피사체를 향해 고정하세요.\n원본과 JPEG, JSON을 Download/SkyGoTo/50M에 저장합니다. 자동 업로드는 적용되지 않습니다.")
        shutter = Button(this).apply {
            text = "50M 한 장 촬영"
            setOnClickListener {
                if (active != null) return@setOnClickListener
                if (Build.MODEL != "SM-F956N") return@setOnClickListener
                isEnabled = false
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val shot = Shot()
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

    private inner class Shot {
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
        val exposure = 33_333_333L
        val w = 8160
        val height = 6120
        fun stage(value: String) {
            phase = value
            runOnUiThread { if (active === this) status.text = value }
        }
        fun guard(action: () -> Unit) {
            if (done) return
            try { action() } catch (e: Exception) {
                val cause = e.cause ?: e
                end("$phase 실패 · ${cause.javaClass.simpleName} ${cause.message.orEmpty()}")
            } catch (e: LinkageError) { end("삼성 출력 API 사용 불가 · ${e.message}") }
        }
        fun cancel() { h.post { end("화면 전환으로 촬영 중단") } }
        fun end(message: String) {
            if (done) return
            done = true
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
                    shutter.isEnabled = true
                    status.text = message
                }
            }
        }

        @android.annotation.SuppressLint("MissingPermission")
        fun start() {
            h.postDelayed({ end("$phase 시간 초과 · 미리보기 $previews · RAW ${raw != null} · JPEG ${jpeg != null} · 결과 ${result != null}") }, 45000)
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
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
            set(CaptureRequest.SENSOR_SENSITIVITY, 50)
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
                                        cs.capture(shot, object : CameraCaptureSession.CaptureCallback() {
                                            override fun onCaptureCompleted(c: CameraCaptureSession, req: CaptureRequest, t: TotalCaptureResult) =
                                                guard { result = t; saveIfReady() }
                                            override fun onCaptureFailed(c: CameraCaptureSession, req: CaptureRequest, f: CaptureFailure) =
                                                end("50M 촬영 실패 · ${f.reason}")
                                        }, h)
                                    }
                                }
                            }, h)
                        }
                    }
                })
            config.sessionParameters = preview
            d.createCaptureSession(config)
        }

        fun saveIfReady() {
            val a = raw ?: return
            val b = jpeg ?: return
            val t = result ?: return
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
            val meta = linkedMapOf<String, Any?>(
                "id" to id, "device" to Build.MODEL, "firmware" to Build.DISPLAY,
                "cameraId" to "0", "width" to w, "height" to height, "format" to a.format,
                "rowStride" to stride, "pixelStride" to plane.pixelStride, "bytes" to bytes,
                "packedRowBytes" to w * 5 / 4, "sampleRange" to stats, "packingMax" to 1023,
                "timestampNs" to a.timestamp, "jpegTimestampNs" to b.timestamp,
                "sensorTimestampNs" to t[CaptureResult.SENSOR_TIMESTAMP],
                "exposureNs" to actual, "iso" to iso, "requestedExposureNs" to exposure, "requestedIso" to 50,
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
            fun write(ext: String, mime: String, source: ByteBuffer): Uri {
                val values = ContentValues().apply {
                    put("_display_name", "$id.$ext")
                    put("relative_path", "Download/SkyGoTo/50M")
                    put("mime_type", mime)
                    put("is_pending", 1)
                }
                val uri = checkNotNull(cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
                pending.add(uri)
                val size = source.remaining()
                checkNotNull(cr.openOutputStream(uri)).use { stream ->
                    val buf = ByteArray(65536)
                    while (source.hasRemaining()) {
                        val len = minOf(source.remaining(), buf.size)
                        source.get(buf, 0, len)
                        stream.write(buf, 0, len)
                    }
                }
                check(cr.openFileDescriptor(uri, "r")?.use { it.statSize } == size.toLong()) { "$ext 길이 오류" }
                return uri
            }
            try {
                write("raw10", "application/octet-stream", data)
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
            end("저장 완료 · $id\n8160×6120 · $bytes bytes · stride $stride\n마지막 행 포함 검사 통과 · ${stats.first()}~${stats.last()}\n센서 보고 ${actual} ns · ISO $iso")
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
