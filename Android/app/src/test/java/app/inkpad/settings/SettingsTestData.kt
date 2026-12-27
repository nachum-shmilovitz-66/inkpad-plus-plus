package app.inkpad.settings

import app.inkpad.core.TestData
import java.io.File

/** The themes as the app has them: upstream's and Inkpad's own. */
object FileThemes : ThemeSource {
    private val files = TestData.themes().associateBy { it.nameWithoutExtension }
    override fun themeNames(): List<String> = files.keys.toList()
    override fun themeData(name: String): ByteArray? = files[name]?.readBytes()
    override fun stylersModel(): ByteArray = TestData.stylers.readBytes()
}

fun themeXml(background: String = "000000") = """<?xml version="1.0" encoding="UTF-8" ?>
<NotepadPlus><LexerStyles/><GlobalStyles>
<WidgetStyle name="Default Style" styleID="32" fgColor="FFFFFF" bgColor="$background" fontName="Courier New" fontSize="10" />
</GlobalStyles></NotepadPlus>""".toByteArray()

fun File.theme(name: String, background: String = "000000"): File =
    File(this, "themes/$name.xml").also {
        it.parentFile!!.mkdirs()
        it.writeBytes(themeXml(background))
    }
