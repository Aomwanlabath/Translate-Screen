package app.livetranslate

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import kotlin.math.max
import kotlin.math.min

/** กล่องข้อความแปลหนึ่งกล่อง (พิกัดเป็นพิกเซลของหน้าจอ) */
class OverlayItem(val rect: RectF, val bg: Int, val fg: Int, val text: String)

/** หน้าต่างเต็มจอ ไม่รับการสัมผัส วาดข้อความที่แปลทับตัวอักษรเดิม */
class OverlayView(context: Context) : View(context) {

    private class Laid(val rect: RectF, val bg: Int, val layout: StaticLayout, val top: Float)

    private val density = resources.displayMetrics.density
    private val pad = 4f * density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var laid: List<Laid> = emptyList()

    fun setItems(items: List<OverlayItem>) {
        laid = items.map { build(it) }
        invalidate()
    }

    private fun build(item: OverlayItem): Laid {
        val width = max((item.rect.width() - 2 * pad).toInt(), (24 * density).toInt())
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = item.fg }
        val minSize = 9f * density
        val maxSize = 22f * density
        var size = max(minSize, min(maxSize, item.rect.height() * 0.6f))

        fun make(): StaticLayout {
            paint.textSize = size
            return StaticLayout.Builder.obtain(item.text, 0, item.text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()
        }

        var layout = make()
        while (layout.height > item.rect.height() - 2 * pad && size > minSize) {
            size = max(minSize, size - density)
            layout = make()
        }

        // ถ้าข้อความไทยยาวกว่ากล่องเดิม ให้ขยายกล่องขึ้น-ลงเท่า ๆ กัน
        val rect = RectF(item.rect)
        val needH = layout.height + 2 * pad
        if (needH > rect.height()) {
            val extra = (needH - rect.height()) / 2f
            rect.top -= extra
            rect.bottom += extra
        }
        val top = rect.top + (rect.height() - layout.height) / 2f
        return Laid(rect, item.bg, layout, top)
    }

    override fun onDraw(canvas: Canvas) {
        for (l in laid) {
            bgPaint.color = l.bg
            canvas.drawRoundRect(l.rect, 10f, 10f, bgPaint)
            canvas.save()
            canvas.translate(l.rect.left + pad, l.top)
            l.layout.draw(canvas)
            canvas.restore()
        }
    }
}
