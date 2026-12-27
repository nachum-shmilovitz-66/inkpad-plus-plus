package app.inkpad.files

import android.content.res.AssetManager
import app.inkpad.core.LanguageCatalog
import app.inkpad.core.StyleTheme
import app.inkpad.settings.ThemeSource
import java.io.IOException

/** The languages and themes that ship in the app (assets/upstream, copied from the shared files at build time). */
class UpstreamData(private val assets: AssetManager) : ThemeSource {
    val catalog: LanguageCatalog by lazy { LanguageCatalog(read("langs.model.xml")) }

    /** Inkpad's own theme, as on the other platforms, for who has no theme of the settings' to paint with. */
    val theme: StyleTheme by lazy { StyleTheme(read("themes/$DEFAULT_THEME.xml")) }

    override fun themeNames(): List<String> = try {
        assets.list("upstream/themes").orEmpty().filter { it.endsWith(".xml") }.map { it.removeSuffix(".xml") }
    } catch (_: IOException) {
        emptyList()
    }

    override fun themeData(name: String): ByteArray? = if ('/' in name) null else read("themes/$name.xml")

    override fun stylersModel(): ByteArray? = read("stylers.model.xml")

    private fun read(name: String): ByteArray? = try {
        assets.open("upstream/$name").use { it.readBytes() }
    } catch (_: IOException) {
        null
    }

    private companion object {
        const val DEFAULT_THEME = "Inkpad Light"
    }
}
