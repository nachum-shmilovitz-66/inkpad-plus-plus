package app.inkpad.files

import android.content.res.AssetManager
import app.inkpad.core.LanguageCatalog
import app.inkpad.core.StyleTheme
import java.io.IOException

/** The languages and themes that ship in the app (assets/upstream, copied from the shared files at build time). */
class UpstreamData(private val assets: AssetManager) {
    val catalog: LanguageCatalog by lazy { LanguageCatalog(read("langs.model.xml")) }

    /** Inkpad's own theme, as on the other platforms; choosing one comes with the settings. */
    val theme: StyleTheme by lazy { StyleTheme(read("themes/$DEFAULT_THEME.xml")) }

    private fun read(name: String): ByteArray? = try {
        assets.open("upstream/$name").use { it.readBytes() }
    } catch (_: IOException) {
        null
    }

    private companion object {
        const val DEFAULT_THEME = "Inkpad Light"
    }
}
