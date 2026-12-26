package com.henkerr.henkerdpi.lite

import android.Manifest
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import java.text.NumberFormat

/** The Lite page, natively: one button and one status line. The rest is behind the two icons. */
class MainActivity : Themed() {
    private lateinit var power: PowerButton
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var sites: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() { render(); handler.postDelayed(this, 1000) }
    }
    private var hint = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(getColor(R.color.page))
        }
        inset(root, 24, 20)
        root.addView(FrameLayout(this).apply {
            addView(centred(22f, R.color.text, true).apply {
                text = SpannableString("HENKERDPI").apply { setSpan(ForegroundColorSpan(getColor(R.color.accent)), 6, 9, 0) }
            }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(icon(R.drawable.ic_log, R.string.log, LogActivity::class.java), FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START))
            addView(icon(R.drawable.ic_settings, R.string.settings, SettingsActivity::class.java), FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END))
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(48)))
        root.addView(View(this), LinearLayout.LayoutParams(0, 0, 1f))
        power = PowerButton(this).apply {
            contentDescription = getString(R.string.toggle)
            setOnClickListener { toggle() }
        }
        root.addView(power, LinearLayout.LayoutParams(dp(236), dp(236)))
        status = centred(22f, R.color.text2, true)
        root.addView(status)
        detail = centred(14f, R.color.text2, false).apply { setPadding(0, dp(6), 0, 0) }
        root.addView(detail)
        root.addView(View(this), LinearLayout.LayoutParams(0, 0, 1f))
        root.addView(LinearLayout(this).apply {
            sites = chip(R.string.all_sites)
            addView(sites)
            addView(chip(R.string.secure_dns), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(8) })
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        setContentView(root)
    }

    private fun icon(image: Int, name: Int, screen: Class<*>) = ImageButton(this).apply {
        setImageResource(image)
        background = ripple(true)
        contentDescription = getString(name)
        setOnClickListener { startActivity(Intent(this@MainActivity, screen)) }
    }

    private fun centred(size: Float, color: Int, bold: Boolean) = text(size, color, bold).apply { gravity = Gravity.CENTER }

    private fun chip(label: Int) = centred(13f, R.color.text2, false).apply {
        setText(label)
        background = card(99)
        setPadding(dp(12), dp(6), dp(12), dp(6))
    }

    override fun onResume() { super.onResume(); handler.post(refresh) }
    override fun onPause() { handler.removeCallbacks(refresh); super.onPause() }

    private fun toggle() {
        hint = 0
        if (BypassService.running) {
            BypassService.stop(this)
        } else if (!Options.consented(this)) {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(this, ConsentActivity::class.java), 3)
            return                                  // continues in onActivityResult
        } else {
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                !asked
            ) {
                asked = true
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
                return                              // continues in onRequestPermissionsResult
            }
            askVpn()
        }
        handler.postDelayed(::render, 150)
    }

    private var asked = false

    // Refusing notifications only hides the status icon; protection works either way.
    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, results: IntArray) {
        if (code == 2) askVpn()
    }

    private fun askVpn() {
        val consent = VpnService.prepare(this)
        @Suppress("DEPRECATION")
        if (consent != null) startActivityForResult(consent, 1) else BypassService.start(this)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        if (code == 3) {
            if (result == RESULT_OK) toggle() else { hint = R.string.consent_needed; render() }
            return
        }
        if (code != 1) return
        if (result == RESULT_OK) BypassService.start(this) else hint = R.string.denied
        render()
    }

    private fun render() {
        val on = BypassService.running
        power.setOn(on)
        status.text = getString(if (on) R.string.on else R.string.off)
        status.setTextColor(getColor(if (on) R.color.text else R.color.text2))
        sites.setText(if (Options.allSites(this)) R.string.all_sites else R.string.some_sites)
        detail.text = when {
            on -> getString(R.string.stats, uptime(), NumberFormat.getInstance().format(BypassService.bypassed.get()))
            BypassService.failed -> getString(R.string.failed)
            else -> getString(if (hint != 0) hint else R.string.tap_to_start)
        }
    }

    private fun uptime(): String {
        val s = (SystemClock.elapsedRealtime() - BypassService.startedAt) / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }
}

private class PowerButton(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private val accent = context.getColor(R.color.accent)
    private val rim = context.getColor(R.color.line)
    private val idle = context.getColor(R.color.text2)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.card) }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private var on = false
    private var level = 0f
    private var anim: ValueAnimator? = null

    init { isClickable = true; isFocusable = true }

    fun setOn(value: Boolean) {
        if (value == on) return
        on = value
        anim?.cancel()
        anim = ValueAnimator.ofFloat(level, if (on) 1f else 0f).apply {
            duration = 250
            addUpdateListener { level = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun mix(a: Int, b: Int): Int {
        fun c(f: (Int) -> Int) = (f(a) + (f(b) - f(a)) * level).toInt()
        return Color.rgb(c(Color::red), c(Color::green), c(Color::blue))
    }

    override fun onDraw(canvas: Canvas) {
        val x = width / 2f; val y = height / 2f
        val r = 80 * d
        if (level > 0f) {
            glow.shader = RadialGradient(
                x, y, r * 1.45f,
                intArrayOf(accent and 0xFFFFFF or ((level * 90).toInt() shl 24), accent and 0xFFFFFF),
                floatArrayOf(0.66f, 1f), Shader.TileMode.CLAMP)
            canvas.drawCircle(x, y, r * 1.45f, glow)
        }
        canvas.drawCircle(x, y, r, fill)
        line.color = mix(rim, accent); line.strokeWidth = 2 * d
        canvas.drawCircle(x, y, r, line)
        line.color = mix(idle, accent); line.strokeWidth = 5.5f * d
        val a = 23 * d
        canvas.drawArc(RectF(x - a, y - a + 3 * d, x + a, y + a + 3 * d), -45f, 270f, false, line)
        canvas.drawLine(x, y - 27 * d, x, y - 3 * d, line)
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        alpha = if (isPressed) 0.75f else 1f
    }

    override fun getAccessibilityClassName() = "android.widget.Button"
}
