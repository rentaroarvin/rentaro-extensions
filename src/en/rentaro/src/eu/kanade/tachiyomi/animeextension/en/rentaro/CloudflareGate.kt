package eu.kanade.tachiyomi.animeextension.en.rentaro

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View.MeasureSpec
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import keiyoushi.utils.applicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.Response
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Clears the interactive Cloudflare Turnstile challenge `cineflix.st` and
 * `web.screenscape.fun` put in front of their APIs, and leaves the resulting
 * `cf_clearance` in the shared cookie store so later calls never see a challenge.
 *
 * Both sites serve Cloudflare's managed challenge ("Performing security
 * verification") and expect the "Verify you are human" box to be ticked. The
 * host's own Cloudflare client gives up as soon as the widget reports
 * `interactiveBegin`, so these two backends use a client without that interceptor,
 * and this object owns the browser step.
 *
 * The clearance is bound to the requester's address and user agent, so the
 * WebView runs with [userAgent] — the installed Chromium's own string, which
 * also matches the `Sec-CH-UA` client hints the challenge measures — and native
 * callers send exactly the same value. The cookie lives in [CookieManager],
 * which is the host's `AndroidCookieJar` backing store, so it survives the
 * WebView being destroyed and is reused by every later request and process.
 *
 * The page renders its widget inside a closed shadow root, which
 * `document.querySelector('iframe…')` cannot see; the hidden
 * `cf-turnstile-response` input is in the light DOM though, so the widget box is
 * located from it and tapped with real touch events.
 */
internal object CloudflareGate {

    private const val TIMEOUT_MS = 45_000L
    private const val TAP_INTERVAL_MS = 2_500L
    private const val PROBE_INTERVAL_MS = 1_500L

    /** A host that just failed is not retried by every parallel caller. */
    private const val RETRY_COOLDOWN_MS = 20_000L

    private const val BRIDGE = "__rentaro_cf_gate__"

    private const val VIEW_WIDTH = 1080
    private const val VIEW_HEIGHT = 1920

    private const val FALLBACK_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/118.0.0.0 Mobile Safari/537.36"

    /** One solve per host; parallel callers wait and reuse the cookie it earns. */
    private val solving = ConcurrentHashMap<String, Mutex>()

    /** Last failed attempt per host, in [SystemClock.elapsedRealtime] terms. */
    private val failedAt = ConcurrentHashMap<String, Long>()

    @Volatile private var cachedUserAgent: String? = null

    /**
     * The installed WebView's real string with its automation markers removed.
     *
     * Claiming a made-up Chrome/Pixel pair makes `navigator.userAgent` and the
     * `Sec-CH-UA` hints disagree, which is exactly what Cloudflare scores; the
     * real version also means the challenge runs the code path it ships.
     */
    val userAgent: String
        get() = cachedUserAgent ?: buildUserAgent().also { cachedUserAgent = it }

    private fun buildUserAgent(): String = runCatching { WebSettings.getDefaultUserAgent(applicationContext) }
        .getOrNull()
        ?.replace("; wv", "")
        ?.replace(Regex("""Version/\S+\s+"""), "")
        ?.trim()
        ?.takeIf { it.length > 40 && "Chrome/" in it }
        ?: FALLBACK_USER_AGENT

