package com.henkerr.henkerdpi.lite

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView

/** Says why the VPN permission is needed and what is used, before Android is asked for it. Nothing starts without a yes. */
class ConsentActivity : Themed() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.page))
        }
        inset(root, 24, 20)
        root.addView(text(22f, R.color.text, true).apply { setText(R.string.consent_title) })
        root.addView(ScrollView(this).apply {
            addView(text(15f, R.color.text2, false).apply {
                setText(R.string.consent_text)
                setLineSpacing(0f, 1.25f)
            })
        }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = dp(14); bottomMargin = dp(14) })
        root.addView(choice(R.string.consent_yes, true) {
            Options.prefs(this).edit().putBoolean("vpnConsent", true).apply()
            setResult(RESULT_OK)
            finish()
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(52)))
        root.addView(choice(R.string.consent_no, false) { finish() },
            LinearLayout.LayoutParams(MATCH_PARENT, dp(52)).apply { topMargin = dp(8) })
        setContentView(root)
    }

    private fun choice(label: Int, main: Boolean, act: (View) -> Unit) = Button(this).apply {
        setText(label)
        isAllCaps = false
        textSize = 16f
        gravity = Gravity.CENTER
        stateListAnimator = null
        background = card(14).apply { if (main) setColor(getColor(R.color.accent)) }
        setTextColor(getColor(if (main) R.color.page else R.color.text))
        setOnClickListener(act)
    }
}
