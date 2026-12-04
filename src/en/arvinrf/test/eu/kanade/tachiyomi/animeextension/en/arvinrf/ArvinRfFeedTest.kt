package eu.kanade.tachiyomi.animeextension.en.arvinrf

import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArvinRfFeedTest {
    @Test
    fun `explore uses the English mixed-provider home feed`() {
        val url = ArvinRf.feedUrl(null, page = 1, popular = false)

        assertEquals("api.reelfren.net", url.host)
        assertEquals("/api/home", url.encodedPath)
        assertEquals("en", url.queryParameter("lang"))
        assertEquals("0", url.queryParameter("offset"))
        assertNull(url.queryParameter("provider"))
        assertNull(url.queryParameter("feed"))
        assertNull(url.queryParameter("category"))
    }

    @Test
    fun `explore offsets are page indexes`() {
        assertEquals("1", ArvinRf.feedUrl(null, page = 2, popular = false).queryParameter("offset"))
    }

    @Test
    fun `popular still requests the selected provider's popular feed`() {
        val url = ArvinRf.feedUrl("mydrama", page = 1, popular = true)

        assertEquals("mydrama", url.queryParameter("provider"))
        assertEquals("popular", url.queryParameter("feed"))
        assertNotEquals(url, ArvinRf.feedUrl(null, page = 1, popular = false))
    }

    @Test
    fun `popular fallback stays on its provider rather than switching to explore`() {
        val url = ArvinRf.feedUrl("reelshort", page = 1, popular = false)

        assertEquals("reelshort", url.queryParameter("provider"))
        assertNull(url.queryParameter("feed"))
        assertNotEquals(
            ArvinRf.feedKey(url),
            ArvinRf.feedKey(ArvinRf.feedUrl(null, page = 1, popular = false)),
        )
    }

    @Test
    fun `WeTV retains its working category without restricting explore`() {
        assertEquals(
            "10240",
            ArvinRf.feedUrl("wetv", page = 1, popular = true).queryParameter("category"),
        )
        assertNull(ArvinRf.feedUrl(null, page = 1, popular = false).queryParameter("category"))
    }

    @Test
    fun `popular and explore track seen titles separately`() {
        assertNotEquals(
            ArvinRf.feedKey(ArvinRf.feedUrl("mydrama", page = 1, popular = true)),
            ArvinRf.feedKey(ArvinRf.feedUrl(null, page = 1, popular = false)),
        )
    }

    @Test
    fun `successive explore pages share seen-title tracking`() {
        assertEquals(
            ArvinRf.feedKey(ArvinRf.feedUrl(null, page = 1, popular = false)),
            ArvinRf.feedKey(ArvinRf.feedUrl(null, page = 2, popular = false)),
        )
    }

    @Test
    fun `search and explore do not share seen-title tracking`() {
        val explore = ArvinRf.feedUrl(null, page = 1, popular = false)
        val search = "https://api.reelfren.net/api/search?lang=en&offset=0".toHttpUrl()

        assertNotEquals(ArvinRf.feedKey(explore), ArvinRf.feedKey(search))
        assertNotEquals(
            ArvinRf.feedKey(search.newBuilder().addQueryParameter("q", "love").build()),
            ArvinRf.feedKey(search.newBuilder().addQueryParameter("q", "mafia").build()),
        )
    }

    @Test
    fun `mixed feeds retain provider identity and large string IDs`() {
        val feed = Json { ignoreUnknownKeys = true }.decodeFromString<FeedDto>(
            """
            {
              "data": [
                {"id":"879886","provider":"vibeshort","title":"Charm Or Genius"},
                {"id":"4215945971911590256","provider":"movieboxshorts","title":"Awakening Rejected Mate"}
              ],
              "offset": 0
            }
            """.trimIndent(),
        )

        assertEquals(listOf("vibeshort", "movieboxshorts"), feed.data.map { it.provider })
        assertEquals("4215945971911590256", feed.data.last().id)
        assertNull(feed.hasMore)
    }

    @Test
    fun `detail and search target reelfren website endpoints`() {
        val detail = ArvinRf.detailUrl("mydrama", "4a3c19e3-0a3f-415f-88d0-fe623e843313")
        assertEquals("reelfren.net", detail.host)
        assertEquals("/drama/mydrama/4a3c19e3-0a3f-415f-88d0-fe623e843313", detail.encodedPath)
        assertEquals("en", detail.queryParameter("lang"))

        val searchPage1 = ArvinRf.searchUrl("mydrama", "love", page = 1)
        assertEquals("reelfren.net", searchPage1.host)
        assertEquals("/api/search", searchPage1.encodedPath)
        assertEquals("mydrama", searchPage1.queryParameter("provider"))
        assertEquals("love", searchPage1.queryParameter("q"))
        assertEquals("0", searchPage1.queryParameter("offset"))
        assertEquals("shell-data-v1", searchPage1.queryParameter("cv"))

        val searchPage2 = ArvinRf.searchUrl("mydrama", "love", page = 2)
        assertEquals("1", searchPage2.queryParameter("offset"))
        assertNull(searchPage2.queryParameter("cv"))
    }

    @Test
    fun `detail HTML parses TVSeries JSON-LD and full episode count`() {
        val html =
            """
            <html>
              <head>
                <title>Mr. Denver | ReelFren</title>
                <script type="application/ld+json">
                  {"@context":"https://schema.org","@type":"WebSite","name":"ReelFren"}
                </script>
                <script type="application/ld+json">
                  {
                    "@context": "https://schema.org",
                    "@type": "TVSeries",
                    "name": "Mr. Denver",
                    "description": "Headstrong Dakota Lennox...",
                    "image": "https://example.com/cover.webp",
                    "numberOfEpisodes": 71
                  }
                </script>
              </head>
              <body>
                <div class="episode-grid">
                  <a class="episode-link" href="/watch/mydrama/123?ep=1&amp;lang=en"><span>EP 1</span></a>
                  <a class="episode-link" href="/watch/mydrama/123?ep=20&amp;lang=en"><span>EP 20</span></a>
                </div>
              </body>
            </html>
            """.trimIndent()

        val parsed = ArvinRf.parseDetailHtml(html, "https://reelfren.net/drama/mydrama/123?lang=en")

        assertEquals("Mr. Denver", parsed.title)
        assertEquals("Headstrong Dakota Lennox...", parsed.description)
        assertEquals("https://example.com/cover.webp", parsed.cover)
        assertEquals((1..71).toList(), parsed.episodes)
    }

    @Test
    fun `detail HTML falls back to DOM metadata and episode range when JSON-LD is absent`() {
        val html =
            """
            <html>
              <body>
                <section class="detail-hero">
                  <div class="detail-poster"><img src="https://example.com/poster.jpg" /></div>
                  <div class="detail-copy">
                    <div class="chips"><span class="chip">MyDrama</span><span class="chip">45 Episode</span></div>
                    <h1>The Club of Desire</h1>
                    <p>Desperate for cash...</p>
                  </div>
                </section>
                <select aria-label="Episode range">
                  <option value="0">1-20</option>
                  <option value="1">21-40</option>
                  <option value="2">41-45</option>
                </select>
                <div class="episode-grid">
                  <a class="episode-link" href="/watch/mydrama/456?ep=1&amp;lang=en"><span>EP 1</span></a>
                </div>
              </body>
            </html>
            """.trimIndent()

        val parsed = ArvinRf.parseDetailHtml(html, "https://reelfren.net/drama/mydrama/456?lang=en")

        assertEquals("The Club of Desire", parsed.title)
        assertEquals("Desperate for cash...", parsed.description)
        assertEquals("https://example.com/poster.jpg", parsed.cover)
        assertEquals((1..45).toList(), parsed.episodes)
    }

    @Test
    fun `detail HTML uses episode links when no total episode count is present`() {
        val html =
            """
            <html>
              <head>
                <meta property="og:title" content="Short Mini" />
                <meta property="og:description" content="Quick story" />
                <meta property="og:image" content="https://example.com/og.jpg" />
              </head>
              <body>
                <div class="episode-grid">
                  <a class="episode-link" href="/watch/mydrama/789?ep=1&amp;lang=en">EP 1</a>
                  <a class="episode-link" href="/watch/mydrama/789?ep=2&amp;lang=en">EP 2</a>
                  <a class="episode-link" href="/watch/mydrama/789?ep=3&amp;lang=en">EP 3</a>
                </div>
              </body>
            </html>
            """.trimIndent()

        val parsed = ArvinRf.parseDetailHtml(html, "https://reelfren.net/drama/mydrama/789?lang=en")

        assertEquals("Short Mini", parsed.title)
        assertEquals("Quick story", parsed.description)
        assertEquals("https://example.com/og.jpg", parsed.cover)
        assertEquals(listOf(1, 2, 3), parsed.episodes)
    }
}
