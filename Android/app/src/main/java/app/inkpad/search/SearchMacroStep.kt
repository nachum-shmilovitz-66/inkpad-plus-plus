package app.inkpad.search

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A Find / Replace dialog operation as recorded in a macro; the JSON is the desktop's (macros.json). */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class SearchMacroStep(
    val operation: Operation,
    val findText: String,
    @EncodeDefault val replaceText: String = "",
    val options: SearchOptions,
    /** Find in Files: the folder; on Android the tree's address. */
    @EncodeDefault val directory: String = "",
    @EncodeDefault val filters: String = "",
) {
    @Serializable
    enum class Operation {
        @SerialName("findNext") FIND_NEXT,
        @SerialName("findPrevious") FIND_PREVIOUS,
        @SerialName("replace") REPLACE,
        @SerialName("replaceAll") REPLACE_ALL,
        @SerialName("count") COUNT,
        @SerialName("markAll") MARK_ALL,
        @SerialName("clearMarks") CLEAR_MARKS,
        @SerialName("findAllInCurrent") FIND_ALL_IN_CURRENT,
        @SerialName("findAllInOpened") FIND_ALL_IN_OPENED,
        @SerialName("replaceAllInOpened") REPLACE_ALL_IN_OPENED,
        @SerialName("findInFiles") FIND_IN_FILES,
        @SerialName("replaceInFiles") REPLACE_IN_FILES,
    }
}
