package fileserver

import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.net.ConnectException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.nio.file.Files
import java.util.Base64
import java.util.zip.ZipInputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Talks to a real server over a real port. */
class ServerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var home: File
    private lateinit var bobHome: File
    private lateinit var server: FileServer
    private lateinit var alice: User
    private lateinit var bob: User
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private var port = 0

    @Before
    fun start() {
        home = tmp.newFolder("alice")
        bobHome = tmp.newFolder("bob")
        alice = User("alice", Passwords.hash("sécret:1"), home.path)
        bob = User("bob", Passwords.hash("hunter2"), bobHome.path)
        server = FileServer(0, listOf(alice, bob), idleTimeoutSeconds = 2)
        server.start()
        port = server.boundPort()
    }

    @After
    fun stop() = server.stop()

    private fun send(
        method: String,
        path: String,
        body: ByteArray? = null,
        headers: Map<String, String> = emptyMap(),
    ): HttpResponse<ByteArray> {
        val b = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .method(method, if (body == null) BodyPublishers.noBody() else BodyPublishers.ofByteArray(body))
        headers.forEach { (k, v) -> b.header(k, v) }
        return http.send(b.build(), BodyHandlers.ofByteArray())
    }

    private val HttpResponse<ByteArray>.text get() = String(body())
    private fun HttpResponse<*>.header(name: String): String? = headers().firstValue(name).orElse(null)
    private fun q(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun login(user: String, password: String): HttpResponse<ByteArray> = send(
        "POST", "/api/login", """{"user":"$user","password":"$password"}""".toByteArray(), mapOf("X-File-Server" to "1"),
    )

    private fun session(user: String = "alice", password: String = "sécret:1"): Map<String, String> {
        val r = login(user, password)
        assertEquals(200, r.statusCode(), r.text)
        return mapOf("Cookie" to r.header("Set-Cookie")!!.substringBefore(';'), "X-File-Server" to "1")
    }

    private fun basic(user: String = "alice", password: String = "sécret:1") =
        mapOf("Authorization" to "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray()))

    private fun post(s: Map<String, String>, action: String, json: String) = send("POST", "/api/$action", json.toByteArray(), s)

    private fun raw(request: String): String = Socket("127.0.0.1", port).use {
        it.soTimeout = 5000
        it.getOutputStream().write(request.toByteArray())
        it.getInputStream().readBytes().decodeToString()
    }

    // ---- Login ----

    @Test
    fun `api and dav need a login`() {
        assertEquals(401, send("GET", "/api/list?path=").statusCode())
        assertEquals(401, send("GET", "/api/list?path=", headers = mapOf("Cookie" to "fs_session=nope")).statusCode())
        val dav = send("PROPFIND", "/dav/")
        assertEquals(401, dav.statusCode())
        assertContains(dav.header("WWW-Authenticate")!!, "Basic")
        assertEquals(401, login("alice", "wrong").statusCode())
        assertEquals(401, login("nobody", "x").statusCode())
        assertEquals(200, send("GET", "/").statusCode())
    }

    @Test
    fun `session cookie is protected and logout ends the session`() {
        val cookie = login("alice", "sécret:1").header("Set-Cookie")!!
        assertContains(cookie, "HttpOnly")
        assertContains(cookie, "SameSite=Strict")
        val s = session()
        assertEquals(200, send("GET", "/api/me", headers = s).statusCode())
        assertEquals(200, post(s, "logout", "{}").statusCode())
        assertEquals(401, send("GET", "/api/me", headers = s).statusCode())
    }

    @Test
    fun `changes without the custom header are refused`() {
        val cookieOnly = session() - "X-File-Server"
        assertEquals(403, post(cookieOnly, "mkdir", """{"path":"/x"}""").statusCode())
        assertFalse(File(home, "x").exists())
    }

    @Test
    fun `guessing is blocked but signed in clients keep working`() {
        assertEquals(207, send("PROPFIND", "/dav/", headers = basic() + ("Depth" to "0")).statusCode())
        val s = session()
        repeat(5) { assertEquals(401, login("alice", "guess$it").statusCode()) }
        assertEquals(429, login("alice", "guess").statusCode())
        assertEquals(429, login("bob", "hunter2").statusCode())
        assertEquals(200, send("GET", "/api/me", headers = s).statusCode())
        assertEquals(207, send("PROPFIND", "/dav/", headers = basic() + ("Depth" to "0")).statusCode())
    }

    @Test
    fun `block time grows and ends`() {
        var time = 0L
        val auth = Auth(listOf(alice)) { time }
        repeat(5) { assertNull(auth.check("alice", "no", "1.2.3.4")) }
        assertEquals(429, assertFailsWith<HttpError> { auth.check("alice", "sécret:1", "1.2.3.4") }.status)
        assertNotNull(auth.check("alice", "sécret:1", "5.6.7.8"))
        time += 2_001
        assertNull(auth.check("alice", "no", "1.2.3.4"))
        time += 2_001
        assertFailsWith<HttpError> { auth.check("alice", "other", "1.2.3.4") }
        time += 2_001
        assertNull(auth.check("alice", "other", "1.2.3.4"))
    }

    /** An address of this computer other than 127.0.0.1, to connect from "another device". */
    private val lan: String = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList() }.first { it is Inet4Address }.hostAddress

    private fun restart(limit: ClientLimit) {
        server.stop()
        server = FileServer(0, listOf(alice, bob), idleTimeoutSeconds = 2, limit = limit)
        server.start()
        port = server.boundPort()
    }

    private fun status(host: String, method: String, path: String, headers: Map<String, String>): Int {
        val b = HttpRequest.newBuilder(URI("http://$host:$port$path")).method(method, BodyPublishers.noBody())
        headers.forEach { (k, v) -> b.header(k, v) }
        return http.send(b.build(), BodyHandlers.discarding()).statusCode()
    }

    @Test
    fun `limited to this device, other addresses do not even connect`() {
        assertEquals(207, status(lan, "PROPFIND", "/dav/", basic()), "not limited yet")
        for (limit in listOf(ClientLimit.ThisDevice, ClientLimit.Proxy("127.0.0.1"))) {
            restart(limit)
            assertEquals(207, send("PROPFIND", "/dav/", headers = basic()).statusCode())
            assertFailsWith<ConnectException> { status(lan, "GET", "/", emptyMap()) }
        }
    }

    @Test
    fun `only the proxy gets an answer`() {
        restart(ClientLimit.Proxy(lan))
        val fake = basic() + mapOf("X-Forwarded-For" to lan, "X-File-Server" to "1")
        for ((method, path) in listOf("GET" to "/", "GET" to "/api/list?path=/", "POST" to "/api/login",
            "PROPFIND" to "/dav/", "PROPFIND" to "/", "OPTIONS" to "/")) {
            assertEquals(403, status("127.0.0.1", method, path, fake), "$method $path")
        }
        assertEquals(207, status(lan, "PROPFIND", "/dav/", basic()))
        assertEquals(200, status(lan, "GET", "/", emptyMap()))
    }

    @Test
    fun `behind the proxy only the guessing client is blocked`() {
        restart(ClientLimit.Proxy("127.0.0.1"))
        fun attempt(from: String, password: String = "wrong") =
            send("PROPFIND", "/dav/", headers = basic("alice", password) + ("X-Forwarded-For" to from)).statusCode()
        repeat(5) { assertEquals(401, attempt("10.9.9.$it, 203.0.113.7")) }
        assertEquals(429, attempt("10.9.9.99, 203.0.113.7"), "made-up first entries do not help")
        assertEquals(207, attempt("203.0.113.8", "sécret:1"))
        repeat(5) { assertEquals(401, attempt("2001:db8:1:2::$it")) }
        assertEquals(429, attempt("2001:db8:1:2:ffff::1"), "same IPv6 network")
        assertEquals(401, attempt("2001:db8:1:3::1"))
        assertEquals(401, attempt("::::"), "nonsense is only a name")
    }

    @Test
    fun `without a proxy its headers mean nothing`() {
        val https = mapOf("X-File-Server" to "1", "X-Forwarded-Proto" to "https")
        val login = """{"user":"alice","password":"sécret:1"}""".toByteArray()
        assertFalse("Secure" in send("POST", "/api/login", login, https).header("Set-Cookie")!!)
        repeat(5) {
            assertEquals(401, send("PROPFIND", "/dav/", headers = basic("alice", "no") + ("X-Forwarded-For" to "10.0.0.$it")).statusCode())
        }
        assertEquals(429, send("PROPFIND", "/dav/", headers = basic("alice", "no") + ("X-Forwarded-For" to "10.0.0.9")).statusCode())

        restart(ClientLimit.Proxy("127.0.0.1"))
        assertContains(send("POST", "/api/login", login, https).header("Set-Cookie")!!, "Secure")
        assertFalse("Secure" in login("alice", "sécret:1").header("Set-Cookie")!!)
    }

    @Test
    fun `proxy addresses are checked`() {
        for (good in listOf("127.0.0.1", "192.168.1.255", "10.0.0.1")) assertTrue(ClientLimit.isAddress(good), good)
        for (bad in listOf("", "0.0.0.0", "1.2.3", "1.2.3.4.5", "256.1.1.1", "01.2.3.4", "1.2.3.4 ", "nas.local", "::1")) {
            assertFalse(ClientLimit.isAddress(bad), bad)
        }
    }

    @Test
    fun `editing a user signs only that user out`() {
        val a = session()
        val b = session("bob", "hunter2")
        server.setUsers(listOf(alice.copy(passwordHash = Passwords.hash("new")), bob))
        assertEquals(401, send("GET", "/api/me", headers = a).statusCode())
        assertEquals(200, send("GET", "/api/me", headers = b).statusCode())
        assertEquals(401, send("PROPFIND", "/dav/", headers = basic()).statusCode())
        server.setUsers(listOf(alice))
        assertEquals(401, send("GET", "/api/me", headers = b).statusCode())
    }

    // ---- Staying inside the home folder ----

    @Test
    fun `users see only their own folder`() {
        File(home, "a.txt").writeText("alice")
        File(bobHome, "b.txt").writeText("bob")
        assertContains(send("GET", "/api/list?path=", headers = session()).text, "a.txt")
        val bobList = send("GET", "/api/list?path=", headers = session("bob", "hunter2")).text
        assertContains(bobList, "b.txt")
        assertFalse("a.txt" in bobList)
    }

    @Test
    fun `paths cannot leave the home folder`() {
        File(bobHome, "b.txt").writeText("SECRET")
        val s = session()
        for (p in listOf("/../bob/b.txt", "../bob/b.txt", "/x/../../bob/b.txt", "/./../bob/b.txt", bobHome.path + "/b.txt", "/a\u0000b")) {
            val r = send("GET", "/api/file?path=${q(p)}", headers = s)
            assertTrue(r.statusCode() in 400..404, "$p gave ${r.statusCode()}")
            assertFalse("SECRET" in r.text)
        }
        val auth = "Authorization: ${basic().values.first()}"
        for (p in listOf("/dav/../bob/b.txt", "/dav/%2e%2e/bob/b.txt", "/dav/..%2fbob/b.txt", "/dav/%2e%2e%2fbob%2fb.txt", "/dav//../bob/b.txt")) {
            val r = raw("GET $p HTTP/1.1\r\nHost: x\r\n$auth\r\nConnection: close\r\n\r\n")
            assertFalse("SECRET" in r, p)
            assertTrue(r.startsWith("HTTP/1.1 4"), "$p gave ${r.lineSequence().first()}")
        }
        for (dest in listOf("/dav/../bob/x", "/dav/%2e%2e/bob/x")) {
            File(home, "mine").writeText("m")
            val r = send("COPY", "/dav/mine", headers = basic() + ("Destination" to "http://127.0.0.1:$port$dest"))
            assertTrue(r.statusCode() in 400..499)
        }
        assertEquals(400, post(s, "mkdir", """{"path":"/../bob/new"}""").statusCode())
        File(home, "r").writeText("r")
        assertEquals(400, post(s, "rename", """{"path":"/r","name":"../bob/r"}""").statusCode())
        assertEquals(listOf("b.txt"), bobHome.list()!!.toList())
    }

    @Test
    fun `symbolic links to outside are neither listed, followed, zipped nor copied`() {
        File(bobHome, "b.txt").writeText("SECRET")
        val dir = File(home, "d").apply { mkdir() }
        Files.createSymbolicLink(File(dir, "link").toPath(), bobHome.toPath())
        Files.createSymbolicLink(File(dir, "file").toPath(), File(bobHome, "b.txt").toPath())
        val s = session()
        assertContains(send("GET", "/api/list?path=/d", headers = s).text, "\"items\":[]")
        assertEquals(403, send("GET", "/api/list?path=/d/link", headers = s).statusCode())
        assertEquals(403, send("GET", "/api/file?path=/d/link/b.txt", headers = s).statusCode())
        assertEquals(403, send("GET", "/dav/d/file", headers = basic()).statusCode())
        assertEquals(listOf("d/"), zipNames(send("GET", "/api/zip?path=/d", headers = s).body()))
        assertEquals(200, post(s, "copy", """{"paths":["/d"],"dest":"/","conflict":"keep"}""").statusCode())
        assertEquals(emptyList(), File(home, "d (2)").list()!!.toList())
        // Deleting a folder deletes the link, not what it points to.
        assertEquals(200, post(s, "delete", """{"paths":["/d"]}""").statusCode())
        assertTrue(File(bobHome, "b.txt").exists())
    }

    @Test
    fun `the home folder itself is safe`() {
        File(home, "keep").writeText("k")
        val s = session()
        for (p in listOf("", "/", "/.")) assertEquals(403, post(s, "delete", """{"paths":["$p"]}""").statusCode())
        assertEquals(403, post(s, "rename", """{"path":"/","name":"x"}""").statusCode())
        assertEquals(403, send("DELETE", "/dav/", headers = basic()).statusCode())
        assertEquals(403, send("COPY", "/dav/keep", headers = basic() + ("Destination" to "/dav/")).statusCode())
        assertTrue(File(home, "keep").exists())
    }

    // ---- Web API ----

    @Test
    fun `awkward names survive every operation`() {
        val s = session()
        for (name in listOf("naïve 日本 🎉.txt", "100% #1?&=+;.txt", "a\"b'<img src=x>.txt", " lead", "%2e%2e")) {
            val p = q("/$name")
            assertEquals(200, send("PUT", "/api/file?path=$p", name.toByteArray(), s).statusCode(), name)
            assertEquals(name, send("GET", "/api/file?path=$p", headers = s).text)
            assertEquals(name, File(home, name).readText())
            val href = Regex("<D:href>([^<]+)</D:href>").findAll(send("PROPFIND", "/dav/", headers = basic()).text).last().groupValues[1]
            assertEquals(name, send("GET", href, headers = basic()).text)
            assertEquals(204, send("DELETE", href, headers = basic()).statusCode())
        }
    }

    @Test
    fun `upload conflicts`() {
        val s = session()
        val f = File(home, "a.txt").apply { writeText("old") }
        val clash = send("PUT", "/api/file?path=/a.txt", "new".toByteArray(), s)
        assertEquals(409, clash.statusCode())
        assertContains(clash.text, "conflicts")
        assertEquals("old", f.readText())
        assertContains(send("PUT", "/api/file?path=/a.txt&conflict=keep", "new".toByteArray(), s).text, "a (2).txt")
        assertEquals(200, send("PUT", "/api/file?path=/a.txt&conflict=replace&mtime=1000000000000", "new".toByteArray(), s).statusCode())
        assertEquals("new", f.readText())
        assertEquals(1000000000000, f.lastModified())
        assertEquals(412, send("PUT", "/api/file?path=/a.txt&conflict=replace&etag=${q("\"1-1\"")}", "x".toByteArray(), s).statusCode())
        assertEquals("new", f.readText())
        assertEquals(409, send("PUT", "/api/file?path=/n/m/a.txt", "x".toByteArray(), s).statusCode())
        assertEquals(200, send("PUT", "/api/file?path=/n/m/a.txt&parents=1", "x".toByteArray(), s).statusCode())
        assertEquals("x", File(home, "n/m/a.txt").readText())
    }

    @Test
    fun `an interrupted upload leaves the old file and no debris`() {
        val f = File(home, "a.txt").apply { writeText("old") }
        val cookie = session()["Cookie"]
        for (framing in listOf("Content-Length: 1000\r\n\r\nhalf", "Transfer-Encoding: chunked\r\n\r\n4\r\nhalf\r\n")) {
            Socket("127.0.0.1", port).use {
                it.getOutputStream().write(
                    "PUT /api/file?path=/a.txt&conflict=replace HTTP/1.1\r\nHost: x\r\nCookie: $cookie\r\nX-File-Server: 1\r\n$framing".toByteArray(),
                )
                it.getOutputStream().flush()
                Thread.sleep(300)
            }
            val deadline = System.currentTimeMillis() + 5000
            while (home.list()!!.size > 1 && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertEquals(listOf("a.txt"), home.list()!!.toList(), framing)
            assertEquals("old", f.readText(), framing)
        }
    }

    @Test
    fun `a refused upload gets its answer and the connection stays sane`() {
        val r = send("PUT", "/dav/big", ByteArray(3_000_000))
        assertEquals(401, r.statusCode())
        assertEquals(200, send("GET", "/").statusCode())
    }

    @Test
    fun `move copy rename`() {
        val s = session()
        File(home, "src/sub").mkdirs()
        File(home, "src/sub/f").writeText("f")
        File(home, "dst").mkdir()
        assertEquals(200, post(s, "copy", """{"paths":["/src"],"dest":"/dst"}""").statusCode())
        assertEquals("f", File(home, "dst/src/sub/f").readText())
        assertEquals(409, post(s, "copy", """{"paths":["/src"],"dest":"/dst"}""").statusCode())
        File(home, "src/sub/f").writeText("f2")
        assertEquals(200, post(s, "copy", """{"paths":["/src"],"dest":"/dst","conflict":"replace"}""").statusCode())
        assertEquals("f2", File(home, "dst/src/sub/f").readText())
        assertEquals(200, post(s, "move", """{"paths":["/src"],"dest":"/dst","conflict":"keep"}""").statusCode())
        assertEquals(setOf("src", "src (2)"), File(home, "dst").list()!!.toSet())
        assertFalse(File(home, "src").exists())
        assertEquals(200, post(s, "rename", """{"path":"/dst/src","name":"new"}""").statusCode())
        assertEquals(409, post(s, "rename", """{"path":"/dst/new","name":"src (2)"}""").statusCode())
        assertEquals(setOf("new", "src (2)"), File(home, "dst").list()!!.toSet())
    }

    @Test
    fun `a move never destroys its own source`() {
        val s = session()
        File(home, "a/a").mkdirs()
        File(home, "a/a/f").writeText("f")
        // Into itself, or replacing the folder it sits in.
        assertEquals(409, post(s, "move", """{"paths":["/a"],"dest":"/a/a"}""").statusCode())
        assertEquals(409, post(s, "copy", """{"paths":["/a"],"dest":"/a"}""").statusCode())
        assertEquals(409, post(s, "move", """{"paths":["/a/a"],"dest":"/","conflict":"replace"}""").statusCode())
        assertEquals(403, send("MOVE", "/dav/a/a/f", headers = basic() + ("Destination" to "/dav/a/a/f")).statusCode())
        assertEquals("f", File(home, "a/a/f").readText())
    }

    @Test
    fun `ranges and caching`() {
        File(home, "v.mp4").writeBytes(ByteArray(1000) { it.toByte() })
        val s = session()
        fun get(vararg h: Pair<String, String>) = send("GET", "/api/file?path=/v.mp4", headers = s + h)
        val full = get()
        assertEquals("video/mp4", full.header("Content-Type"))
        val part = get("Range" to "bytes=100-199")
        assertEquals(206, part.statusCode())
        assertEquals("bytes 100-199/1000", part.header("Content-Range"))
        assertTrue(part.body().contentEquals(full.body().copyOfRange(100, 200)))
        assertEquals("bytes 990-999/1000", get("Range" to "bytes=-10").header("Content-Range"))
        assertEquals("bytes 999-999/1000", get("Range" to "bytes=999-5000").header("Content-Range"))
        assertEquals(416, get("Range" to "bytes=1000-").statusCode())
        assertEquals(200, get("Range" to "bytes=0-1", "If-Range" to "\"old\"").statusCode())
        assertEquals(304, get("If-None-Match" to full.header("ETag")!!).statusCode())
        val head = send("HEAD", "/dav/v.mp4", headers = basic())
        assertEquals("1000", head.header("Content-Length"))
        assertEquals(0, head.body().size)
        File(home, "empty").createNewFile()
        assertEquals(0, send("GET", "/api/file?path=/empty", headers = s).body().size)
    }

    @Test
    fun `served files cannot run as the user`() {
        File(home, "x.html").writeText("<script>1</script>")
        for (r in listOf(send("GET", "/api/file?path=/x.html", headers = session()), send("GET", "/dav/x.html", headers = basic()))) {
            assertContains(r.header("Content-Security-Policy")!!, "sandbox")
            assertEquals("nosniff", r.header("X-Content-Type-Options"))
        }
    }

    private fun zipNames(bytes: ByteArray) = ZipInputStream(bytes.inputStream()).use { z ->
        generateSequence { z.nextEntry }.map { it.name }.toList()
    }

    @Test
    fun `zip of a selection`() {
        File(home, "d/é").mkdirs()
        File(home, "d/é/f").writeText("f")
        File(home, "g").writeText("g")
        val r = send("GET", "/api/zip?path=/d&path=/g", headers = session())
        assertEquals(setOf("d/", "d/é/", "d/é/f", "g"), zipNames(r.body()).toSet())
    }

    @Test
    fun `large files are streamed and slow transfers are not cut off`() {
        // 3 GB with a 256 MB heap; sparse, so it needs no disk space.
        val size = 3_000_000_000L
        java.io.RandomAccessFile(File(home, "big"), "rw").use { it.setLength(size) }
        val req = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/dav/big")).apply { basic().forEach { (k, v) -> header(k, v) } }
        val input: InputStream = http.send(req.build(), BodyHandlers.ofInputStream()).body()
        val buf = ByteArray(1 shl 20)
        var total = input.readNBytes(1000).size.toLong()
        Thread.sleep(3500) // longer than the 2 s idle timeout set above
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
        }
        assertEquals(size, total)
        File(home, "big").delete()

        val zeros = object : InputStream() {
            var left = 1_500_000_000L
            var paused = false
            override fun read() = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!paused && left < 1_000_000_000L) { paused = true; Thread.sleep(3500) }
                if (left == 0L) return -1
                val n = minOf(len.toLong(), left).toInt()
                left -= n
                return n
            }
        }
        val put = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/dav/up")).apply { basic().forEach { (k, v) -> header(k, v) } }
            .PUT(BodyPublishers.ofInputStream { zeros })
        assertEquals(201, http.send(put.build(), BodyHandlers.discarding()).statusCode())
        assertEquals(1_500_000_000L, File(home, "up").length())
    }

    // ---- WebDAV details not covered by litmus ----

    @Test
    fun `locks keep others from writing`() {
        val f = File(home, "a.txt").apply { writeText("old") }
        val lockBody = """<?xml version="1.0"?><D:lockinfo xmlns:D="DAV:"><D:lockscope><D:exclusive/></D:lockscope>
            <D:locktype><D:write/></D:locktype><D:owner>me &amp; you</D:owner></D:lockinfo>""".toByteArray()
        val lock = send("LOCK", "/dav/a.txt", lockBody, basic())
        assertEquals(200, lock.statusCode())
        assertContains(lock.text, "me &amp; you")
        val token = lock.header("Lock-Token")!!
        assertEquals(423, send("PUT", "/dav/a.txt", "x".toByteArray(), basic()).statusCode())
        assertEquals(423, send("DELETE", "/dav/a.txt", headers = basic()).statusCode())
        assertEquals("old", f.readText())
        assertEquals(204, send("PUT", "/dav/a.txt", "x".toByteArray(), basic() + ("If" to "($token)")).statusCode())
        assertEquals(204, send("UNLOCK", "/dav/a.txt", headers = basic() + ("Lock-Token" to token)).statusCode())
        assertEquals(204, send("PUT", "/dav/a.txt", "y".toByteArray(), basic()).statusCode())
    }

    @Test
    fun `hostile xml is refused`() {
        val xml = """<?xml version="1.0"?><!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/passwd">]><propfind xmlns="DAV:"><prop><e>&e;</e></prop></propfind>"""
        for (cs in listOf(Charsets.UTF_8, Charsets.UTF_16)) {
            assertEquals(400, send("PROPFIND", "/dav/", xml.toByteArray(cs), basic()).statusCode())
        }
    }

    @Test
    fun `windows can set file times`() {
        val f = File(home, "a.txt").apply { writeText("x") }
        val body = """<?xml version="1.0"?><D:propertyupdate xmlns:D="DAV:" xmlns:Z="urn:schemas-microsoft-com:"><D:set><D:prop>
            <Z:Win32LastModifiedTime>Sun, 09 Sep 2001 01:46:40 GMT</Z:Win32LastModifiedTime><Z:Win32FileAttributes>00000020</Z:Win32FileAttributes>
            </D:prop></D:set></D:propertyupdate>"""
        val r = send("PROPPATCH", "/dav/a.txt", body.toByteArray(), basic())
        assertEquals(207, r.statusCode())
        assertFalse("403" in r.text)
        assertEquals(1_000_000_000_000, f.lastModified())
    }

    // ---- Server ----

    @Test
    fun `a port in use is reported and the port is free after stop`() {
        ServerSocket(0).use { taken ->
            assertFailsWith<java.io.IOException> { FileServer(taken.localPort, listOf(alice)).start() }
        }
        server.stop()
        val again = FileServer(port, listOf(alice))
        again.start()
        again.stop()
    }

    @Test
    fun `a missing home folder is reported and not created`() {
        val s = session()
        home.deleteRecursively()
        assertEquals(503, send("GET", "/api/list?path=", headers = s).statusCode())
        assertFalse(home.exists())
    }
}
