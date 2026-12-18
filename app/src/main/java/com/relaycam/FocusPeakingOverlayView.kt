package com.relaycam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import android.widget.FrameLayout
import android.os.SystemClock
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Draws edge pixels over the local preview only. It is an independent VideoTrack sink. */
class FocusPeakingOverlayView(context: Context) : View(context), VideoSink {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    @Volatile private var enabled = false
    @Volatile private var edgeBitmap: Bitmap? = null
    @Volatile private var lastFrameAt = 0L
    @Volatile private var lastFrameTimestampNs = 0L
    @Volatile private var warning: String? = null
    private val destination = Rect()

    init {
        layoutParams = FrameLayout.LayoutParams(-1, -1)
        isClickable = false
        contentDescription = "Focus peaking overlay"
    }

    fun toggle(): Boolean {
        enabled = !enabled
        warning = null
        if (!enabled) edgeBitmap = null
        postInvalidate()
        return enabled
    }

    override fun onFrame(frame: VideoFrame) {
        if (!enabled) return
        val start = SystemClock.elapsedRealtime()
        val frameIntervalMs = if (lastFrameTimestampNs == 0L) 0L else (frame.timestampNs - lastFrameTimestampNs) / 1_000_000
        lastFrameTimestampNs = frame.timestampNs
        val buffer = frame.buffer.toI420() ?: return
        try {
            val width = min(320, buffer.width)
            val height = max(1, width * buffer.height / buffer.width)
            val yPlane = buffer.dataY
            val stride = buffer.strideY
            val scaleX = buffer.width.toFloat() / width
            val scaleY = buffer.height.toFloat() / height
            val pixels = IntArray(width * height)
            for (y in 1 until height - 1) for (x in 1 until width - 1) {
                val sourceX = (x * scaleX).toInt()
                val sourceY = (y * scaleY).toInt()
                val index = sourceY * stride + sourceX
                val center = yPlane.get(index).toInt() and 0xff
                val right = yPlane.get(index + max(1, scaleX.toInt())).toInt() and 0xff
                val below = yPlane.get(index + max(1, scaleY.toInt()) * stride).toInt() and 0xff
                if (abs(center - right) + abs(center - below) >= 38) pixels[y * width + x] = Color.argb(225, 45, 255, 80)
            }
            val elapsed = SystemClock.elapsedRealtime() - start
            if (frameIntervalMs > 0 && elapsed >= frameIntervalMs) {
                edgeBitmap = null
                warning = "Focus peaking paused: preview processing is too slow."
                lastFrameAt = SystemClock.elapsedRealtime()
            } else {
                edgeBitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
                warning = null
                lastFrameAt = SystemClock.elapsedRealtime()
            }
        } finally {
            buffer.release()
        }
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!enabled) return
        val age = SystemClock.elapsedRealtime() - lastFrameAt
        val stale = lastFrameAt == 0L || age > 500
        val bitmap = edgeBitmap
        if (!stale && warning == null && bitmap != null) {
            destination.set(0, 0, width, height)
            canvas.drawBitmap(bitmap, null, destination, paint)
            postInvalidateDelayed(250)
            return
        }
        val message = warning ?: if (stale) "Focus peaking paused: preview frames are not current." else null
        if (message != null) {
            paint.color = Color.WHITE
            paint.textSize = 14f * resources.displayMetrics.density
            val padding = 8f * resources.displayMetrics.density
            val textWidth = paint.measureText(message)
            canvas.drawRoundRect(padding, height - 40f * resources.displayMetrics.density, textWidth + padding * 3, height - padding, 6f, 6f, Paint().apply { color = 0xff7f1d1d.toInt() })
            canvas.drawText(message, padding * 2, height - 17f * resources.displayMetrics.density, paint)
            postInvalidateDelayed(250)
        }
    }
}
