package app.photonshare.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SweepGradient
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Lightweight, zero-allocation Radar canvas for ShareMe-style Wi-Fi Direct peer discovery.
 * Honors reduced-motion settings automatically (stays crisp & static if animations are disabled).
 */
class RadarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var sweepAngle = 0f
    private var pulsePhase = 0f
    private var peerCount = 0
    private var isActive = false
    private var animator: ValueAnimator? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0B1640")
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3322D3EE")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6622D3EE")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val centerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#44FFD166")
        style = Paint.Style.FILL
    }
    private val centerCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD166")
        style = Paint.Style.FILL
    }
    private val peerDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22D3EE")
        style = Paint.Style.FILL
    }
    private val peerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val sweepMatrix = Matrix()
    private var sweepShader: SweepGradient? = null
    private var lastCx = -1f
    private var lastCy = -1f

    fun setState(active: Boolean, discoveredCount: Int) {
        isActive = active
        peerCount = discoveredCount.coerceAtLeast(0)
        if (active) startSweep() else stopSweep()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (isActive) startSweep()
    }

    override fun onDetachedFromWindow() {
        stopSweep()
        super.onDetachedFromWindow()
    }

    private fun startSweep() {
        if (animator?.isRunning == true) return
        if (!ValueAnimator.areAnimatorsEnabled()) return
        animator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 2800L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                sweepAngle = va.animatedValue as Float
                pulsePhase = (sweepAngle / 360f)
                invalidate()
            }
            start()
        }
    }

    private fun stopSweep() {
        animator?.cancel()
        animator = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val maxR = min(cx, cy) - 8f
        if (maxR <= 16f) return

        // Base navy disc
        canvas.drawCircle(cx, cy, maxR, bgPaint)

        // Rotating sweep wedge
        if (sweepShader == null || cx != lastCx || cy != lastCy) {
            lastCx = cx
            lastCy = cy
            sweepShader = SweepGradient(
                cx, cy,
                intArrayOf(
                    Color.TRANSPARENT,
                    Color.TRANSPARENT,
                    Color.parseColor("#4422D3EE"),
                    Color.parseColor("#9922D3EE")
                ),
                floatArrayOf(0f, 0.72f, 0.96f, 1f)
            )
            sweepPaint.shader = sweepShader
        }
        if (isActive) {
            sweepMatrix.setRotate(sweepAngle, cx, cy)
            sweepShader?.setLocalMatrix(sweepMatrix)
            canvas.drawCircle(cx, cy, maxR, sweepPaint)

            // Expanding pulse ring
            val pr = maxR * (0.18f + 0.80f * pulsePhase)
            pulsePaint.alpha = ((1f - pulsePhase) * 140f).toInt().coerceIn(0, 140)
            canvas.drawCircle(cx, cy, pr, pulsePaint)
        }

        // Static range rings
        canvas.drawCircle(cx, cy, maxR * 0.34f, ringPaint)
        canvas.drawCircle(cx, cy, maxR * 0.66f, ringPaint)
        canvas.drawCircle(cx, cy, maxR * 0.98f, ringPaint)

        // Subtle peer blips distributed around the rings
        val shown = peerCount.coerceAtMost(8)
        for (i in 0 until shown) {
            val angleRad = Math.toRadians((i * (360.0 / shown)) - 55.0)
            val dist = maxR * if (i % 2 == 0) 0.52f else 0.76f
            val px = cx + (cos(angleRad) * dist).toFloat()
            val py = cy + (sin(angleRad) * dist).toFloat()
            canvas.drawCircle(px, py, 13f, peerDotPaint)
            canvas.drawCircle(px, py, 13f, peerRingPaint)
        }

        // Photon center beacon
        canvas.drawCircle(cx, cy, 26f, centerGlowPaint)
        canvas.drawCircle(cx, cy, 13f, centerCorePaint)
    }
}

