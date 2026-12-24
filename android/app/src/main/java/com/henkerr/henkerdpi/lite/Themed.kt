package com.henkerr.henkerdpi.lite

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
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