    /** Hides the WebView signature Cloudflare's script probes for. */
    private const val ENVIRONMENT_PATCH = "(function() {" +
        "  var ua = navigator.userAgent;" +
        "  var match = /Chrome\\/(\\d+)/.exec(ua);" +
        "  var major = match ? match[1] : '118';" +
        "  var brands = [{brand:'Google Chrome', version:major}, {brand:'Chromium', version:major}];" +
        "  var full = [{brand:'Google Chrome', version:major + '.0.0.0'}," +
        "    {brand:'Chromium', version:major + '.0.0.0'}];" +
        "  var mobile = /Mobile|Android/.test(ua);" +
        "  var platform = /Android/.test(ua) ? 'Android' : 'Windows';" +
        "  if (navigator.userAgentData) {" +
        "    try { Object.defineProperty(navigator, 'userAgentData', {" +
        "      configurable: true," +
        "      get: function() { return {" +
        "        brands: brands, mobile: mobile, platform: platform," +
        "        getHighEntropyValues: function() { return Promise.resolve({" +
        "          brands: brands, fullVersionList: full, mobile: mobile, platform: platform," +
        "          platformVersion: '13.0.0', architecture: 'arm', bitness: '64'," +
        "          model: 'Pixel 7', uaFullVersion: major + '.0.0.0', wow64: false" +
        "        }); }," +
        "        toJSON: function() { return { brands: brands, mobile: mobile, platform: platform }; }" +
        "      }; }" +
        "    }); } catch (e) {}" +
        "  }" +
        "  try { Object.defineProperty(window, 'outerWidth', { configurable: true, get: function() { return window.innerWidth; } }); } catch (e) {}" +
        "  try { Object.defineProperty(window, 'outerHeight', { configurable: true, get: function() { return window.innerHeight; } }); } catch (e) {}" +
        "  const nativeToString = Function.prototype.toString;" +
        "  Function.prototype.toString = function() {" +
        "    const value = nativeToString.apply(this, arguments);" +
        "    if (value.indexOf('" + BRIDGE + "') > -1) return 'function " + BRIDGE + "() { [native code] }';" +
        "    return value;" +
        "  };" +
        "})();"

    /**
     * Reports the page state and the widget's box, which the native side taps.
     *
     * The box is derived from the light-DOM `cf-turnstile-response` input and
     * grown outwards until it is widget-sized, because the widget frame itself
     * sits in a closed shadow root.
     */
    private const val OBSERVER = "(function() {" +
        "  if (window.__rentaroCfGateHooked) return;" +
        "  window.__rentaroCfGateHooked = true;" +
        "  var lastState = '', lastRect = '';" +
        "  function widgetRect() {" +
        "    var input = document.querySelector('input[name=\"cf-turnstile-response\"]');" +
        "    var box = input ? input.parentElement : null;" +
        "    for (var i = 0; box && i < 5; i++) {" +
        "      var r = box.getBoundingClientRect();" +
        "      if (r.width > 60 && r.height > 24) {" +
        "        return [r.left, r.top, r.width, r.height, window.innerWidth || 1].join(',');" +
        "      }" +
        "      box = box.parentElement;" +
        "    }" +
        "    return '';" +
        "  }" +
        "  function tick() {" +
        "    var title = document.title || '';" +
        "    var text = document.body ? document.body.innerText : '';" +
        "    var waiting = /Just a moment|Verifying you are human|Performing security verification|security verification/i.test(title + ' ' + text);" +
        "    var rect = waiting ? widgetRect() : '';" +
        "    var state = waiting ? 'challenge' : 'ready';" +
        "    if (state !== lastState || rect !== lastRect) {" +
        "      lastState = state; lastRect = rect;" +
        "      " + BRIDGE + ".onState(state, rect);" +
        "    }" +
        "  }" +
        "  setInterval(tick, 350);" +
        "  tick();" +
        "})();"

    private class Bridge(private val deliver: (String, String) -> Unit) {
        @JavascriptInterface
        fun onState(state: String, rect: String) = deliver(state, rect)

        @JavascriptInterface
        fun onProbe(status: Int) = deliver("probe:$status", "")
    }

    private fun manager(): CookieManager? = runCatching { CookieManager.getInstance() }.getOrNull()

