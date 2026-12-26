package app.inkpad.core

import java.io.File

/** The real data files, read from the repository. */
object TestData {
    private val repository = File(checkNotNull(System.getProperty("inkpad.repository")) { "inkpad.repository is not set" })

    val langs = File(repository, "vendor/upstream/PowerEditor/src/langs.model.xml")
    val stylers = File(repository, "vendor/upstream/PowerEditor/src/stylers.model.xml")
    val inkpadLight = File(repository, "Themes/Inkpad Light.xml")

    fun themes(): List<File> =
        File(repository, "vendor/upstream/PowerEditor/installer/themes").listFiles { f -> f.extension == "xml" }!!.toList() + inkpadLight
}

fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
