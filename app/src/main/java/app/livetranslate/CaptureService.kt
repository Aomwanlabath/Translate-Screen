package app.livetranslate

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max

/**
 * วงจรการทำงาน:
 *  SETTLING  รอให้หน้าจอนิ่ง  ->  WORKING  OCR + แปล  ->  SHOWN  วางข้อความแปลทับ
 *  ถ้าหน้าจอเปลี่ยน (เลื่อน/เปลี่ยนตอน) ขณะ SHOWN จะล้าง overlay แล้วกลับไป SETTLING อัตโนมัติ
 */
class CaptureService : Service() {

    companion object {
        const val ACTION_START = "app.livetranslate.START"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"

        @Volatile
        var running = false

        private const val TAG = "LiveTranslate"
        private const val CHANNEL = "live_translate"
        private const val NOTIF_ID = 1
        private const val POLL_MS = 200L
        private const val GRACE_MS = 400L
        private const val SIG_W = 54
        private const val SIG_H = 96
        private const val SIG_SKIP_ROWS = 4 // ข้ามแถบสถานะ/แถบนำทาง
        private const val CACHE_MAX = 600
    }

    private enum class St { SETTLING, WORKING, SHOWN, PAUSED }

    private lateinit var prefs: Prefs
    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val loopThread = HandlerThread("live-loop").apply { start() }
    private val loop = Handler(loopThread.looper)
    private val worker = Executors.newSingleThreadExecutor()

    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var overlay: OverlayView? = null
    private var bubble: TextView? = null
    private var recognizer: TextRecognizer? = null
    private var translator: TextTranslator? = null

    private var screenW = 0
    private var screenH = 0
    private var src = "ko"
    private var settleMs = 400L

    // สถานะทั้งหมดนี้ถูกแตะจาก loop thread เท่านั้น
    private var state = St.SETTLING
    private var latest: Bitmap? = null
    private var latestSig: IntArray? = null
    private var prevSig: IntArray? = null
    private var baseline: IntArray? = null
    private var lastChange = 0L
    private var shownAt = 0L

    // ตัวนับไว้ดูสถานะในแถบแจ้งเตือน
    private var frames = 0
    @Volatile private var ocrRuns = 0
    @Volatile private var rawBlocks = 0
    @Volatile private var matchedBlocks = 0
    @Volatile private var lastErr = ""
    private var lastStatusAt = 0L
    private var lastStatus = ""

