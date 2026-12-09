package dev.navframe.app

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.*

/** Small dark-theme building blocks shared by the settings, places and information dialogs. */
class Ui(private val context: Context) {
    companion object {
        const val SURFACE = 0xFF17212D.toInt()
        const val ACCENT = 0xFFB5EADA.toInt()
        const val ACCENT_STRONG = 0xFF50D5B6.toInt()
        const val ON_ACCENT = 0xFF0D191C.toInt()
        const val TEXT_SECONDARY = 0xFFA9B6C2.toInt()
        const val DIVIDER = 0x33FFFFFF
        const val CHIP = 0xFF24333F.toInt()
    }

    fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun pressable(normal: Int, pressed: Int, radius: Int) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), rounded(pressed, radius))
        addState(intArrayOf(), rounded(normal, radius))
    }

    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    fun row() = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

    /** Standard padded body for a dialog; wrap in a ScrollView with [scroll]. */
    fun body() = column().apply { setPadding(dp(20), dp(4), dp(20), dp(8)) }
    fun scroll(content: View) = ScrollView(context).apply { addView(content) }

    /** Dialog with the shared rounded dark surface. The caller decides how to show it. */
    fun dialog(title: String, content: View, closeLabel: String = "Cerrar"): AlertDialog =
        AlertDialog.Builder(context).setTitle(title).setView(scroll(content)).setPositiveButton(closeLabel, null).create().also { dialog ->
            dialog.window?.setBackgroundDrawable(rounded(SURFACE, 24))
        }

    fun sectionHeader(text: String) = TextView(context).apply {
        this.text = text.uppercase(java.util.Locale("es", "ES")); textSize = 12f; setTextColor(ACCENT); letterSpacing = 0.08f
        typeface = android.graphics.Typeface.DEFAULT_BOLD; setPadding(dp(2), dp(20), 0, dp(4))
        if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
    }
    fun caption(text: String, size: Float = 12f) = TextView(context).apply { this.text = text; textSize = size; setTextColor(TEXT_SECONDARY); setPadding(dp(2), dp(4), dp(2), dp(4)) }
    fun divider() = View(context).apply { setBackgroundColor(DIVIDER); layoutParams = LinearLayout.LayoutParams(-1, 1) }

    private fun texts(title: String, subtitle: String?): LinearLayout = column().apply {
        addView(TextView(context).apply { text = title; textSize = 16f; setTextColor(Color.WHITE) })
        if (!subtitle.isNullOrBlank()) addView(TextView(context).apply { text = subtitle; textSize = 13f; setTextColor(TEXT_SECONDARY); setPadding(0, dp(2), 0, 0) })
    }
    private fun rowBackground() = pressable(0x00000000, 0x22FFFFFF, 12)

    /** Left-aligned title with optional secondary line and a trailing value or chevron. */
    fun settingRow(title: String, subtitle: String? = null, value: String? = "›", description: String? = null, onClick: () -> Unit): LinearLayout = row().apply {
        minimumHeight = dp(56); setPadding(dp(4), dp(8), dp(4), dp(8)); background = rowBackground(); isClickable = true; isFocusable = true
        contentDescription = description ?: listOfNotNull(title, subtitle).joinToString(". ")
        addView(texts(title, subtitle), LinearLayout.LayoutParams(0, -2, 1f))
        if (value != null) addView(TextView(context).apply { text = value; textSize = if (value == "›") 22f else 14f; setTextColor(if (value == "›") TEXT_SECONDARY else ACCENT); setPadding(dp(12), 0, dp(4), 0) })
        setOnClickListener { onClick() }
    }
    /** Title and optional secondary text with a trailing switch. */
    fun switchRow(title: String, subtitle: String? = null, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout = row().apply {
        minimumHeight = dp(56); setPadding(dp(4), dp(8), dp(4), dp(8))
        val toggle = Switch(context).apply { isChecked = checked; contentDescription = title; setOnCheckedChangeListener { _, enabled -> onChange(enabled) } }
        addView(texts(title, subtitle), LinearLayout.LayoutParams(0, -2, 1f))
        addView(toggle, LinearLayout.LayoutParams(-2, dp(48)).apply { leftMargin = dp(12) })
        isClickable = true; background = rowBackground(); setOnClickListener { toggle.toggle() }
    }
    /** Dense list row (places, results): name over one secondary line, no button chrome. */
    fun listRow(title: String, subtitle: String?, onClick: () -> Unit): LinearLayout = column().apply {
        minimumHeight = dp(56); setPadding(dp(4), dp(10), dp(4), dp(10)); background = rowBackground(); isClickable = true; isFocusable = true
        contentDescription = listOfNotNull(title, subtitle).joinToString(". ")
        addView(TextView(context).apply { text = title; textSize = 16f; setTextColor(Color.WHITE); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
        if (!subtitle.isNullOrBlank()) addView(TextView(context).apply { text = subtitle; textSize = 13f; setTextColor(TEXT_SECONDARY); setPadding(0, dp(2), 0, 0); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
        setOnClickListener { onClick() }
    }

    fun primaryButton(title: String, onClick: () -> Unit) = Button(context).apply {
        text = title; textSize = 14f; isAllCaps = false; minHeight = dp(48); setTextColor(ON_ACCENT); typeface = android.graphics.Typeface.DEFAULT_BOLD
        background = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), rounded(0xFF31413F.toInt(), 16))
            addState(intArrayOf(android.R.attr.state_pressed), rounded(ACCENT, 16))
            addState(intArrayOf(), rounded(ACCENT_STRONG, 16))
        }
        setOnClickListener { onClick() }
    }
    /** Filled neutral button for secondary actions. */
    fun secondaryButton(title: String, onClick: () -> Unit) = Button(context).apply {
        text = title; textSize = 14f; isAllCaps = false; minHeight = dp(48); minimumWidth = dp(48); setTextColor(Color.WHITE)
        background = pressable(0xEE24333F.toInt(), 0xFF365A56.toInt(), 16)
        setPadding(dp(12), 0, dp(12), 0); setOnClickListener { onClick() }
    }
    /** Secondary line of a [settingRow], to update it live. */
    fun subtitleOf(row: LinearLayout): TextView? = (row.getChildAt(0) as? LinearLayout)?.getChildAt(1) as? TextView
    /** Trailing value of a [settingRow], to update it live. */
    fun valueOf(row: LinearLayout): TextView? = row.getChildAt(1) as? TextView
    /** Borderless accent text button; minimum touch target 48 dp. */
    fun textButton(title: String, onClick: () -> Unit) = Button(context).apply {
        text = title; textSize = 14f; isAllCaps = false; minHeight = dp(48); minimumWidth = dp(64); setTextColor(ACCENT); background = rowBackground()
        setPadding(dp(12), 0, dp(12), 0); setOnClickListener { onClick() }
    }
    /** Selectable filter chip. */
    fun chip(title: String, selected: Boolean, onClick: () -> Unit) = TextView(context).apply {
        text = title; textSize = 14f; gravity = Gravity.CENTER; minHeight = dp(48)
        setTextColor(if (selected) ON_ACCENT else Color.WHITE); isClickable = true; isFocusable = true
        // Setting a background resets padding to the drawable's insets, so pad afterwards.
        background = InsetDrawables.chip(this@Ui, if (selected) ACCENT_STRONG else CHIP)
        setPadding(dp(14), 0, dp(14), 0)
        setOnClickListener { onClick() }
    }
    fun input(hint: String) = EditText(context).apply {
        this.hint = hint; setSingleLine(true); setTextColor(Color.WHITE); setHintTextColor(TEXT_SECONDARY); isSaveEnabled = false
        minHeight = dp(48)
    }
    fun fieldLabel(text: String) = TextView(context).apply { this.text = text; textSize = 13f; setTextColor(TEXT_SECONDARY); setPadding(dp(2), dp(14), 0, 0) }
}

/** Chip background: a 48 dp touch target containing a 36 dp visual pill. */
private object InsetDrawables {
    fun chip(ui: Ui, color: Int): android.graphics.drawable.Drawable =
        android.graphics.drawable.InsetDrawable(ui.rounded(color, 18), 0, ui.dp(6), 0, ui.dp(6))
}
