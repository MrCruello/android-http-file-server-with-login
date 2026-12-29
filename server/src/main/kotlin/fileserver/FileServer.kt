package fileserver

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.decodeURLPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.serverConfig
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.helpers.NOPLogger
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.UnknownHostException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale

/** Which connections the server answers. */
sealed interface ClientLimit {
    data object None : ClientLimit

    /** Listens on 127.0.0.1 only. */
    data object ThisDevice : ClientLimit

    /** Only the reverse proxy at this IPv4 [address], which is trusted to say who the real client is. */
    data class Proxy(val address: String) : ClientLimit

    val loopbackOnly: Boolean get() = this == ThisDevice || this == Proxy(LOOPBACK)

    companion object {
        const val LOOPBACK = "127.0.0.1"
        private val IPV4 = Regex("""(0|[1-9]\d{0,2})(\.(0|[1-9]\d{0,2})){3}""")

        fun isAddress(s: String) = IPV4.matches(s) && s.split('.').all { it.toInt() <= 255 } && s != "0.0.0.0"
    }
}

/**
 * The HTTP server: web page at "/", its JSON API under "/api/", WebDAV under "/dav/".
 *
 * [onFileCreated] is told about every new file, so the app can make it visible to the gallery.
 */
class FileServer(
    private val port: Int,
    users: List<User>,
    idleTimeoutSeconds: Int = 45,
    private val limit: ClientLimit = ClientLimit.None,
    private val onFileCreated: (File) -> Unit = {},
) {
    private val auth = Auth(users)
    private val api = FileApi(auth, limit, onFileCreated)
    private val dav = WebDav(onFileCreated)

    private val engine: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration> = embeddedServer(
        CIO,
        serverConfig(applicationEnvironment { log = NOPLogger.NOP_LOGGER }) {
            watchPaths = emptyList()
            module { intercept(ApplicationCallPipeline.Call) { handle(context); finish() } }
        },
    ) {
        connector {
            host = if (limit.loopbackOnly) ClientLimit.LOOPBACK else "0.0.0.0"
            port = this@FileServer.port
        }
        reuseAddress = true
        connectionIdleTimeoutSeconds = idleTimeoutSeconds
    }

    /** Starts listening. Throws an [IOException] if the port cannot be used. */
    fun start() {
        try {
            engine.start(wait = false)
        } catch (e: Throwable) {
            stop()
            throw generateSequence(e) { it.cause }.firstOrNull { it is IOException } ?: e
        }
    }

    fun stop() = engine.stop(gracePeriodMillis = 100, timeoutMillis = 1000)

    fun boundPort(): Int = runBlocking { engine.engine.resolvedConnectors().first().port }

    fun setUsers(users: List<User>) = auth.setUsers(users)

    private suspend fun handle(call: ApplicationCall) {
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header("Referrer-Policy", "no-referrer")
        try {
            if (limit is ClientLimit.Proxy && call.request.local.remoteAddress != limit.address) {
                throw HttpError(403, "This server only answers its reverse proxy.")
            }
            route(call)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpError) {
            respondError(call, e)
        } catch (e: Exception) {
            // Mostly disk errors: full storage, names the file system refuses, removed SD card.
            respondError(call, HttpError(500, describe(e)))
        }
    }

    private suspend fun route(call: ApplicationCall) {
        val path = decodePath(call.request.path())
        val method = call.request.httpMethod.value
        when {
            path == "/dav" || path.startsWith("/dav/") -> {
                if (method == "OPTIONS") dav.options(call)
                else dav.handle(call, method, basicAuth(call), path.removePrefix("/dav"))
            }
            // Windows and macOS look at the server root before opening the WebDAV folder.
            method == "OPTIONS" -> dav.options(call)
            method == "PROPFIND" && path == "/" -> {
                basicAuth(call)
                dav.serverRoot(call)
            }
            path.startsWith("/api/") -> api.handle(call, method, path.removePrefix("/api/"))
            method == "GET" || method == "HEAD" -> page(call, path)
            else -> throw HttpError(405, "Method not allowed.")
        }
    }

    private suspend fun basicAuth(call: ApplicationCall): User {
        val header = call.request.header(HttpHeaders.Authorization)
        if (header != null && header.startsWith("Basic ", ignoreCase = true)) {
            val pair = try {
                String(Base64.getDecoder().decode(header.substring(6).trim()))
            } catch (_: IllegalArgumentException) {
                ""
            }
            val user = withContext(Dispatchers.IO) {
                auth.check(pair.substringBefore(':'), pair.substringAfter(':', ""), clientAddress(call, limit))
            }
            if (user != null) return user
        }
        call.response.header(HttpHeaders.WWWAuthenticate, "Basic realm=\"File Server\", charset=\"UTF-8\"")
        throw HttpError(401, "Wrong username or password.")
    }

    private suspend fun page(call: ApplicationCall, path: String) {
        val (name, type) = when (path) {
            "/" -> "index.html" to ContentType.Text.Html
            "/app.js" -> "app.js" to ContentType.Text.JavaScript
            "/style.css" -> "style.css" to ContentType.Text.CSS
            else -> throw HttpError(404, "Not found.")
        }
        val bytes = FileServer::class.java.getResourceAsStream("/web/$name")!!.use { it.readBytes() }
        call.response.header(
            "Content-Security-Policy",
            "default-src 'self'; img-src 'self' data:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'",
        )
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respondBytes(bytes, type.withCharsetUtf8())
    }
}

