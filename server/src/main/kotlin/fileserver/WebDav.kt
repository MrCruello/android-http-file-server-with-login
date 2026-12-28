package fileserver

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.File
import java.io.StringReader
import java.net.URI
import java.nio.file.Files
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.xml.parsers.DocumentBuilderFactory

/** WebDAV class 1 and 2 (RFC 4918), so computers can mount the home folder as a network drive. */
class WebDav(private val onFileCreated: (File) -> Unit) {
    private class Lock(val token: String, val path: String, val deep: Boolean, val owner: String, var expires: Long)
    private class Prop(val ns: String, val name: String)

    // In memory, by real path, so users whose folders overlap see each other's locks.
    private val locks = HashMap<String, Lock>()

    suspend fun options(call: ApplicationCall) {
        call.response.header("DAV", "1, 2")
        call.response.header("MS-Author-Via", "DAV")
        call.response.header(
            HttpHeaders.Allow,
            "OPTIONS, GET, HEAD, PUT, DELETE, MKCOL, COPY, MOVE, PROPFIND, PROPPATCH, LOCK, UNLOCK",
        )
        call.respondText("")
    }

    /** Tells clients that look at "/" that there is a "dav" folder in it. */
    suspend fun serverRoot(call: ApplicationCall) {
        val collection = "<D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop>" +
            "<D:status>HTTP/1.1 200 OK</D:status></D:propstat>"
        multistatus(call, listOf("/", "/dav/").joinToString("") { "<D:response><D:href>$it</D:href>$collection</D:response>" })
    }

    suspend fun handle(call: ApplicationCall, method: String, user: User, path: String) {
        val home = UserRoot(user.root)
        val file = home.resolve(path)
        when (method) {
            "GET", "HEAD" -> respondFile(call, file, head = method == "HEAD", download = false)
            "PROPFIND" -> propfind(call, home, file)
            "PROPPATCH" -> proppatch(call, home, file)
            "PUT" -> put(call, home, path)
            "MKCOL" -> mkcol(call, home, path)
            "DELETE" -> delete(call, home, path)
            "COPY", "MOVE" -> transfer(call, home, path, move = method == "MOVE")
            "LOCK" -> lock(call, home, file)
            "UNLOCK" -> unlock(call, file)
            else -> throw HttpError(405, "Method not allowed.")
        }
    }

    // ---- Properties ----

    private suspend fun propfind(call: ApplicationCall, home: UserRoot, file: File) {
        val doc = xml(readSmallBody(call))
        if (!file.exists()) throw HttpError(404, "Not found.")
        val prop = doc?.documentElement?.children()?.firstOrNull { it.localName == "prop" }
        val wanted = prop?.children()?.map { Prop(it.namespaceURI.orEmpty(), it.localName) }
        val namesOnly = doc?.documentElement?.children()?.any { it.localName == "propname" } == true
        // "infinity" is treated as 1: walking a whole phone would take minutes.
        val depth = call.request.header("Depth") ?: "1"
        val body = withContext(Dispatchers.IO) {
            val files = if (depth != "0" && file.isDirectory) listOf(file) + home.list(file) else listOf(file)
            files.joinToString("") { response(home, it, wanted, namesOnly) }
        }
        multistatus(call, body)
    }

    private fun response(home: UserRoot, f: File, wanted: List<Prop>?, namesOnly: Boolean): String {
        val props = properties(f, quota = wanted?.any { it.name.startsWith("quota-") } == true)
        val found = StringBuilder()
        val missing = StringBuilder()
        if (wanted == null) {
            props.forEach { (name, value) -> found.append(if (namesOnly) "<D:$name/>" else "<D:$name>$value</D:$name>") }
        } else {
            for (p in wanted) {
                val value = if (p.ns == "DAV:") props[p.name] else null
                if (value != null) found.append("<D:${p.name}>$value</D:${p.name}>")
                else missing.append("<x:${p.name} xmlns:x=\"${escape(p.ns)}\"/>".let { if (p.ns.isEmpty()) "<${p.name} xmlns=\"\"/>" else it })
            }
        }
        return buildString {
            append("<D:response><D:href>").append(href(home, f)).append("</D:href>")
            if (found.isNotEmpty() || missing.isEmpty()) append(propstat(found, "200 OK"))
            if (missing.isNotEmpty()) append(propstat(missing, "404 Not Found"))
            append("</D:response>")
        }
    }

