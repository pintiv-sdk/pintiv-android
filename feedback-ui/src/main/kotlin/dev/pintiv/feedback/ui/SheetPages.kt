package dev.pintiv.feedback.ui

import android.annotation.SuppressLint
import android.content.Context
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.pintiv.feedback.PintivTheme

/** The success sheet: a check in a tonal circle, the thanks and a line under it. */
@SuppressLint("ViewConstructor")
internal class SuccessView(
    context: Context,
    theme: PintivTheme,
    titleRes: Int = dev.pintiv.feedback.ui.R.string.pintiv_success_title,
    bodyRes: Int = dev.pintiv.feedback.ui.R.string.pintiv_success_body,
) : LinearLayout(context) {
    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(24), dp(8), dp(24), dp(24))
        val badge = FrameLayout(context).apply {
            background = rounded(theme.primaryContainer, dpF(36f))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        badge.addView(
            ImageView(context).apply { setImageDrawable(IconDrawable(context, Icon.CHECK, 24f, theme.onPrimaryContainer)) },
            FrameLayout.LayoutParams(dp(24), dp(18), Gravity.CENTER),
        )
        addView(badge, LayoutParams(dp(72), dp(72)).apply { bottomMargin = dp(24) })
        addView(TextView(context).apply {
            setText(titleRes)
            style(Type.HEADLINE_SMALL, theme.onSurface)
            gravity = Gravity.CENTER
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(16) })
        addView(TextView(context).apply {
            setText(bodyRes)
            style(Type.BODY_MEDIUM, theme.onSurfaceVariant)
            gravity = Gravity.CENTER
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(24) })
    }
}

/**
 * The sign-in sheet for updates: Google, "or", the email field, "Email me a code", "Not now" and the
 * footer; then the code step in the same style (not drawn in the design). The methods come from the config's
 * `signIn.methods`; Apple is never shown on Android.
 */
