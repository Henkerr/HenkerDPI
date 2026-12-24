package com.henkerr.henkerdpi.lite

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.CheckedTextView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.text.Collator

/** The choices behind the gear. Every one is saved and in use as soon as it is made. */
class SettingsActivity : Themed() {
    private lateinit var page: LinearLayout
    private var inUse: TextView? = null
    private var measure: View? = null
    private var open: AlertDialog? = null
    private val prefs by lazy { Options.prefs(this) }
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() { live(); handler.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        inset(page, 20, 12)
        setContentView(ScrollView(this).apply {
            setBackgroundColor(getColor(R.color.page))
            isVerticalScrollBarEnabled = false
            addView(page)
        })
        build()
    }

    override fun onResume() { super.onResume(); handler.post(refresh) }
    override fun onPause() { handler.removeCallbacks(refresh); super.onPause() }
    override fun onDestroy() { open?.dismiss(); super.onDestroy() }

    private fun build() {
        page.removeAllViews()
        inUse = null; measure = null
        page.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(text(26f, R.color.text2, false).apply {
                text = "‹"
                gravity = Gravity.CENTER
                contentDescription = getString(R.string.back)
                background = ripple(true)
                setOnClickListener { finish() }
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(text(20f, R.color.text, true).apply { setText(R.string.settings); setPadding(dp(4), 0, 0, 0) })
        })

        val looks = listOf("dark" to R.string.look_dark, "light" to R.string.look_light, "system" to R.string.look_system)
        section(R.string.look)
        group {
            row(R.string.theme, looks.first { it.first == Options.look(context) }.second) {
                pick(R.string.theme, looks, Options.look(context)) { save("look", it); recreate() }
            }
        }

        val o = Options.load(this)
        section(R.string.connection)
        group {
            row(R.string.method, methodName(o.technique)) {
                pick(R.string.method, listOf("" to R.string.method_auto) + Options.TECHNIQUES.map { it to methodName(it) },
                    o.technique ?: "") { change("technique", it) }
            }
            if (o.technique == null) {
                inUse = row(R.string.method_now, null, null)
                measure = row(R.string.measure, null) { BypassService.measure(context); live() }.parent as View
            }
        }
        note(R.string.method_why)
        group {
            val names = Options.RESOLVERS.zip(listOf(R.string.cloudflare, R.string.google, R.string.quad9))
            val now = o.resolver ?: Options.RESOLVERS[0]
            row(R.string.secure_dns, names.first { it.first == now }.second) {
                pick(R.string.secure_dns, names, now) { change("resolver", it) }
            }
        }
        note(R.string.dns_why)

        section(R.string.sites)
        group {
            switch(R.string.all_sites, Options.allSites(context)) { change("allSites", it) }
            if (!Options.allSites(context)) {
                row(R.string.sites_groups, null, ::pickGroups).text = "${Options.groups(context).size}/${Options.GROUPS.size}"
                row(R.string.sites_own, null, ::typeSites).text = Options.names(Options.ownSites(context)).size.toString()
            }
        }
        note(if (o.sites?.isEmpty() == true) R.string.sites_none else R.string.sites_why)

        section(R.string.apps)
        group { row(R.string.apps_out, null, ::pickApps).text = o.excluded.size.toString() }
        note(R.string.apps_why)

        section(R.string.about)
        group {
            val i = packageManager.getPackageInfo(packageName, 0)
            @Suppress("DEPRECATION")
            row(R.string.version, null, null).text = "${i.versionName} (${i.versionCode % 10})"
            row(R.string.privacy, null) {
                show(AlertDialog.Builder(this@SettingsActivity).setTitle(R.string.privacy)
                    .setMessage(R.string.privacy_text).setPositiveButton(R.string.done, null))
            }
            row(R.string.help, null) { browse("https://github.com/Henkerr/HenkerDPI/issues") }
            row(R.string.source, null) { browse("https://github.com/Henkerr/HenkerDPI") }
        }
        group {
            row(R.string.reset, null) {
                show(AlertDialog.Builder(this@SettingsActivity).setTitle(R.string.reset).setMessage(R.string.reset_ask)
                    .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.reset) { _, _ ->
                        prefs.edit().clear().apply()
                        BypassService.apply(this@SettingsActivity)
                        recreate()
                    })
            }
        }
    }

    /** The lines that change while the screen is open. */
    private fun live() {
        val on = BypassService.running
        inUse?.setText(when {
            !on -> R.string.off
            BypassService.measuring -> R.string.measuring
            else -> methodName(BypassService.technique)
        })
        val can = on && !BypassService.measuring
        measure?.isEnabled = can
        measure?.alpha = if (can) 1f else 0.4f
    }

    private fun methodName(technique: String?) = when (technique) {
        null, "" -> R.string.method_auto
        "tlsrec" -> R.string.method_tlsrec
        "tlsrec+split" -> R.string.method_tlsrec_split
        "split:sni" -> R.string.method_split_sni
        "split:record" -> R.string.method_split_record
        "disorder" -> R.string.method_disorder
        "oob" -> R.string.method_oob
        else -> R.string.method_none
    }

    // ---- saving ----

    private fun save(key: String, value: Any) = prefs.edit().apply {
        @Suppress("UNCHECKED_CAST")
        when (value) {
            is Boolean -> putBoolean(key, value)
            is Set<*> -> putStringSet(key, value as Set<String>)
            else -> putString(key, value as String)
        }
    }.apply()

    private fun change(key: String, value: Any) {
        save(key, value)
        BypassService.apply(this)
        build()
        live()
    }

    // ---- choosing ----

    private fun show(b: AlertDialog.Builder): AlertDialog {
        open?.dismiss()
        return b.create().also {
            open = it
            it.window?.setBackgroundDrawable(InsetDrawable(card(20), dp(20)))
            it.show()
        }
    }

    private fun pick(title: Int, from: List<Pair<String, Int>>, now: String, done: (String) -> Unit) {
        show(AlertDialog.Builder(this).setTitle(title)
            .setSingleChoiceItems(from.map { getString(it.second) }.toTypedArray(), from.indexOfFirst { it.first == now }) { d, i ->
                d.dismiss()
                if (from[i].first != now) done(from[i].first)
            }.setNegativeButton(R.string.cancel, null))
    }

    private fun pickGroups() {
        val names = listOf(R.string.group_discord, R.string.group_social, R.string.group_video, R.string.group_ai,
            R.string.group_wiki, R.string.group_media, R.string.group_dev, R.string.group_vpn).map(::getString).toTypedArray()
        val on = Options.groups(this).toMutableSet()
        show(AlertDialog.Builder(this).setTitle(R.string.sites_groups)
            .setMultiChoiceItems(names, Options.GROUPS.map { it in on }.toBooleanArray()) { _, i, yes ->
                if (yes) on += Options.GROUPS[i] else on -= Options.GROUPS[i]
            }
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.done) { _, _ -> change("groups", on) })
    }

    private fun typeSites() {
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            hint = "roblox.com, wattpad.com"
            setText(Options.ownSites(context))
            setSelection(length())
        }
        show(AlertDialog.Builder(this).setTitle(R.string.sites_own).setMessage(R.string.sites_own_why)
            .setView(FrameLayout(this).apply { setPadding(dp(20), 0, dp(20), 0); addView(field) })
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.done) { _, _ -> change("ownSites", Options.names(field.text.toString()).joinToString(", ")) })
    }

    private class App(val id: String, val name: String, val icon: Drawable)

    /** Every app with an icon on the home screen; reading the names takes a moment. */
    private fun pickApps() {
        val on = Options.load(this).excluded.toMutableSet()
        val list = ListView(this).apply { divider = null }
        val dialog = show(AlertDialog.Builder(this).setTitle(R.string.apps_out).setView(list)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.done) { _, _ -> change("excluded", on) })
        Thread {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = packageManager.queryIntentActivities(home, 0).map { it.activityInfo.applicationInfo }
                .distinctBy { it.packageName }.filter { it.packageName != packageName }
                .map { App(it.packageName, it.loadLabel(packageManager).toString(), it.loadIcon(packageManager)) }
                .sortedWith(compareBy<App> { it.id !in on }.thenBy(Collator.getInstance()) { it.name })
            runOnUiThread { if (dialog.isShowing) fill(list, apps, on) }
        }.start()
    }

    private fun fill(list: ListView, apps: List<App>, on: MutableSet<String>) {
        on.retainAll(apps.map { it.id }.toSet())       // an app removed since would never leave the list
        list.adapter = object : ArrayAdapter<App>(this, android.R.layout.simple_list_item_multiple_choice, apps) {
            override fun getView(i: Int, old: View?, parent: ViewGroup) = (super.getView(i, old, parent) as CheckedTextView).apply {
                text = apps[i].name
                textSize = 16f
                compoundDrawablePadding = dp(14)
                apps[i].icon.setBounds(0, 0, dp(32), dp(32))
                setCompoundDrawablesRelative(apps[i].icon, null, null, null)
                isChecked = apps[i].id in on
            }
        }
        list.setOnItemClickListener { _, v, i, _ ->
            if (!on.remove(apps[i].id)) on += apps[i].id
            (v as CheckedTextView).isChecked = apps[i].id in on
        }
    }

    private fun browse(url: String) = try {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: ActivityNotFoundException) {
    }

    // ---- drawing ----

    private val context get() = this

    private fun ripple(round: Boolean) = TypedValue().let {
        theme.resolveAttribute(if (round) android.R.attr.selectableItemBackgroundBorderless else android.R.attr.selectableItemBackground, it, true)
        getDrawable(it.resourceId)
    }

    private var titled = false                         // the group that follows belongs to a title

    private fun section(title: Int) {
        titled = true
        page.addView(text(13f, R.color.text2, true).apply {
            setText(title); setPadding(dp(16), dp(24), dp(16), dp(8))
        })
    }

    private fun note(id: Int) = page.addView(text(13f, R.color.text2, false).apply {
        setText(id); setPadding(dp(16), dp(8), dp(16), 0)
    })

    private fun group(fill: LinearLayout.() -> Unit) = page.addView(LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = card(14)
        clipToOutline = true
        fill()
    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { if (!titled) topMargin = dp(16); titled = false })

    /** A title and a value; returns the value. */
    private fun LinearLayout.row(title: Int, value: Int?, tap: (() -> Unit)?): TextView {
        val right = text(15f, R.color.text2, false).apply { if (value != null) setText(value); gravity = Gravity.END }
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(54)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(text(16f, R.color.text, false).apply { setText(title) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(right, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(12) })
            if (tap != null) { background = ripple(false); setOnClickListener { tap() } }
        })
        return right
    }

    private fun LinearLayout.switch(title: Int, on: Boolean, change: (Boolean) -> Unit) = addView(Switch(context).apply {
        setText(title)
        textSize = 16f
        setTextColor(getColor(R.color.text))
        minHeight = dp(54)
        setPadding(dp(16), 0, dp(16), 0)
        isChecked = on
        setOnCheckedChangeListener { _, now -> change(now) }
    })
}
