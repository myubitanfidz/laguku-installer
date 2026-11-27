package com.laguku.installer.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.provider.Settings
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import androidx.core.graphics.ColorUtils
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
    private var ambientTintColor: Int? = null
    private val backdropView: View = View(context).apply {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setBackgroundColor(Color.argb(48, 255, 255, 255))
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
            }
        }
        clipToOutline = true
    }

    init {
        setWillNotDraw(false)
        clipToPadding = false
        elevation = 10f * density
        addView(backdropView, 0, LayoutParams(0, 0))
        applyTransparencyProfile()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (backdropView.parent === this && measuredWidth > 0 && measuredHeight > 0) {
            backdropView.measure(
                MeasureSpec.makeMeasureSpec(measuredWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY)
            )
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (backdropView.parent === this) {
            backdropView.layout(0, 0, right - left, bottom - top)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        boundsRect.set(0f, 0f, w.toFloat(), h.toFloat())
        val halfStroke = rimStrokePx * 0.5f
        rimRect.set(halfStroke, halfStroke, w - halfStroke, h - halfStroke)

        clipPath.reset()
        clipPath.addRoundRect(boundsRect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
        updateShaders(w, h)
    }

    fun setAmbientTintColor(color: Int?) {
        if (ambientTintColor == color) return
        ambientTintColor = color
        if (width > 0 && height > 0) {
            updateShaders(width, height)
        }
        invalidate()
    }

    private fun updateShaders(w: Int, h: Int) {
        val tintBase = ambientTintColor ?: Color.rgb(94, 158, 255)
        // 135-degree directional specular rim highlight (top-left bright -> ambient tint -> bottom-right subtle)
        rimPaint.shader = LinearGradient(
            0f,
            0f,
            w.toFloat(),
            h.toFloat(),
            intArrayOf(
                Color.argb(145, 255, 255, 255),
                Color.argb(46, 255, 255, 255),
                ColorUtils.setAlphaComponent(tintBase, if (ambientTintColor != null) 115 else 24),
                Color.argb(85, 255, 255, 255)
            ),
            floatArrayOf(0f, 0.35f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )

        val glowAlpha = if (ambientTintColor != null) 44 else 26
        val glowColor = if (ambientTintColor != null) tintBase else Color.WHITE
        innerGlowPaint.shader = LinearGradient(
            0f,
            0f,
            w.toFloat(),
            h.toFloat(),
            intArrayOf(
                ColorUtils.setAlphaComponent(glowColor, glowAlpha),
                ColorUtils.setAlphaComponent(glowColor, 0)
            ),
            floatArrayOf(0f, 0.62f),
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            backdropView.setRenderEffect(
                if (highContrast) null else RenderEffect.createBlurEffect(16f, 16f, Shader.TileMode.CLAMP)
            )
        }
        backdropView.visibility = if (highContrast) GONE else VISIBLE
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