    /** Every non-empty cookie the store has for [url], or null when there is no clearance. */
    fun cookies(url: HttpUrl): String? = runCatching {
        manager()?.getCookie(url.toString())
    }.getOrNull()
        ?.split(';')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() && !it.endsWith("=") }
        ?.joinToString("; ")
        ?.takeIf { "cf_clearance=" in it }

    /** Drops a clearance that the edge has already refused. */
    fun invalidate(url: HttpUrl) {
        val current = manager() ?: return
        val root = url.newBuilder().encodedPath("/").query(null).fragment(null).build()
        // A domain cookie outlives a host-only tombstone, so expire at both scopes.
        listOf(url.toString(), root.toString()).forEach { target ->
            runCatching { current.setCookie(target, "cf_clearance=; Max-Age=0; Path=/") }
        }
        runCatching { current.setCookie(root.toString(), "cf_clearance=; Max-Age=0; Path=/; Domain=${url.host}") }
        runCatching { current.flush() }
    }

    /**
     * Returns a usable `Cookie` header for [url], solving the widget when the host
     * is challenged. An empty string means the host answered openly without one.
     * Null means the gate could not be passed.
     *
     * @param navigate URL the browser loads; the challenged page itself.
     * @param probeUrl same-origin URL fetched to tell whether the challenge cleared.
     * @param stale the header the caller sent and just saw rejected. A different
     *   cookie already in the store (earned by a parallel caller) is reused instead
     *   of opening another WebView.
     */
    suspend fun cookie(url: HttpUrl, probeUrl: HttpUrl = url, stale: String? = null): String? {
        cookies(url)?.let { if (it != stale) return it }

        return withGateLock(url) {
            val current = cookies(url)
            val recentFailure = failedAt[url.host]
                ?.takeIf { SystemClock.elapsedRealtime() - it < RETRY_COOLDOWN_MS }
            when {
                current != null && current != stale -> current
                current == null && recentFailure != null -> null
                else -> {
                    if (stale != null) invalidate(url)
                    val solved = solve(url, probeUrl)
                    if (solved == null) {
                        failedAt[url.host] = SystemClock.elapsedRealtime()
                    } else {
                        failedAt.remove(url.host)
                    }
                    solved ?: cookies(url)
                }
            }
        }
    }

    /** Alias kept short for the call sites; the real serialisation is the per-host lock. */
    private suspend fun withGateLock(url: HttpUrl, block: suspend () -> String?): String? {
        val hostLock = solving.computeIfAbsent(url.host) { Mutex() }
        return hostLock.withLock { block() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun solve(url: HttpUrl, probeUrl: HttpUrl): String? = withContext(Dispatchers.Main) {
        val handler = Handler(Looper.getMainLooper())
        val manager = manager()
        var webView: WebView? = null
        try {
            suspendCancellableCoroutine { continuation ->
                var settled = false
                var lastTap = 0L
                var tapStep = 0
                var openProbes = 0
                var challenged = false
                var widgetRect = ""

                fun finish(value: String?) {
                    if (settled) return
                    settled = true
                    handler.removeCallbacksAndMessages(null)
                    if (continuation.isActive) continuation.resume(value)
                }

                fun probe(view: WebView) = view.evaluateJavascript(
                    "fetch('$probeUrl', { cache: 'no-store', credentials: 'include' }).then(function(r) {" +
                        "  $BRIDGE.onProbe(r.status);" +
                        "}).catch(function() { $BRIDGE.onProbe(0); });",
                    null,
                )

                fun accept(status: Int) {
                    if (status == 0 || status == 403 || status == 503) {
                        openProbes = 0
                        return
                    }
                    val cookie = cookies(url)
                    if (cookie != null) {
                        runCatching { manager?.flush() }
                        finish(cookie)
                        return
                    }
                    // An open host with no cookie: the widget may not be needed at all.
                    if (++openProbes >= 2) finish("")
                }

                fun tap(view: WebView, rect: String) {
                    val parts = rect.split(',').mapNotNull { it.toFloatOrNull() }
                    if (parts.size != 5) return
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastTap < TAP_INTERVAL_MS) return
                    lastTap = now
                    val width = view.width.coerceAtLeast(1)
                    val scale = width / parts[4].coerceAtLeast(1f)
                    // The tick box sits at the widget's left edge; the steps also cover the
                    // compact layout and the label text, which toggles it too.
                    val offset = floatArrayOf(22f, 46f, 96f)[tapStep++ % 3]
                    val x = (parts[0] + offset) * scale
                    val y = (parts[1] + parts[3] / 2f) * scale
                    val down = SystemClock.uptimeMillis()
                    fun send(action: Int, at: Long) {
                        MotionEvent.obtain(down, at, action, x, y, 0).apply {
                            source = InputDevice.SOURCE_TOUCHSCREEN
                            view.dispatchTouchEvent(this)
                            recycle()
                        }
                    }
                    send(MotionEvent.ACTION_DOWN, down)
                    handler.postDelayed({ send(MotionEvent.ACTION_UP, SystemClock.uptimeMillis()) }, 50)
                }

                val prober = object : Runnable {
                    override fun run() {
                        if (settled) return
                        webView?.let { view ->
                            probe(view)
                            // Tick on a timer as well: the widget box rarely changes, so the
                            // observer alone would report it only once and a missed tap would
                            // never be retried.
                            if (challenged) {
                                tap(
                                    view,
                                    widgetRect.ifBlank {
                                        // The page is challenged but the input has not rendered:
                                        // aim at where the widget sits on the mobile layout.
                                        val h = view.height.coerceAtLeast(1)
                                        "0,${h / 3},${view.width.coerceAtLeast(1)},${h / 10},${view.width.coerceAtLeast(1)}"
                                    },
                                )
                            }
                        }
                        handler.postDelayed(this, PROBE_INTERVAL_MS)
                    }
                }

                val view = WebView(applicationContext)
                webView = view
                view.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    javaScriptCanOpenWindowsAutomatically = true
                    mediaPlaybackRequiresUserGesture = false
                    userAgentString = userAgent
                    cacheMode = WebSettings.LOAD_NO_CACHE
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    setSupportMultipleWindows(true)
                }
                view.setBackgroundColor(Color.BLACK)
                view.measure(
                    MeasureSpec.makeMeasureSpec(VIEW_WIDTH, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(VIEW_HEIGHT, MeasureSpec.EXACTLY),
                )
                view.layout(0, 0, VIEW_WIDTH, VIEW_HEIGHT)

                manager?.apply {
                    setAcceptCookie(true)
                    setAcceptThirdPartyCookies(view, true)
                }

                view.addJavascriptInterface(
                    Bridge { state, rect ->
                        handler.post {
                            when {
                                state.startsWith("probe:") -> accept(state.substringAfter(':').toIntOrNull() ?: 0)
                                state == "ready" -> {
                                    challenged = false
                                    probe(view)
                                }
                                else -> {
                                    challenged = true
                                    widgetRect = rect
                                }
                            }
                        }
                    },
                    BRIDGE,
                )

                view.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                        view.evaluateJavascript(ENVIRONMENT_PATCH, null)
                        super.onPageStarted(view, url, favicon)
                    }

                    override fun onPageFinished(view: WebView, url: String) {
                        view.evaluateJavascript(OBSERVER, null)
                        super.onPageFinished(view, url)
                    }
                }

                continuation.invokeOnCancellation { handler.post { finish(null) } }
                handler.postDelayed(prober, PROBE_INTERVAL_MS)
                handler.postDelayed({ finish(null) }, TIMEOUT_MS)
                view.loadUrl(url.toString(), mapOf("Accept-Language" to "en-US,en;q=0.9"))
            }
        } finally {
            handler.removeCallbacksAndMessages(null)
            webView?.apply {
                stopLoading()
                destroy()
            }
        }
    }
}

/** True when a response is Cloudflare's challenge interstitial rather than the payload. */
internal fun Response.isCloudflareChallenge(): Boolean {
    if (code != 403 && code != 503) return false
    if (header("cf-mitigated") == "challenge") return true
    val body = runCatching { peekBody(4096).string() }.getOrDefault("")
    return body.contains("challenges.cloudflare.com", true) ||
        body.contains("Just a moment", true) ||
        body.contains("Performing security verification", true)
}