private fun ContentType.withCharsetUtf8() = withParameter("charset", "utf-8")

fun describe(e: Exception): String = when {
    e.message?.contains("ENOSPC") == true || e.message?.contains("No space left") == true -> "The device storage is full."
    e.message?.contains("EACCES") == true || e.message?.contains("Permission denied") == true ||
        e is java.nio.file.AccessDeniedException -> "Android does not allow access to this location."
    // Android storage refuses names with characters such as : ? * " < > |
    e.message?.contains("Operation not permitted") == true -> "Android does not allow this name or location."
    else -> "The operation failed: ${(e as? java.nio.file.FileSystemException)?.reason ?: e.javaClass.simpleName}."
}

internal suspend fun respondError(call: ApplicationCall, e: HttpError) {
    if (call.response.isCommitted) throw e
    // The client may still be sending a body we did not read; do not reuse the connection for it.
    if (hasBody(call)) call.response.header(HttpHeaders.Connection, "close")
    val body = buildJsonObject {
        put("error", e.message)
        if (e.conflicts.isNotEmpty()) put("conflicts", JsonArray(e.conflicts.map(::JsonPrimitive)))
    }
    call.respondText(body.toString(), ContentType.Application.Json, HttpStatusCode.fromValue(e.status))
}

/**
 * Whom to blame for a failed login. Behind the proxy that is the last X-Forwarded-For entry: the proxy
 * added it, while earlier ones come from the client and can be made up. Without a proxy all of it can.
 */
internal fun clientAddress(call: ApplicationCall, limit: ClientLimit): String {
    val direct = call.request.local.remoteAddress
    if (limit !is ClientLimit.Proxy) return direct
    val client = lastForwarded(call, "X-Forwarded-For") ?: return direct
    if (':' !in client || !client.all { it in "0123456789abcdefABCDEF:." }) return client
    // One IPv6 customer has at least 2^64 addresses, so count the whole network as one client.
    val bytes = try {
        InetAddress.getByName(client).address // a literal, so this never asks DNS
    } catch (_: UnknownHostException) {
        return client
    }
    return if (bytes.size == 16) bytes.take(8).joinToString("") { "%02x".format(Locale.ROOT, it) } else client
}

internal fun cameByHttps(call: ApplicationCall, limit: ClientLimit): Boolean =
    limit is ClientLimit.Proxy && lastForwarded(call, "X-Forwarded-Proto").equals("https", ignoreCase = true)

private fun lastForwarded(call: ApplicationCall, header: String): String? =
    call.request.headers.getAll(header)?.lastOrNull()?.substringAfterLast(',')?.trim()?.ifEmpty { null }

internal fun hasBody(call: ApplicationCall): Boolean =
    call.request.header(HttpHeaders.TransferEncoding) != null ||
        (call.request.header(HttpHeaders.ContentLength)?.toLongOrNull() ?: 0) > 0

internal fun decodePath(raw: String): String = try {
    raw.decodeURLPart()
} catch (_: Exception) {
    throw HttpError(400, "Invalid path.")
}

private const val PATH_SAFE = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~/"

internal fun encodePath(path: String): String = buildString {
    for (b in path.toByteArray()) {
        val c = (b.toInt() and 0xff).toChar()
        if (c in PATH_SAFE) append(c) else append('%').append("%02X".format(Locale.ROOT, c.code))
    }
}

internal suspend fun readSmallBody(call: ApplicationCall, limit: Int = 1 shl 20): ByteArray {
    val channel = call.receiveChannel()
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val n = channel.readAvailable(buf)
        if (n < 0) return out.toByteArray()
        out.write(buf, 0, n)
        if (out.size() > limit) throw HttpError(413, "Request too large.")
    }
}

/** Streams the request body into [target] by way of a temp file, so a broken upload changes nothing. */
internal suspend fun receiveFile(call: ApplicationCall, target: File, replace: Boolean, mtime: Long? = null) {
    val length = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
    if (length != null && length > target.parentFile!!.usableSpace) {
        throw HttpError(507, "Not enough free space on the device.")
    }
    val channel = call.receiveChannel()
    withContext(Dispatchers.IO) {
        FileOps.viaTemp(target, replace) { tmp ->
            var total = 0L
            FileOutputStream(tmp).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = channel.readAvailable(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    total += n
                }
            }
            channel.closedCause?.let { throw it }
            if (length != null && total != length) throw HttpError(400, "The upload was cut off.")
            if (mtime != null) tmp.setLastModified(mtime)
        }
    }
}

internal fun etag(f: File) = "\"${f.length().toString(16)}-${f.lastModified().toString(16)}\""

private val HTTP_DATE = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC)

internal fun httpDate(millis: Long): String = HTTP_DATE.format(Instant.ofEpochMilli(millis))

