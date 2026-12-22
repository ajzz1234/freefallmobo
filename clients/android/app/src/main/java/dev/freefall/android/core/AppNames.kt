package dev.freefall.android.core

/**
 * Which installed app a spoken or written name means, by launcher label.
 * Dictation and models write "google chrome", "whats app" or "the browser";
 * the launcher says "Chrome", "WhatsApp" and "Internet".
 */
object AppNames {
    /** What people call an app, and the labels phones give it, best first. */
    private val KINDS: Map<String, List<String>> = buildMap {
        fun kind(names: String, vararg labels: String) = names.split(",").forEach { put(it, labels.toList()) }
        kind("browser,web browser,internet browser,internet,web", "Chrome", "Samsung Internet", "Internet", "Firefox", "Edge", "Brave", "Opera")
        kind("gallery,photo gallery,photos,pictures,album,albums", "Gallery", "Photos", "Google Photos")
        kind("messages,message,sms,texts,text messages,messaging", "Messages", "Messaging", "Google Messages")
        kind("email,mail,emails", "Gmail", "Email", "Outlook", "Mail")
        kind("maps,map,navigation", "Maps", "Google Maps")
        kind("phone,dialer,dialler,phone calls,calls", "Phone", "Dialer")
        kind("contacts,address book", "Contacts")
        kind("clock,alarm,alarms,timer,stopwatch", "Clock")
        kind("files,file manager,my files,downloads", "My Files", "Files", "File Manager", "Files by Google")
        kind("app store,play store,google play,store,playstore", "Play Store", "Google Play Store")
        kind("music,songs", "YouTube Music", "Spotify", "Samsung Music", "Music")
        kind("notes", "Samsung Notes", "Keep Notes", "Notes")
        kind("calendar", "Calendar", "Google Calendar")
        kind("camera", "Camera")
        kind("calculator,calc", "Calculator")
        kind("settings,setting,phone settings", "Settings")
        kind("twitter", "X", "Twitter")
    }
    private val EXTRA = Regex("^(?:the|my|an|a)\\s+|\\s+(?:app|application)$")

    /** Letters and digits only, lower case: "Whats-App" and "WhatsApp" are the same. */
    fun norm(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

    /** The index in `labels` of the app `name` means, or -1. */
    fun match(name: String, labels: List<String>): Int {
        val said = name.trim().lowercase()
        val exact = labels.indexOfFirst { it.trim().lowercase() == said }
        if (exact >= 0) return exact
        var plain = said
        while (true) plain = plain.replace(EXTRA, "").trim().also { if (it == plain) return find(plain, labels) }
    }

    private fun find(name: String, labels: List<String>): Int {
        val want = norm(name)
        if (want.isEmpty()) return -1
        val norms = labels.map { norm(it) }
        norms.indexOf(want).let { if (it >= 0) return it }
        KINDS[name]?.forEach { label -> norms.indexOf(norm(label)).let { if (it >= 0) return it } }
        if (want.length >= 2) {
            shortest(norms) { it.startsWith(want) }.let { if (it >= 0) return it }
        }
        if (want.length >= 3) {
            shortest(norms) { it.contains(want) }.let { if (it >= 0) return it }
        }
        // "google chrome", "samsung gallery": the label is a word of the name.
        val words = name.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 }
        return norms.indices.filter { norms[it].length >= 3 && norms[it] in words }.maxByOrNull { norms[it].length } ?: -1
    }

    /** The match with the least left over: "Maps" before "Maps Go" for "map". */
    private fun shortest(norms: List<String>, ok: (String) -> Boolean): Int =
        norms.indices.filter { ok(norms[it]) }.minByOrNull { norms[it].length } ?: -1
}
