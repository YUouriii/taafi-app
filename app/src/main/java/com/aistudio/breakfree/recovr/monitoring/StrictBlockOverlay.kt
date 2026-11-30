package com.aistudio.breakfree.recovr.monitoring

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.CountDownTimer
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.aistudio.breakfree.recovr.R
import com.aistudio.breakfree.recovr.localization.Translations
import com.aistudio.breakfree.recovr.model.AppLanguage
import kotlin.math.roundToInt

/**
 * The hard-block screen.
 *
 * Unlike the step-back reminder, this window is **focusable and full screen**: it covers
 * the flagged page completely and swallows taps, so the content cannot be watched while
 * the block is up. It has one action, and that action only becomes available after a
 * short breathing countdown — long enough to interrupt the impulse, short enough that it
 * never feels like a trap.
 *
 * The window is owned by the accessibility service, so the service also hides it the
 * moment the user leaves the flagged app (for example with the Home button).
 *
 * All methods must be called on the main thread.
 */
class StrictBlockOverlayController(private val context: Context) {

    private val windowManager: WindowManager? =
        context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager

    private var overlayView: StrictBlockOverlayView? = null
    private var timer: CountDownTimer? = null
    private var isAttached = false

    val isShowing: Boolean get() = isAttached

    /**
     * Covers the screen and starts the breathing countdown.
     *
     * @param onStepBack invoked after the user taps the button (or immediately when the
     *   overlay permission is missing, in which case the caller should just leave the app).
     * @return true when the window is on screen.
     */
    fun show(
        language: AppLanguage,
        countdownSeconds: Int = BREATHE_SECONDS,
        onStepBack: () -> Unit
    ): Boolean {
        if (isAttached) return true
        val wm = windowManager ?: return false

        if (!OverlayPermission.isGranted(context)) {
            // Without the overlay there is nothing to cover the page with. Leaving the
            // app is still a block, so the caller's action runs immediately.
            Log.d(TAG, "Overlay permission missing; leaving the app instead of covering it")
            onStepBack()
            return false
        }

        val view = StrictBlockOverlayView(context)
        view.render(language)
        view.onStepBack = {
            // Post so the window is not removed from inside its own click dispatch.
            view.post {
                hide()
                onStepBack()
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            // Focusable and touchable on purpose: this window is the block.
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            android.graphics.PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        }

        return try {
            wm.addView(view, params)
            overlayView = view
            isAttached = true
            view.alpha = 0f
            view.animate().alpha(1f).setDuration(140L).start()
            startCountdown(view, countdownSeconds)
            true
        } catch (e: RuntimeException) {
            Log.e(TAG, "Could not attach the block screen", e)
            onStepBack()
            false
        }
    }

    private fun startCountdown(view: StrictBlockOverlayView, seconds: Int) {
        timer?.cancel()
        if (seconds <= 0) {
            view.setRemainingSeconds(0)
            return
        }
        view.setRemainingSeconds(seconds)
        timer = object : CountDownTimer(seconds * 1000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                view.setRemainingSeconds(((millisUntilFinished + 999L) / 1000L).toInt())
            }

            override fun onFinish() {
                view.setRemainingSeconds(0)
            }
        }.start()
    }

    /** Removes the block. Safe to call when nothing is attached, and safe twice. */
    fun hide() {
        timer?.cancel()
        timer = null
        val view = overlayView ?: return
        overlayView = null
        if (!isAttached) return
        isAttached = false
        try {
            windowManager?.removeViewImmediate(view)
        } catch (e: IllegalArgumentException) {
            Log.d(TAG, "Block screen was already detached")
        } catch (e: RuntimeException) {
            Log.w(TAG, "Failed to remove the block screen cleanly", e)
        }
    }

    /** Called from the service's onDestroy/onInterrupt: never leave a window behind. */
    fun destroy() = hide()

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    companion object {
        private const val TAG = "StrictBlockOverlay"

        /** Seconds the breathing circle runs before the exit button unlocks. */
        const val BREATHE_SECONDS = 15
    }
}

/**
 * Full-screen, non-dismissible block. Plain views for the same reason as the reminder
 * card: it lives in an accessibility-service window with no Compose lifecycle owner.
 */
@SuppressLint("ClickableViewAccessibility", "ViewConstructor")
class StrictBlockOverlayView(context: Context) : LinearLayout(context) {

    private val titleView: TextView
    private val bodyView: TextView
    private val footerView: TextView
    private val countdownView: TextView
    private val actionButton: TextView
    private val ringView: BreathingRingView
    private var renderedLanguage: AppLanguage? = null

