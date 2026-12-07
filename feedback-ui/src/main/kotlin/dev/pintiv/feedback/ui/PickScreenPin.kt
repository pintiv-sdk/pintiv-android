package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme
import dev.pintiv.feedback.core.pintivExcludedFromCapture
import java.lang.ref.WeakReference

/**
 * The pick-a-screen pin's window (frame 47:1931): the floating button's pin and a hint bubble ("Go to the screen you
 * mean, then tap here", with ✕), at the bottom end of the resumed activity, in a small panel window excluded from
 * capture. The window is only as big as the pin and the hint, and doesn't take focus or outside touches, so the app
 * underneath keeps working (its own dialogs and sheets can be closed, and the person can navigate). It follows the
 * resumed activity: [EntryFlow] detaches it when the activity pauses and attaches it to the next. Main thread only.
 */
internal object PickScreenPin {
    /** Two small windows (the hint, and the pin), so the app takes every touch around them. */
    private class Attached(
        val activity: WeakReference<Activity>,
        val wm: WindowManager,
        val hintRoot: View,
        val pinRoot: View,
        val pin: View,
        val close: View,
    )

    private var attached: Attached? = null

    val isShowing: Boolean get() = attached != null

    /** The activity it's attached to, or null. */
    val activity: Activity? get() = attached?.activity?.get()

    /**
     * Attaches the pin to [activity] (once its window has a token; else [recheck] runs after its first layout).
     * [onTap] and [onClose] run on the main thread.
     */
    fun show(activity: Activity, theme: PintivTheme, palette: ChooserPalette, recheck: () -> Unit, onTap: () -> Unit, onClose: () -> Unit) {
        val current = attached
        if (current != null) {
            if (current.activity.get() === activity) return
            detach()
        }
        if (activity.isFinishing || activity.isDestroyed) return
        val decor = activity.window?.peekDecorView() ?: return
        if (decor.windowToken == null) {
            decor.post { safely("pick pin") { if (attached == null) recheck() } }
            return
        }
        try {
            attach(activity, decor, theme, palette, onTap, onClose)
        } catch (t: Throwable) {
            UiLog.w("pick pin failed: ${t.javaClass.simpleName}")
            detach()
        }
    }

    fun detach() {
        val a = attached ?: return
        attached = null
        for (v in listOf(a.pinRoot, a.hintRoot)) {
            try {
                if (v.isAttachedToWindow || v.parent != null) a.wm.removeViewImmediate(v)
            } catch (_: Throwable) {
            }
        }
    }

    /** Reads [text] to TalkBack from the pin's window, when it's attached. */
    fun announce(text: String) {
        try {
            attached?.pinRoot?.announceForAccessibility(text)
        } catch (_: Throwable) {
        }
    }

