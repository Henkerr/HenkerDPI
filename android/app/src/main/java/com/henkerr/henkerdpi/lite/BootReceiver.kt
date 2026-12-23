package com.henkerr.henkerdpi.lite

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // An update ends the running app as a restart of the phone does.
        if (intent.action !in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) return
        if (!enabled(context)) return
        // Not null means the permission is gone; only the app's own window can ask again.
        if (VpnService.prepare(context) == null) BypassService.start(context)
    }

    companion object {
        private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)
        fun enabled(c: Context) = prefs(c).getBoolean("autostart", false)
        fun setEnabled(c: Context, on: Boolean) = prefs(c).edit().putBoolean("autostart", on).apply()
    }
}
