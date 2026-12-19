package eu.kanade.tachiyomi.animeextension.en.rentaro

import eu.kanade.tachiyomi.animesource.model.Video
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MiroResolutionTest {
    @Test
    fun `a fast provider is published while a slow provider is still resolving`() = runBlocking {
        val slowStarted = CompletableDeferred<Unit>()
        val releaseSlow = CountDownLatch(1)
        val extractor = extractor { host ->
            when (host) {
                MOVIE_BOX -> {
                    slowStarted.complete(Unit)
                    assertTrue(releaseSlow.await(10, TimeUnit.SECONDS))
                    sources(SLOW_VIDEO, FAST_VIDEO) // Duplicate an already-published URL.
                }
                MOVILAX -> sources(FAST_VIDEO)
                else -> error("Unexpected request to $host")
            }
        }
        val snapshots = Channel<List<Video>>(Channel.UNLIMITED)
        val job = launch {
            extractor.miroVideos(setOf("moviebox", "movilax")).collect { snapshots.send(it) }
        }
        try {
            withTimeout(5_000) {
                slowStarted.await()
                val first = snapshots.receive().single()
                assertEquals(FAST_VIDEO, first.videoUrl)
                assertTrue(first.videoTitle.startsWith("Miro/Movilax"))
                assertTrue(job.isActive)
                releaseSlow.countDown()

                val last = snapshots.receive()
                assertEquals(listOf(SLOW_VIDEO, FAST_VIDEO), last.map { it.videoUrl })
                assertEquals(first.videoTitle, last.last().videoTitle)
                job.join()
            }
        } finally {
            releaseSlow.countDown()
        }
    }

    @Test
    fun `only selected providers are listed and a hoster resolves just its provider`() = runBlocking {
        val hosters = Movir.hosters("movie/1", setOf("movilax", "moviebox", "unknown"))
        assertEquals(listOf("Miro/MovieBox", "Miro/Movilax"), hosters.map { it.hosterName })
        assertTrue(Movir.hosters("movie/1", emptySet()).isEmpty())

        val extractor = extractor { host ->
            if (host == MOVILAX) sources(FAST_VIDEO) else throw AssertionError("Unexpected request to $host")
        }
        val hoster = hosters.last()
        assertEquals(listOf(FAST_VIDEO), extractor.miroVideos(setOf(hoster.internalData)).last().map { it.videoUrl })
        assertTrue(extractor.miroVideos(emptySet()).last().isEmpty())
    }

    @Test
    fun `separate Miro hosters share the same fallback subtitle lookup`() = runBlocking {
        val subtitleRequests = AtomicInteger()
        val extractor = extractor { host ->
            when (host) {
                MOVIE_BOX -> sources(SLOW_VIDEO)
                MOVILAX -> sources(FAST_VIDEO)
                SUBTITLES -> {
                    subtitleRequests.incrementAndGet()
                    """{"subtitles":[{"lang":"eng","url":"https://media.example.test/captions.vtt"}]}"""
                }
                else -> error("Unexpected request to $host")
            }
        }
        val movieBox = async { extractor.miroVideos(setOf("moviebox"), subLimit = 1).last() }
        val movilax = async { extractor.miroVideos(setOf("movilax"), subLimit = 1).last() }
        assertEquals("English", movieBox.await().single().subtitleTracks.single().lang)
        assertEquals("English", movilax.await().single().subtitleTracks.single().lang)
        assertEquals(1, subtitleRequests.get())
    }

    @Test
    fun `Art enables both Hub providers by default`() {
        val entries = RentaroExtractor.nexusProviderValues().zip(RentaroExtractor.nexusProviderEntries()).toMap()
        assertTrue("k4khdhub" in RentaroExtractor.NEXUS_PROVIDER_DEFAULT)
        assertTrue("k4khdhub-direct" in RentaroExtractor.NEXUS_PROVIDER_DEFAULT)
        assertTrue(entries.getValue("k4khdhub").startsWith("4k-Hub - "))
        assertTrue(entries.getValue("k4khdhub-direct").startsWith("4k-Hublink - "))
    }

    private fun RentaroExtractor.miroVideos(providers: Set<String>, subLimit: Int = 0) = videosFlowFromUrl(
        path = "movie/1",
        title = "Example",
        year = "",
        imdbId = "tt1234567",
        enabledServers = setOf(Movir.SERVER_NAME),
        subLimit = subLimit,
        qualityPref = "720",
        enabledMiroProviders = providers,
    )

    private fun extractor(answer: (String) -> String): RentaroExtractor {
        // All requests are answered by this interceptor; no media or network access is needed.
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = if (request.url.host == "media.example.test") {
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1500000,RESOLUTION=1280x720\ntrack.m3u8\n"
            } else {
                answer(request.url.host)
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody())
                .build()
        }.build()
        return RentaroExtractor(client, Headers.Builder().build())
    }

    private fun sources(vararg urls: String): String = urls.joinToString(prefix = """{"sources":[""", postfix = "]}") { url ->
        """{"url":"$url","original_url":"$url","type":"hls","directPlay":true}"""
    }

    private companion object {
        const val MOVIE_BOX = "themoviebox.uk"
        const val MOVILAX = "movilax.lol"
        const val SUBTITLES = "opensubtitles-v3.strem.io"
        const val FAST_VIDEO = "https://media.example.test/fast.m3u8"
        const val SLOW_VIDEO = "https://media.example.test/slow.m3u8"
    }
}
