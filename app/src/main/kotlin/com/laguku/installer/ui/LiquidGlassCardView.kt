package com.laguku.installer.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.provider.Settings
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce

/**
 * Apple Liquid Glass elevated container with 135-degree directional rim light,
 * zero-allocation drawing, and composite-only `SpringAnimation` progress rendering.
 */
class LiquidGlassCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val cornerRadiusPx = 22f * density
    private val rimStrokePx = 1.25f * density

    private val boundsRect = RectF()
    private val rimRect = RectF()
    private val clipPath = Path()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = rimStrokePx
    }

    private val innerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private var springProgressBar: View? = null
    private var progressSpring: SpringAnimation? = null

    init {
        setWillNotDraw(false)
        clipToPadding = false
        elevation = 10f * density
        applyTransparencyProfile()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        boundsRect.set(0f, 0f, w.toFloat(), h.toFloat())
        val halfStroke = rimStrokePx * 0.5f
        rimRect.set(halfStroke, halfStroke, w - halfStroke, h - halfStroke)

        clipPath.reset()
        clipPath.addRoundRect(boundsRect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)

        // 135-degree directional specular rim highlight (top-left bright -> bottom-right subtle)
        rimPaint.shader = LinearGradient(
            0f,
            0f,
            w.toFloat(),
            h.toFloat(),
            intArrayOf(
                Color.argb(145, 255, 255, 255),
                Color.argb(46, 255, 255, 255),
                Color.argb(18, 94, 158, 255),
                Color.argb(85, 255, 255, 255)
            ),
            floatArrayOf(0f, 0.35f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )

        innerGlowPaint.shader = LinearGradient(
            0f,
            0f,
            w.toFloat(),
            h.toFloat(),
            intArrayOf(
                Color.argb(26, 255, 255, 255),
                Color.argb(0, 255, 255, 255)
            ),
            floatArrayOf(0f, 0.55f),
            Shader.TileMode.CLAMP
        )
    }

    override fun dispatchDraw(canvas: Canvas) {
        val save = canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRoundRect(boundsRect, cornerRadiusPx, cornerRadiusPx, fillPaint)
        canvas.drawRoundRect(boundsRect, cornerRadiusPx, cornerRadiusPx, innerGlowPaint)
        super.dispatchDraw(canvas)
        canvas.drawRoundRect(rimRect, cornerRadiusPx, cornerRadiusPx, rimPaint)
        canvas.restoreToCount(save)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isClickable && !isReducedMotionEnabled()) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    animate().scaleX(0.985f).scaleY(0.985f).setDuration(90L).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
                }
            }
        }
        return super.onTouchEvent(event)
    }

    /**
     * Binds a progress fill view whose `scaleX` (0f..1f) is animated via `SpringAnimation`
     * on the composite-only `scaleX` property so frame budgets stay flat.
     */
    fun attachProgressFillView(fillView: View) {
        springProgressBar = fillView
        fillView.pivotX = 0f
        progressSpring = SpringAnimation(fillView, DynamicAnimation.SCALE_X, 0f).apply {
            spring.stiffness = SpringForce.STIFFNESS_LOW
            spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
        }
    }

    fun setProgressFraction(fraction: Float, animateSpring: Boolean = true) {
        val target = fraction.coerceIn(0f, 1f)
        val fillView = springProgressBar ?: return
        fillView.pivotX = 0f

        if (!animateSpring || isReducedMotionEnabled()) {
            progressSpring?.cancel()
            fillView.scaleX = target
            return
        }

        val spring = progressSpring ?: return
        spring.animateToFinalPosition(target)
    }

    private fun applyTransparencyProfile() {
        val highContrast = runCatching {
            Settings.Secure.getInt(context.contentResolver, "high_text_contrast_enabled", 0) == 1
        }.getOrDefault(false)
        // Standard dark Liquid Glass (#CC1D1D20) vs high-contrast opaque floor (~92% alpha)
        fillPaint.color = if (highContrast) {
            Color.argb(235, 29, 29, 32)
        } else {
            Color.argb(204, 29, 29, 32)
        }
    }

    private fun isReducedMotionEnabled(): Boolean {
        val scale = runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            )
        }.getOrDefault(1f)
        return scale == 0f
    }
}
