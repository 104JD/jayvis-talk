package com.jayvis.talk.ui

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import com.jayvis.talk.core.AssistantState

/**
 * Calm, joyful breathing sun/orb with a vivid core and soft pastel halo.
 * Pulses gently (~5 seconds per breath) and transitions smoothly across states.
 */
class BreathingOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var breathPhase = 0f
    private var currentState = AssistantState.IDLE

    private var coreStartColor = Color.parseColor("#FF8A00")
    private var coreEndColor = Color.parseColor("#FFD60A")
    private var haloInnerColor = Color.parseColor("#FFB38A")
    private var haloOuterColor = Color.parseColor("#FFE08A")

    private val argbEvaluator = ArgbEvaluator()
    private var colorAnimator: ValueAnimator? = null

    private val outerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val midHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val facePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 7f
    }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val smileRect = RectF()

    private val breathAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2600L // ~5.2 seconds per full calm breath
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        interpolator = AccelerateDecelerateInterpolator()
        addUpdateListener { anim ->
            breathPhase = anim.animatedValue as Float
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!breathAnimator.isStarted) breathAnimator.start()
    }

    override fun onDetachedFromWindow() {
        breathAnimator.cancel()
        colorAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    fun setAssistantState(state: AssistantState) {
        if (state == currentState) return
        currentState = state

        val (targetCore1, targetCore2, targetHalo1, targetHalo2) = when (state) {
            AssistantState.LISTENING -> Quad(
                Color.parseColor("#00C2D1"), // Vivid turquoise
                Color.parseColor("#2BD96B"), // Leaf green pop
                Color.parseColor("#7FD8E8"), // Sky aqua pastel
                Color.parseColor("#8FE3C8")  // Mint pastel
            )
            AssistantState.THINKING -> Quad(
                Color.parseColor("#FFD60A"), // Sunshine yellow
                Color.parseColor("#FF8A00"), // Warm sunrise edge
                Color.parseColor("#FFE08A"), // Butter yellow pastel
                Color.parseColor("#C8B6FF")  // Lavender pastel
            )
            AssistantState.SPEAKING, AssistantState.REMINDER_SPEAKING -> Quad(
                Color.parseColor("#FF8A00"), // Sunrise orange
                Color.parseColor("#FF4F81"), // Hot coral pink
                Color.parseColor("#FFB38A"), // Peach pastel
                Color.parseColor("#FF8FA3")  // Soft coral pastel
            )
            AssistantState.WAKE_LISTENING, AssistantState.IDLE, AssistantState.ERROR -> Quad(
                Color.parseColor("#FF8A00"), // Sunrise orange
                Color.parseColor("#FFD60A"), // Sunshine yellow
                Color.parseColor("#FFB38A"), // Peach pastel
                Color.parseColor("#FFE08A")  // Butter yellow pastel
            )
        }

        val startC1 = coreStartColor
        val startC2 = coreEndColor
        val startH1 = haloInnerColor
        val startH2 = haloOuterColor

        colorAnimator?.cancel()
        colorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 650L
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                coreStartColor = argbEvaluator.evaluate(f, startC1, targetCore1) as Int
                coreEndColor = argbEvaluator.evaluate(f, startC2, targetCore2) as Int
                haloInnerColor = argbEvaluator.evaluate(f, startH1, targetHalo1) as Int
                haloOuterColor = argbEvaluator.evaluate(f, startH2, targetHalo2) as Int
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val maxRadius = (minOf(width, height) / 2f) * 0.94f
        if (maxRadius <= 0f) return

        val outerR = maxRadius * (0.86f + 0.14f * breathPhase)
        val midR = maxRadius * (0.68f + 0.10f * breathPhase)
        val coreR = maxRadius * (0.48f + 0.05f * breathPhase)

        // Outer soft pastel glow
        outerHaloPaint.shader = RadialGradient(
            cx, cy, outerR,
            intArrayOf(
                withAlpha(haloOuterColor, 120),
                withAlpha(haloOuterColor, 48),
                Color.TRANSPARENT
            ),
            floatArrayOf(0.45f, 0.78f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, outerR, outerHaloPaint)

        // Middle pastel halo
        midHaloPaint.shader = RadialGradient(
            cx, cy, midR,
            intArrayOf(
                withAlpha(haloInnerColor, 195),
                withAlpha(haloInnerColor, 95),
                Color.TRANSPARENT
            ),
            floatArrayOf(0.4f, 0.8f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, midR, midHaloPaint)

        // Vivid sun core
        corePaint.shader = RadialGradient(
            cx - coreR * 0.22f,
            cy - coreR * 0.22f,
            coreR * 1.25f,
            intArrayOf(coreEndColor, coreStartColor),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, coreR, corePaint)

        // Gentle smiling face inside the sun core for warm feel-good vibes
        val eyeOffsetX = coreR * 0.25f
        val eyeOffsetY = coreR * 0.12f
        val eyeRadius = (coreR * 0.075f).coerceAtLeast(5f)
        canvas.drawCircle(cx - eyeOffsetX, cy - eyeOffsetY, eyeRadius, eyePaint)
        canvas.drawCircle(cx + eyeOffsetX, cy - eyeOffsetY, eyeRadius, eyePaint)

        facePaint.strokeWidth = (coreR * 0.07f).coerceAtLeast(5f)
        val smileW = coreR * 0.34f
        val smileH = coreR * 0.24f
        smileRect.set(cx - smileW, cy - smileH * 0.1f, cx + smileW, cy + smileH * 1.25f)
        canvas.drawArc(smileRect, 18f, 144f, false, facePaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }

    private data class Quad(val a: Int, val b: Int, val c: Int, val d: Int)
}
