package com.autocast.player.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.autocast.player.R
import com.autocast.player.databinding.ViewSpotlightTooltipBinding

class SpotlightTourView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    data class TourStep(
        val title: String,
        val body: String,
        val targetProvider: () -> View?,
        val onBeforeShow: (() -> Unit)? = null,
        val cornerRadiusDp: Float = 20f
    )

    private val dp = resources.displayMetrics.density
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC000000.toInt()
    }
    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * dp
        color = 0xCCFFFFFF.toInt()
    }

    private val tooltipBinding: ViewSpotlightTooltipBinding
    private val holeRect = RectF()
    private val animStartRect = RectF()
    private val animTargetRect = RectF()
    private var holeRadiusPx: Float = 20f * dp
    private var hasHole: Boolean = false
    private var holeAnimator: ValueAnimator? = null

    private var steps: List<TourStep> = emptyList()
    private var currentIndex: Int = 0
    private var onCompleteCallback: (() -> Unit)? = null

    private var topInsetPx: Int = 0
    private var bottomInsetPx: Int = 0

    init {
        setWillNotDraw(false)
        isClickable = true
        isFocusable = true

        tooltipBinding = ViewSpotlightTooltipBinding.inflate(LayoutInflater.from(context), this, false)
        val lp = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            val hMargin = (16 * dp).toInt()
            marginStart = hMargin
            marginEnd = hMargin
        }
        addView(tooltipBinding.root, lp)

        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            topInsetPx = bars.top
            bottomInsetPx = bars.bottom
            if (visibility == View.VISIBLE && hasHole) {
                positionTooltip()
            }
            insets
        }

        tooltipBinding.btnTourSkip.setOnClickListener {
            dismiss(notifyComplete = true)
        }
        tooltipBinding.btnTourPrev.setOnClickListener {
            if (currentIndex > 0) {
                showStep(currentIndex - 1)
            }
        }
        tooltipBinding.btnTourNext.setOnClickListener {
            if (currentIndex < steps.lastIndex) {
                showStep(currentIndex + 1)
            } else {
                dismiss(notifyComplete = true)
            }
        }
    }

    fun start(tourSteps: List<TourStep>, onComplete: () -> Unit) {
        if (tourSteps.isEmpty()) {
            onComplete()
            return
        }
        steps = tourSteps
        onCompleteCallback = onComplete
        hasHole = false
        alpha = 0f
        visibility = View.VISIBLE
        ViewCompat.requestApplyInsets(this)
        animate().cancel()
        animate().alpha(1f).setDuration(180L).start()
        rebuildDots()
        showStep(0)
    }

    fun dismiss(notifyComplete: Boolean = true) {
        holeAnimator?.cancel()
        holeAnimator = null
        animate().cancel()
        val cb = onCompleteCallback
        onCompleteCallback = null
        animate()
            .alpha(0f)
            .setDuration(160L)
            .withEndAction {
                visibility = View.GONE
                alpha = 1f
                hasHole = false
                if (notifyComplete) {
                    cb?.invoke()
                }
            }
            .start()
    }

    private fun showStep(index: Int) {
        val step = steps.getOrNull(index) ?: return
        currentIndex = index

        tooltipBinding.tvTourStep.text =
            context.getString(R.string.onboarding_step_format, index + 1, steps.size)
        tooltipBinding.tvTourTitle.text = step.title
        tooltipBinding.tvTourBody.text = step.body

        val isFirst = index == 0
        val isLast = index == steps.lastIndex
        tooltipBinding.btnTourPrev.visibility = if (isFirst) View.GONE else View.VISIBLE
        tooltipBinding.btnTourNext.setText(if (isLast) R.string.btn_get_started else R.string.btn_next)
        updateDots()

        step.onBeforeShow?.invoke()
        post {
            postDelayed({
                if (visibility != View.VISIBLE || currentIndex != index) return@postDelayed
                measureAndFocusTarget(step)
            }, 60L)
        }
    }

    private fun measureAndFocusTarget(step: TourStep) {
        val target = step.targetProvider()
        if (target == null || target.width <= 0 || target.height <= 0 || !target.isShown) {
            hasHole = false
            invalidate()
            positionTooltip()
            return
        }

        val overlayLoc = IntArray(2)
        val targetLoc = IntArray(2)
        getLocationInWindow(overlayLoc)
        target.getLocationInWindow(targetLoc)

        val pad = 6f * dp
        val left = (targetLoc[0] - overlayLoc[0]) - pad
        val top = (targetLoc[1] - overlayLoc[1]) - pad
        val right = left + target.width + pad * 2f
        val bottom = top + target.height + pad * 2f
        val targetRect = RectF(
            left.coerceAtLeast(4f * dp),
            top.coerceAtLeast(4f * dp),
            right.coerceAtMost(width - 4f * dp),
            bottom.coerceAtMost(height - 4f * dp)
        )
        holeRadiusPx = step.cornerRadiusDp * dp

        holeAnimator?.cancel()
        if (!hasHole) {
            holeRect.set(targetRect)
            hasHole = true
            invalidate()
            positionTooltip(animate = false)
        } else {
            animStartRect.set(holeRect)
            animTargetRect.set(targetRect)
            holeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 220L
                interpolator = DecelerateInterpolator()
                addUpdateListener { va ->
                    val t = va.animatedValue as Float
                    holeRect.set(
                        lerp(animStartRect.left, animTargetRect.left, t),
                        lerp(animStartRect.top, animTargetRect.top, t),
                        lerp(animStartRect.right, animTargetRect.right, t),
                        lerp(animStartRect.bottom, animTargetRect.bottom, t)
                    )
                    invalidate()
                }
                start()
            }
            tooltipBinding.root.post { positionTooltip(targetRect) }
        }
    }

    private fun positionTooltip(overrideHole: RectF? = null, animate: Boolean = true) {
        val card = tooltipBinding.root
        val parentW = width
        val parentH = height
        if (parentW <= 0 || parentH <= 0) return

        val hMargin = (16 * dp).toInt()
        val widthSpec = MeasureSpec.makeMeasureSpec(
            (parentW - hMargin * 2).coerceAtLeast(0),
            MeasureSpec.EXACTLY
        )
        val heightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        card.measure(widthSpec, heightSpec)
        val cardH = card.measuredHeight

        val gap = 14f * dp
        val safeTop = topInsetPx + 14f * dp
        val safeBottom = parentH - bottomInsetPx - 14f * dp
        val rect = overrideHole ?: holeRect

        val targetY = if (!hasHole) {
            ((safeTop + safeBottom) / 2f) - cardH / 2f
        } else {
            val spaceBelow = safeBottom - (rect.bottom + gap)
            val spaceAbove = (rect.top - gap) - safeTop
            when {
                spaceBelow >= cardH -> rect.bottom + gap
                spaceAbove >= cardH -> rect.top - gap - cardH
                spaceBelow >= spaceAbove -> safeBottom - cardH
                else -> safeTop
            }
        }

        val clampedY = targetY.coerceIn(safeTop, (safeBottom - cardH).coerceAtLeast(safeTop))
        card.animate().cancel()
        if (animate) {
            card.animate().translationY(clampedY).setDuration(180L).setInterpolator(DecelerateInterpolator()).start()
        } else {
            card.translationY = clampedY
        }
    }

    private fun rebuildDots() {
        val container = tooltipBinding.tourDotsContainer
        container.removeAllViews()
        repeat(steps.size) { idx ->
            val dot = View(context).apply {
                setBackgroundResource(R.drawable.bg_dot_circle)
                layoutParams = LinearLayout.LayoutParams(
                    (7 * dp).toInt(),
                    (7 * dp).toInt()
                ).apply {
                    marginEnd = if (idx < steps.lastIndex) (6 * dp).toInt() else 0
                }
            }
            container.addView(dot)
        }
        updateDots()
    }

    private fun updateDots() {
        val container = tooltipBinding.tourDotsContainer
        val activeColor = ContextCompat.getColor(context, R.color.accent_bg)
        val inactiveColor = ContextCompat.getColor(context, R.color.track_bg)
        for (i in 0 until container.childCount) {
            val dot = container.getChildAt(i)
            val active = i == currentIndex
            dot.backgroundTintList = ColorStateList.valueOf(if (active) activeColor else inactiveColor)
            val lp = dot.layoutParams as ViewGroup.LayoutParams
            lp.width = ((if (active) 18 else 7) * dp).toInt()
            lp.height = (7 * dp).toInt()
            dot.layoutParams = lp
        }
    }

    override fun onDraw(canvas: Canvas) {
        val layer = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
        if (hasHole && holeRect.width() > 0f && holeRect.height() > 0f) {
            canvas.drawRoundRect(holeRect, holeRadiusPx, holeRadiusPx, clearPaint)
            canvas.drawRoundRect(holeRect, holeRadiusPx, holeRadiusPx, borderPaint)
        }
        canvas.restoreToCount(layer)
        super.onDraw(canvas)
    }

    override fun onDetachedFromWindow() {
        holeAnimator?.cancel()
        holeAnimator = null
        super.onDetachedFromWindow()
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}