    private fun propstat(props: CharSequence, status: String) =
        "<D:propstat><D:prop>$props</D:prop><D:status>HTTP/1.1 $status</D:status></D:propstat>"

    private fun properties(f: File, quota: Boolean): Map<String, String> = buildMap {
        val dir = f.isDirectory
        put("displayname", escape(f.name))
        put("resourcetype", if (dir) "<D:collection/>" else "")
        put("getlastmodified", httpDate(f.lastModified()))
        put("creationdate", Instant.ofEpochMilli(f.lastModified() / 1000 * 1000).toString())
        if (!dir) {
            put("getcontentlength", f.length().toString())
            put("getcontenttype", mimeType(f.name))
            put("getetag", escape(etag(f)))
        }
        if (dir && quota) {
            put("quota-available-bytes", f.usableSpace.toString())
            put("quota-used-bytes", (f.totalSpace - f.usableSpace).toString())
        }
        put(
            "supportedlock",
            "<D:lockentry><D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockentry>",
        )
        put("lockdiscovery", locksOn(f).joinToString("") { activeLock(it) })
    }

    /** Only file times are stored; Windows gives up on a copy if it cannot set them. */
    private suspend fun proppatch(call: ApplicationCall, home: UserRoot, file: File) {
        val doc = xml(readSmallBody(call)) ?: throw HttpError(400, "Missing body.")
        if (!file.exists()) throw HttpError(404, "Not found.")
        checkLocks(call, file)
        val done = StringBuilder()
        val refused = StringBuilder()
        for (action in doc.documentElement.children()) for (prop in action.children().filter { it.localName == "prop" }) {
            for (p in prop.children()) {
                val ns = p.namespaceURI.orEmpty()
                val name = "<x:${p.localName} xmlns:x=\"${escape(ns)}\"/>"
                val microsoft = ns == "urn:schemas-microsoft-com:"
                val isTime = (microsoft && p.localName == "Win32LastModifiedTime") || (ns == "DAV:" && p.localName == "getlastmodified")
                if (action.localName == "set" && isTime) {
                    parseDate(p.textContent.trim())?.let(file::setLastModified)
                    done.append(name)
                } else if (microsoft) {
                    done.append(name)
                } else {
                    refused.append(name)
                }
            }
        }
        multistatus(
            call,
            "<D:response><D:href>${href(home, file)}</D:href>" +
                (if (done.isNotEmpty()) propstat(done, "200 OK") else "") +
                (if (refused.isNotEmpty()) propstat(refused, "403 Forbidden") else "") + "</D:response>",
        )
    }

