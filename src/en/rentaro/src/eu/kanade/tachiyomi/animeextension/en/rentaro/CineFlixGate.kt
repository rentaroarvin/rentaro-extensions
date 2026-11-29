package eu.kanade.tachiyomi.animeextension.en.rentaro

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import kotlin.coroutines.resume

/**
 * Passes the Cloudflare Turnstile gate `cineflix.st` puts in front of every request.
 *
 * The site's managed challenge is interactive: it renders a "Verify you are human"
 * widget and only answers with a `cf_clearance` cookie once that widget is
 * submitted. An OkHttp request cannot do that by itself, and the host's shared
 * Cloudflare client gives up on it too, so this runs the challenge exactly as the
 * site expects: a WebView with a current Chrome profile loads the origin, the
 * widget's checkbox is tapped when it appears, and the clearance is probed with a
 * same-origin `fetch` before it is handed back.
 *
 * The clearance is bound to the requester's address and the WebView user agent,
 * so [USER_AGENT] is used for the native API calls as well, the cookie is kept
 * only briefly, and an expired one is refreshed on the next 403.
 */
internal object CineFlixGate {

    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/118.0.0.0 Mobile Safari/537.36"

    private const val BASE = "https://cineflix.st"
    private const val PROBE = "$BASE/api/search/suggestions?q=a"

    private const val TIMEOUT_MS = 45_000L
    private const val TAP_INTERVAL_MS = 3_000L
    private const val PROBE_INTERVAL_MS = 2_000L

    /** A clearance older than this is replaced before use instead of trusted. */
    private const val CACHE_MS = 30 * 60_000L

    private const val BRIDGE = "__dave_gate__"

    private val lock = Mutex()

    @Volatile private var cached: String? = null

    @Volatile private var cachedAt = 0L

    /** Hides the WebView signature the challenge script probes for. */
    private const val ENVIRONMENT_PATCH = "(function() {" +
        "  var brands = [{brand:'Google Chrome', version:'118'}, {brand:'Chromium', version:'118'}];" +
        "  var full = [{brand:'Google Chrome', version:'118.0.0.0'}, {brand:'Chromium', version:'118.0.0.0'}];" +
        "  if (navigator.userAgentData) {" +
        "    try { Object.defineProperty(navigator, 'userAgentData', {" +
        "      configurable: true," +
        "      get: function() { return {" +
        "        brands: brands, mobile: true, platform: 'Android'," +
        "        getHighEntropyValues: function() { return Promise.resolve({" +
        "          brands: brands, fullVersionList: full, mobile: true, platform: 'Android'," +
        "          platformVersion: '13.0.0', architecture: 'arm', bitness: '64'," +
        "          model: 'Pixel 7', uaFullVersion: '118.0.0.0', wow64: false" +
        "        }); }," +
        "        toJSON: function() { return { brands: brands, mobile: true, platform: 'Android' }; }" +
        "      }; }" +
        "    }); } catch (e) {}" +
        "  }" +
        "  const nativeToString = Function.prototype.toString;" +
        "  Function.prototype.toString = function() {" +
        "    const value = nativeToString.apply(this, arguments);" +
        "    if (value.indexOf('" + BRIDGE + "') > -1) return 'function " + BRIDGE + "() { [native code] }';" +
        "    return value;" +
        "  };" +
        "})();"

    /**
     * Reports the page state and the Turnstile widget's rectangle, which the native side taps.
     * The widget sits in a cross-origin frame, but its `iframe` element and box are readable here.
     */
    private const val OBSERVER = "(function() {" +
        "  if (window.__daveGateHooked) return;" +
        "  window.__daveGateHooked = true;" +
        "  var lastState = '', lastRect = '';" +
        "  function tick() {" +
        "    var title = document.title || '';" +
        "    var text = document.body ? document.body.innerText : '';" +
        "    var waiting = /Just a moment|Verifying you are human|security verification/i.test(title + ' ' + text);" +
        "    var rect = '';" +
        "    var frame = document.querySelector('iframe[src*=\"challenges.cloudflare.com\"]');" +
        "    if (frame) {" +
        "      var box = frame.getBoundingClientRect();" +
        "      if (box.width > 0 && box.height > 0) {" +
        "        rect = [box.left, box.top, box.width, box.height, window.innerWidth || 1].join(',');" +
        "      }" +
        "    }" +
        "    var state = waiting ? 'challenge' : 'ready';" +
        "    if (state !== lastState || rect !== lastRect) {" +
        "      lastState = state; lastRect = rect;" +
        "      " + BRIDGE + ".onState(state, rect);" +
        "    }" +
        "  }" +
        "  setInterval(tick, 400);" +
        "  tick();" +
        "})();"

