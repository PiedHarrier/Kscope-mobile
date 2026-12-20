package jp.kscope.mobile

import android.content.Context
import android.graphics.*
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Spectrum (top) and waterfall (bottom) of one swept range. Pinch = zoom, drag = pan, tap = listen, double tap = reset. */
class SpectrumView(ctx: Context) : View(ctx) {
    var first10Hz = 0L; private set
    var step10Hz = 2500; private set
    var count = 0; private set
    var onTap: ((Long) -> Unit)? = null
    var dbMin = -130f; var dbMax = -40f
    var marker10Hz = 0L // frequency being listened to (0 = none)
    private var chNames: Array<String>? = null   // channel mode: one bar for each channel, in the radio's sweep order
    private var chFreqs: LongArray? = null
    private var noiseDb = -130f // median of the sweep, tracked smoothly
    val noise: Float get() = noiseDb
    var thresholdDb: Float? = null // auto-listen threshold line (null = hidden)
    var info = ""       // status text drawn at the bottom-left

    private var level = FloatArray(0)   // dBm, NaN = not measured
    private var peak = FloatArray(0)
    private var rows = Array(0) { IntArray(0) }
    private var head = 0
    private var bmp: Bitmap? = null
    private val wfRows = 220
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var winStart = 0f   // visible window, in point indices
    private var winEnd = 0f

    fun setChannels(names: Array<String>, freqs: LongArray) {
        chNames = names; chFreqs = freqs
        first10Hz = 0; step10Hz = 1; count = freqs.size
        alloc(count)
    }

    fun setRange(first: Long, step: Int, n: Int) {
        chNames = null; chFreqs = null
        first10Hz = first; step10Hz = step; count = n
        alloc(n)
    }

    private fun alloc(n: Int) {
        level = FloatArray(n) { Float.NaN }; peak = FloatArray(n) { Float.NaN }
        rows = Array(wfRows) { IntArray(n) }; head = 0
        bmp = Bitmap.createBitmap(max(n, 1), wfRows, Bitmap.Config.ARGB_8888)
        winStart = 0f; winEnd = (n - 1).toFloat()
        invalidate()
    }

    fun freqAt(i: Int): Long = chFreqs?.get(i) ?: (first10Hz + i.toLong() * step10Hz)

