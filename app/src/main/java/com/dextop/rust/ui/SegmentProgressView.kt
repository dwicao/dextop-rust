package com.dextop.rust.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import org.json.JSONArray

/**
 * MDM-style multi-connection segment progress bar.
 * Draws each segment's completed range ([start, cursor)), in-flight head
 * ([cursor, reserved)), and subtle boundary ticks with zero allocations in onDraw.
 */
class SegmentProgressView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    data class SegmentBar(
        val start: Long,
        val cursor: Long,
        val reserved: Long,
        val end: Long,
        val active: Boolean,
        val receiving: Boolean
    )

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x22808080
        style = Paint.Style.FILL
    }
    private val donePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF2A78D6.toInt()
        style = Paint.Style.FILL
    }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF34C759.toInt()
        style = Paint.Style.FILL
    }
    private val waitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF59E0B.toInt()
        style = Paint.Style.FILL
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FFFFFF
        strokeWidth = 2f
    }
    private val drawRect = RectF()
    private val clipRect = RectF()

    private var totalBytes: Long = 0L
    private var segments: List<SegmentBar> = emptyList()
    private var lastRawJson: String = ""

    fun update(total: Long, segmentsJson: String) {
        if (total == totalBytes && segmentsJson == lastRawJson) return
        totalBytes = total
        lastRawJson = segmentsJson
        segments = parseSegments(segmentsJson)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f
        clipRect.set(0f, 0f, w, h)
        canvas.drawRoundRect(clipRect, r, r, trackPaint)
        val total = totalBytes
        if (total <= 0L || segments.isEmpty()) return

        for (seg in segments) {
            val s = (seg.start.toDouble() / total.toDouble()).coerceIn(0.0, 1.0).toFloat() * w
            val c = (seg.cursor.toDouble() / total.toDouble()).coerceIn(0.0, 1.0).toFloat() * w
            val res = (seg.reserved.toDouble() / total.toDouble()).coerceIn(0.0, 1.0).toFloat() * w
            if (c > s) {
                drawRect.set(s, 0f, c.coerceAtLeast(s + 1.5f).coerceAtMost(w), h)
                canvas.drawRect(drawRect, donePaint)
            }
            if (res > c) {
                drawRect.set(c, 0f, res.coerceAtLeast(c + 2f).coerceAtMost(w), h)
                canvas.drawRect(drawRect, if (seg.receiving) activePaint else waitPaint)
            } else if (seg.active && !seg.receiving) {
                drawRect.set(c, 0f, (c + 3f).coerceAtMost(w), h)
                canvas.drawRect(drawRect, waitPaint)
            }
            if (s > 1f) {
                canvas.drawLine(s, 0f, s, h, tickPaint)
            }
        }
    }

    internal companion object {
        internal fun parseSegments(json: String): List<SegmentBar> {
            if (json.isBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(json)
                ArrayList<SegmentBar>(arr.length()).apply {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val start = o.optLong("start", 0L)
                        val end = o.optLong("end", 0L)
                        if (end <= start) continue
                        add(
                            SegmentBar(
                                start = start,
                                cursor = o.optLong("cursor", start),
                                reserved = o.optLong("reserved", start),
                                end = end,
                                active = o.optBoolean("active", false),
                                receiving = o.optBoolean("receiving", false)
                            )
                        )
                    }
                }
            }.getOrDefault(emptyList())
        }
    }
}
