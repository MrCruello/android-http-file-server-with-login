package fileserver

import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The JSON API used by the web page. */
class FileApi(private val auth: Auth, private val limit: ClientLimit, private val onFileCreated: (File) -> Unit) {

    suspend fun handle(call: ApplicationCall, method: String, action: String) {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        // Other web sites cannot add this header, so they cannot make the user's browser change files.
        if (method != "GET" && method != "HEAD" && call.request.header("X-File-Server") == null) {
            throw HttpError(403, "Missing X-File-Server header.")
        }
        val token = call.request.cookies[COOKIE]
        if (action == "login" && method == "POST") return login(call)
        if (action == "logout" && method == "POST") {
            auth.closeSession(token)
            return ok(call)
        }
        val user = auth.session(token) ?: throw HttpError(401, "Please log in.")
        val home = UserRoot(user.root)
        when ("$method $action") {
            "GET me" -> json(call, buildJsonObject { put("user", user.name) })
            "GET list" -> json(call, withContext(Dispatchers.IO) { list(home, home.resolve(param(call, "path"))) })
            "GET file", "HEAD file" -> {
                val f = home.resolve(param(call, "path"))
                respondFile(call, f, head = method == "HEAD", download = call.request.queryParameters["download"] != null)
            }
            "PUT file" -> upload(call, home)
            "GET zip" -> zip(call, home)
            "POST mkdir", "POST rename", "POST delete", "POST copy", "POST move" -> {
                val body = body(call)
                withContext(Dispatchers.IO) {
                    when (action) {
                        "mkdir" -> mkdir(home, body)
                        "rename" -> rename(home, body)
                        "delete" -> body.strings("paths").map(home::resolveItem).forEach(FileOps::deleteTree)
                        else -> transfer(home, body, move = action == "move")
                    }
                }
                ok(call)
            }
            else -> throw HttpError(404, "Not found.")
        }
    }

    private suspend fun login(call: ApplicationCall) {
        val body = body(call)
        val user = withContext(Dispatchers.IO) {
            auth.check(body.string("user"), body.string("password"), clientAddress(call, limit))
        } ?: throw HttpError(401, "Wrong username or password.")
        val token = auth.openSession(user)
        call.response.cookies.append(
            Cookie(
                COOKIE, token, path = "/api", httpOnly = true, secure = cameByHttps(call, limit), maxAge = 7 * 24 * 3600,
                extensions = mapOf("SameSite" to "Strict"),
            ),
        )
        json(call, buildJsonObject { put("user", user.name) })
    }

    private fun list(home: UserRoot, dir: File): JsonObject {
        val files = home.list(dir)
        return buildJsonObject {
            put("free", dir.usableSpace)
            putJsonArray("items") {
                for (f in files) addJsonObject {
                    val isDir = f.isDirectory
                    put("name", f.name)
                    put("dir", isDir)
                    put("size", if (isDir) 0 else f.length())
                    put("mtime", f.lastModified())
                }
            }
        }
    }

    private suspend fun upload(call: ApplicationCall, home: UserRoot) {
        val q = call.request.queryParameters
        var target = home.resolveItem(param(call, "path"))
        FileOps.checkName(target.name)
        val mode = q["conflict"] ?: "fail"
        val parent = target.parentFile!!
        if (!parent.isDirectory) {
            // Dropping a folder on the page uploads its files with their sub-folders.
            if (q["parents"] == null || !(parent.mkdirs() || parent.isDirectory)) {
                throw HttpError(409, "The destination folder does not exist.")
            }
        }
        if (target.isDirectory && mode == "replace") throw HttpError(409, "There is a folder with this name.")
        if (mode == "keep") target = FileOps.freeName(target)
        // Checked before reading the body, so a clash is reported without uploading everything first.
        if (FileOps.exists(target) && mode != "replace") throw HttpError(409, "Already exists.", listOf(target.name))
        // The text editor refuses to overwrite changes made elsewhere since the file was opened.
        val expected = q["etag"]
        if (expected != null && (!target.exists() || etag(target) != expected)) {
            throw HttpError(412, "The file was changed by someone else since you opened it.")
        }
        receiveFile(call, target, replace = mode == "replace", mtime = q["mtime"]?.toLongOrNull())
        onFileCreated(target)
        json(call, buildJsonObject { put("name", target.name); put("etag", etag(target)) })
    }

