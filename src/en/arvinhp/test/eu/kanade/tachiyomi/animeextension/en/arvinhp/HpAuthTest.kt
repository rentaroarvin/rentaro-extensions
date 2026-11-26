package eu.kanade.tachiyomi.animeextension.en.arvinhp

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Loopback-only requests exercise the real OkHttp cookie/cache bridge. No email or OTP reaches HotPlot. */
class HpAuthTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun setUp() {
            Injekt.addSingleton(Json { ignoreUnknownKeys = true })
        }
    }

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val guest = """{"data":{"kicked":false,"user":null},"meta":{"request_id":"test"}}"""
    private val member = """{"data":{"kicked":false,"user":{"id":"member"}}}"""
    private val headers = Headers.headersOf("User-Agent", "WatchBox-test", "Accept", "application/json")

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

    private class Site(cache: Cache? = null, answer: (Sent) -> Reply) : Closeable {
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
                    val reply = answer(request)
                    exchange.responseHeaders.add("Content-Type", "application/json")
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

    private fun auth(site: Site) = HpAuth(site.client, site.baseUrl, headers)

    private fun json(body: String): JsonObject = Json.parseToJsonElement(body) as JsonObject

    @Test
    fun `request code sends the current form fields once and trims the email`() {
        Site { Reply("""{"data":{"ok":true}}""") }.use { site ->
            val result = auth(site).requestCode("  me@example.com  ")

            assertTrue(result.message, result.ok)
            val post = site.posts().single()
            assertEquals("/api/v1/auth/email-otp", post.path)
            assertEquals(json("""{"email":"me@example.com","locale":"en-US"}"""), json(post.body))
            assertEquals(site.baseUrl, post.headers["Origin"])
            assertTrue(post.headers["Content-Type"].orEmpty().startsWith("application/json"))
        }
    }

    @Test
    fun `invalid email partial codes and missing terms never reach the network`() {
        Site { Reply("{}") }.use { site ->
            val auth = auth(site)
            assertFalse(auth.requestCode("not-an-email").ok)
            assertFalse(auth.verifyCode("", "123456", true).ok)
            assertFalse(auth.verifyCode("me@example.com", "123456", false).ok)
            listOf("", "1", "12345", "1234567", "12a456", "１２３４５６").forEach { code ->
                assertFalse(code, auth.verifyCode("me@example.com", code, true).ok)
            }
            assertTrue(site.sent.isEmpty())
        }
    }

    @Test
    fun `verification sends one OTP and checks the session with the new cookie`() {
        Site { request ->
            if (request.method == "POST") {
                Reply("""{"data":{"ok":true}}""", headers = mapOf("Set-Cookie" to "hp_session=member; Path=/; HttpOnly"))
            } else {
                Reply(if (request.headers["Cookie"]?.contains("hp_session=member") == true) member else guest)
            }
        }.use { site ->
            val result = auth(site).verifyCode(" me@example.com ", " 123456 ", true)

            assertTrue(result.message, result.ok)
            val post = site.posts().single()
            assertEquals("/api/v1/auth/email-otp/verify", post.path)
            assertEquals(
                json("""{"email":"me@example.com","code":"123456","accept_terms":true,"terms_version":"current"}"""),
                json(post.body),
            )
            assertEquals(listOf("POST", "GET"), site.sent.map { it.method })
            val session = site.sent.last()
            assertEquals("/api/v1/session", session.path)
            assertTrue(session.headers["Cookie"].orEmpty().contains("hp_session=member"))
            assertTrue(session.headers["Cache-Control"].orEmpty().contains("no-store"))
            assertEquals("member", site.cookies.loadForRequest(site.baseUrl.toHttpUrl()).single().value)
        }
    }

    @Test
    fun `an old cached guest session cannot hide a successful sign-in`() {
        val signedIn = AtomicBoolean(false)
        val cache = Cache(temporaryFolder.newFolder("sessions"), 1024L * 1024L)
        Site(cache) { request ->
            if (request.method == "POST") {
                signedIn.set(true)
                Reply("""{"data":{"ok":true}}""")
            } else {
                Reply(if (signedIn.get()) member else guest, headers = mapOf("Cache-Control" to "public, max-age=600"))
            }
        }.use { site ->
            val sessionUrl = "${site.baseUrl}/api/v1/session"
            val request = Request.Builder().url(sessionUrl).headers(headers).build()
            site.client.newCall(request).execute().use { assertEquals(guest, it.body.string()) }
            site.client.newCall(request).execute().use {
                assertTrue("The regression requires a real cached guest response.", it.cacheResponse != null)
            }
            assertEquals(1, site.sent.size)

            val result = auth(site).verifyCode("me@example.com", "123456", true)

            assertTrue(result.message, result.ok)
            assertEquals(2, site.sent.count { it.path == "/api/v1/session" })
            assertEquals(1, site.posts().size)
        }
    }

    @Test
    fun `an accepted code without a user is not reported as signed in or retried`() {
        Site { request -> Reply(if (request.method == "POST") "{}" else guest) }.use { site ->
            val result = auth(site).verifyCode("me@example.com", "123456", true)

            assertFalse(result.ok)
            assertTrue(result.message, result.message.contains("accepted the code"))
            assertTrue(result.message, result.message.contains("check status"))
            assertEquals(1, site.posts().size)
        }
    }

    @Test
    fun `a kicked session cannot confirm a successful sign-in`() {
        Site { Reply("""{"data":{"kicked":true,"user":{"id":"member"}}}""") }.use { site ->
            val result = auth(site).verifyCode("me@example.com", "123456", true)

            assertFalse(result.ok)
            assertTrue(result.message, result.message.contains("another device"))
        }
    }

    @Test
    fun `incorrect and locked codes are reported once with no session lookup`() {
        listOf("OTP_INVALID" to "incorrect or expired", "OTP_LOCKED" to "Too many incorrect").forEach { (code, message) ->
            Site { Reply("""{"error":{"code":"$code"}}""", 400) }.use { site ->
                val result = auth(site).verifyCode("me@example.com", "123456", true)
                assertFalse(result.ok)
                assertTrue(result.message, result.message.contains(message))
                assertEquals(1, site.sent.size)
                assertEquals(1, site.posts().size)
            }
        }
    }

    @Test
    fun `a challenged code request or status check names the required WebView check`() {
        Site { Reply("<title>Just a moment...</title>", 403, mapOf("cf-mitigated" to "challenge")) }.use { site ->
            assertEquals(HpAuth.CHALLENGE_MESSAGE, auth(site).requestCode("me@example.com").message)
            assertEquals(HpAuth.CHALLENGE_MESSAGE, auth(site).status().message)
            assertEquals(2, site.sent.size)
        }
    }

    @Test
    fun `a challenge after code acceptance is not mistaken for an incorrect code`() {
        Site { request ->
            if (request.method == "POST") Reply("{}") else Reply("<title>Just a moment...</title>", 403)
        }.use { site ->
            val result = auth(site).verifyCode("me@example.com", "123456", true)
            assertFalse(result.ok)
            assertTrue(result.message, result.message.contains(HpAuth.CHALLENGE_MESSAGE))
            assertEquals(1, site.posts().size)
        }
    }

    @Test
    fun `invalid JSON and non-user values cannot become a signed-in session`() {
        listOf("not json", "{}", """{"data":{"user":null}}""", """{"data":{"user":false}}""", """{"data":{"user":{}}}""").forEach { body ->
            Site { Reply(body) }.use { site ->
                assertFalse(body, auth(site).status().ok)
            }
        }
        Site { Reply(member) }.use { site -> assertTrue(auth(site).status().ok) }
    }

    @Test
    fun `HTTP errors preserve the status when the error body is not JSON`() {
        Site { Reply("Service unavailable", 503) }.use { site ->
            val result = auth(site).status()
            assertFalse(result.ok)
            assertTrue(result.message, result.message.contains("503"))
        }
    }

    @Test
    fun `connection failures return a useful message without replaying the OTP`() {
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor {
            calls++
            throw IOException("offline")
        }.build()
        val result = HpAuth(client, "https://hotplot.ai", headers).verifyCode("me@example.com", "123456", true)
        assertFalse(result.ok)
        assertTrue(result.message, result.message.contains("offline"))
        assertEquals(1, calls)
    }

    @Test
    fun `sign out removes the account session but keeps Cloudflare clearance`() {
        Site { Reply("{}") }.use { site ->
            val url = site.baseUrl.toHttpUrl()
            site.cookies.saveFromResponse(
                url,
                listOf("hp_session=member", "cf_clearance=keep", "__cf_bm=keep-too").map { Cookie.parse(url, "$it; Path=/")!! },
            )

            assertTrue(auth(site).signOutLocally().ok)
            assertEquals(setOf("cf_clearance", "__cf_bm"), site.cookies.loadForRequest(url).map { it.name }.toSet())
            assertTrue("Local sign-out must not make a site request.", site.sent.isEmpty())
        }
    }
}
