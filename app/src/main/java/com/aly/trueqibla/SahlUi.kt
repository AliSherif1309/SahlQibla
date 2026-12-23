package com.aly.trueqibla

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.aly.typography.ArabicFonts

/**
 * Sahl UI kit: pure platform Views only (no AndroidX / Material). Dialogs and bottom sheets are plain
 * [Dialog]s drawn with [GradientDrawable] / [RippleDrawable] in Sahl emerald and gold. Every generated
 * window is registered with [ArabicFonts] so the bundled Thmanyah Arabic typography applies.
 */
object SahlUi {
    const val EMERALD_DEEP = 0xFF0B5D4B.toInt()
    const val EMERALD = 0xFF127A52.toInt()
    const val EMERALD_LIGHT = 0xFF3CC88F.toInt()
    const val GOLD = 0xFFD4AF37.toInt()

    /** Light/dark surface and ink tokens. */
    class Palette(val dark: Boolean) {
        val bg = if (dark) 0xFF091E18.toInt() else 0xFFF4F1EA.toInt()
        val surface = if (dark) 0xFF0E2A22.toInt() else 0xFFFFFFFF.toInt()
        val ink = if (dark) 0xFFE9EEEB.toInt() else 0xFF1D2421.toInt()
        val muted = if (dark) 0xFF9AA7A1.toInt() else 0xFF68716C.toInt()
        val ring = if (dark) 0xFF1D3D33.toInt() else 0xFFD9D4C8.toInt()
        val green = if (dark) 0xFF1FD199.toInt() else EMERALD
        val greenSoft = if (dark) 0xFF12352A.toInt() else 0xFFE2F2EA.toInt()
        val gold = 0xFFE5BC54.toInt()
        val goldSoft = if (dark) 0xFF2E2612.toInt() else 0xFFFFF4D6.toInt()
        val orange = if (dark) 0xFFE5BC54.toInt() else 0xFFB5621A.toInt()
        val orangeSoft = if (dark) 0xFF2E2612.toInt() else 0xFFFBEEDD.toInt()
        val red = if (dark) 0xFFE5534B.toInt() else 0xFFB23A3A.toInt()
        val redSoft = if (dark) 0xFF381B1B.toInt() else 0xFFF8E3E3.toInt()
    }

    /** Status tones for [statusPill]. */
    enum class Tone { READY, WARN, ERROR, NEUTRAL }

    /** One dialog button. */
    class Action(
        val label: String,
        val primary: Boolean = false,
        val dismiss: Boolean = true,
        val onClick: () -> Unit = {}
    )

    // ------------------------------------------------------------------ preferences-derived state

    /** In-app language override first, then the system locale. */
    fun isArabic(ctx: Context): Boolean {
        val saved = ctx.getSharedPreferences("qibla", Context.MODE_PRIVATE).getString("lang", null)
        return if (saved != null) saved == "ar" else ctx.resources.configuration.locales[0].language == "ar"
    }

    fun isDark(ctx: Context): Boolean = when (ctx.getSharedPreferences("qibla", Context.MODE_PRIVATE).getString("theme", "system")) {
        "dark" -> true
        "light" -> false
        else -> (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    fun palette(ctx: Context) = Palette(isDark(ctx))

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    // ------------------------------------------------------------------ drawables

    fun shape(fill: Int, radiusPx: Int, strokePx: Int = 0, stroke: Int = Color.TRANSPARENT) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radiusPx.toFloat()
        if (strokePx > 0) setStroke(strokePx, stroke)
    }

    fun ripple(content: Drawable?, color: Int, radiusPx: Int): Drawable {
        val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = radiusPx.toFloat() }
        val rippleColor = Color.argb(48, Color.red(color), Color.green(color), Color.blue(color))
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    // ------------------------------------------------------------------ building blocks

    fun label(ctx: Context, text: CharSequence, p: Palette, sizeSp: Float = 14f, bold: Boolean = false, color: Int = p.ink) =
        TextView(ctx).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setLineSpacing(0f, 1.15f)
        }

