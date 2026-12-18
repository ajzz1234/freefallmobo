package dev.freefall.android.core

/**
 * `press` on Android. An accessibility service cannot post key codes, so each
 * key the brain may send becomes one of the things it can do: a global action
 * (back, home, recents, notifications, quick settings) or an action on the
 * focused text field (enter, delete, select all, clipboard, cursor moves).
 */
sealed class KeyAction {
    enum class Global { BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, ALL_APPS }
    enum class Edit { ENTER, BACKSPACE, FORWARD_DELETE, SELECT_ALL, COPY, CUT, PASTE }
    enum class Dir { LEFT, RIGHT, UP, DOWN }

    data class System(val action: Global) : KeyAction()
    data class Text(val action: Edit) : KeyAction()
    data class Cursor(val dir: Dir) : KeyAction()
    /** tab / shift+tab: input focus to the next or previous field. */
    data class Focus(val forward: Boolean) : KeyAction()
    /** page up / page down: a swipe of most of a screen. */
    data class Page(val down: Boolean) : KeyAction()
    /** space typed into the focused field. */
    data class Insert(val text: String) : KeyAction()

    /** Leaves the app in front (refused in Private mode, as the brain does). */
    val leavesApp: Boolean
        get() = this is System && action != Global.BACK

    override fun toString(): String = when (this) {
        is System -> action.name.lowercase()
        is Text -> action.name.lowercase()
        is Cursor -> "cursor ${dir.name.lowercase()}"
        is Focus -> if (forward) "focus next" else "focus previous"
        is Page -> if (down) "page down" else "page up"
        is Insert -> "insert ${text.length}"
    }
}

object Keys {
    private val ALIASES = mapOf(
        "enter" to "return", "ret" to "return", "↩" to "return", "kp_enter" to "return",
        "esc" to "escape",
        "backspace" to "delete", "bksp" to "delete", "back_space" to "delete",
        "del" to "forwarddelete", "forward_delete" to "forwarddelete",
        "command" to "ctrl", "cmd" to "ctrl", "meta" to "ctrl", "super" to "ctrl", "win" to "ctrl",
        "control" to "ctrl", "ctl" to "ctrl", "⌘" to "ctrl", "⌃" to "ctrl",
        "alt" to "alt", "option" to "alt", "opt" to "alt",
        "⇧" to "shift",
        "arrowleft" to "left", "arrowright" to "right", "arrowup" to "up", "arrowdown" to "down",
        "pgup" to "pageup", "pgdn" to "pagedown", "page_up" to "pageup", "page_down" to "pagedown",
        "spacebar" to "space",
        "recent" to "recents", "recentapps" to "recents", "recent_apps" to "recents", "overview" to "recents",
        "appswitch" to "recents", "app_switch" to "recents", "appswitcher" to "recents",
        "notification" to "notifications", "quick_settings" to "quicksettings",
        "go_back" to "back",
        "all_apps" to "allapps", "appdrawer" to "allapps", "app_drawer" to "allapps", "apps" to "allapps",
        "applibrary" to "allapps", "app_library" to "allapps", "appsscreen" to "allapps", "apps_screen" to "allapps",
    )
    private val MODIFIERS = setOf("ctrl", "shift", "alt", "fn")

    fun normalize(name: String): String {
        val k = name.trim().lowercase()
        return ALIASES[k] ?: k
    }

    /** The action for a `press` combo, or an error the brain shows the model. */
    fun action(keys: List<String>): KeyAction {
        val names = keys.map(::normalize)
        val mods = names.filter { it in MODIFIERS }.toSet()
        val mains = names.filter { it !in MODIFIERS }
        if (mains.size != 1) throw LineError(unsupported(keys))
        val main = mains[0]
        if (mods.isEmpty()) {
            return when (main) {
                "back", "escape" -> KeyAction.System(KeyAction.Global.BACK)
                "home" -> KeyAction.System(KeyAction.Global.HOME)
                "recents" -> KeyAction.System(KeyAction.Global.RECENTS)
                "notifications" -> KeyAction.System(KeyAction.Global.NOTIFICATIONS)
                "quicksettings" -> KeyAction.System(KeyAction.Global.QUICK_SETTINGS)
                "allapps" -> KeyAction.System(KeyAction.Global.ALL_APPS)
                "return" -> KeyAction.Text(KeyAction.Edit.ENTER)
                "delete" -> KeyAction.Text(KeyAction.Edit.BACKSPACE)
                "forwarddelete" -> KeyAction.Text(KeyAction.Edit.FORWARD_DELETE)
                "left" -> KeyAction.Cursor(KeyAction.Dir.LEFT)
                "right" -> KeyAction.Cursor(KeyAction.Dir.RIGHT)
                "up" -> KeyAction.Cursor(KeyAction.Dir.UP)
                "down" -> KeyAction.Cursor(KeyAction.Dir.DOWN)
                "tab" -> KeyAction.Focus(true)
                "space" -> KeyAction.Insert(" ")
                "pageup" -> KeyAction.Page(false)
                "pagedown" -> KeyAction.Page(true)
                else -> throw LineError(unsupported(keys))
            }
        }
        if (mods == setOf("shift") && main == "tab") return KeyAction.Focus(false)
        if (mods == setOf("ctrl")) {
            when (main) {
                "a" -> return KeyAction.Text(KeyAction.Edit.SELECT_ALL)
                "c" -> return KeyAction.Text(KeyAction.Edit.COPY)
                "x" -> return KeyAction.Text(KeyAction.Edit.CUT)
                "v" -> return KeyAction.Text(KeyAction.Edit.PASTE)
            }
        }
        throw LineError(unsupported(keys))
    }

    fun unsupported(keys: List<String>) =
        "bad_command: ${keys.joinToString("+")} is not a key on this Android phone. Use press back, home, recents, " +
            "notifications, quicksettings, allapps, return, backspace, del, tab, escape, left, right, up, down, ctrl+a, ctrl+c, " +
            "ctrl+x or ctrl+v, or tap what you need"
}
