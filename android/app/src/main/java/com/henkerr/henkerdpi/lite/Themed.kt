package com.henkerr.henkerdpi.lite

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView

/** Dresses a screen in the chosen look, whatever the phone itself is set to. */
abstract class Themed : Activity() {
    private var look = ""

    protected fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun attachBaseContext(base: Context) {
        look = Options.look(base)
        val night = when (look) {
            "dark" -> Configuration.UI_MODE_NIGHT_YES
            "light" -> Configuration.UI_MODE_NIGHT_NO
            else -> return super.attachBaseContext(base)
        }
        super.attachBaseContext(base.createConfigurationContext(Configuration(base.resources.configuration).apply {
            uiMode = uiMode and Configuration.UI_MODE_NIGHT_MASK.inv() or night
        }))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // So that the start screen, which Android draws before any of this runs, matches too.
        if (Build.VERSION.SDK_INT >= 31) getSystemService(UiModeManager::class.java).setApplicationNightMode(when (look) {
            "dark" -> UiModeManager.MODE_NIGHT_YES
            "light" -> UiModeManager.MODE_NIGHT_NO
            else -> UiModeManager.MODE_NIGHT_AUTO
        })
    }

    override fun onResume() {
        super.onResume()
        if (look != Options.look(this)) recreate()     // changed in Settings, on top of this one
    }

    protected fun text(size: Float, color: Int, bold: Boolean) = TextView(this).apply {
        textSize = size
        setTextColor(getColor(color))
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    protected fun methodName(technique: String?) = when (technique) {
        null, "" -> R.string.method_auto
        "tlsrec" -> R.string.method_tlsrec
        "tlsrec+split" -> R.string.method_tlsrec_split
        "split:sni" -> R.string.method_split_sni
        "split:record" -> R.string.method_split_record
        "disorder" -> R.string.method_disorder
        "oob" -> R.string.method_oob
        else -> R.string.method_none
    }

    protected fun ripple(round: Boolean): Drawable? = TypedValue().let {
        theme.resolveAttribute(if (round) android.R.attr.selectableItemBackgroundBorderless else android.R.attr.selectableItemBackground, it, true)
        getDrawable(it.resourceId)
    }

    /** The way back and the title of a screen. */
    protected fun header(title: Int) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(text(26f, R.color.text2, false).apply {
            text = "‹"
            gravity = Gravity.CENTER
            contentDescription = getString(R.string.back)
            background = ripple(true)
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        addView(text(20f, R.color.text, true).apply { setText(title); setPadding(dp(4), 0, 0, 0) },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    protected fun card(radius: Int) = GradientDrawable().apply {
        setColor(getColor(R.color.card)); setStroke(dp(1), getColor(R.color.line)); cornerRadius = dp(radius).toFloat()
    }

    /** Keeps [v] clear of the system bars, and as wide as a phone on anything wider. */
    protected fun inset(v: View, side: Int, edge: Int) {
        // Before Android 15 the system bars are outside this view and no insets arrive.
        val x = maxOf(dp(side), (resources.displayMetrics.widthPixels - dp(480)) / 2)
        v.setPadding(x, dp(edge), x, dp(edge))
        v.setOnApplyWindowInsetsListener { _, insets ->
            @Suppress("DEPRECATION")
            v.setPadding(x, insets.systemWindowInsetTop + dp(edge), x, insets.systemWindowInsetBottom + dp(edge))
            insets
        }
    }
}
