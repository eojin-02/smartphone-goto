package com.skygoto

import android.app.Activity
import android.content.ContentValues
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.hardware.camera2.params.*
import android.media.Image
import android.media.ImageReader
import android.os.*
import android.provider.MediaStore
import android.widget.*
import android.view.WindowManager
import java.util.concurrent.Executor

class ExposureLab : Activity() {
    private val manager by lazy { getSystemService(CameraManager::class.java)!! }
    private val worker = HandlerThread("SkyProbe").apply { start() }
    private val h = Handler(worker.looper)
    private lateinit var log: TextView
    private lateinit var progress: TextView
    private val buttons = mutableListOf<Button>()
    @Volatile private var current: Shot? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(36,100,36,100) }
        setContentView(ScrollView(this).apply { addView(box) })
        fun label(value:String) = TextView(this).apply { text=value; textSize=16f; box.addView(this) }
        label("SkyGoTo 실험실 · 후면 #0 · ISO 50 · 무한대 요청\n미리보기 없이 한 장 저장 · 촬영 중 화면 유지")
        fun test(name:String, sec:Int, high:Boolean=false, jpeg:Boolean=false, physical:Boolean=false) {
            buttons += Button(this).apply {
                text=name
                setOnClickListener {
                    if(current!=null) return@setOnClickListener
                    val shot=Shot(sec,high,jpeg,physical)
                    current=shot
                    buttons.forEach { it.isEnabled=false }
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    log.text="$name\n"+log.text
                    h.post { shot.guard { shot.open() } }
                }
                box.addView(this)
            }
        }
        for(t in listOf(10,30,60,120,210)) test("RAW ${t}초",t)
        for(p in listOf(false,true)) for(j in listOf(true,false))
            test("50M "+(if(j) "JPEG" else "RAW")+(if(p) " · #0 → #5" else " · #0"),0,true,j,p)
        progress=label("50M 시험은 0.1초 · 저장 위치 Pictures/SkyGoTo/Lab")
        log=label("${Build.MODEL} · Android ${Build.VERSION.RELEASE}\n").apply { setTextIsSelectable(true) }
        if(checkSelfPermission(android.Manifest.permission.CAMERA)!=0)
            requestPermissions(arrayOf(android.Manifest.permission.CAMERA),1)
    }
    override fun onPause() {
        super.onPause()
        current?.let { s -> h.post { s.end("화면 이탈") } }
    }
    override fun onDestroy() { worker.quitSafely(); super.onDestroy() }

    private inner class Shot(val sec:Int,val high:Boolean,val jpeg:Boolean,val physical:Boolean) {
        val ns=if(high) 100_000_000L else sec*1_000_000_000L
        val w=if(high) 8160 else 4080
        val height=if(high) 6120 else 3060
        var reader:ImageReader?=null
        var camera:CameraDevice?=null
        var image:Image?=null
        var result:TotalCaptureResult?=null
        val timeout=Runnable { end("시간 초과 · 지원 여부 미확정") }
        var start=0L
        val tick=object:Runnable {
            override fun run() {
                if(current!==this@Shot) return
                val left=sec-(SystemClock.elapsedRealtime()-start)/1000
                runOnUiThread { progress.text=if(left>0) "예상 잔여 ${left}초" else "결과 대기 중" }
                h.postDelayed(this,1000)
            }
        }
        fun guard(block:()->Unit) {
            if(current!==this) return
            try { block() } catch(e:Exception) { end("${e.javaClass.simpleName} · ${e.message}") }
        }
        fun end(msg:String) {
            if(current!==this) return
            h.removeCallbacks(timeout); h.removeCallbacks(tick)
            runCatching { image?.close() }; runCatching { reader?.close() }; runCatching { camera?.close() }
            current=null
            runOnUiThread {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                buttons.forEach { it.isEnabled=true }
                progress.text="종료"
                log.text=msg+"\n"+log.text
            }
        }
        @android.annotation.SuppressLint("MissingPermission")
        fun open() {
            h.postDelayed(timeout,30000)
            val c=manager.getCameraCharacteristics("0")
            if(physical) check("5" in c.physicalCameraIds) { "#5 연결 없음" }
            val tags=c.availableCaptureRequestKeys.map { it.name }.filter { !it.startsWith("android.") }
            android.util.Log.i("SkyProbe","vendor keys: "+tags.joinToString())
            val out=ImageReader.newInstance(w,height,if(jpeg) ImageFormat.JPEG else ImageFormat.RAW_SENSOR,1)
            reader=out
            out.setOnImageAvailableListener({ r -> guard { image=r.acquireNextImage(); save() } },h)
            manager.openCamera("0",object:CameraDevice.StateCallback(){
                override fun onDisconnected(d:CameraDevice){ d.close(); end("연결 종료") }
                override fun onError(d:CameraDevice,error:Int){ d.close(); end("카메라 오류 $error") }
                override fun onOpened(d:CameraDevice) {
                    if(current!==this@Shot){ d.close(); return }
                    camera=d
                    guard {
                        val output=OutputConfiguration(out.surface)
                        if(physical) output.setPhysicalCameraId("5")
                        d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                            listOf(output),Executor { h.post(it) },object:CameraCaptureSession.StateCallback(){
                            override fun onConfigureFailed(s:CameraCaptureSession){ end("요청한 출력 구성 거부") }
                            override fun onConfigured(s:CameraCaptureSession)=guard {
                                val req=d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                    addTarget(out.surface)
                                    set(CaptureRequest.CONTROL_AE_MODE,0)
                                    set(CaptureRequest.SENSOR_EXPOSURE_TIME,ns)
                                    set(CaptureRequest.SENSOR_SENSITIVITY,50)
                                    set(CaptureRequest.CONTROL_AF_MODE,0)
                                    set(CaptureRequest.LENS_FOCUS_DISTANCE,0f)
                                    set(CaptureRequest.CONTROL_AWB_MODE,1)
                                }.build()
                                start=SystemClock.elapsedRealtime()
                                h.removeCallbacks(timeout); h.postDelayed(timeout,sec*1000L+35000)
                                h.post(tick)
                                s.capture(req,object:CameraCaptureSession.CaptureCallback(){
                                    override fun onCaptureFailed(s:CameraCaptureSession,r:CaptureRequest,f:CaptureFailure){ end("촬영 실패 ${f.reason}") }
                                    override fun onCaptureCompleted(s:CameraCaptureSession,r:CaptureRequest,t:TotalCaptureResult)=guard {
                                        result=t; save()
                                    }
                                },h)
                            }
                        }))
                    }
                }
            },h)
        }
        fun save() {
            val i=image?:return
            val t=result?:return
            val r=if(physical) checkNotNull(t.physicalCameraResults["5"]) { "#5 결과 없음" } else t
            check(i.timestamp==r[CaptureResult.SENSOR_TIMESTAMP]) { "타임스탬프 불일치" }
            val actual=r[CaptureResult.SENSOR_EXPOSURE_TIME]
            val iso=r[CaptureResult.SENSOR_SENSITIVITY]
            val elapsed=SystemClock.elapsedRealtime()-start
            val bytes=if(jpeg) i.planes[0].buffer.let { b -> ByteArray(b.remaining()).also { b.get(it) } } else null
            if(bytes!=null){
                val o=BitmapFactory.Options().apply { inJustDecodeBounds=true }
                BitmapFactory.decodeByteArray(bytes,0,bytes.size,o)
                check(o.outWidth==w && o.outHeight==height) { "JPEG ${o.outWidth}×${o.outHeight} · 50M 미달" }
            } else check(i.width==w && i.height==height) { "RAW ${i.width}×${i.height} · 크기 불일치" }
            val name="Lab_${System.currentTimeMillis()}."+(if(jpeg)"jpg" else "dng")
            val values=ContentValues().apply {
                put("_display_name",name); put("relative_path","Pictures/SkyGoTo/Lab")
                put("mime_type",if(jpeg)"image/jpeg" else "image/x-adobe-dng"); put("is_pending",1)
            }
            val cr=contentResolver
            val uri=checkNotNull(cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values))
            try {
                checkNotNull(cr.openOutputStream(uri)).use { stream ->
                    if(bytes!=null) stream.write(bytes)
                    else DngCreator(manager.getCameraCharacteristics(if(physical)"5" else "0"),r).use { it.writeImage(stream,i) }
                }
                values.clear(); values.put("is_pending",0); check(cr.update(uri,values,null,null)==1)
            } catch(e:Exception){ runCatching { cr.delete(uri,null,null) }; throw e }
            end("$name · ${w}×$height\n요청 ${ns/1e9}초 · 보고 ${actual?.div(1e9)}초 · ISO $iso · 경과 ${elapsed}ms")
        }
    }
}
