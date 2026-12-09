package com.example.torrentor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

// A small, modern line-area chart for the main screen's download/upload
// speed history - replaces the old block-character sparkline (the
// "▁▂▃▄▅▆▇█" text that used to sit inside speedGraphText) with a real
// drawn graph: a rounded dark panel, a light grid, and two smooth gradient-
// filled lines (download/upload). Pure Canvas drawing, no chart library
// and no XML, consistent with the rest of this app's fully-programmatic UI.
//
// Usage: add to a layout like any other View (give it a fixed height - it
// has no intrinsic content size), then call setData(download, upload)
// every time MainActivity's addSpeedSample() gets a new sample. Both lists
// are read left-to-right as oldest-to-newest, same order as the history
// lists MainActivity already keeps.
class SpeedGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var downloadValues: List<Int> = emptyList()
    private var uploadValues: List<Int> = emptyList()

    private val downloadColor = Color.parseColor("#8BC34A") // lime green
    private val uploadColor = Color.parseColor("#42A5F5")   // blue

    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2D2D2D") // qBittorrent graph background
        style = Paint.Style.FILL
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#585858")
        strokeWidth = 2f
        style = Paint.Style.STROKE
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(10f, 8f), 0f)
    }

    private val downloadLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = downloadColor
        style = Paint.Style.STROKE
        strokeWidth = 5f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val uploadLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = uploadColor
        style = Paint.Style.STROKE
        strokeWidth = 5f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val downloadFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val uploadFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val panelRect = RectF()
    private val cornerRadius = 24f

    // Latest real speeds for the readout (the drawn series can be averaged
    // over a long period, so its last point is not the speed right now).
    private var liveDown: Int? = null
    private var liveUp: Int? = null

    fun setData(download: List<Int>, upload: List<Int>, liveDownKb: Int? = null, liveUpKb: Int? = null) {
        downloadValues = download
        uploadValues = upload
        liveDown = liveDownKb
        liveUp = liveUpKb
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        panelRect.set(0f, 0f, w, h)
        canvas.drawRoundRect(panelRect, cornerRadius, cornerRadius, panelPaint)

        // qBittorrent-style dashed grid: 7 horizontal lines and 7 vertical
        // "columns", all in the same light grey dashes.
        // The first horizontal line runs through the middle of the speed
        // digits, so each "0" sits exactly on a grid crossing.
        for (i in 1..6) {
            val y = h * (READOUT_Y + 0.13f * i)
            canvas.drawLine(0f, y, w, y, gridPaint)
        }
        // The first two vertical lines pass through the download and upload
        // zeros of the readout; the rest continue at the normal spacing.
        val (gridX1, gridX2) = readoutCenters(w)
        val step = w * 0.155f
        var gx = gridX2 + step
        while (gx < w) {
            canvas.drawLine(gx, 0f, gx, h, gridPaint)
            gx += step
        }

        // The first horizontal line and the two zero columns are cut open
        // around the middle of each "0": four arms (left, right, up, down)
        // that start a small gap from the centre and run outward, so they
        // never meet and leave room for a dot.
        val armGap = ARM_GAP_DP * resources.displayMetrics.density
        val rowY = h * READOUT_Y
        val midX = (gridX1 + gridX2) / 2f
        canvas.drawLine(gridX1 + armGap, rowY, midX, rowY, gridPaint)
        canvas.drawLine(gridX1 - armGap, rowY, 0f, rowY, gridPaint)
        canvas.drawLine(gridX2 + armGap, rowY, w, rowY, gridPaint)
        canvas.drawLine(gridX2 - armGap, rowY, midX, rowY, gridPaint)
        for (cx in floatArrayOf(gridX1, gridX2)) {
            canvas.drawLine(cx, rowY - armGap, cx, 0f, gridPaint)
            canvas.drawLine(cx, rowY + armGap, cx, h, gridPaint)
        }

        drawReadout(canvas, w, h)

        if (downloadValues.size < 2 && uploadValues.size < 2) {
            return
        }

        val maxValue = ((downloadValues + uploadValues).maxOrNull() ?: 0).coerceAtLeast(1)

        downloadFillPaint.shader = verticalFade(downloadColor, h)
        uploadFillPaint.shader = verticalFade(uploadColor, h)

        // Upload drawn first so the (usually larger) download line/fill
        // sits on top, matching which number people care about most.
        drawSeries(canvas, uploadValues, maxValue, w, h, uploadLinePaint, uploadFillPaint)
        drawSeries(canvas, downloadValues, maxValue, w, h, downloadLinePaint, downloadFillPaint)
    }

    private val READOUT_Y = 0.12f

    // Gap between the centre of a "0" and where the four grid arms start.
    private val ARM_GAP_DP = 1.4f

    // Solid, grid-coloured paint for the short inner part of the arms that is
    // drawn again on top of the digits.
    private val armOverlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#585858")
        strokeWidth = 2f
        style = Paint.Style.STROKE
    }

    private val readoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 14f * resources.displayMetrics.scaledDensity
    }

    private val gapPx get() = readoutPaint.measureText(" ")

    // Speeds arrive in KB/s. Show them in the unit that fits: KB/s up to
    // 1023, then MB/s, GB/s and TB/s (steps of 1024, like the title bar).
    private fun speedNumber(kb: Int): String {
        val v = kb.coerceAtLeast(0)
        return when {
            v < 1024 -> v.toString()
            v < 1024 * 1024 -> String.format("%.1f", v / 1024.0)
            v < 1024L * 1024L * 1024L -> String.format("%.2f", v / 1024.0 / 1024.0)
            else -> String.format("%.2f", v / 1024.0 / 1024.0 / 1024.0)
        }
    }

    private fun speedUnit(kb: Int): String {
        val v = kb.coerceAtLeast(0)
        return when {
            v < 1024 -> "KB/s"
            v < 1024 * 1024 -> "MB/s"
            v < 1024L * 1024L * 1024L -> "GB/s"
            else -> "TB/s"
        }
    }

    private fun downNow() = liveDown ?: (downloadValues.lastOrNull() ?: 0)
    private fun upNow() = liveUp ?: (uploadValues.lastOrNull() ?: 0)
    private fun downNumber() = speedNumber(downNow())
    private fun upNumber() = speedNumber(upNow())
    private fun downUnit() = speedUnit(downNow())
    private fun upUnit() = speedUnit(upNow())

    // X centres of the download and upload numbers. Download sits on the
    // first grid position; upload sits on the next one, pushed right only
    // as far as needed so the arrow clears the download "KB/s". The grid
    // lines are then drawn through these two centres.
    private fun readoutCenters(w: Float): Pair<Float, Float> {
        val gap = gapPx
        val downCenter = w * 0.068f
        val downNumW = readoutPaint.measureText(downNumber())
        val arrowW = readoutPaint.measureText("\u2193")
        val unitW = readoutPaint.measureText(downUnit())
        val downEnd = downCenter + downNumW / 2f + gap + unitW
        val upNumW = readoutPaint.measureText(upNumber())
        val upArrowW = readoutPaint.measureText("\u2191")
        val minUpCenter = downEnd + gap * 1.5f + upArrowW + gap + upNumW / 2f
        val upCenter = maxOf(w * (0.068f + 0.155f), minUpCenter)
        return Pair(downCenter.coerceAtLeast(8f + arrowW + gap + downNumW / 2f), upCenter)
    }

    private fun drawReadout(canvas: Canvas, w: Float, h: Float) {
        val fm = readoutPaint.fontMetrics
        val zero = android.graphics.Rect()
        readoutPaint.getTextBounds("0", 0, 1, zero)
        // Put the vertical middle of a digit on the first grid line.
        val baseline = h * READOUT_Y - zero.exactCenterY()
        val gap = gapPx
        val (downCenter, upCenter) = readoutCenters(w)

        fun block(arrow: String, number: String, unit: String, center: Float, color: Int) {
            readoutPaint.color = color
            val arrowW = readoutPaint.measureText(arrow)
            val numW = readoutPaint.measureText(number)
            // Centre the drawn digits (ink), not the advance width.
            val nb = android.graphics.Rect()
            readoutPaint.getTextBounds(number, 0, number.length, nb)
            val numLeft = center - (nb.left + nb.right) / 2f
            canvas.drawText(arrow, numLeft - gap - arrowW, baseline, readoutPaint)
            canvas.drawText(number, numLeft, baseline, readoutPaint)
            canvas.drawText(unit, numLeft + numW + gap, baseline, readoutPaint)
        }

        block("\u2193", downNumber(), downUnit(), downCenter, downloadColor)
        block("\u2191", upNumber(), upUnit(), upCenter, uploadColor)

        // The short inner part of each arm again, on top of the digits, so
        // it shows inside and across the "0".
        val d = resources.displayMetrics.density
        val g = ARM_GAP_DP * d
        val len = 5f * d
        val rowY = h * READOUT_Y
        for (cx in floatArrayOf(downCenter, upCenter)) {
            canvas.drawLine(cx + g, rowY, cx + g + len, rowY, armOverlayPaint)
            canvas.drawLine(cx - g, rowY, cx - g - len, rowY, armOverlayPaint)
            canvas.drawLine(cx, rowY + g, cx, rowY + g + len, armOverlayPaint)
            canvas.drawLine(cx, rowY - g, cx, rowY - g - len, armOverlayPaint)
        }
    }

    private fun verticalFade(color: Int, h: Float): LinearGradient {
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)

        return LinearGradient(
            0f, 0f, 0f, h,
            Color.argb(130, r, g, b),
            Color.argb(0, r, g, b),
            Shader.TileMode.CLAMP
        )
    }

    private fun drawSeries(
        canvas: Canvas,
        values: List<Int>,
        maxValue: Int,
        w: Float,
        h: Float,
        linePaint: Paint,
        fillPaint: Paint
    ) {
        if (values.size < 2) return

        // Leave a little headroom at the top so a peak never touches the
        // panel's rounded corner.
        val topPadding = h * 0.12f
        val usableHeight = h - topPadding
        val stepX = w / (values.size - 1).coerceAtLeast(1)

        fun yFor(value: Int): Float {
            val ratio = value.toFloat() / maxValue.toFloat()
            return h - (ratio * usableHeight)
        }

        val linePath = Path()
        val fillPath = Path()

        values.forEachIndexed { index, value ->
            val x = index * stepX
            val y = yFor(value)

            if (index == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, h)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
        }

        fillPath.lineTo((values.size - 1) * stepX, h)
        fillPath.close()

        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(linePath, linePaint)
    }
}


