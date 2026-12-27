package app.inkpad.macro

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonObject

/** upstream's four kinds of step, stored as their numbers. */
@Serializable(with = StepKindSerializer::class)
enum class StepKind { SCINTILLA, SCINTILLA_STRING, MENU_COMMAND, SEARCH }

object StepKindSerializer : KSerializer<StepKind> {
    override val descriptor = PrimitiveSerialDescriptor("app.inkpad.macro.StepKind", PrimitiveKind.INT)
    override fun serialize(encoder: Encoder, value: StepKind) = encoder.encodeInt(value.ordinal)
    override fun deserialize(decoder: Decoder): StepKind =
        StepKind.entries.getOrNull(decoder.decodeInt()) ?: throw IllegalArgumentException("unknown step kind")
}

/**
 * One step of a macro, with the Mac's JSON names: a Scintilla message (with a number or a text), a menu command, or a
 * Find / Replace operation ([search], which the search part reads).
 */
@Serializable
data class MacroStep(
    val kind: StepKind,
    val message: Int = 0,
    val wParam: Long = 0,
    val lParam: Long = 0,
    val string: String? = null,
    /** Menu command: the Mac's action name and the item's tag. */
    val action: String? = null,
    val tag: Int = 0,
    val search: JsonObject? = null,
) {
    companion object {
        fun scintilla(message: Int, wParam: Long = 0, lParam: Long = 0) = MacroStep(StepKind.SCINTILLA, message, wParam, lParam)
        fun text(message: Int, string: String, wParam: Long = 0) = MacroStep(StepKind.SCINTILLA_STRING, message, wParam, string = string)
        fun command(action: String, tag: Int = 0) = MacroStep(StepKind.MENU_COMMAND, action = action, tag = tag)
    }
}

/** A saved macro; [key] and [modifiers] are its shortcut as every platform stores it, an empty key for none. */
@Serializable
data class Macro(val name: String, val steps: List<MacroStep>, val key: String = "", val modifiers: Long = 0)