/** Sends a file, honouring a single Range so video can seek and downloads can resume. */
internal suspend fun respondFile(call: ApplicationCall, f: File, head: Boolean, download: Boolean) {
    if (!f.exists()) throw HttpError(404, "File not found.")
    if (!f.isFile) throw HttpError(400, "Not a file.")
    if (!f.canRead()) throw HttpError(403, "Android does not allow access to this file.")
    val size = f.length()
    val tag = etag(f)
    val type = mimeType(f.name)
    val r = call.response
    r.header(HttpHeaders.ETag, tag)
    r.header(HttpHeaders.LastModified, httpDate(f.lastModified()))
    r.header(HttpHeaders.AcceptRanges, "bytes")
    r.header(HttpHeaders.CacheControl, "private, no-cache")
    // Uploaded files share the page's address. Sandboxing stops HTML or SVG from running as the user.
    if (type != "application/pdf") r.header("Content-Security-Policy", "sandbox; default-src 'none'; style-src 'unsafe-inline'; img-src 'self'; media-src 'self'")
    val disposition = if (download) "attachment" else "inline"
    r.header(HttpHeaders.ContentDisposition, "$disposition; filename*=UTF-8''${encodePath(f.name)}")

    if (call.request.header(HttpHeaders.IfNoneMatch)?.contains(tag) == true) {
        return call.respond(HttpStatusCode.NotModified)
    }
    var range: LongRange? = null
    val header = call.request.header(HttpHeaders.Range)
    val ifRange = call.request.header(HttpHeaders.IfRange)
    if (header != null && (ifRange == null || ifRange == tag)) {
        range = parseRange(header, size)
        if (range != null && range.isEmpty()) {
            r.header(HttpHeaders.ContentRange, "bytes */$size")
            return call.respond(HttpStatusCode.RequestedRangeNotSatisfiable)
        }
    }
    val sent = range ?: (0 until size)
    if (range != null) r.header(HttpHeaders.ContentRange, "bytes ${range.first}-${range.last}/$size")
    val status = if (range != null) HttpStatusCode.PartialContent else HttpStatusCode.OK
    val length = sent.last - sent.first + 1
    call.respond(if (head) HeadContent(length, type, status) else FileContent(f, sent.first, length, type, status))
}

/** Null: ignore the header and send everything. Empty: the range cannot be satisfied. */
internal fun parseRange(header: String, size: Long): LongRange? {
    val m = Regex("""bytes=(\d*)-(\d*)""").matchEntire(header.trim()) ?: return null
    val (a, b) = m.destructured
    if (a.isEmpty()) {
        val suffix = b.toLongOrNull() ?: return null
        return if (suffix == 0L || size == 0L) LongRange.EMPTY else maxOf(0, size - suffix) until size
    }
    val start = a.toLongOrNull() ?: return null
    val end = if (b.isEmpty()) size - 1 else b.toLongOrNull() ?: return null
    if (b.isNotEmpty() && end < start) return null
    return if (start >= size) LongRange.EMPTY else start..minOf(end, size - 1)
}

private class HeadContent(override val contentLength: Long, type: String, override val status: HttpStatusCode) :
    OutgoingContent.NoContent() {
    override val contentType = ContentType.parse(type)
}

private class FileContent(
    private val file: File,
    private val start: Long,
    override val contentLength: Long,
    type: String,
    override val status: HttpStatusCode,
) : OutgoingContent.WriteChannelContent() {
    override val contentType = ContentType.parse(type)

    override suspend fun writeTo(channel: ByteWriteChannel) = withContext(Dispatchers.IO) {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(64 * 1024)
            var left = contentLength
            while (left > 0) {
                val n = raf.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                if (n < 0) throw IOException("File became shorter while being sent")
                channel.writeFully(buf, 0, n)
                left -= n
            }
        }
    }
}

private val MIME = mapOf(
    "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif",
    "webp" to "image/webp", "avif" to "image/avif", "heic" to "image/heic", "bmp" to "image/bmp",
    "ico" to "image/x-icon", "svg" to "image/svg+xml",
    "mp4" to "video/mp4", "m4v" to "video/mp4", "webm" to "video/webm", "mkv" to "video/x-matroska",
    "mov" to "video/quicktime", "3gp" to "video/3gpp", "avi" to "video/x-msvideo",
    "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac", "ogg" to "audio/ogg",
    "opus" to "audio/ogg", "oga" to "audio/ogg", "wav" to "audio/wav", "flac" to "audio/flac",
    "pdf" to "application/pdf", "zip" to "application/zip", "apk" to "application/vnd.android.package-archive",
    "json" to "application/json", "xml" to "text/xml; charset=utf-8",
    "html" to "text/html; charset=utf-8", "htm" to "text/html; charset=utf-8",
    "css" to "text/css; charset=utf-8", "csv" to "text/csv; charset=utf-8",
    "txt" to "text/plain; charset=utf-8", "log" to "text/plain; charset=utf-8", "md" to "text/plain; charset=utf-8",
)

internal fun mimeType(name: String): String =
    MIME[name.substringAfterLast('.', "").lowercase(Locale.ROOT)] ?: "application/octet-stream"