// ---------------------------------------------------------------------
// Long speed history for the Period choice (1 minute ... 24 hours), like
// qBittorrent's graph. TorrentService records one sample every second
// (also while the app screen is closed or in the background) into a ring
// that covers the last 24 hours, and saves it to a file so it survives a
// restart. Nothing is recorded while the service is not running (after
// "Shut down"), so that time shows as a flat line.
// ---------------------------------------------------------------------
object SpeedHistory {
    private const val SLOT_SEC = 1
    private const val SLOTS = 86400 // 24 hours of 1-second slots
    private const val MAGIC = 0x53504832

    // Older saved file: 2-second slots (kept readable so the history that
    // was already recorded is not lost when this version is installed).
    private const val OLD_MAGIC = 0x53504831
    private const val OLD_SLOTS = 43200

    private val down = IntArray(SLOTS)
    private val up = IntArray(SLOTS)
    private var lastSlot = -1L
    private var loaded = false
    private var lastSaveMs = 0L
    private val saver = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun fileFor(context: Context) = java.io.File(context.filesDir, "speed_history.bin")

    private fun nowSlot(): Long = System.currentTimeMillis() / 1000L / SLOT_SEC

    @Synchronized
    private fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        try {
            val f = fileFor(context)
            if (!f.exists()) return
            val bytes = f.readBytes()
            val bb = java.nio.ByteBuffer.wrap(bytes)
            val magic = bb.int
            if (magic == MAGIC) {
                val last = bb.long
                if (bb.int != SLOTS) return
                if (bytes.size < 16 + SLOTS * 8) return
                for (i in 0 until SLOTS) down[i] = bb.int
                for (i in 0 until SLOTS) up[i] = bb.int
                lastSlot = last
            } else if (magic == OLD_MAGIC) {
                val lastOld = bb.long
                if (bb.int != OLD_SLOTS) return
                if (bytes.size < 16 + OLD_SLOTS * 8) return
                val od = IntArray(OLD_SLOTS)
                val ou = IntArray(OLD_SLOTS)
                for (i in 0 until OLD_SLOTS) od[i] = bb.int
                for (i in 0 until OLD_SLOTS) ou[i] = bb.int
                // Every old 2-second slot becomes two 1-second slots.
                val newLast = lastOld * 2 + 1
                var k = 0
                while (k < OLD_SLOTS) {
                    val s = lastOld - k
                    if (s < 0) break
                    val src = (s % OLD_SLOTS).toInt()
                    for (j in 0..1) {
                        val ns = s * 2 + j
                        if (ns <= newLast && ns > newLast - SLOTS) {
                            val i = (ns % SLOTS).toInt()
                            down[i] = od[src]
                            up[i] = ou[src]
                        }
                    }
                    k++
                }
                lastSlot = newLast
            }
        } catch (_: Throwable) {
            java.util.Arrays.fill(down, 0)
            java.util.Arrays.fill(up, 0)
            lastSlot = -1L
        }
    }

    // Parses the total download and upload speed (KB/s) out of the
    // detailed status text, the same way the main screen does.
    fun parseSpeedsKb(status: String): Pair<Int, Int> {
        var totalDown = 0.0
        var totalUp = 0.0
        val downRegex = Regex("\u2193\\s*([\\d.]+)\\s*(B|KB|MB|GB|TB)/s")
        val upRegex = Regex("\u2191\\s*([\\d.]+)\\s*(B|KB|MB|GB|TB)/s")
        fun toKb(v: Double, unit: String): Double = when (unit) {
            "B" -> v / 1024.0
            "KB" -> v
            "MB" -> v * 1024.0
            "GB" -> v * 1024.0 * 1024.0
            "TB" -> v * 1024.0 * 1024.0 * 1024.0
            else -> 0.0
        }
        for (line in status.lines()) {
            downRegex.find(line)?.let { m ->
                val v = m.groupValues[1].toDoubleOrNull()
                if (v != null) totalDown += toKb(v, m.groupValues[2])
            }
            upRegex.find(line)?.let { m ->
                val v = m.groupValues[1].toDoubleOrNull()
                if (v != null) totalUp += toKb(v, m.groupValues[2])
            }
        }
        return Pair(totalDown.toInt().coerceAtLeast(0), totalUp.toInt().coerceAtLeast(0))
    }

    @Synchronized
    fun record(context: Context, downKb: Int, upKb: Int) {
        ensureLoaded(context)
        val slot = maxOf(nowSlot(), lastSlot)
        if (lastSlot >= 0 && slot > lastSlot) {
            val gap = minOf(slot - lastSlot - 1, SLOTS.toLong())
            // One or two slots skipped because a timer fired a little late:
            // carry the new value over so the graph does not dip to 0.
            // A longer gap means nothing was recorded (service stopped): 0.
            val carry = gap in 1L..2L
            var k = 1L
            while (k <= gap) {
                val idx = ((lastSlot + k) % SLOTS).toInt()
                down[idx] = if (carry) downKb.coerceAtLeast(0) else 0
                up[idx] = if (carry) upKb.coerceAtLeast(0) else 0
                k++
            }
        }
        val i = (slot % SLOTS).toInt()
        down[i] = downKb.coerceAtLeast(0)
        up[i] = upKb.coerceAtLeast(0)
        lastSlot = slot

        val now = System.currentTimeMillis()
        if (now - lastSaveMs > 60_000L) {
            lastSaveMs = now
            saveInBackground(context)
        }
    }

    // Averages the last periodSec seconds into at most "points" buckets
    // (oldest first). Time with no recording counts as 0.
    @Synchronized
    fun snapshot(context: Context, periodSec: Int, points: Int): Pair<IntArray, IntArray> {
        ensureLoaded(context)
        val total = maxOf(1, periodSec / SLOT_SEC)
        val n = maxOf(2, minOf(points, total))
        val outD = IntArray(n)
        val outU = IntArray(n)
        val end = maxOf(nowSlot(), lastSlot)
        val start = end - total + 1
        for (b in 0 until n) {
            val from = start + (b.toLong() * total) / n
            val to = start + ((b + 1).toLong() * total) / n
            var sd = 0L
            var su = 0L
            var c = 0
            var s = from
            while (s < to) {
                c++
                if (lastSlot >= 0 && s <= lastSlot && s > lastSlot - SLOTS && s >= 0) {
                    val idx = (s % SLOTS).toInt()
                    sd += down[idx]
                    su += up[idx]
                }
                s++
            }
            if (c > 0) {
                outD[b] = (sd / c).toInt()
                outU[b] = (su / c).toInt()
            }
        }
        return Pair(outD, outU)
    }

    fun saveInBackground(context: Context) {
        val app = context.applicationContext
        val bytes = synchronized(this) {
            if (!loaded || lastSlot < 0) return
            val bb = java.nio.ByteBuffer.allocate(16 + SLOTS * 8)
            bb.putInt(MAGIC)
            bb.putLong(lastSlot)
            bb.putInt(SLOTS)
            for (i in 0 until SLOTS) bb.putInt(down[i])
            for (i in 0 until SLOTS) bb.putInt(up[i])
            bb.array()
        }
        try {
            saver.execute { writeFile(app, bytes) }
        } catch (_: Throwable) {
        }
    }

    // Used when the service stops: writes on the calling thread.
    fun saveNow(context: Context) {
        val app = context.applicationContext
        val bytes = synchronized(this) {
            if (!loaded || lastSlot < 0) return
            val bb = java.nio.ByteBuffer.allocate(16 + SLOTS * 8)
            bb.putInt(MAGIC)
            bb.putLong(lastSlot)
            bb.putInt(SLOTS)
            for (i in 0 until SLOTS) bb.putInt(down[i])
            for (i in 0 until SLOTS) bb.putInt(up[i])
            bb.array()
        }
        writeFile(app, bytes)
    }

    private fun writeFile(context: Context, bytes: ByteArray) {
        try {
            val f = fileFor(context)
            val tmp = java.io.File(f.parentFile, "speed_history.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
        } catch (_: Throwable) {
        }
    }
}
