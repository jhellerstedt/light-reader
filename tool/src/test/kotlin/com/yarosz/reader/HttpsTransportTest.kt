package com.yarosz.reader

import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Drives the real HttpURLConnection against a local server. The server speaks plain http, so the
 * transport's https URLs are sent to it by path; the redirect rules only look at the Location header.
 */
class HttpsTransportTest {

    private class Canned(val status: Int, val location: String?, val body: String)

    /** Written by the test thread, read by the server's. */
    private val routes = ConcurrentHashMap<String, Canned>()
    private val requested: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val userAgents: MutableList<String?> = Collections.synchronizedList(mutableListOf())
    private val authorizations: MutableList<String?> = Collections.synchronizedList(mutableListOf())
    private val methods: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val bodies: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                runCatching { socket.use(::answer) }
            }
        }
    }

    /** Answers one connection. A client that hangs up early fails only that connection, never the server. */
    private fun answer(socket: Socket) {
        val reader = socket.getInputStream().bufferedReader()
        val (method, path) = reader.readLine().split(' ')
        val headers = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.toList()
        val length = headers.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
        methods += method
        bodies += buildString {
            var bytes = 0
            while (bytes < length) {
                val c = reader.read().takeIf { it >= 0 }?.toChar() ?: break
                append(c)
                bytes += c.toString().toByteArray().size
            }
        }
        userAgents += headers.firstOrNull { it.startsWith("User-Agent:", ignoreCase = true) }?.substringAfter(':')?.trim()
        authorizations += headers.firstOrNull { it.startsWith("Authorization:", ignoreCase = true) }?.substringAfter(':')?.trim()
        requested += path
        val canned = routes[path] ?: Canned(404, null, "")
        val body = canned.body.toByteArray()
        val head = "HTTP/1.1 ${canned.status} X\r\n" + (canned.location?.let { l -> "Location: $l\r\n" } ?: "") +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply { write(head.toByteArray()); write(body); flush() }
    }

    /** Every host is this server: a path on another host is served as "/<host><path>". */
    private val transport = HttpsTransport { url ->
        val uri = java.net.URI(url.value)
        val path = (if (uri.host == "books.example.org") "" else "/" + uri.host) + uri.rawPath.orEmpty().ifEmpty { "/" }
        URL("http://127.0.0.1:${server.localPort}$path").openConnection() as HttpURLConnection
    }

    @AfterTest
    fun stop() = server.close()

    private fun serve(path: String, status: Int, location: String? = null, body: String = "") {
        routes[path] = Canned(status, location, body)
    }

    private fun url(path: String) = HttpsUrl.parse("https://books.example.org$path")!!

    @Test
    fun `a redirect within https is followed, and the response knows where it landed`() {
        serve("/a", 302, location = "/b")
        serve("/b", 200, body = "<feed/>")
        transport.get(url("/a")).use { response ->
            assertEquals(200, response.status)
            assertEquals(url("/b"), response.url)
            assertEquals("<feed/>", response.body.readBytes().decodeToString())
        }
    }

    @Test
    fun `every request names the Tool, redirects included`() {
        serve("/a", 302, location = "/b")
        serve("/b", 200, body = "<feed/>")
        transport.get(url("/a")).use { it.body.readBytes() }
        assertEquals(listOf(USER_AGENT, USER_AGENT), userAgents.toList())
    }

    @Test
    fun `a Sign-in goes to its own origin on every hop, and never to another host`() {
        val signIn = SignIn("ana", "p&ss: wörd")
        val signIns = SignIns.NONE.with(url("/").origin, signIn)
        serve("/a", 302, location = "/b")
        serve("/b", 302, location = "https://cdn.example.net/c")
        serve("/cdn.example.net/c", 200, body = "<feed/>")
        transport.get(url("/a"), signIns).use { it.body.readBytes() }
        assertEquals(listOf("/a", "/b", "/cdn.example.net/c"), requested.toList())
        assertEquals(listOf(signIn.header, signIn.header, null), authorizations.toList())
    }

    @Test
    fun `a request with no Sign-in for its origin sends none`() {
        serve("/a", 200, body = "<feed/>")
        val elsewhere = SignIns.NONE.with(HttpsUrl.parse("https://books.example.org:8443/")!!.origin, SignIn("ana", "x"))
        transport.get(url("/a"), elsewhere).use { it.body.readBytes() }
        transport.get(url("/a")).use { it.body.readBytes() }
        assertEquals(listOf(null, null), authorizations.toList())
    }

    @Test
    fun `a PUT sends its JSON, the Tool's name and its origin's Sign-in, and returns a redirect as it is`() {
        val signIn = SignIn("ana", "secret")
        val signIns = SignIns.NONE.with(url("/").origin, signIn)
        serve("/api/progress/abc", 200, body = """{"accepted":true}""")
        serve("/moved", 302, location = "/api/progress/abc")
        val json = """{"percentage":0.5,"context":{"after":"wörd"}}"""
        transport.put(url("/api/progress/abc"), json, signIns).use { response ->
            assertEquals(200, response.status)
            assertEquals("""{"accepted":true}""", response.body.readBytes().decodeToString())
        }
        transport.put(url("/moved"), json, signIns).use { assertEquals(302, it.status) }
        transport.put(url("/api/progress/abc"), json, SignIns.NONE).use { it.body.readBytes() }
        assertEquals(listOf("PUT", "PUT", "PUT"), methods.toList())
        assertEquals(listOf("/api/progress/abc", "/moved", "/api/progress/abc"), requested.toList())
        assertEquals(listOf(signIn.header, signIn.header, null), authorizations.toList())
        assertEquals(listOf(USER_AGENT, USER_AGENT, USER_AGENT), userAgents.toList())
        assertEquals(json, bodies.first())
    }

    @Test
    fun `a redirect to http is never followed, and fetching through it means no HTTPS`() {
        serve("/insecure", 301, location = "http://books.example.org/plain")
        serve("/plain", 200, body = "<feed/>")
        assertFailsWith<InsecureRedirectException> { transport.get(url("/insecure")) }
        assertEquals(Fetched.Failed(NoHttps), fetchPage(transport, url("/insecure")))
        assertEquals(listOf("/insecure", "/insecure"), requested.toList())
    }

    @Test
    fun `redirects stop after the cap, and one to another scheme is returned as it is`() {
        serve("/loop", 302, location = "/loop")
        serve("/ftp", 302, location = "ftp://books.example.org/b.epub")
        assertEquals(Fetched.Failed(HttpError(302)), fetchPage(transport, url("/loop")))
        assertEquals(MAX_REDIRECTS + 1, requested.size)
        assertEquals(Fetched.Failed(HttpError(302)), fetchPage(transport, url("/ftp")))
    }

    @Test
    fun `a timeout while connecting or while reading reaches the caller as a socket timeout`() {
        class Stalled(private val connecting: Boolean) : HttpURLConnection(URL("https://books.example.org/")) {
            override fun connect() {
                if (connecting) throw SocketTimeoutException("failed to connect after 15000ms")
            }

            override fun getResponseCode(): Int = throw SocketTimeoutException("Read timed out")

            override fun disconnect() = Unit

            override fun usingProxy() = false
        }
        assertFailsWith<SocketTimeoutException> { HttpsTransport { Stalled(connecting = true) }.get(url("/a")) }
        assertFailsWith<SocketTimeoutException> { HttpsTransport { Stalled(connecting = false) }.get(url("/a")) }
    }
}
