package com.henkerr.henkerdpi.lite

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/** What the person chose in Settings. Left alone, everything decides itself. */
class Options(
    val technique: String? = null,                     // null: measure the line
    val resolver: String? = null,                      // the one asked first
    val sites: Set<String>? = null,                    // null: every site
    val excluded: Set<String> = emptySet(),            // apps that stay outside the tunnel
) {
    companion object {
        /** All of Desync.TECHNIQUES except "none". */
        val TECHNIQUES = listOf("tlsrec", "tlsrec+split", "split:sni", "split:record", "disorder", "oob")
        // By address: a line that forges DNS cannot be trusted to find them by name.
        val RESOLVERS = listOf("1.1.1.1", "8.8.8.8", "9.9.9.9")
        val GROUPS = listOf("discord", "social", "video", "ai", "wiki", "media", "dev", "vpn")

        fun prefs(c: Context): SharedPreferences = c.getSharedPreferences("settings", Context.MODE_PRIVATE)
        /** Whether the page that explains the VPN permission was accepted. */
        fun consented(c: Context) = prefs(c).getBoolean("vpnConsent", false)
        fun look(c: Context): String = prefs(c).getString("look", null) ?: "dark"
        fun allSites(c: Context) = prefs(c).getBoolean("allSites", true)
        fun groups(c: Context): Set<String> = prefs(c).getStringSet("groups", null) ?: GROUPS.toSet()
        fun ownSites(c: Context): String = prefs(c).getString("ownSites", null) ?: ""

        fun load(c: Context): Options {
            val p = prefs(c)
            return Options(
                p.getString("technique", null)?.takeIf { it in TECHNIQUES },
                p.getString("resolver", null),
                if (allSites(c)) null else sites(c),
                p.getStringSet("excluded", null)?.toSet() ?: emptySet())
        }

        private fun sites(c: Context): Set<String> {
            val all = JSONObject(c.assets.open("sites.json").use { it.readBytes().decodeToString() })
            return groups(c).mapNotNull(all::optJSONArray)
                .flatMap { a -> (0 until a.length()).map(a::getString) }.toSet() + names(ownSites(c))
        }

        /** Whether [host] or a domain above it was chosen. */
        fun covers(sites: Set<String>?, host: String?): Boolean {
            if (sites == null) return true
            var name = host?.lowercase() ?: return false
            while (name !in sites) name = name.substringAfter('.', "").ifEmpty { return false }
            return true
        }

        /** Site names out of whatever was typed or pasted: addresses, commas, new lines. */
        fun names(text: String): List<String> = text.lowercase().split(Regex("[\\s,;]+"))
            .map { it.substringAfter("://").takeWhile { c -> c !in "/?#:" }.removePrefix("www.").trim('.') }
            .filter { '.' in it }.distinct()
    }
}