    private fun clampWindow(s: Float, e: Float): Pair<Float, Float> {
        val full = (count - 1).toFloat()
        val w = (e - s).coerceIn(min(20f, full), full)
        val a = s.coerceIn(0f, full - w)
        return a to a + w
    }

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            if (count < 2) return true
            val w = winEnd - winStart
            val ratio = (d.focusX / width).coerceIn(0f, 1f)
            val anchor = winStart + ratio * w
            val nw = w / d.scaleFactor
            val (a, b) = clampWindow(anchor - ratio * nw, anchor + (1 - ratio) * nw)
            winStart = a; winEnd = b; invalidate(); return true
        }
    })
    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (count < 2 || scaler.isInProgress) return true
            val w = winEnd - winStart
            val shift = dx / width * w
            val (a, b) = clampWindow(winStart + shift, winEnd + shift)
            winStart = a; winEnd = b; invalidate(); return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            winStart = 0f; winEnd = max(count - 1, 0).toFloat(); invalidate(); return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (count < 2) return true
            val i = Math.round(winStart + e.x / width * (winEnd - winStart)).coerceIn(0, count - 1)
            onTap?.invoke(freqAt(i)); return true
        }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e); gestures.onTouchEvent(e); return true
    }

    fun onPoints(pt: Points) {
        for (i in pt.levels.indices) {
            val k = pt.first + i * pt.stride
            if (k !in 0 until count) continue
            val v = pt.levels[i]
            level[k] = if (v == 0) Float.NaN else (v - 160).toFloat()
            if (!level[k].isNaN() && (peak[k].isNaN() || level[k] > peak[k])) peak[k] = level[k]
        }
        // a sweep ends: freeze it as one waterfall row
        if (pt.end || (pt.stride == 1 && pt.first + pt.levels.size >= count)) pushRow()
        postInvalidateOnAnimation()
    }

    /** Fit the dB axis to what was measured: floor = 5th percentile, ceiling = strongest + margin. */
    private fun autoRange() {
        val v = level.filter { !it.isNaN() }.sorted()
        if (v.size < 8) return
        val lo = v[(v.size * 0.05f).toInt()] - 5f
        val hi = maxOf(v.last() + 5f, lo + 25f)
        dbMin += (lo - dbMin) * 0.3f
        dbMax += (hi - dbMax) * 0.3f
        noiseDb += (v[v.size / 2] - noiseDb) * 0.3f
    }

    private fun pushRow() {
        if (count == 0) return
        autoRange()
        head = (head + wfRows - 1) % wfRows
        val r = rows[head]
        for (i in 0 until count) r[i] = color(level[i])
    }

    /** Noise floor stays dark blue; anything a few dB above it is stretched cyan -> green -> yellow -> red. */
    private fun color(db: Float): Int {
        if (db.isNaN()) return Color.BLACK
        val lo = noiseDb + 2f
        if (db < lo) {
            val v = ((db - (noiseDb - 8f)) / 10f).coerceIn(0f, 1f)
            return Color.rgb(0, (10 + 30 * v).toInt(), (30 + 60 * v).toInt())
        }
        val hi = max(dbMax - 3f, lo + 15f)
        val t = Math.pow(((db - lo) / (hi - lo)).coerceIn(0f, 1f).toDouble(), 0.8).toFloat()
        return Color.HSVToColor(floatArrayOf(200f * (1f - t), 1f, 0.6f + 0.4f * t))
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.rgb(8, 10, 14))
        val w = width.toFloat(); val h = height.toFloat()
        if (count < 2) {
            p.color = Color.GRAY; p.textSize = 36f; c.drawText("プリセットか範囲を選んで Start", 40f, h / 2, p)
            drawInfo(c, h); return
        }
        val axisH = 36f; val specH = (h - axisH) * 0.4f; val wfTop = specH + axisH
        val winW = winEnd - winStart
        // grid
        p.strokeWidth = 1f; p.textSize = 26f
        val gs = if (dbMax - dbMin < 40f) 5 else 10
        var d = floor(dbMax / gs).toInt() * gs
        while (d >= dbMin) {
            val y = specH * (dbMax - d) / (dbMax - dbMin)
            p.color = Color.rgb(40, 46, 56); c.drawLine(0f, y, w, y, p)
            p.color = Color.GRAY; c.drawText("$d", 4f, max(y - 3f, 26f), p); d -= gs
        }
        // spectrum
        fun xOf(i: Int) = w * (i - winStart) / winW
        fun yOf(db: Float) = specH * (dbMax - db.coerceIn(dbMin, dbMax)) / (dbMax - dbMin)
        val freqs = chFreqs
        if (freqs != null) {   // channels: a bar each, the peak as a tick
            val bw = max(3f, w / winW * 0.7f)
            p.style = Paint.Style.FILL
            for (i in max(0, floor(winStart).toInt())..min(count - 1, ceil(winEnd).toInt())) {
                val x = xOf(i)
                if (!level[i].isNaN()) { p.color = Color.rgb(80, 255, 140); c.drawRect(x - bw / 2, yOf(level[i]), x + bw / 2, specH, p) }
                if (!peak[i].isNaN()) { p.color = Color.argb(200, 255, 180, 0); c.drawRect(x - bw / 2, yOf(peak[i]) - 1.5f, x + bw / 2, yOf(peak[i]) + 1.5f, p) }
            }
        } else {
            p.style = Paint.Style.STROKE; p.strokeWidth = 2f
            p.color = Color.argb(120, 255, 180, 0); strokePath(c, peak, ::xOf, ::yOf)
            p.color = Color.rgb(80, 255, 140); strokePath(c, level, ::xOf, ::yOf)
        }
        p.style = Paint.Style.FILL
        thresholdDb?.let { t ->
            if (t in dbMin..dbMax) {
                val y = yOf(t)
                p.style = Paint.Style.STROKE; p.strokeWidth = 2f; p.color = Color.rgb(255, 80, 80)
                p.pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f); c.drawLine(0f, y, w, y, p); p.pathEffect = null
                p.style = Paint.Style.FILL; p.textSize = 24f; c.drawText("しきい値 ${t.toInt()}", w - 190f, max(y - 4f, 26f), p)
            }
        }
        // axis (follows the visible window)
        val fLo = first10Hz + (winStart * step10Hz).toLong()
        val fHi = first10Hz + (winEnd * step10Hz).toLong()
        val span = max(fHi - fLo, 1L)
        p.color = Color.LTGRAY; p.textSize = 28f
        val names = chNames
        if (freqs != null && names != null) {   // a label every few channels: the name, or the frequency when it has none
            val every = max(1, ceil(winW / 7f).toInt())
            var i = ceil(winStart).toInt()
            while (i <= min(count - 1, floor(winEnd).toInt())) {
                val x = xOf(i)
                c.drawLine(x, specH, x, specH + 8f, p)
                val t = names[i].ifEmpty { "%.3f".format(freqs[i] / 100000.0) }.take(9)
                c.drawText(t, min(max(x - 4f, 0f), w - 150f), specH + axisH - 6f, p); i += every
            }
        } else {
            val tick = niceTick(span / 6)
            var f = (fLo + tick - 1) / tick * tick
            while (f <= fHi) {
                val x = w * (f - fLo).toFloat() / span
                c.drawLine(x, specH, x, specH + 8f, p)
                c.drawText("%.3f".format(f / 100000.0), min(x + 3f, w - 90f), specH + axisH - 6f, p); f += tick
            }
        }
        // waterfall (only the visible columns)
        val b = bmp
        if (b != null) {
            for (r in 0 until wfRows) b.setPixels(rows[(head + r) % wfRows], 0, count, 0, r, count, 1)
            val a = floor(winStart).toInt().coerceIn(0, count - 1)
            val z = min(count, ceil(winEnd).toInt() + 1)
            c.drawBitmap(b, Rect(a, 0, max(z, a + 1), wfRows), RectF(0f, wfTop, w, h), null)
        }
        if (freqs != null) {
            val k = freqs.indexOf(marker10Hz)
            if (marker10Hz != 0L && k >= 0 && k >= winStart && k <= winEnd) {
                val x = xOf(k); p.color = Color.WHITE; p.strokeWidth = 2f; c.drawLine(x, 0f, x, h, p)
            }
        } else if (marker10Hz in fLo..fHi) {
            val x = w * (marker10Hz - fLo).toFloat() / span
            p.color = Color.WHITE; p.strokeWidth = 2f; c.drawLine(x, 0f, x, h, p)
        }
        drawInfo(c, h)
    }

    private fun drawInfo(c: Canvas, h: Float) {
        if (info.isEmpty()) return
        p.style = Paint.Style.FILL; p.textSize = 28f
        val tw = p.measureText(info)
        p.color = Color.argb(160, 0, 0, 0); c.drawRect(0f, h - 40f, tw + 16f, h, p)
        p.color = Color.WHITE; c.drawText(info, 8f, h - 10f, p)
    }

    private fun strokePath(c: Canvas, a: FloatArray, xOf: (Int) -> Float, yOf: (Float) -> Float) {
        val path = Path(); var pen = false
        for (i in a.indices) {
            if (a[i].isNaN()) { pen = false; continue }
            if (pen) path.lineTo(xOf(i), yOf(a[i])) else { path.moveTo(xOf(i), yOf(a[i])); pen = true }
        }
        c.drawPath(path, p)
    }

    private fun niceTick(raw: Long): Long {
        var t = 1L
        while (t * 10 < raw) t *= 10
        return if (raw <= t * 2) t * 2 else if (raw <= t * 5) t * 5 else t * 10
    }
}