    private const val VIEW_WIDTH = 1080
    private const val VIEW_HEIGHT = 1920

    private class Bridge(private val deliver: (String, String) -> Unit) {
        @JavascriptInterface
        fun onState(state: String, rect: String) = deliver(state, rect)

        @JavascriptInterface
        fun onProbe(status: Int) = deliver("probe:$status", "")
    }

    /**
     * Returns a usable `cf_clearance` cookie header, or null when the gate does not
     * finish in time. Cached for [CACHE_MS]; [force] replaces a cached value.
     */
    suspend fun cookie(force: Boolean = false): String? {
        val current = cached
        if (!force && current != null && SystemClock.elapsedRealtime() - cachedAt < CACHE_MS) return current

        return lock.withLock {
            val shared = cached
            if (!force && shared != null && SystemClock.elapsedRealtime() - cachedAt < CACHE_MS) {
                shared
            } else {
                val fresh = run()
                cached = fresh
                cachedAt = SystemClock.elapsedRealtime()
                fresh
            }
        }
    }

    /** Forgets the cached clearance, e.g. after the API answers a challenge anyway. */
    fun invalidate() {
        cached = null
        cachedAt = 0L
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun run(): String? = withContext(Dispatchers.Main) {
        val handler = Handler(Looper.getMainLooper())
        var webView: WebView? = null
        try {
            suspendCancellableCoroutine { continuation ->
                var settled = false
                var lastTap = 0L

                fun finish(value: String?) {
                    if (settled) return
                    settled = true
                    handler.removeCallbacksAndMessages(null)
                    if (continuation.isActive) continuation.resume(value)
                }

                fun probe(view: WebView) = view.evaluateJavascript(
                    "fetch('$PROBE', { cache: 'no-store' }).then(function(r) {" +
                        "  $BRIDGE.onProbe(r.status);" +
                        "}).catch(function() { $BRIDGE.onProbe(0); });",
                    null,
                )

                fun tap(view: WebView, rect: String) {
                    val parts = rect.split(',').mapNotNull { it.toFloatOrNull() }
                    if (parts.size != 5) return
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastTap < TAP_INTERVAL_MS) return
                    lastTap = now
                    val width = view.width.coerceAtLeast(1)
                    val scale = width / parts[4].coerceAtLeast(1f)
                    // The checkbox sits at the widget's left edge; the rest of the box is text.
                    val x = (parts[0] + parts[2].coerceAtMost(48f) / 2f) * scale
                    val y = (parts[1] + parts[3] / 2f) * scale
                    val down = SystemClock.uptimeMillis()
                    MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0).let(view::dispatchTouchEvent)
                    handler.postDelayed({
                        MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0)
                            .let(view::dispatchTouchEvent)
                    }, 40)
                }

                fun accept(status: Int) {
                    if (status != 200) return
                    val cookie = CookieManager.getInstance().getCookie(BASE)
                    if (cookie?.contains("cf_clearance=") == true) finish(cookie)
                }

                // The interstitial keeps its title until it navigates, so the probe runs on a
                // timer instead of only on the state flip, which may never happen.
                val prober = object : Runnable {
                    override fun run() {
                        if (settled) return
                        webView?.let(::probe)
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
                    userAgentString = USER_AGENT
                    cacheMode = WebSettings.LOAD_NO_CACHE
                }
                view.setBackgroundColor(Color.BLACK)
                view.measure(
                    MeasureSpec.makeMeasureSpec(VIEW_WIDTH, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(VIEW_HEIGHT, MeasureSpec.EXACTLY),
                )
                view.layout(0, 0, VIEW_WIDTH, VIEW_HEIGHT)

                CookieManager.getInstance().apply {
                    setAcceptCookie(true)
                    setAcceptThirdPartyCookies(view, true)
                }

                view.addJavascriptInterface(
                    Bridge { state, rect ->
                        handler.post {
                            when {
                                state.startsWith("probe:") -> accept(state.substringAfter(':').toIntOrNull() ?: 0)
                                state == "ready" -> probe(view)
                                rect.isNotBlank() -> tap(view, rect)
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
                view.loadUrl(BASE, mapOf("Accept-Language" to "en-US,en;q=0.9"))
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