    /** Emerald primary or subtle secondary pill button. */
    fun pillButton(ctx: Context, text: String, primary: Boolean, p: Palette, onClick: () -> Unit): TextView {
        val r = dp(ctx, 22)
        return TextView(ctx).apply {
            this.text = text
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(if (primary) Color.WHITE else p.green)
            minHeight = dp(ctx, 44)
            setPadding(dp(ctx, 18), dp(ctx, 10), dp(ctx, 18), dp(ctx, 10))
            background = ripple(
                if (primary) shape(if (p.dark) EMERALD else EMERALD_DEEP, r)
                else shape(Color.TRANSPARENT, r, dp(ctx, 1), p.ring),
                if (primary) Color.WHITE else p.green, r
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    /**
     * Single-line status pill. WRAP_CONTENT width, never ellipsized or wrapped: pair it with a text column
     * laid out as `LayoutParams(0, WRAP_CONTENT, 1f)` so the column shrinks instead of the pill.
     */
    fun statusPill(ctx: Context, text: String, tone: Tone, p: Palette): TextView {
        val (fg, bg) = when (tone) {
            Tone.READY -> p.green to p.greenSoft
            Tone.WARN -> p.orange to p.orangeSoft
            Tone.ERROR -> p.red to p.redSoft
            Tone.NEUTRAL -> p.muted to p.bg
        }
        return TextView(ctx).apply {
            this.text = text
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(fg)
            gravity = Gravity.CENTER
            isSingleLine = true
            maxLines = 1
            ellipsize = null
            setPadding(dp(ctx, 12), dp(ctx, 5), dp(ctx, 12), dp(ctx, 5))
            background = shape(bg, dp(ctx, 14), dp(ctx, 1), fg)
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        }
    }

    /** Custom pill toggle row (replaces the stock Switch): text column + pill track with a sliding knob. */
    class SahlToggleRow(
        ctx: Context,
        private val p: Palette,
        title: String,
        desc: String?,
        checked: Boolean,
        private val onChange: (Boolean) -> Unit
    ) : LinearLayout(ctx) {
        private val track = FrameLayout(ctx)
        private val knob = View(ctx)
        var isOn: Boolean = checked
            private set

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
            val col = LinearLayout(ctx).apply { orientation = VERTICAL }
            col.addView(label(ctx, title, p, 15f, bold = true))
            if (!desc.isNullOrBlank()) col.addView(label(ctx, desc, p, 13f, color = p.muted).apply { setPadding(0, dp(ctx, 3), 0, 0) })
            addView(col, LayoutParams(0, WRAP_CONTENT, 1f))
            track.addView(knob, FrameLayout.LayoutParams(dp(ctx, 20), dp(ctx, 20)).apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                marginStart = dp(ctx, 3); marginEnd = dp(ctx, 3)
            })
            addView(track, LayoutParams(dp(ctx, 46), dp(ctx, 26)).apply { marginStart = dp(ctx, 12) })
            isClickable = true
            isFocusable = true
            contentDescription = title
            setOnClickListener { set(!isOn, true) }
            render()
        }

        fun set(on: Boolean, notify: Boolean = false) {
            if (on == isOn && !notify) return
            isOn = on
            render()
            if (notify) onChange(on)
        }

        private fun render() {
            val c = context
            track.background = shape(if (isOn) (if (p.dark) EMERALD else EMERALD_DEEP) else p.ring, dp(c, 13))
            knob.background = shape(if (isOn) Color.WHITE else p.muted, dp(c, 10))
            (knob.layoutParams as FrameLayout.LayoutParams).gravity =
                Gravity.CENTER_VERTICAL or (if (isOn) Gravity.END else Gravity.START)
            knob.requestLayout()
            background = ripple(shape(if (isOn) p.greenSoft else Color.TRANSPARENT, dp(c, 12), dp(c, 1), if (isOn) p.green else p.ring), p.green, dp(c, 12))
            if (Build.VERSION.SDK_INT >= 30) {
                stateDescription = if (isArabic(c)) (if (isOn) "مُفعّل" else "متوقف") else (if (isOn) "On" else "Off")
            }
        }
    }

    fun toggleRow(ctx: Context, p: Palette, title: String, desc: String?, checked: Boolean, onChange: (Boolean) -> Unit) =
        SahlToggleRow(ctx, p, title, desc, checked, onChange)

    // ------------------------------------------------------------------ windows

    private class MaxHeightScrollView(ctx: Context, private val maxPx: Int) : ScrollView(ctx) {
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(maxPx, MeasureSpec.AT_MOST))
        }
    }

    private fun bottomInsetPadding(view: View, extraBottomPx: Int) {
        view.setOnApplyWindowInsetsListener { v, insets ->
            val bottom = if (Build.VERSION.SDK_INT >= 30) {
                insets.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.ime()).bottom
            } else {
                @Suppress("DEPRECATION") insets.systemWindowInsetBottom
            }
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, extraBottomPx + bottom)
            insets
        }
        view.requestApplyInsets()
    }

    private fun actionsRow(ctx: Context, dialog: Dialog, actions: List<Action>, p: Palette): View {
        val stack = actions.size > 2
        val row = LinearLayout(ctx).apply { orientation = if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL }
        actions.forEachIndexed { i, a ->
            val b = pillButton(ctx, a.label, a.primary, p) {
                if (a.dismiss) dialog.dismiss()
                a.onClick()
            }
            val lp = if (stack) LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { if (i > 0) topMargin = dp(ctx, 8) }
            else LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = dp(ctx, 8) }
            row.addView(b, lp)
        }
        return row
    }

    private fun baseDialog(activity: Activity): Dialog = Dialog(activity).apply {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window?.apply {
            setBackgroundDrawable(shape(Color.TRANSPARENT, 0))
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    private fun finish(dialog: Dialog, root: View, ar: Boolean, bottom: Boolean, ctx: Context) {
        root.layoutDirection = if (ar) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        dialog.setContentView(root)
        dialog.window?.apply {
            val dm = ctx.resources.displayMetrics
            val w = if (bottom) MATCH_PARENT else minOf((dm.widthPixels * 0.92f).toInt(), dp(ctx, 440))
            setLayout(w, WRAP_CONTENT)
            setGravity(if (bottom) Gravity.BOTTOM else Gravity.CENTER)
        }
        ArabicFonts.watch(dialog.window)
    }

    /** Centered Sahl dialog with title, optional message / custom content and pill actions. */
    fun sahlDialog(
        activity: Activity,
        title: String,
        message: CharSequence? = null,
        content: View? = null,
        actions: List<Action> = listOf(Action(if (isArabic(activity)) "حسنًا" else "OK", primary = true)),
        onDismiss: (() -> Unit)? = null
    ): Dialog {
        val ar = isArabic(activity)
        val p = palette(activity)
        val dialog = baseDialog(activity)
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20), dp(activity, 20), dp(activity, 20), dp(activity, 16))
            background = shape(p.surface, dp(activity, 24), dp(activity, 1), p.ring)
        }
        card.addView(label(activity, title, p, 19f, bold = true))
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        if (!message.isNullOrEmpty()) body.addView(label(activity, message, p, 14.5f).apply { setPadding(0, dp(activity, 10), 0, 0) })
        if (content != null) body.addView(content, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(activity, 10) })
        val maxH = (activity.resources.displayMetrics.heightPixels * 0.62f).toInt()
        card.addView(MaxHeightScrollView(activity, maxH).apply { addView(body) }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        if (actions.isNotEmpty()) card.addView(actionsRow(activity, dialog, actions, p),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(activity, 16) })
        if (onDismiss != null) dialog.setOnDismissListener { onDismiss() }
        finish(dialog, card, ar, false, activity)
        dialog.show()
        return dialog
    }

    /**
     * Bottom sheet with a drag handle. The content sits in a [ScrollView]; the sheet bottom is padded with
     * the navigation-bar (and keyboard) insets so nothing hides behind system UI.
     */
    fun sahlBottomSheet(
        activity: Activity,
        title: String,
        content: View,
        actions: List<Action> = emptyList(),
        onDismiss: (() -> Unit)? = null
    ): Dialog {
        val ar = isArabic(activity)
        val p = palette(activity)
        val dialog = baseDialog(activity)
        val top = dp(activity, 26).toFloat()
        val sheet = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val base = dp(activity, 16)
            setPadding(dp(activity, 18), dp(activity, 10), dp(activity, 18), base)
            background = GradientDrawable().apply {
                setColor(p.surface)
                cornerRadii = floatArrayOf(top, top, top, top, 0f, 0f, 0f, 0f)
                setStroke(dp(activity, 1), p.ring)
            }
        }
        sheet.addView(View(activity).apply { background = shape(p.ring, dp(activity, 3)) },
            LinearLayout.LayoutParams(dp(activity, 40), dp(activity, 5)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(activity, 10) })
        sheet.addView(label(activity, title, p, 19f, bold = true).apply { setPadding(dp(activity, 2), 0, dp(activity, 2), dp(activity, 8)) })
        val maxH = (activity.resources.displayMetrics.heightPixels * 0.78f).toInt()
        sheet.addView(MaxHeightScrollView(activity, maxH).apply { isFillViewport = false; addView(content) },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        if (actions.isNotEmpty()) sheet.addView(actionsRow(activity, dialog, actions, p),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(activity, 12) })
        bottomInsetPadding(sheet, dp(activity, 16))
        if (onDismiss != null) dialog.setOnDismissListener { onDismiss() }
        finish(dialog, sheet, ar, true, activity)
        dialog.show()
        return dialog
    }

    /** Re-register an inflated tree (e.g. rebuilt sheet content) with the Arabic typography watcher. */
    fun watch(root: View) { ArabicFonts.watchRoot(root) }
}
