package com.henkerr.henkerdpi.lite

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.text.DateFormat
import java.util.Date

/** The live log: where each connection went and how it ended. */
class LogActivity : Themed() {
    private var lines = emptyList<Journal.Line>()
    private var wanted = ""                            // an act, or empty for all
    private var shown: Any? = null
    private lateinit var search: EditText
    private lateinit var empty: TextView
    private val chips = mutableMapOf<String, TextView>()
    private val clock = DateFormat.getTimeInstance(DateFormat.MEDIUM)
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() { render(); handler.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.page))
        }
        inset(page, 20, 12)
        page.addView(header(R.string.log).apply {
            addView(text(15f, R.color.accent, true).apply {
                setText(R.string.log_clear)
                gravity = Gravity.CENTER
                setPadding(dp(12), 0, dp(12), 0)
                background = ripple(true)
                setOnClickListener { Journal.clear(); render() }
            }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)))
        })
        search = EditText(this).apply {
            setHint(R.string.log_search)
            textSize = 16f
            setTextColor(getColor(R.color.text))
            setHintTextColor(getColor(R.color.text2))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            background = card(12)
            setPadding(dp(14), 0, dp(14), 0)
            isSaveEnabled = false                      // what was looked for is not kept either
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) = render()
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            })
        }
        page.addView(search, LinearLayout.LayoutParams(MATCH_PARENT, dp(48)).apply { topMargin = dp(8) })
        page.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(LinearLayout(context).apply {
                for ((act, name) in listOf("" to R.string.log_all, Journal.BYPASS to R.string.log_bypass,
                    Journal.PASS to R.string.log_pass, Journal.FAIL to R.string.log_fail)) addView(text(14f, R.color.text2, false).apply {
                        setText(name)
                        gravity = Gravity.CENTER
                        setPadding(dp(14), 0, dp(14), 0)
                        setOnClickListener { wanted = act; render() }
                        chips[act] = this
                    }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(40)).apply { marginEnd = dp(8) })
            })
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12); bottomMargin = dp(8) })
        empty = text(15f, R.color.text2, false).apply { gravity = Gravity.CENTER; setPadding(dp(16), dp(48), dp(16), 0) }
        page.addView(empty)
        page.addView(ListView(this).apply {
            divider = null
            selector = getDrawable(android.R.color.transparent)!!
            isVerticalScrollBarEnabled = false
            adapter = rows
        }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        page.addView(text(13f, R.color.text2, false).apply { setText(R.string.log_why); setPadding(0, dp(10), 0, 0) })
        setContentView(page)
        page.isFocusableInTouchMode = true             // so that the keyboard waits for a tap
        page.requestFocus()
    }

    override fun onResume() { super.onResume(); handler.post(refresh) }
    override fun onPause() { handler.removeCallbacks(refresh); super.onPause() }

    private fun render() {
        val on = BypassService.running
        val word = search.text.toString().trim()
        val now = listOf(on, word, wanted, Journal.version)
        if (now == shown) return
        shown = now
        val all = Journal.all()
        lines = all.filter { (wanted.isEmpty() || it.act == wanted) && it.host.contains(word, ignoreCase = true) }
        for ((act, chip) in chips) {
            chip.isSelected = act == wanted
            chip.setTextColor(getColor(if (act == wanted) R.color.accent else R.color.text2))
            chip.background = card(99).apply { if (act == wanted) setStroke(dp(1), getColor(R.color.accent)) }
        }
        empty.visibility = if (lines.isEmpty()) View.VISIBLE else View.GONE
        empty.setText(if (!on) R.string.log_off else if (all.isEmpty()) R.string.log_empty else R.string.log_none)
        rows.notifyDataSetChanged()
    }

    private val rows = object : BaseAdapter() {
        override fun getCount() = lines.size
        override fun getItem(i: Int) = lines[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun isEnabled(i: Int) = false

        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val row = old as LinearLayout? ?: LinearLayout(this@LogActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(9), 0, dp(9))
                addView(text(16f, R.color.text, false).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.MIDDLE })
                addView(text(13f, R.color.text2, false))
            }
            val l = lines[i]
            (row.getChildAt(0) as TextView).text = if (l.act == Journal.METHOD) getString(methodName(l.host)) else l.host
            (row.getChildAt(1) as TextView).apply {
                val end = getString(when (l.act) {
                    Journal.BYPASS -> R.string.log_bypass
                    Journal.PASS -> R.string.log_pass
                    Journal.FAIL -> R.string.log_fail
                    else -> R.string.method
                })
                text = clock.format(Date(l.at)) + " · " + end + if (l.n > 1) " ×${l.n}" else ""
                setTextColor(getColor(when (l.act) {
                    Journal.BYPASS -> R.color.accent
                    Journal.FAIL -> R.color.bad
                    else -> R.color.text2
                }))
            }
            return row
        }
    }
}