    var onStepBack: (() -> Unit)? = null

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(28f), dp(32f), dp(28f), dp(32f))
        background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(BACKGROUND_TOP, BACKGROUND_BOTTOM)
        )
        // Consume every touch that lands on the block, including the empty space.
        setOnTouchListener { _, _ -> true }
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true

        val icon = ImageView(context).apply {
            setImageResource(R.drawable.ic_stat_shield)
            setColorFilter(SOFT_CORAL, PorterDuff.Mode.SRC_IN)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(icon, LinearLayout.LayoutParams(dp(64f), dp(64f)))

        titleView = TextView(context).apply {
            setTextColor(TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 25f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setLineSpacing(dp(2f).toFloat(), 1f)
        }
        addView(
            titleView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(22f) }
        )

        bodyView = TextView(context).apply {
            setTextColor(TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setLineSpacing(dp(4f).toFloat(), 1f)
        }
        addView(
            bodyView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14f) }
        )

        val ring = BreathingRingView(context)
        ringView = ring
        addView(
            ring,
            LinearLayout.LayoutParams(dp(168f), dp(168f)).apply { topMargin = dp(28f) }
        )

        countdownView = TextView(context).apply {
            setTextColor(TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        addView(
            countdownView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10f) }
        )

        actionButton = TextView(context).apply {
            setTextColor(ON_CORAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(dp(26f), dp(15f), dp(26f), dp(15f))
            background = GradientDrawable().apply {
                cornerRadius = dpf(50f)
                setColor(SOFT_CORAL)
            }
            isClickable = true
            isFocusable = true
            alpha = DISABLED_ALPHA
            isEnabled = false
            setOnClickListener { onStepBack?.invoke() }
        }
        addView(
            actionButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(26f) }
        )

        footerView = TextView(context).apply {
            setTextColor(TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setLineSpacing(dp(2f).toFloat(), 1f)
        }
        addView(
            footerView,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18f) }
        )
    }

    fun render(language: AppLanguage) {
        if (language == renderedLanguage) return
        renderedLanguage = language
        layoutDirection =
            if (language.isRtl) LAYOUT_DIRECTION_RTL else LAYOUT_DIRECTION_LTR
        titleView.text = Translations.t("block_title", language)
        bodyView.text = Translations.t("block_body", language)
        footerView.text = Translations.t("block_footer", language)
        actionButton.text = Translations.t("block_step_back", language)
        countdownView.text = Translations.t("block_breathe", language)
        ringView.setLabel(Translations.t("block_breathe_word", language))
    }

    /** 0 unlocks the exit button; anything above shows the remaining breath count. */
    fun setRemainingSeconds(seconds: Int) {
        val language = renderedLanguage ?: AppLanguage.ENGLISH
        if (seconds <= 0) {
            countdownView.text = Translations.t("block_ready", language)
            actionButton.isEnabled = true
            actionButton.alpha = 1f
        } else {
            countdownView.text =
                "${Translations.t("block_breathe", language)} · ${seconds}s"
            actionButton.isEnabled = false
            actionButton.alpha = DISABLED_ALPHA
        }
    }

    /** Swallow Back and Volume keys so the block cannot be dismissed with hardware keys. */
    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        val code = event?.keyCode
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) return true
        return super.dispatchKeyEvent(event)
    }

    private fun dp(value: Float): Int = dpf(value).roundToInt()
    private fun dpf(value: Float): Float = value * resources.displayMetrics.density

    private companion object {
        const val DISABLED_ALPHA = 0.35f
    }
}

/**
 * A slow 4s-in / 4s-out circle: a physical pacing cue for the urge-surfing pause, drawn
 * without any Compose dependency.
 */
private class BreathingRingView(context: Context) : View(context) {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = RING_FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = RING_STROKE
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 2f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = TEXT_SECONDARY
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            12.5f,
            resources.displayMetrics
        )
    }
    private val rect = RectF()
    private var scale = 0.62f
    private var animator: ValueAnimator? = null
    private var label: String = "Breathe"

    fun setLabel(text: String) {
        if (text == label) return
        label = text
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator = ValueAnimator.ofFloat(0.62f, 1f).apply {
            duration = 4000L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener {
                scale = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val maxRadius = minOf(width, height) / 2f - 4f
        val radius = maxRadius * scale

        rect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        canvas.drawOval(rect, fillPaint)
        canvas.drawOval(rect, strokePaint)
        canvas.drawText(label, cx, cy + labelPaint.textSize / 3f, labelPaint)
    }
}

// Mirrors ui/theme/Color.kt so the block screen matches the app.
private val BACKGROUND_TOP = 0xFF0A1410.toInt()
private val BACKGROUND_BOTTOM = 0xFF050806.toInt()
private val TEXT_PRIMARY = 0xFFEDF6F1.toInt()
private val TEXT_SECONDARY = 0xFFA8BDB3.toInt()
private val TEXT_MUTED = 0xFF7E9389.toInt()
private val SOFT_CORAL = 0xFFFB7185.toInt()
private val ON_CORAL = 0xFF050806.toInt()
private val RING_FILL = 0x22FB7185
private val RING_STROKE = 0x66FB7185
