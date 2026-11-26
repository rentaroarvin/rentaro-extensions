package eu.kanade.tachiyomi.animeextension.en.arvinhd

import com.sun.net.httpserver.HttpServer
import okhttp3.Cache
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Real HTTP on loopback only: no account credentials or login attempts reach HepDrama. */
class HdAuthTransportTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val action = "60fbec380de5f2656a7c0afe9d56b6075a0c42e109"
    private val home = """<script src="/_next/static/chunks/sign-in.js"></script>"""
    private val script get() = """createServerReference("$action",callServer,void 0,findSourceMapURL,"loginAction")"""
    private val member = """{"user":{"id":"member","emailVerified":true}}"""
    private val guest = """{"user":null}"""
    private val headers = Headers.headersOf("User-Agent", "WatchBox-test")

    private data class Sent(val method: String, val path: String, val headers: Headers, val body: String)
    private data class Reply(val body: String, val code: Int = 200, val headers: Map<String, String> = emptyMap())

    private class MemoryCookies : CookieJar {
        private val cookies = mutableListOf<Cookie>()

        @Synchronized
        override fun loadForRequest(url: HttpUrl): List<Cookie> = cookies.filter { it.expiresAt > System.currentTimeMillis() && it.matches(url) }

        @Synchronized
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            cookies.forEach { next ->
                this.cookies.removeAll { it.name == next.name && it.domain == next.domain && it.path == next.path }
                if (next.expiresAt > System.currentTimeMillis()) this.cookies += next
            }
        }
    }

    private class Site(cache: Cache? = null, answer: (Sent) -> Reply?) : Closeable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        val sent = CopyOnWriteArrayList<Sent>()
        val cookies = MemoryCookies()
        val client = OkHttpClient.Builder()
            .cookieJar(cookies)
            .cache(cache)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()

        init {
            server.createContext("/") { exchange ->
                exchange.use {
                    val requestHeaders = Headers.Builder().apply {
                        exchange.requestHeaders.forEach { (key, values) -> values.forEach { add(key, it) } }
                    }.build()
                    val request = Sent(
                        exchange.requestMethod,
                        exchange.requestURI.path,
                        requestHeaders,
                        exchange.requestBody.bufferedReader().use { it.readText() },
                    )
                    sent += request
                    // A null reply deliberately drops the connection after receiving the request.
                    val reply = answer(request) ?: return@createContext
                    exchange.responseHeaders.add("Content-Type", "text/plain")
                    reply.headers.forEach { (key, value) -> exchange.responseHeaders.add(key, value) }
                    val bytes = reply.body.toByteArray()
                    exchange.sendResponseHeaders(reply.code, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
            }
            server.start()
        }

        fun posts() = sent.filter { it.method == "POST" }

        override fun close() {
            server.stop(0)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
            client.cache?.close()
        }
    }

    @Test
    fun `the new session cookie confirms sign-in instead of an old cached guest response`() {
        val cache = Cache(temporaryFolder.newFolder("sessions"), 1024L * 1024L)
        Site(cache) { request ->
            when {
                request.method == "POST" -> Reply("1:{\"ok\":true}\n", headers = mapOf("Set-Cookie" to "hd_session=member; Path=/; HttpOnly"))
                request.path == "/en" -> Reply(home)
                request.path.endsWith("sign-in.js") -> Reply(script)
                request.path == "/api/me" -> Reply(
                    if (request.headers["Cookie"].orEmpty().contains("hd_session=member")) member else guest,
                    headers = mapOf("Cache-Control" to "public, max-age=600"),
                )
                else -> Reply("missing", 404)
            }
        }.use { site ->
            val request = Request.Builder().url("${site.baseUrl}/api/me").build()
            site.client.newCall(request).execute().use { assertEquals(guest, it.body.string()) }
            site.client.newCall(request).execute().use {
                assertTrue("The regression requires a real cached guest response.", it.cacheResponse != null)
            }
            assertEquals(1, site.sent.size)

            val password = "  s3cret pass  "
            val result = HdAuth(site.client, site.baseUrl, headers).signIn("me@example.com", password)

            assertTrue(result.message, result.ok)
            val post = site.posts().single()
            assertEquals("/en", post.path)
            assertEquals(action, post.headers["Next-Action"])
            assertTrue(post.body.contains("name=\"_1_password\"\r\n\r\n$password\r\n"))
            assertEquals(2, site.sent.count { it.path == "/api/me" })
            val session = site.sent.last()
            assertEquals("/api/me", session.path)
            assertTrue(session.headers["Cookie"].orEmpty().contains("hd_session=member"))
            assertTrue(session.headers["Cache-Control"].orEmpty().contains("no-store"))
            assertEquals("member", site.cookies.loadForRequest(site.baseUrl.toHttpUrl()).single().value)
        }
    }

    @Test
    fun `an ambiguous dropped connection does not replay a password attempt`() {
        Site { request ->
            when {
                request.method == "POST" -> null
                request.path == "/en" -> Reply(home)
                request.path.endsWith("sign-in.js") -> Reply(script)
                else -> Reply("missing", 404)
            }
        }.use { site ->
            assertTrue("The host starts with retries enabled.", site.client.retryOnConnectionFailure)
            val result = HdAuth(site.client, site.baseUrl, headers).signIn("me@example.com", "password1")

            assertFalse(result.ok)
            assertTrue(result.message, result.message.contains("Could not reach HepDrama"))
            assertEquals(1, site.posts().size)
            assertTrue(site.sent.none { it.path == "/api/me" })
        }
    }
}
