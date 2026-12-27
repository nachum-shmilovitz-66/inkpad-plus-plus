package app.inkpad.help

import app.inkpad.feedback.FeedbackMail
import app.inkpad.update.PackageFacts
import java.io.File
import java.nio.file.Files

/** Answers from a script, in order, and remembers what was asked. Nothing here reaches a network. */
class ScriptedHttp(vararg answers: (HttpRequest) -> HttpResponse) : Http {
    val script = ArrayDeque(answers.toList())
    val requests = mutableListOf<HttpRequest>()
    val urls get() = requests.map { it.url }

    override fun send(request: HttpRequest): HttpResponse {
        requests += request
        return checkNotNull(script.removeFirstOrNull()) { "not expected: ${request.url}" }(request)
    }
}

fun answer(status: Int, body: String = "", vararg headers: Pair<String, String>): (HttpRequest) -> HttpResponse =
    { HttpResponse(status, mapOf(*headers), body.toByteArray()) }

fun redirect(to: String) = answer(302, "", "Location" to to)

/** Hands the bytes to the request's sink, as the real one does. */
fun file(bytes: ByteArray): (HttpRequest) -> HttpResponse = { request ->
    bytes.toList().chunked(1000).forEach { part -> request.sink!!(part.toByteArray(), part.size) }
    HttpResponse(200)
}

class FakePhone(private val own: PackageFacts, private val downloaded: PackageFacts? = null) : Phone {
    var allowed = true
    var opens = true
    val installedFiles = mutableListOf<File>()
    val pages = mutableListOf<String>()
    var permissionPages = 0
    override fun installed() = own
    override fun archive(file: File) = downloaded
    override fun canInstall() = allowed
    override fun openInstallPermission() = true.also { permissionPages++ }
    override fun install(apk: File) = opens.also { if (it) installedFiles += apk }
    override fun openPage(url: String) = true.also { pages += url }
    override fun mail(mail: FeedbackMail) = true
}

fun temporaryFolder(): File = Files.createTempDirectory("inkpad-help").toFile().apply { deleteOnExit() }
