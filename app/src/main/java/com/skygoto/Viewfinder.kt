package com.skygoto

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.*
import android.widget.*
import kotlin.math.*

internal class Viewfinder(
    private val ctx: Activity, private val preview: SurfaceView, private val panel: LinearLayout,
    private val options: CameraOptions, private val fields: List<EditText>,
    private val status: TextView, private val start: Button, private val stop: Button
) {
    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).roundToInt()
    val root = FrameLayout(ctx)
    private val overlay = FrameLayout(ctx)
    private val sheet = ScrollView(ctx)
    private val gold = 0xffffce68.toInt()
    private var ratio = 9f / 16
    private var busy = false
    private var ready = false
    private var grid = false
    private val marks = object : View(ctx) {
        val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(1).toFloat() }
        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (grid) {
                pen.color = 0x66ffffff
                for (i in 1..2) {
                    c.drawLine(w*i/3,0f,w*i/3,h,pen)
                    c.drawLine(0f,h*i/3,w,h*i/3,pen)
                }
            }
            pen.color = 0xbbffffff.toInt()
            val d = dp(8).toFloat()
            c.drawLine(w/2-d,h/2,w/2+d,h/2,pen)
            c.drawLine(w/2,h/2-d,w/2,h/2+d,pen)
        }
    }
    private fun shade(top: Boolean) = GradientDrawable(
        if (top) GradientDrawable.Orientation.TOP_BOTTOM else GradientDrawable.Orientation.BOTTOM_TOP,
        intArrayOf(0xf5080b11.toInt(),0xbf080b11.toInt(),0x00000000))
    private fun row() = LinearLayout(ctx).apply { gravity = Gravity.CENTER }
    private fun LinearLayout.chip(label: String, action: () -> Unit): TextView {
        val v = TextView(ctx).apply {
            gravity = Gravity.CENTER
            text = label
            textSize = 13f
            setTextColor(Color.WHITE)
            setShadowLayer(5f,0f,1f,Color.BLACK)
            setOnClickListener { action() }
            isFocusable = true
        }
        addView(v, LinearLayout.LayoutParams(0,dp(54),1f))
        return v
    }
    private val top = row()
    private val bottom = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
    private val tools = row()
    private val footer = row()
    private val shutter = FrameLayout(ctx)
    private val center = View(ctx)
    private val settings = mutableListOf<TextView>()
    private val format = top.run {
        chip("‹  뒤로") { ctx.onBackPressed() }
        chip("해상도") { choose(0, "형식 · 해상도") }
    }
    private val timer = top.chip("타이머") { choose(3,"첫 촬영 타이머") }
    private val frames = top.chip("장수") { number(2,"촬영 장수") }
    private val gain = tools.chip("ISO") { number(0,"ISO") }
    private val exposure = tools.chip("노출") { number(1,"노출 시간 (초)") }
    private val white = tools.chip("WB") { choose(2,"화이트밸런스") }
    private val focus = tools.chip("초점") { choose(4,"초점") }
    private val zoom = TextView(ctx)
    private val prefs = ctx.getSharedPreferences("viewfinder",0)
    var limits = listOf(50.0 to 6400.0,0.0001 to 30.0,1.0 to 100.0)

    init {
        root.setBackgroundColor(Color.BLACK)
        root.addView(preview, FrameLayout.LayoutParams(-1,-1,Gravity.CENTER))
        root.addView(marks, -1,-1)
        root.addView(overlay,-1,-1)
        root.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> resize(ratio) }
        top.background = shade(true)
        top.setPadding(0,0,0,dp(22))
        val toggle = top.chip("격자") { grid = !grid; marks.invalidate(); update() }
        toggle.contentDescription = "격자선 전환"
        overlay.addView(top,FrameLayout.LayoutParams(-1,-2,Gravity.TOP))
        bottom.background = shade(false)
        bottom.setPadding(dp(8),dp(24),dp(8),dp(10))
        bottom.addView(zoom,dp(80),dp(42))
        zoom.gravity = Gravity.CENTER
        zoom.setTextColor(gold)
        zoom.background = GradientDrawable().apply { setColor(0xaa11161d.toInt()); cornerRadius = dp(24).toFloat() }
        zoom.setOnClickListener { choose(1,"배율") }
        bottom.addView(status,-1,-2)
        status.apply {
            gravity = Gravity.CENTER
            textSize = 12f
            setPadding(0,dp(6),0,0)
            setTextColor(Color.WHITE)
            setShadowLayer(5f,0f,1f,Color.BLACK)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        bottom.addView(tools,-1,-2)
        footer.chip("최근 사진") { lastPhoto() }
        shutter.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setStroke(dp(3),Color.WHITE)
        }
        shutter.addView(center,FrameLayout.LayoutParams(dp(60),dp(60),Gravity.CENTER))
        shutter.setOnClickListener { if (busy) stop.performClick() else start.performClick() }
        footer.addView(shutter,dp(74),dp(74))
        footer.chip("설정") { if (!busy) showSheet(true) }
        bottom.addView(footer,-1,dp(84))
        overlay.addView(bottom,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        settings.addAll(listOf(format,timer,frames,gain,exposure,white,focus,zoom))
        val close = Button(ctx).apply { text = "완료 · 미리보기로"; setOnClickListener { showSheet(false) } }
        panel.addView(close,0)
        sheet.addView(panel)
        sheet.visibility = View.INVISIBLE
        overlay.addView(sheet,FrameLayout.LayoutParams(-1,-1,Gravity.BOTTOM))
        overlay.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ ->
            val h = (overlay.height * 0.78).toInt()
            if (h > 0 && sheet.layoutParams.height != h) sheet.layoutParams = FrameLayout.LayoutParams(-1,h,Gravity.BOTTOM)
        }
        val pinch = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            var scale = 1f
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                scale = options.ratioAt(options.position(1))
                return ready && !busy
            }
            override fun onScale(d: ScaleGestureDetector): Boolean {
                scale = (scale * d.scaleFactor).coerceIn(1f,options.ratioAt(options.items(1).lastIndex))
                options.items(1).indices.minByOrNull { abs(options.ratioAt(it)-scale) }?.let { options.select(1,it) }
                update()
                return true
            }
        })
        marks.setOnTouchListener { _, event ->
            if (sheet.visibility == View.VISIBLE) showSheet(false) else pinch.onTouchEvent(event)
            true
        }
        options.display = { root.post { update() } }
        update()
    }

    fun resize(aspect: Float) {
        ratio = aspect
        val w = root.width
        val h = root.height
        if (w == 0 || h == 0) return
        val width = max(w,(h*ratio).roundToInt())
        val height = max(h,(w/ratio).roundToInt())
        if (preview.layoutParams.width != width || preview.layoutParams.height != height)
            preview.layoutParams = FrameLayout.LayoutParams(width,height,Gravity.CENTER)
    }

    fun dismiss(): Boolean {
        if (sheet.visibility != View.VISIBLE) return false
        showSheet(false)
        return true
    }

    private fun showSheet(open: Boolean) {
        sheet.visibility = if (open) View.VISIBLE else View.INVISIBLE
        bottom.visibility = if (open) View.INVISIBLE else View.VISIBLE
        if (open) sheet.scrollTo(0,0)
        else {
            ctx.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .hideSoftInputFromWindow(sheet.windowToken,0)
            update()
        }
    }

    fun state(canShoot: Boolean, running: Boolean) {
        ready = canShoot
        busy = running
        shutter.isEnabled = ready || busy
        shutter.alpha = if (shutter.isEnabled) 1f else 0.38f
        shutter.contentDescription = if (busy) "촬영 중지" else "촬영 시작"
        center.layoutParams = FrameLayout.LayoutParams(dp(if (busy) 30 else 60),dp(if (busy) 30 else 60),Gravity.CENTER)
        center.background = GradientDrawable().apply {
            cornerRadius = dp(if (busy) 7 else 30).toFloat()
            setColor(if (busy) 0xffff5c55.toInt() else Color.WHITE)
        }
        settings.forEach { it.isEnabled = !busy }
        update()
    }

    fun update() {
        val v = options.labels()
        format.text = v[0].substringBefore(" · ").ifEmpty { "형식" } + "\n" + v[0].split(" · ").getOrNull(1).orEmpty()
        timer.text = "타이머\n" + v[3]
        frames.text = "연속\n" + fields[2].text + "장"
        gain.text = "ISO\n" + fields[0].text
        exposure.text = "노출\n" + fields[1].text + "s"
        white.text = "WB\n" + v[2]
        focus.text = "초점\n" + if (v[4]=="수동") v[5].substringBefore(" · ") else v[4].substringBefore(" (")
        zoom.text = v[1].ifEmpty { "배율" }
        (top.getChildAt(4) as TextView).setTextColor(if (grid) gold else Color.WHITE)
    }

    private fun choose(i: Int, title: String) {
        val items = options.items(i)
        if (items.isEmpty()) { showSheet(true); return }
        AlertDialog.Builder(ctx).setTitle(title)
            .setSingleChoiceItems(items.toTypedArray(),options.position(i)) { d, n ->
                options.select(i,n)
                d.dismiss()
                update()
                if (i == 4 && items[n] == "수동") manual()
            }.setNegativeButton("닫기",null).show()
    }

    private fun manual() {
        val items = options.items(5)
        if (items.isEmpty()) return
        val title = TextView(ctx).apply { gravity = Gravity.CENTER; text = items[options.position(5)] }
        val bar = SeekBar(ctx).apply { max = items.lastIndex; progress = options.position(5) }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(b: SeekBar, p: Int, user: Boolean) {
                if (user) { options.select(5,p); title.text = items[p]; update() }
            }
            override fun onStartTrackingTouch(b: SeekBar) {}
            override fun onStopTrackingTouch(b: SeekBar) {}
        })
        val content = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; addView(title); addView(bar) }
        val dialog = AlertDialog.Builder(ctx).setTitle("수동 초점").setView(content).setPositiveButton("완료",null).show()
        dialog.window?.apply { setGravity(Gravity.BOTTOM); setDimAmount(0f) }
    }
    private fun number(i: Int, title: String) {
        val (lo,hi) = limits[i]
        val input = EditText(ctx).apply {
            inputType = fields[i].inputType
            setText(fields[i].text.toString())
            selectAll()
        }
        val bar = SeekBar(ctx).apply {
            max = if (i == 2) 99 else 1000
            val v = input.text.toString().replace(',', '.').toDoubleOrNull()?.coerceIn(lo,hi) ?: lo
            progress = when {
                i == 2 -> v.toInt()-1
                lo == hi -> 0
                else -> (max * ln(v/lo) / ln(hi/lo)).roundToInt()
            }
        }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(b: SeekBar, p: Int, user: Boolean) {
                if (!user) return
                val v = lo * (hi/lo).pow(p.toDouble()/b.max)
                input.setText(when (i) {
                    2 -> (p+1).toString()
                    1 -> java.math.BigDecimal.valueOf((v*1e9).roundToLong(),9).stripTrailingZeros().toPlainString()
                    else -> v.roundToInt().toString()
                })
            }
            override fun onStartTrackingTouch(b: SeekBar) {}
            override fun onStopTrackingTouch(b: SeekBar) {}
        })
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18),0,dp(18),dp(12))
            addView(input); addView(bar)
            if (i == 1 && hi >= 1.0) {
                addView(TextView(ctx).apply { text = "초 단위 직접 입력 또는 선택 · 최대 ${hi}초" })
                val grid = GridLayout(ctx).apply { columnCount = 4 }
                for (sec in listOf(1,5,10,15,30,60,120,210)) {
                    if (sec.toDouble() !in lo..hi) continue
                    grid.addView(Button(ctx).apply {
                        text = "${sec}초"
                        textSize = 12f
                        minWidth = 0
                        setPadding(0,0,0,0)
                        setOnClickListener {
                            input.setText(sec.toString())
                            if (hi > lo) bar.progress = (bar.max * ln(sec/lo) / ln(hi/lo)).roundToInt()
                        }
                    }, GridLayout.LayoutParams().apply {
                        width = 0
                        columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    })
                }
                addView(grid)
            }
        }
        val dialog = AlertDialog.Builder(ctx).setTitle(title).setView(content)
            .setNegativeButton("취소",null).setPositiveButton("적용",null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val text = input.text.toString().replace(',', '.')
            val value = text.toDoubleOrNull()
            if (value == null || value !in lo..hi || (i != 1 && text.toIntOrNull() == null)) {
                input.error = "$lo ~ $hi"
            } else {
                fields[i].setText(text)
                update()
                dialog.dismiss()
            }
        }
    }

    fun rememberPhoto(uri: Uri) { prefs.edit().putString("last",uri.toString()).apply() }
    private fun lastPhoto() {
        val uri = prefs.getString("last",null)
        if (uri == null || busy) {
            Toast.makeText(ctx,if (busy) "촬영 완료 후 확인하세요" else "아직 촬영한 사진이 없습니다",Toast.LENGTH_SHORT).show()
            return
        }
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(uri)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) { Toast.makeText(ctx,"내 파일 → Pictures/SkyGoTo에서 확인하세요",Toast.LENGTH_LONG).show() }
    }
}
