package com.handmotion.ai.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.util.AttributeSet
import android.view.View
import com.handmotion.ai.ml.LandmarkPoint
import kotlin.math.min

/**
 * Draws the real-time 21-landmark hand skeleton on top of the camera preview.
 * Used by the Gesture Studio ("show a real-time hand skeleton") and the Testing Lab.
 *
 * Landmarks are normalized (0..1); the view scales them to its own size, flipping the
 * Y axis so the drawing matches what the user sees in the (mirrored) preview.
 */
class HandSkeletonView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    /** MediaPipe hand bones (pairs of landmark indices). */
    private val bones = listOf(
        0 to 1, 1 to 2, 2 to 3, 3 to 4,          // thumb
        0 to 5, 5 to 6, 6 to 7, 7 to 8,          // index
        5 to 9, 9 to 10, 10 to 11, 11 to 12,     // middle
        9 to 13, 13 to 14, 14 to 15, 15 to 16,   // ring
        13 to 17, 0 to 17, 17 to 18, 18 to 19, 19 to 20 // pinky + palm
    )

    private val tips = setOf(4, 8, 12, 16, 20)

    private val bonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
        color = Color.parseColor("#4F8CFF")
    }
    private val jointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#FFFFFF")
    }
    private val tipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#FFD166")
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f
        color = Color.parseColor("#FF6B6B")
        alpha = 140
    }

    private var landmarks: List<LandmarkPoint>? = null
    private val trail = ArrayList<PointF>()
    private var showTrail = true
    private var accent = Color.parseColor("#4F8CFF")

    fun setHand(frame: List<LandmarkPoint>?) {
        landmarks = frame
        if (frame != null) {
            val w = frame[0]
            val p = PointF(w.x, w.y)
            if (trail.isEmpty() || p.x != trail.last().x || p.y != trail.last().y) {
                trail.add(p)
                if (trail.size > 60) trail.removeAt(0)
            }
        } else {
            trail.clear()
        }
        invalidate()
    }

    fun setAccent(color: Int) {
        accent = color
        bonePaint.color = color
        invalidate()
    }

    fun setShowTrail(v: Boolean) {
        showTrail = v
        if (!v) trail.clear()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val lm = landmarks ?: return
        if (lm.size != 21) return

        val scale = min(width, height).toFloat()
        val offX = (width - scale) / 2f
        val offY = (height - scale) / 2f
        fun px(i: Int) = PointF(offX + lm[i].x * scale, offY + (1f - lm[i].y) * scale)

        if (showTrail && trail.size > 1) {
            for (i in 1 until trail.size) {
                val a = trail[i - 1]; val b = trail[i]
                canvas.drawLine(offX + a.x * scale, offY + (1f - a.y) * scale,
                    offX + b.x * scale, offY + (1f - b.y) * scale, trailPaint)
            }
        }

        for ((a, b) in bones) {
            val pa = px(a); val pb = px(b)
            canvas.drawLine(pa.x, pa.y, pb.x, pb.y, bonePaint)
        }
        for (i in 0 until 21) {
            val p = px(i)
            val r = if (i in tips) 14f else 8f
            canvas.drawCircle(p.x, p.y, r, if (i in tips) tipPaint else jointPaint)
        }
    }
}