    /** The on-screen center of "pickPin" or "pickClose", for the debug API; null when not shown. */
    fun controlCenterOnScreen(name: String): IntArray? {
        val a = attached ?: return null
        val v = when (name) {
            "pickPin" -> a.pin
            "pickClose" -> a.close
            else -> return null
        }
        if (!v.isAttachedToWindow || v.width == 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return intArrayOf(loc[0] + v.width / 2, loc[1] + v.height / 2)
    }

    private fun attach(activity: Activity, decor: View, theme: PintivTheme, palette: ChooserPalette, onTap: () -> Unit, onClose: () -> Unit) {
        val ctx: Context = activity
        val density = ctx.resources.displayMetrics.density
        val rtl = ctx.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val safe = SafeInsets.of(decor.rootWindowInsets)
        val layout = PickPinLayout(density, rtl, safe.left, safe.right, safe.bottom)

        // The pin's window: the 52 × 56 dp pin and room for its shadow, nothing more.
        val pinRoot = FrameLayout(ctx).apply {
            pintivExcludedFromCapture = true
            clipChildren = false
            clipToPadding = false
            setPadding(layout.pinPad, layout.pinPad, layout.pinPad, layout.pinPad)
        }
        val pin = FloatingButton.ButtonView(ctx, theme.primary, theme.onPrimary, R.string.pintiv_pick_pin_description)
        pin.setOnClickListener { safely("pick pin") { onTap() } }
        pinRoot.addView(pin, FrameLayout.LayoutParams(ctx.dp(52), ctx.dp(56)))

        // The hint's window (frame 47:2007): inverse surface, 12 dp corners, the text and a 28 dp ✕ in a 48 dp target,
        // then the pointer over the pin's middle.
        val hintRoot = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            pintivExcludedFromCapture = true
            clipChildren = false
            clipToPadding = false
        }
        val hint = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(palette.hint, ctx.dpF(12f))
            setPadding(ctx.dp(14), 0, 0, 0)
        }
        hint.addView(TextView(ctx).apply {
            setText(R.string.pintiv_pick_hint)
            style(Type.LABEL_LARGE, palette.onHint)
            maxWidth = ctx.dp(200)
            setPadding(0, ctx.dp(10), 0, ctx.dp(10))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val close = FrameLayout(ctx).apply {
            val inset = ctx.dp(10)
            val circle = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(withAlpha(palette.onHint, 0.14f)) }
            background = ripple(InsetDrawable(circle, inset), InsetDrawable(GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.BLACK) }, inset), withAlpha(palette.onHint, 0.2f))
            isClickable = true
            isFocusable = true
            contentDescription = ctx.getString(R.string.pintiv_pick_close_description)
            setOnClickListener { safely("pick pin close") { onClose() } }
        }
        close.addView(ImageView(ctx).apply {
            setImageDrawable(IconDrawable(ctx, Icon.CLOSE, 10f, palette.onHint))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(ctx.dp(10), ctx.dp(10), Gravity.CENTER))
        hint.addView(close, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
        hintRoot.addView(hint, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        hintRoot.addView(PointerView(ctx, palette.hint), LinearLayout.LayoutParams(ctx.dp(14), ctx.dp(8)).apply {
            marginEnd = (ctx.dp(52) - ctx.dp(14)) / 2
        })

        val wm = activity.windowManager
        fun params(x: Int, y: Int, title: String) = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            token = decor.windowToken
            // WindowManager doesn't resolve START/END: the side is absolute, mirrored in right-to-left layouts.
            gravity = layout.gravity
            this.x = x
            this.y = y
            this.title = title
            windowAnimations = 0
        }
        val a = Attached(WeakReference(activity), wm, hintRoot, pinRoot, pin, close)
        attached = a
        wm.addView(pinRoot, params(layout.pinX, layout.pinY, "pintiv pick"))
        wm.addView(hintRoot, params(layout.hintX, layout.hintY, "pintiv pick hint"))
    }


    /** The hint's pointer: a small triangle pointing down at the pin. */
    @SuppressLint("ViewConstructor")
    private class PointerView(context: Context, color: Int) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }
        private val path = Path()

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            path.reset()
            path.moveTo(0f, 0f); path.lineTo(w.toFloat(), 0f); path.lineTo(w / 2f, h.toFloat()); path.close()
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawPath(path, paint)
        }
    }
}

/**
 * Where the pick-a-screen pin's two windows go, in pixels from the bottom and the end side (absolute gravity: right,
 * or left in right-to-left layouts), inside the safe area: the pin 16 dp from the side and 96 dp up (clear of an 80 dp
 * bottom navigation bar, as frame 3 draws it), and the hint 6 dp above the pin, its end edge on the pin's. Pure, for
 * the JVM tests.
 */
internal class PickPinLayout(private val density: Float, rtl: Boolean, safeLeft: Int, safeRight: Int, safeBottom: Int) {
    private fun dp(v: Int): Int = Math.round(v * density)

    /** Room for the pin's shadow inside its window. */
    val pinPad: Int = dp(12)

    val gravity: Int = android.view.Gravity.BOTTOM or if (rtl) android.view.Gravity.LEFT else android.view.Gravity.RIGHT

    private val side = if (rtl) safeLeft else safeRight

    val pinX: Int = side + dp(SIDE_DP) - pinPad
    val pinY: Int = safeBottom + dp(PIN_BOTTOM_DP) - pinPad

    val hintX: Int = side + dp(SIDE_DP)
    val hintY: Int = safeBottom + dp(PIN_BOTTOM_DP) + dp(PIN_HEIGHT_DP) + dp(HINT_GAP_DP)

    companion object {
        const val SIDE_DP: Int = 16
        const val PIN_BOTTOM_DP: Int = 96
        const val PIN_HEIGHT_DP: Int = 56
        const val HINT_GAP_DP: Int = 6
    }
}
