package app.inkpad.commands

import android.content.Context
import androidx.annotation.StringRes
import kotlinx.serialization.Serializable

/**
 * A shortcut the way every platform stores it (the Mac's): a key equivalent, which is a lower-case
 * character or a function key's code point such as F3's U+F706, and NSEvent modifier bits. On Android
 * Command and Control both read as Ctrl, Option as Alt.
 */
@Serializable
data class Shortcut(val key: String, val modifiers: Long) {
    val isNone: Boolean get() = key.isEmpty()

    companion object {
        const val SHIFT = 1L shl 17
        const val CONTROL = 1L shl 18
        const val OPTION = 1L shl 19
        const val COMMAND = 1L shl 20

        /** A cleared shortcut. */
        val NONE = Shortcut("", 0)

        const val UP = "\uF700"
        const val DOWN = "\uF701"
        const val LEFT = "\uF702"
        const val RIGHT = "\uF703"

        fun f(number: Int): String = (0xF704 + number - 1).toChar().toString()

        fun plain(key: String, shift: Boolean = false) = Shortcut(key, if (shift) SHIFT else 0)

        fun ctrl(key: String, shift: Boolean = false, alt: Boolean = false) =
            Shortcut(key, COMMAND or (if (shift) SHIFT else 0) or (if (alt) OPTION else 0))

        fun alt(key: String, shift: Boolean = false) = Shortcut(key, OPTION or (if (shift) SHIFT else 0))
    }
}

/**
 * A command, named like the Mac's menu action plus its tag ("lineOperation:#33"): recorded macros and
 * changed shortcuts then mean the same on every platform.
 */
class AppCommand(
    val id: String,
    val title: String,
    /** The menu it sits in ("Line Operations"), for the Shortcut Mapper. */
    val category: String,
    val defaultShortcut: Shortcut?,
    play: (suspend () -> Boolean)? = null,
    /** Runs or, when it reads and writes files or asks something, starts it. */
    val run: () -> Unit,
) {
    /** Runs it to its end, for a macro; false when it failed or the user cancelled it. */
    val play: suspend () -> Boolean = play ?: {
        run()
        true
    }

    /** It goes on after [run] has returned: files are written or a question is asked, and other things may happen meanwhile. */
    val waits = play != null
    val action: String get() = id.substringBeforeLast('#')
    val tag: Int get() = id.substringAfterLast('#').toIntOrNull() ?: 0
}

fun commandId(action: String, tag: Int = 0): String = "$action#$tag"

/** Hears of commands that are run by the user, to record them (the macro recorder). */
interface CommandRecorder {
    fun commandWillRun(action: String)
    fun commandDidRun(action: String, tag: Int)
}

/** Every command of the app. Menus, hardware keys, macro playback and the Shortcut Mapper all go through it. */
class CommandRegistry(private val context: Context) {
    private val commands = LinkedHashMap<String, AppCommand>()

    /** In the order they were registered, which is the menus' order. */
    val all: Collection<AppCommand> get() = commands.values

    /** The user's own shortcut for a command: null for the default one, [Shortcut.NONE] for a cleared one. */
    var overrides: (String) -> Shortcut? = { null }
    var recorder: CommandRecorder? = null

    /** Whether the user's commands do nothing now: while a macro plays, none may get between its steps. */
    var isHeld: () -> Boolean = { false }

    /** [play]: for a command that goes on after [run] has returned. */
    fun register(
        action: String, tag: Int, title: String, category: String, shortcut: Shortcut? = null, play: (suspend () -> Boolean)? = null, run: () -> Unit,
    ) {
        val id = commandId(action, tag)
        commands[id] = AppCommand(id, title, category, shortcut, play, run)
    }

    fun register(
        action: String, @StringRes title: Int, @StringRes category: Int, shortcut: Shortcut? = null, tag: Int = 0,
        play: (suspend () -> Boolean)? = null, run: () -> Unit,
    ) = register(action, tag, context.getString(title), context.getString(category), shortcut, play, run)

    operator fun get(id: String): AppCommand? = commands[id]

    fun shortcut(id: String): Shortcut? = (overrides(id) ?: commands[id]?.defaultShortcut)?.takeUnless { it.isNone }

    /** Tells the user that an edit or a search found too little memory. */
    var onOutOfMemory: () -> Unit = {}

    /** Runs [work], an edit or a search; false when it failed, or ran out of memory, of which the user is told. */
    inline fun inMemory(work: () -> Boolean): Boolean = try {
        work()
    } catch (_: OutOfMemoryError) {
        onOutOfMemory()
        false
    }

    /** Runs a command for the user; the recorder records it as itself, not as the messages it sends. */
    fun perform(id: String) {
        val command = commands[id] ?: return
        if (isHeld()) return
        recorder?.commandWillRun(command.action)
        try {
            inMemory {
                command.run()
                true
            }
        } finally {
            recorder?.commandDidRun(command.action, command.tag)
        }
    }

    fun waits(action: String, tag: Int): Boolean = commands[commandId(action, tag)]?.waits == true

    /** Runs a recorded command to its end, without recording it again; false when it failed or was cancelled. */
    suspend fun play(action: String, tag: Int): Boolean = commands[commandId(action, tag)]?.play?.invoke() ?: true
}

/** A menu's contents, built when it is shown. */
sealed interface MenuEntry

/** A registered command; [isOn] gives it a check mark. */
class CommandEntry(val id: String, val isEnabled: Boolean = true, val isOn: Boolean? = null, val title: String? = null) : MenuEntry

/** An item that is no command, such as a recent file. */
class ActionEntry(val title: String, val detail: String? = null, val isEnabled: Boolean = true, val isOn: Boolean? = null, val run: () -> Unit) : MenuEntry

class SubmenuEntry(val title: String, val entries: () -> List<MenuEntry>) : MenuEntry

data object MenuDivider : MenuEntry