    private fun mkdir(home: UserRoot, body: JsonObject) {
        val dir = home.resolveItem(body.string("path"))
        FileOps.checkName(dir.name)
        if (FileOps.exists(dir)) throw HttpError(409, "Already exists.", listOf(dir.name))
        Files.createDirectory(dir.toPath())
    }

    private fun rename(home: UserRoot, body: JsonObject) {
        val src = home.resolveItem(body.string("path"))
        val target = File(src.parentFile, FileOps.checkName(body.string("name")))
        if (src.name != target.name) FileOps.transfer(src, target, move = true, replace = false)
    }

    private fun transfer(home: UserRoot, body: JsonObject, move: Boolean) {
        val dest = home.resolve(body.string("dest"))
        if (!dest.isDirectory) throw HttpError(409, "The destination folder does not exist.")
        val mode = body["conflict"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: "fail"
        // Copying next to the original always makes a second copy; it can never replace itself.
        val jobs = body.strings("paths").map(home::resolveItem).map { src ->
            val target = File(dest, src.name)
            val here = src.parentFile == dest
            if (move && here) throw HttpError(409, "${src.name} is already in this folder.")
            src to if (mode == "keep" || here) FileOps.freeName(target) else target
        }
        if (mode == "fail") {
            val clashes = jobs.map { it.second }.filter(FileOps::exists).map { it.name }
            if (clashes.isNotEmpty()) throw HttpError(409, "Already exists.", clashes)
        }
        for ((src, target) in jobs) {
            FileOps.transfer(src, target, move, replace = mode == "replace")
            onFileCreated(target)
        }
    }

    private suspend fun zip(call: ApplicationCall, home: UserRoot) {
        val items = call.request.queryParameters.getAll("path").orEmpty().map(home::resolve)
        if (items.isEmpty()) throw HttpError(400, "Nothing selected.")
        items.forEach { if (!it.exists()) throw HttpError(404, "${it.name} was not found.") }
        val name = if (items.size == 1 && items[0] != home.root) items[0].name else "files"
        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename*=UTF-8''${encodePath("$name.zip")}")
        call.respondOutputStream(ContentType.Application.Zip) { writeZip(this, items) }
    }

    private fun writeZip(out: OutputStream, items: List<File>) {
        val zip = ZipOutputStream(out)
        zip.setLevel(Deflater.BEST_SPEED)
        for (item in items) {
            val top = item.canonicalFile.toPath()
            fun name(p: Path) = if (p == top) item.name else "${item.name}/${top.relativize(p)}"
            Files.walkFileTree(top, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    zip.putNextEntry(ZipEntry(name(dir) + "/").apply { time = attrs.lastModifiedTime().toMillis() })
                    zip.closeEntry()
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isRegularFile || file.toString() in FileOps.activeTemps) return FileVisitResult.CONTINUE
                    zip.putNextEntry(ZipEntry(name(file)).apply { time = attrs.lastModifiedTime().toMillis() })
                    // An unreadable file aborts the download: better a failed zip than one silently missing files.
                    Files.newInputStream(file).use { it.copyTo(zip, 64 * 1024) }
                    zip.closeEntry()
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = throw exc
            })
        }
        zip.finish()
        zip.flush()
    }

    private fun param(call: ApplicationCall, name: String): String =
        call.request.queryParameters[name] ?: throw HttpError(400, "Missing $name.")

    private suspend fun body(call: ApplicationCall): JsonObject = try {
        Json.parseToJsonElement(String(readSmallBody(call))) as JsonObject
    } catch (e: HttpError) {
        throw e
    } catch (_: Exception) {
        throw HttpError(400, "Invalid request.")
    }

    private fun JsonObject.string(name: String): String =
        (this[name] as? JsonPrimitive)?.contentOrNull ?: throw HttpError(400, "Missing $name.")

    private fun JsonObject.strings(name: String): List<String> =
        (this[name] as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull ?: throw HttpError(400, "Invalid $name.") }
            ?.ifEmpty { null } ?: throw HttpError(400, "Missing $name.")

    private suspend fun ok(call: ApplicationCall) = json(call, buildJsonObject { put("ok", true) })

    private suspend fun json(call: ApplicationCall, value: JsonObject) =
        call.respondText(value.toString(), ContentType.Application.Json)

    private companion object {
        const val COOKIE = "fs_session"
    }
}