    // ใช้จาก worker thread เท่านั้น
    private val cache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > CACHE_MAX
    }

    private val tickRunnable = Runnable { tick() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        wm = getSystemService(WindowManager::class.java)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Live Translate", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        startForeground(
            NOTIF_ID,
            notification("กำลังเริ่มทำงาน..."),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )

        val code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            setup(code, data)
        } catch (e: Exception) {
            Log.e(TAG, "setup failed", e)
            toast("เริ่มไม่ได้: ${e.message}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    // ---------------------------------------------------------------- setup

    private fun setup(code: Int, data: Intent) {
        src = prefs.source
        settleMs = prefs.settleMs
        val tgt = prefs.target
        recognizer = makeRecognizer(src)
        translator = when (prefs.engine) {
            "mlkit" -> MlKitTranslator(src, tgt)
            "gemini" -> GeminiTranslator(prefs.apiKey, prefs.model, src, tgt)
            else -> ClaudeTranslator(prefs.claudeKey, prefs.claudeModel, src, tgt)
        }

        val bounds = wm.maximumWindowMetrics.bounds
        screenW = bounds.width()
        screenH = bounds.height()

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = mpm.getMediaProjection(code, data)
        projection = p
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                main.post { stopSelf() }
            }
        }
        projectionCallback = cb
        p.registerCallback(cb, main) // Android 14 บังคับให้ลงทะเบียนก่อนสร้าง VirtualDisplay

        val r = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
        reader = r
        display = p.createVirtualDisplay(
            "live-translate", screenW, screenH, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
        )

        addOverlay()
        addBubble()

        running = true
        state = St.SETTLING
        lastChange = SystemClock.uptimeMillis()
        loop.postDelayed(tickRunnable, POLL_MS)
        updateNotification("กำลังเฝ้าหน้าจอ: ${Langs.english(src)} → ${Langs.english(tgt)}")
    }

    private fun makeRecognizer(code: String): TextRecognizer = when (code) {
        "ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        "ja" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        "zh" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    // ---------------------------------------------------------------- main loop (loop thread)

    private fun tick() {
        try {
            step()
        } catch (e: Exception) {
            Log.e(TAG, "tick error", e)
        }
        publishStatus()
        if (running) loop.postDelayed(tickRunnable, POLL_MS)
    }

    private fun publishStatus() {
        val now = SystemClock.uptimeMillis()
        if (now - lastStatusAt < 1500) return
        lastStatusAt = now
        val sig = latestSig
        val bright = if (sig == null) -1 else sig.average().toInt()
        val st = when (state) {
            St.SETTLING -> "รอหน้าจอนิ่ง"
            St.WORKING -> "กำลังอ่าน/แปล"
            St.SHOWN -> "แสดงผลแล้ว"
            St.PAUSED -> "พัก"
        }
        val warn = when {
            frames == 0 -> "\n⚠ ยังไม่ได้ภาพจากหน้าจอ (ลองเลือกแชร์ \"ทั้งหน้าจอ\" ใหม่)"
            bright in 0..8 -> "\n⚠ ภาพที่จับได้เป็นสีดำ (เลือกแชร์ผิดแอป หรือแอปนั้นกันการจับภาพ)"
            else -> ""
        }
        val err = if (lastErr.isNotEmpty()) "\nข้อผิดพลาดล่าสุด: $lastErr" else ""
        val text = "$st | เฟรม $frames | ความสว่าง $bright\n" +
            "OCR $ocrRuns ครั้ง | พบข้อความ $rawBlocks กล่อง | ตรงภาษา $matchedBlocks กล่อง$warn$err"
        if (text != lastStatus) {
            lastStatus = text
            updateNotification(text)
        }
    }

    private fun step() {
        val now = SystemClock.uptimeMillis()
        val frame = grab()
        if (frame != null) {
            latest = frame
            latestSig = signature(frame)
            frames++
        }
        val cur = latestSig ?: return

        when (state) {
            St.SHOWN -> if (now - shownAt > GRACE_MS) {
                val base = baseline
                if (base == null) {
                    baseline = cur // ภาพที่มี overlay แล้ว ใช้เป็นจุดเทียบ
                } else if (frame != null && diff(cur, base) > 0.06) {
                    // หน้าจอเปลี่ยนจริง (เลื่อน/เปลี่ยนหน้า) ล้างข้อความเก่าแล้วรอให้นิ่งใหม่
                    clearOverlay()
                    state = St.SETTLING
                    lastChange = now
                    prevSig = cur
                }
            }

            St.SETTLING -> {
                if (frame != null) {
                    val p = prevSig
                    if (p != null && diff(cur, p) > 0.01) lastChange = now
                    prevSig = cur
                }
                if (latest != null && now - lastChange >= settleMs) startWork(cur)
            }

            else -> {}
        }
    }

    private fun startWork(sigAtStart: IntArray) {
        val bmp = latest ?: return
        state = St.WORKING
        worker.execute {
            val items = try {
                process(bmp)
            } catch (e: Exception) {
                Log.e(TAG, "process failed", e)
                reportError(e)
                emptyList()
            }
            loop.post { finishWork(items, sigAtStart) }
        }
    }

    private fun finishWork(items: List<OverlayItem>, sigAtStart: IntArray) {
        if (!running || state != St.WORKING) return
        val now = SystemClock.uptimeMillis()
        val cur = latestSig
        if (cur != null && diff(cur, sigAtStart) > 0.03) {
            // ระหว่างรอแปล ผู้ใช้เลื่อนหน้าไปแล้ว ผลลัพธ์เก่าเกินไป ทิ้งแล้วทำใหม่
            state = St.SETTLING
            lastChange = now
            prevSig = cur
            return
        }
        main.post { overlay?.setItems(items) }
        state = St.SHOWN
        shownAt = now
        baseline = null
    }

    private fun clearOverlay() {
        main.post { overlay?.setItems(emptyList()) }
    }

    private fun togglePause() {
        val now = SystemClock.uptimeMillis()
        if (state == St.PAUSED) {
            state = St.SETTLING
            lastChange = now
            prevSig = latestSig
        } else {
            state = St.PAUSED
            clearOverlay()
        }
        updateBubble(state == St.PAUSED)
    }

    // ---------------------------------------------------------------- OCR + แปล (worker thread)

    private class Block(val rect: Rect, val text: String)

    private fun process(bmp: Bitmap): List<OverlayItem> {
        val rec = recognizer ?: return emptyList()
        val result = Tasks.await(rec.process(InputImage.fromBitmap(bmp, 0)), 30, TimeUnit.SECONDS)
        val joiner = if (src == "ja" || src == "zh") "" else " "

        val blocks = result.textBlocks.mapNotNull { b ->
            val r = b.boundingBox ?: return@mapNotNull null
            val t = b.lines.joinToString(joiner) { it.text }.trim()
            if (r.width() < 12 || r.height() < 12 || !Langs.looksLike(src, t)) null else Block(r, t)
        }
        ocrRuns++
        rawBlocks = result.textBlocks.size
        matchedBlocks = blocks.size
        if (blocks.isEmpty()) return emptyList()

        val missing = blocks.map { it.text }.distinct().filter { !cache.containsKey(it) }
        if (missing.isNotEmpty()) {
            val out = translator?.translate(missing) ?: missing
            missing.forEachIndexed { i, t -> cache[t] = out.getOrElse(i) { t } }
        }

        return blocks.mapNotNull { b ->
            val tr = (cache[b.text] ?: b.text).trim()
            if (tr.isEmpty()) null else makeItem(bmp, b.rect, tr)
        }
    }

    private fun makeItem(bmp: Bitmap, box: Rect, text: String): OverlayItem {
        val rect = RectF(box)
        rect.inset(-6f, -6f)
        rect.left = max(0f, rect.left)
        rect.top = max(0f, rect.top)
        rect.right = rect.right.coerceAtMost(screenW.toFloat())
        rect.bottom = rect.bottom.coerceAtMost(screenH.toFloat())
        val bg = sampleBackground(bmp, box)
        val lum = 0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)
        val fg = if (lum > 140) Color.BLACK else Color.WHITE
        return OverlayItem(rect, bg, fg, text)
    }

    /** สุ่มสีพื้นหลังจากขอบรอบกล่องข้อความ แล้วเอาค่ากลาง (median) */
    private fun sampleBackground(bmp: Bitmap, r: Rect): Int {
        val pad = 8
        val l = (r.left - pad).coerceIn(0, bmp.width - 1)
        val t = (r.top - pad).coerceIn(0, bmp.height - 1)
        val rr = (r.right + pad).coerceIn(0, bmp.width - 1)
        val b = (r.bottom + pad).coerceIn(0, bmp.height - 1)
        val rs = ArrayList<Int>()
        val gs = ArrayList<Int>()
        val bs = ArrayList<Int>()
        fun add(x: Int, y: Int) {
            val p = bmp.getPixel(x, y)
            rs.add(Color.red(p)); gs.add(Color.green(p)); bs.add(Color.blue(p))
        }
        val sx = max(1, (rr - l) / 24)
        var x = l
        while (x <= rr) { add(x, t); add(x, b); x += sx }
        val sy = max(1, (b - t) / 24)
        var y = t
        while (y <= b) { add(l, y); add(rr, y); y += sy }
        rs.sort(); gs.sort(); bs.sort()
        val m = rs.size / 2
        return Color.rgb(rs[m], gs[m], bs[m])
    }

    // ---------------------------------------------------------------- จับภาพหน้าจอ

    private fun grab(): Bitmap? {
        val img = reader?.acquireLatestImage() ?: return null
        try {
            val plane = img.planes[0]
            val w = plane.rowStride / plane.pixelStride
            val full = Bitmap.createBitmap(w, img.height, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(plane.buffer)
            return if (w != img.width) {
                val cropped = Bitmap.createBitmap(full, 0, 0, img.width, img.height)
                full.recycle()
                cropped
            } else full
        } finally {
            img.close()
        }
    }

    /** ภาพย่อสีเทา 54x96 ไว้เทียบว่าหน้าจอเปลี่ยนไหม */
    private fun signature(frame: Bitmap): IntArray {
        val s = Bitmap.createScaledBitmap(frame, SIG_W, SIG_H, true)
        val px = IntArray(SIG_W * SIG_H)
        s.getPixels(px, 0, SIG_W, 0, 0, SIG_W, SIG_H)
        if (s !== frame) s.recycle()
        return IntArray(px.size) { i ->
            val p = px[i]
            (((p shr 16) and 0xFF) * 3 + ((p shr 8) and 0xFF) * 6 + (p and 0xFF)) / 10
        }
    }

    /** สัดส่วนพิกเซลที่เปลี่ยนไปมาก (0..1) */
    private fun diff(a: IntArray, b: IntArray): Double {
        val from = SIG_SKIP_ROWS * SIG_W
        val to = (SIG_H - SIG_SKIP_ROWS) * SIG_W
        var n = 0
        for (i in from until to) if (abs(a[i] - b[i]) > 30) n++
        return n.toDouble() / (to - from)
    }

    // ---------------------------------------------------------------- หน้าต่างลอย

    private fun addOverlay() {
        val v = OverlayView(this)
        val lp = WindowManager.LayoutParams(
            screenW, screenH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.layoutInDisplayCutoutMode =
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        wm.addView(v, lp)
        overlay = v
    }

    /** ปุ่มกลมลอย: แตะ = พัก/เล่นต่อ, กดค้าง = ปิดแอป, ลาก = ย้ายตำแหน่ง */
    private fun addBubble() {
        val size = dp(46)
        val tv = TextView(this).apply {
            text = "แปล"
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xCC1565C0.toInt())
            }
        }
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = screenW - size - dp(8)
        lp.y = screenH / 3

        tv.setOnTouchListener(object : View.OnTouchListener {
            var sx = 0f
            var sy = 0f
            var ox = 0
            var oy = 0
            var moved = false
            var downAt = 0L

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y
                        moved = false
                        downAt = SystemClock.uptimeMillis()
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - sx
                        val dy = e.rawY - sy
                        if (abs(dx) > dp(8) || abs(dy) > dp(8)) moved = true
                        if (moved) {
                            lp.x = ox + dx.toInt()
                            lp.y = oy + dy.toInt()
                            wm.updateViewLayout(tv, lp)
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            if (SystemClock.uptimeMillis() - downAt > 700) stopSelf()
                            else loop.post { togglePause() }
                        }
                    }
                }
                return true
            }
        })
        wm.addView(tv, lp)
        bubble = tv
    }

    private fun updateBubble(paused: Boolean) {
        main.post {
            bubble?.text = if (paused) "พัก" else "แปล"
            (bubble?.background as? GradientDrawable)?.setColor(
                if (paused) 0xCC616161.toInt() else 0xCC1565C0.toInt()
            )
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ---------------------------------------------------------------- แจ้งเตือน

    private fun notification(text: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, CaptureService::class.java).setAction("app.livetranslate.STOP"), flags
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("Live Translate")
            .setContentText(text.lineSequence().first())
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    "หยุด", stop
                ).build()
            )
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))
    }

    private fun toast(msg: String) {
        main.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }
    }

    private fun reportError(e: Exception) {
        val msg = e.cause?.message ?: e.message ?: e.javaClass.simpleName
        lastErr = msg
        toast("แปลไม่สำเร็จ: $msg")
        updateNotification("ผิดพลาด: $msg")
    }

    // ---------------------------------------------------------------- ปิดงาน

    override fun onDestroy() {
        running = false
        loop.removeCallbacksAndMessages(null)
        loopThread.quitSafely()
        worker.shutdownNow()
        runCatching { display?.release() }
        runCatching { reader?.close() }
        runCatching {
            projectionCallback?.let { projection?.unregisterCallback(it) }
            projection?.stop()
        }
        runCatching { overlay?.let { wm.removeView(it) } }
        runCatching { bubble?.let { wm.removeView(it) } }
        runCatching { recognizer?.close() }
        runCatching { translator?.close() }
        super.onDestroy()
    }
}
