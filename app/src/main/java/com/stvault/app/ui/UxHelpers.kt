package com.stvault.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Build
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.graphics.Typeface
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.recyclerview.widget.RecyclerView
import com.stvault.app.R

object UxHelpers {

    const val PREF_AUTO_HIDE_SCROLL_FAB = "auto_hide_scroll_fab"
    const val PREF_HAPTIC_ENABLED = "haptic_feedback_enabled"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("st_vault_prefs", Context.MODE_PRIVATE)

    fun isAutoHideScrollFab(ctx: Context): Boolean =
        prefs(ctx).getBoolean(PREF_AUTO_HIDE_SCROLL_FAB, true)

    fun isHapticEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(PREF_HAPTIC_ENABLED, true)

    fun hapticTick(view: View?) {
        val v = view ?: return
        if (!isHapticEnabled(v.context)) return
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            HapticFeedbackConstants.CLOCK_TICK
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        v.performHapticFeedback(code)
    }

    fun hapticConfirm(view: View?) {
        val v = view ?: return
        if (!isHapticEnabled(v.context)) return
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            HapticFeedbackConstants.CONTEXT_CLICK
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        v.performHapticFeedback(code)
    }

    fun hideKeyboard(view: View?) {
        val v = view ?: return
        val imm = v.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(v.windowToken, 0)
        v.clearFocus()
    }

    fun attachAutoHideKeyboardOnScroll(rv: RecyclerView, focusProvider: () -> View?) {
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    val focused = focusProvider()
                    if (focused is EditText) {
                        hideKeyboard(focused)
                    }
                }
            }
        })
    }

    /**
     * Adds an inline clear (x) button to any EditText without altering its XML layout.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attachInlineClearButton(et: EditText) {
        val ctx = et.context
        val clearIcon: Drawable? = ContextCompat.getDrawable(ctx, android.R.drawable.ic_menu_close_clear_cancel)?.mutate()?.apply {
            val tint = ContextCompat.getColor(ctx, R.color.text_muted)
            DrawableCompat.setTint(this, tint)
            val sizePx = (16 * ctx.resources.displayMetrics.density).toInt()
            setBounds(0, 0, sizePx, sizePx)
        }
        val origDrawables = et.compoundDrawablesRelative
        val startD = origDrawables[0]
        val topD = origDrawables[1]
        val bottomD = origDrawables[3]

        fun syncIcon(hasText: Boolean) {
            val endD = if (hasText) clearIcon else null
            et.setCompoundDrawablesRelative(startD, topD, endD, bottomD)
        }

        syncIcon(!et.text.isNullOrEmpty())
        et.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                syncIcon(!s.isNullOrEmpty())
            }
        })
        et.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP && !et.text.isNullOrEmpty()) {
                val endDrawable = et.compoundDrawablesRelative[2]
                if (endDrawable != null) {
                    val hitAreaStart = et.width - et.paddingEnd - endDrawable.bounds.width() - (12 * ctx.resources.displayMetrics.density).toInt()
                    if (event.x >= hitAreaStart) {
                        hapticTick(v)
                        et.setText("")
                        return@setOnTouchListener true
                    }
                }
            }
            false
        }
    }

    /**
     * Softly highlights all occurrences of [query] in [rawText] with a day/night-aware tint.
     */
    fun highlightQuery(ctx: Context, rawText: String, query: String): CharSequence {
        val q = query.trim()
        if (q.isEmpty() || rawText.isEmpty()) return rawText
        val lower = rawText.lowercase()
        val qLower = q.lowercase()
        var idx = lower.indexOf(qLower)
        if (idx < 0) return rawText

        val isNight = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val bgColor = if (isNight) Color.parseColor("#55D9A441") else Color.parseColor("#44E5A93B")

        val sb = SpannableStringBuilder(rawText)
        var count = 0
        while (idx >= 0 && count < 80) {
            val end = (idx + qLower.length).coerceAtMost(rawText.length)
            sb.setSpan(BackgroundColorSpan(bgColor), idx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), idx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            count++
            idx = lower.indexOf(qLower, end)
        }
        return sb
    }

    /**
     * Manages auto-hide fade-in/fade-out for floating Top/Bottom scroll buttons.
     */
    class ScrollFabAutoHider(
        private val fabView: View,
        private val autoHideEnabled: () -> Boolean,
        private val hideDelayMs: Long = 2200L
    ) {
        private val hideRunnable = Runnable {
            if (!autoHideEnabled()) return@Runnable
            fabView.animate()
                .alpha(0f)
                .setDuration(220L)
                .withEndAction {
                    if (autoHideEnabled() && fabView.alpha <= 0.05f) {
                        fabView.visibility = View.GONE
                    }
                }
                .start()
        }

        fun applyInitialState() {
            fabView.removeCallbacks(hideRunnable)
            fabView.animate().cancel()
            if (autoHideEnabled()) {
                fabView.alpha = 0f
                fabView.visibility = View.GONE
            } else {
                fabView.alpha = 1f
                fabView.visibility = View.VISIBLE
            }
        }

        fun onScrolled(dy: Int) {
            if (!autoHideEnabled()) {
                if (fabView.visibility != View.VISIBLE || fabView.alpha < 1f) {
                    fabView.animate().cancel()
                    fabView.alpha = 1f
                    fabView.visibility = View.VISIBLE
                }
                return
            }
            if (kotlin.math.abs(dy) < 6) return
            fabView.removeCallbacks(hideRunnable)
            if (fabView.visibility != View.VISIBLE || fabView.alpha < 1f) {
                fabView.animate().cancel()
                fabView.visibility = View.VISIBLE
                fabView.animate().alpha(1f).setDuration(150L).start()
            }
            fabView.postDelayed(hideRunnable, hideDelayMs)
        }

        fun attachTo(rv: RecyclerView) {
            rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    this@ScrollFabAutoHider.onScrolled(dy)
                }
            })
        }
    }
}