    private fun parseDate(s: String): Long? = try {
        ZonedDateTime.parse(s, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    } catch (_: Exception) {
        null
    }

    // ---- Changing files ----

    private suspend fun put(call: ApplicationCall, home: UserRoot, path: String) {
        val target = home.resolveItem(path)
        if (target.isDirectory || path.endsWith("/")) throw HttpError(405, "There is a folder with this name.")
        if (target.parentFile?.isDirectory != true) throw HttpError(409, "The folder does not exist.")
        // Storing part of a file as if it were all of it would corrupt it (RFC 9110, 14.5).
        if (call.request.header(HttpHeaders.ContentRange) != null) throw HttpError(400, "Partial uploads are not supported.")
        checkLocks(call, target)
        val existed = target.exists()
        if (existed && call.request.header(HttpHeaders.IfNoneMatch) == "*") throw HttpError(412, "Already exists.")
        call.request.header(HttpHeaders.IfMatch)?.let {
            if (!existed || (it != "*" && etag(target) !in it)) throw HttpError(412, "The file has changed.")
        }
        // rclone and ownCloud-style clients send the original time.
        val mtime = call.request.header("X-OC-Mtime")?.toDoubleOrNull()?.let { (it * 1000).toLong() }
        receiveFile(call, target, replace = true, mtime = mtime)
        if (mtime != null) call.response.header("X-OC-Mtime", "accepted")
        onFileCreated(target)
        call.response.header(HttpHeaders.ETag, etag(target))
        call.respond(if (existed) HttpStatusCode.NoContent else HttpStatusCode.Created)
    }

    private suspend fun mkcol(call: ApplicationCall, home: UserRoot, path: String) {
        val dir = home.resolve(path)
        if (hasBody(call)) throw HttpError(415, "Unexpected body.")
        if (FileOps.exists(dir)) throw HttpError(405, "Already exists.")
        if (dir.parentFile?.isDirectory != true) throw HttpError(409, "The parent folder does not exist.")
        checkLocks(call, dir)
        withContext(Dispatchers.IO) { Files.createDirectory(dir.toPath()) }
        call.respond(HttpStatusCode.Created)
    }

    private suspend fun delete(call: ApplicationCall, home: UserRoot, path: String) {
        val file = home.resolveItem(path)
        if (!FileOps.exists(file)) throw HttpError(404, "Not found.")
        checkLocks(call, file, below = true)
        withContext(Dispatchers.IO) { FileOps.deleteTree(file) }
        forgetLocks(file)
        call.respond(HttpStatusCode.NoContent)
    }

    private suspend fun transfer(call: ApplicationCall, home: UserRoot, path: String, move: Boolean) {
        val src = home.resolveItem(path)
        val header = call.request.header("Destination") ?: throw HttpError(400, "Missing Destination.")
        val destPath = try {
            decodePath(URI(header).rawPath)
        } catch (_: Exception) {
            throw HttpError(400, "Invalid Destination.")
        }
        if (!destPath.startsWith("/dav/")) throw HttpError(502, "Destination is on another server.")
        val target = home.resolveItem(destPath.removePrefix("/dav"))
        if (move) checkLocks(call, src, below = true)
        checkLocks(call, target, below = true)
        val existed = FileOps.exists(target)
        val overwrite = !call.request.header("Overwrite").equals("F", ignoreCase = true)
        if (existed && !overwrite) throw HttpError(412, "Already exists.")
        val deep = move || call.request.header("Depth") != "0"
        withContext(Dispatchers.IO) { FileOps.transfer(src, target, move, overwrite, deep) }
        if (move) forgetLocks(src)
        onFileCreated(target)
        call.respond(if (existed) HttpStatusCode.NoContent else HttpStatusCode.Created)
    }

    // ---- Locks ----

    private suspend fun lock(call: ApplicationCall, home: UserRoot, file: File) {
        val doc = xml(readSmallBody(call))
        val seconds = call.request.header("Timeout")?.let { Regex("""Second-(\d{1,9})""").find(it) }
            ?.groupValues?.get(1)?.toLong()?.coerceIn(1, MAX_LOCK_SECONDS) ?: MAX_LOCK_SECONDS
        val expires = System.currentTimeMillis() + seconds * 1000
        if (doc == null) { // refresh
            val tokens = sentTokens(call)
            val lock = locksOn(file).firstOrNull { it.token in tokens } ?: throw HttpError(412, "No such lock.")
            synchronized(locks) { lock.expires = expires }
            return respondLock(call, lock, HttpStatusCode.OK)
        }
        val info = doc.documentElement.children()
        if (info.any { s -> s.localName == "lockscope" && s.children().any { it.localName == "shared" } }) {
            throw HttpError(403, "Shared locks are not supported.")
        }
        if (file.parentFile?.isDirectory != true) throw HttpError(409, "The folder does not exist.")
        val lock = Lock(
            token = "opaquelocktoken:${UUID.randomUUID()}",
            path = file.path,
            deep = call.request.header("Depth") != "0",
            owner = info.firstOrNull { it.localName == "owner" }?.let(::ownerXml).orEmpty(),
            expires = expires,
        )
        synchronized(locks) {
            if (locksOn(file).isNotEmpty() || (lock.deep && locksBelow(file).isNotEmpty())) throw HttpError(423, "Locked.")
            locks[lock.token] = lock
        }
        val created = !file.exists()
        if (created) { // Locking a new name reserves it with an empty file.
            home.resolveItem(home.clientPath(file))
            withContext(Dispatchers.IO) { Files.createFile(file.toPath()) }
        }
        call.response.header("Lock-Token", "<${lock.token}>")
        respondLock(call, lock, if (created) HttpStatusCode.Created else HttpStatusCode.OK)
    }

    private suspend fun respondLock(call: ApplicationCall, lock: Lock, status: HttpStatusCode) = call.respondText(
        "$XML_HEADER<D:prop xmlns:D=\"DAV:\"><D:lockdiscovery>${activeLock(lock)}</D:lockdiscovery></D:prop>",
        XML_TYPE, status,
    )

    private suspend fun unlock(call: ApplicationCall, file: File) {
        val token = call.request.header("Lock-Token")?.trim('<', '>', ' ') ?: throw HttpError(400, "Missing Lock-Token.")
        synchronized(locks) {
            if (locksOn(file).none { it.token == token }) throw HttpError(409, "No such lock.")
            locks.remove(token)
        }
        call.respond(HttpStatusCode.NoContent)
    }

    private fun ownerXml(owner: Element): String {
        val href = owner.children().firstOrNull { it.localName == "href" }
        return if (href != null) "<D:href>${escape(href.textContent.trim())}</D:href>" else escape(owner.textContent.trim())
    }

    private fun activeLock(l: Lock): String =
        "<D:activelock><D:locktype><D:write/></D:locktype><D:lockscope><D:exclusive/></D:lockscope>" +
            "<D:depth>${if (l.deep) "infinity" else "0"}</D:depth><D:owner>${l.owner}</D:owner>" +
            "<D:timeout>Second-${maxOf(0, (l.expires - System.currentTimeMillis()) / 1000)}</D:timeout>" +
            "<D:locktoken><D:href>${l.token}</D:href></D:locktoken></D:activelock>"

    private fun sentTokens(call: ApplicationCall): Set<String> =
        Regex("""<(opaquelocktoken:[^>]+)>""").findAll(call.request.header("If").orEmpty()).map { it.groupValues[1] }.toSet()

    /** Throws 423 if [file] (or something [below] it) is locked and the client did not send the lock's token. */
    private fun checkLocks(call: ApplicationCall, file: File, below: Boolean = false) {
        val tokens = sentTokens(call)
        val relevant = locksOn(file) + if (below) locksBelow(file) else emptyList()
        if (relevant.any { it.token !in tokens }) throw HttpError(423, "Locked by another program.")
    }

    private fun locksOn(file: File): List<Lock> = liveLocks { it.path == file.path || (it.deep && under(file.path, it.path)) }

    private fun locksBelow(file: File): List<Lock> = liveLocks { under(it.path, file.path) }

    private fun under(path: String, folder: String) = path.startsWith(folder.trimEnd('/') + "/")

    private inline fun liveLocks(test: (Lock) -> Boolean): List<Lock> = synchronized(locks) {
        val now = System.currentTimeMillis()
        locks.values.removeAll { it.expires < now }
        locks.values.filter(test)
    }

    private fun forgetLocks(file: File) = synchronized(locks) {
        locks.values.removeAll { it.path == file.path || under(it.path, file.path) }
    }

    // ---- XML ----

    private fun href(home: UserRoot, f: File): String {
        val path = "/dav" + home.clientPath(f)
        return encodePath(if (f.isDirectory) "$path/" else path)
    }

    private suspend fun multistatus(call: ApplicationCall, responses: String) = call.respondText(
        "$XML_HEADER<D:multistatus xmlns:D=\"DAV:\">$responses</D:multistatus>",
        XML_TYPE, HttpStatusCode.MultiStatus,
    )

    private fun xml(body: ByteArray): Document? {
        if (body.isEmpty()) return null
        // No WebDAV client sends a DOCTYPE; refusing it rules out entity attacks. Zero bytes are
        // dropped so UTF-16 text is caught too.
        if ("<!DOCTYPE" in String(body.filter { it != 0.toByte() }.toByteArray(), Charsets.ISO_8859_1).uppercase()) {
            throw HttpError(400, "Invalid XML.")
        }
        return try {
            val builder = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
            builder.setEntityResolver { _, _ -> InputSource(StringReader("")) }
            builder.setErrorHandler(null)
            builder.parse(ByteArrayInputStream(body))
        } catch (_: Exception) {
            throw HttpError(400, "Invalid XML.")
        }
    }

    private fun Node.children(): List<Element> =
        (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>()

    private fun escape(s: String): String = buildString {
        for (c in s) when {
            c == '&' -> append("&amp;")
            c == '<' -> append("&lt;")
            c == '>' -> append("&gt;")
            c == '"' -> append("&quot;")
            c < ' ' && c != '\t' && c != '\n' && c != '\r' -> append('\uFFFD') // not allowed in XML
            else -> append(c)
        }
    }

    private companion object {
        const val XML_HEADER = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
        const val MAX_LOCK_SECONDS = 3600L
        val XML_TYPE = ContentType.parse("application/xml; charset=utf-8")
    }
}