@SuppressLint("ViewConstructor")
internal class SignInView(
    context: Context,
    private val theme: PintivTheme,
    methods: List<SignInMethod>,
    private val callbacks: Callbacks,
) : LinearLayout(context) {
    interface Callbacks {
        fun onGoogle()
        fun onEmail(email: String)
        fun onCode(email: String, code: String)
        fun onNotNow()
        fun onOtherEmail()
    }

    enum class Step { CHOOSE, CODE }

    private val title = TextView(context)
    private val body = TextView(context)
    private val google: PintivButton = PintivButton(context, theme, ButtonKind.OUTLINED, dev.pintiv.feedback.ui.R.string.pintiv_signin_google, 56, Type.LABEL_BUTTON)
    private val divider = LinearLayout(context)
    private val fieldLabel = TextView(context)
    val field = EditText(context).also { BrandingEnvironment.tintField(it, theme) }
    private val errorText = TextView(context)
    val primary = PintivButton(context, theme, ButtonKind.FILLED, dev.pintiv.feedback.ui.R.string.pintiv_signin_email_code, 56, Type.LABEL_BUTTON)
    private val other = PintivButton(context, theme, ButtonKind.TEXT, dev.pintiv.feedback.ui.R.string.pintiv_signin_other_email)
    val notNow = PintivButton(context, theme, ButtonKind.TEXT, dev.pintiv.feedback.ui.R.string.pintiv_signin_not_now)
    private val footer = TextView(context)
    private val hasGoogle = SignInMethod.GOOGLE in methods
    private val hasEmail = SignInMethod.EMAIL in methods
    private var step = Step.CHOOSE
    private var email = ""
    private var busy = false

    init {
        orientation = VERTICAL
        setPadding(dp(24), 0, dp(24), 0)
        title.style(Type.TITLE_LARGE, theme.onSurface)
        if (android.os.Build.VERSION.SDK_INT >= 28) title.isAccessibilityHeading = true
        addView(title, lp().apply { bottomMargin = dp(16) })
        body.style(Type.BODY_MEDIUM, theme.onSurfaceVariant)
        addView(body, lp().apply { bottomMargin = dp(16) })
        google.setOnClickListener {
            safely("google") {
                if (!busy) {
                    setBusy(true, google = true)
                    callbacks.onGoogle()
                }
            }
        }
        addView(google, lp().apply { bottomMargin = dp(8) })
        buildDivider()
        fieldLabel.apply {
            style(Type.BODY_SMALL, theme.onSurfaceVariant)
            setPadding(dp(4), 0, dp(4), 0)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(fieldLabel, lp().apply { bottomMargin = dp(4) })
        field.apply {
            style(Type.BODY_LARGE, theme.onSurface)
            setHintTextColor(theme.onSurfaceVariant)
            setSingleLine(true)
            minHeight = dp(56)
            gravity = Gravity.CENTER_VERTICAL
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), rounded(theme.surface, dpF(4f), theme.primary, dp(2)))
                addState(intArrayOf(), rounded(theme.surface, dpF(4f), theme.outline, dp(1)))
            }
            setPadding(dp(16), 0, dp(16), 0)
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_DONE) {
                    safely("submit") { submit() }
                    true
                } else {
                    false
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    safely("sign in field") {
                        if (errorText.visibility == VISIBLE) errorText.visibility = GONE
                        refreshPrimary()
                    }
                }
            })
        }
        addView(field, lp())
        errorText.apply {
            style(Type.BODY_SMALL, theme.onErrorContainer)
            setPadding(dp(16), dp(4), dp(16), 0)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
            visibility = GONE
        }
        addView(errorText, lp())
        primary.setOnClickListener { safely("submit") { submit() } }
        addView(primary, lp().apply { topMargin = dp(16) })
        other.setOnClickListener { safely("other email") { if (!busy) callbacks.onOtherEmail() } }
        addView(other, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(8) })
        notNow.setOnClickListener { safely("not now") { callbacks.onNotNow() } }
        addView(notNow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(8) })
        footer.apply {
            setText(dev.pintiv.feedback.ui.R.string.pintiv_signin_footer)
            style(Type.BODY_SMALL, theme.onSurfaceVariant)
        }
        addView(footer, lp().apply { topMargin = dp(16); bottomMargin = dp(8) })
        show(Step.CHOOSE, "")
    }

    private fun lp() = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

    private fun buildDivider() {
        divider.apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(40) }
        fun line() = View(context).apply { setBackgroundColor(theme.outlineVariant); importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
        divider.addView(line(), LayoutParams(0, dp(1), 1f))
        divider.addView(TextView(context).apply {
            setText(dev.pintiv.feedback.ui.R.string.pintiv_signin_or)
            style(Type.LABEL_MEDIUM, theme.onSurfaceVariant)
            setPadding(dp(24), 0, dp(24), 0)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        divider.addView(line(), LayoutParams(0, dp(1), 1f))
        addView(divider, lp().apply { bottomMargin = dp(8) })
    }

    val currentStep: Step get() = step

    /** "Continue with Google" (debug API's control lookup). */
    val googleButton: View get() = google

    /** Shows a step. [email] is the address the code went to (shown on screen only, never logged). */
    fun show(s: Step, email: String) {
        step = s
        this.email = email
        busy = false
        google.isEnabled = true
        google.setText(dev.pintiv.feedback.ui.R.string.pintiv_signin_google)
        field.isEnabled = true
        errorText.visibility = GONE
        field.text = null
        if (s == Step.CHOOSE) {
            title.setText(dev.pintiv.feedback.ui.R.string.pintiv_signin_title)
            body.setText(dev.pintiv.feedback.ui.R.string.pintiv_signin_body)
            google.visibility = if (hasGoogle) VISIBLE else GONE
            divider.visibility = if (hasGoogle && hasEmail) VISIBLE else GONE
            val emailVisibility = if (hasEmail) VISIBLE else GONE
            fieldLabel.visibility = emailVisibility
            field.visibility = emailVisibility
            primary.visibility = emailVisibility
            fieldLabel.setText(dev.pintiv.feedback.ui.R.string.pintiv_signin_email_label)
            field.setHint(dev.pintiv.feedback.ui.R.string.pintiv_signin_email_hint)
            field.contentDescription = null
            field.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            field.filters = arrayOf(InputFilter.LengthFilter(320))
            if (android.os.Build.VERSION.SDK_INT >= 26) field.setAutofillHints(View.AUTOFILL_HINT_EMAIL_ADDRESS)
            primary.setText(dev.pintiv.feedback.ui.R.string.pintiv_signin_email_code)
            other.visibility = GONE
        } else {
            title.setText(dev.pintiv.feedback.ui.R.string.pintiv_signin_code_title)
            body.text = context.getString(dev.pintiv.feedback.ui.R.string.pintiv_signin_code_body, email)
            google.visibility = GONE
            divider.visibility = GONE
            fieldLabel.visibility = VISIBLE
            field.visibility = VISIBLE
            primary.visibility = VISIBLE
            fieldLabel.setText(dev.pintiv.feedback.ui.R.string.pintiv_signin_code_label)
            field.hint = "000000"
            field.inputType = InputType.TYPE_CLASS_NUMBER
            field.filters = arrayOf(InputFilter.LengthFilter(SignInInput.CODE_LENGTH))
            if (android.os.Build.VERSION.SDK_INT >= 26) field.setAutofillHints("smsOTPCode")
            primary.setText(dev.pintiv.feedback.ui.R.string.pintiv_signin_verify)
            other.visibility = VISIBLE
        }
        field.setAccessibilityDelegate(object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                safely("sign in field accessibility") {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    AccessibilityHint.apply(info, (host as? android.widget.TextView)?.text, fieldLabel.text)
                }
            }
        })
        refreshPrimary()
    }

    private fun refreshPrimary() {
        val text = field.text?.toString() ?: ""
        primary.isEnabled = !busy && when (step) {
            Step.CHOOSE -> text.isNotBlank()
            Step.CODE -> SignInInput.normalizeCode(text).length == SignInInput.CODE_LENGTH
        }
    }

    private fun submit() {
        if (busy) return
        val text = field.text?.toString()?.trim() ?: ""
        when (step) {
            Step.CHOOSE -> {
                if (!SignInInput.isPlausibleEmail(text)) {
                    showError(dev.pintiv.feedback.ui.R.string.pintiv_signin_error_email)
                    return
                }
                setBusy(true)
                callbacks.onEmail(text)
            }
            Step.CODE -> {
                val code = SignInInput.normalizeCode(text)
                if (code.length != SignInInput.CODE_LENGTH) return
                setBusy(true)
                callbacks.onCode(email, code)
            }
        }
    }

    /** Shows a request in progress on the button that started it ([google], else the email or code button). */
    fun setBusy(b: Boolean, google: Boolean = false) {
        busy = b
        primary.setText(
            when {
                b && !google -> dev.pintiv.feedback.ui.R.string.pintiv_signin_working
                step == Step.CHOOSE -> dev.pintiv.feedback.ui.R.string.pintiv_signin_email_code
                else -> dev.pintiv.feedback.ui.R.string.pintiv_signin_verify
            },
        )
        this.google.setText(if (b && google) dev.pintiv.feedback.ui.R.string.pintiv_signin_working else dev.pintiv.feedback.ui.R.string.pintiv_signin_google)
        this.google.isEnabled = !b
        field.isEnabled = !b
        refreshPrimary()
    }

    fun showError(res: Int) {
        setBusy(false)
        errorText.setText(res)
        errorText.visibility = VISIBLE
    }
}
