package dev.freefall.android.ui

/** What the screens ask of the activity (and of a stand-in in screenshot tests). */
interface UiHost {
    fun accessibilityOn(): Boolean
    fun micOn(): Boolean
    fun notifyOn(): Boolean
    fun openAccessibility()
    fun askMicrophone()
    fun askNotifications()
    /** Start Freefall; an error for the user, or null. */
    fun startAgent(): String?
    fun quitAgent()
    fun restart()
    fun ui(block: () -> Unit)
    fun copy(label: String, text: String)
}
