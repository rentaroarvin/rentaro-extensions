package eu.kanade.tachiyomi.animeextension.en.rentaro

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Clears the interactive Cloudflare Turnstile challenge `cineflix.st` and
 * `web.screenscape.fun` put in front of their APIs.
 *
 * Both sites serve Cloudflare's managed challenge ("Performing security
 * verification") and expect the "Verify you are human" box to be ticked. The
 * host's own Cloudflare client gives up as soon as the widget reports
 * `interactiveBegin`, so this object owns the browser step.
 *
 * The clearance is *not* portable. Cloudflare binds `cf_clearance` to the
 * browser that earned it — its BoringSSL/JA4 TLS fingerprint, HTTP/2 settings
 * and `Sec-CH-UA`/`Sec-Fetch-*` headers — and a tablet's WebView clearance is
 * refused when the very next call replays it through OkHttp, which uses
 * Conscrypt and h2 with a different fingerprint. So [fetch] replays the API
 * call *inside* a live WebView instead, and [cookie] plus the native helper in
 * the extractor remain only as the fast path for the hosts that accept it.
 *
 * Cookies live in [CookieManager], which is the host's `AndroidCookieJar`
 * backing store, so they survive the WebView and every later process.
 *
 * The page renders its widget inside a closed shadow root, which
 * `document.querySelector('iframe…')` cannot see; the hidden
 * `cf-turnstile-response` input is in the light DOM though, so the widget box is
 * located from it and tapped with real touch events.
 */
internal object CloudflareGate {

    private const val TIMEOUT_MS = 45_000L
    private const val ORIGIN_TIMEOUT_MS = 25_000L
    private const val FETCH_TIMEOUT_MS = 95_000L
    private const val TAP_INTERVAL_MS = 2_500L
    private const val PROBE_INTERVAL_MS = 1_500L

    /** A host that just failed is not retried by every parallel caller. */
    private const val RETRY_COOLDOWN_MS = 20_000L

    /** An idle transport page is closed after this long; the cookies stay. */
    private const val SESSION_IDLE_MS = 150_000L

    /** How long a host stays on the WebView transport after OkHttp was refused. */
    private const val WEBVIEW_ONLY_MS = 10 * 60_000L

    private const val BRIDGE = "__rentaro_cf_gate__"

    private const val VIEW_WIDTH = 1080
    private const val VIEW_HEIGHT = 1920

    private const val FALLBACK_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/118.0.0.0 Mobile Safari/537.36"

    /** One solve (or one transport page) per host; parallel callers wait for it. */
    private val solving = ConcurrentHashMap<String, Mutex>()

    /** Last failed attempt per host, in [SystemClock.elapsedRealtime] terms. */
    private val failedAt = ConcurrentHashMap<String, Long>()

    /** Live transport pages, keyed by host. Main thread only. */
    private val sessions = HashMap<String, Session>()

    /** Hosts whose clearance OkHttp cannot use, with the time they were marked. */
    private val webViewOnly = ConcurrentHashMap<String, Long>()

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

    /** True while [host] is known to refuse a clearance replayed over OkHttp's TLS stack. */
    fun prefersWebView(url: HttpUrl): Boolean {
        val marked = webViewOnly[url.host] ?: return false
        if (SystemClock.elapsedRealtime() - marked < WEBVIEW_ONLY_MS) return true
        webViewOnly.remove(url.host)
        return false
    }

    /** Remembers that [url]'s host refused the clearance on the native path. */
    fun markWebViewOnly(url: HttpUrl) {
        webViewOnly[url.host] = SystemClock.elapsedRealtime()
    }

    /**
     * Returns a usable `Cookie` header for [url], solving the widget when the host
     * is challenged. An empty string means the host answered openly without one.
     * Null means the gate could not be passed.
     *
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

    /**
     * Replays [request] inside a WebView on the host, so the request carries the
     * same TLS, h2 and client-hint fingerprint as the clearance it earned.
     *
     * Cloudflare binds `cf_clearance` to the browser that solved the widget, not
     * just to the address and user agent, so replaying the cookie from OkHttp's
     * Conscrypt stack is refused even seconds later. This is why the retried call
     * is made from the page instead of from the client.
     *
     * The page is navigated once per host and reused for the rest of the burst;
     * a challenged fetch is solved and retried once. The returned [Response] is
     * assembled locally, so callers keep using their normal parsers.
     */
    suspend fun fetch(request: Request): Response {
        val url = request.url
        return withGateLock(url) {
            val session = withContext(Dispatchers.Main) { sessionFor(url) }
            try {
                touch(session)
                // A challenge page as the very first navigation is normal; the fetch
                // below reports it and the retry path solves it.
                runCatching { withContext(Dispatchers.Main) { prepare(session, url) } }
                var response = withContext(Dispatchers.Main) { execute(session, request) }
                if (response.isCloudflareChallenge()) {
                    response.close()
                    invalidate(url)
                    runCatching { withContext(Dispatchers.Main) { navigate(session, url) } }
                    response = withContext(Dispatchers.Main) { execute(session, request) }
                }
                response
            } finally {
                touch(session)
            }
        }
    }

    private suspend fun <T> withGateLock(url: HttpUrl, block: suspend () -> T): T {
        val hostLock = solving.computeIfAbsent(url.host) { Mutex() }
        return hostLock.withLock { block() }
    }

    // ---- transport -------------------------------------------------------

    /** One hidden WebView kept warm for a host, plus the state the tapper needs. */
    private class Session(val host: String, val handler: Handler) {
        lateinit var view: WebView
        var challenged = false
        var widgetRect = ""
        var prepared = false
        var lastTap = 0L
        var tapStep = 0
        var onReady: (() -> Unit)? = null
        var onResponse: ((Int, String, String, String) -> Unit)? = null
        var destroyed = false

        val ticker = object : Runnable {
            override fun run() {
                if (destroyed) return
                // The widget box rarely changes, so the observer alone would report it
                // once; a missed tap has to be retried on a timer.
                if (challenged) {
                    if (widgetRect.isBlank()) tapBlind() else tap()
                }
                handler.postDelayed(this, PROBE_INTERVAL_MS)
            }
        }

        val idle = object : Runnable {
            override fun run() = destroy()
        }

        fun tap() {
            val parts = widgetRect.split(',').mapNotNull { it.toFloatOrNull() }
            if (parts.size != 5) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastTap < TAP_INTERVAL_MS) return
            lastTap = now
            val width = view.width.coerceAtLeast(1)
            val height = view.height.coerceAtLeast(1)
            val scale = width / parts[4].coerceAtLeast(1f)
            // The tick box sits at the widget's left edge; the steps also cover the
            // compact layout and the label text, which toggles it too.
            val offset = floatArrayOf(22f, 46f, 96f)[tapStep++ % 3]
            val x = (parts[0] + offset) * scale
            val y = (parts[1] + parts[3] / 2f) * scale
            send(x.coerceIn(1f, width - 1f), y.coerceIn(1f, height - 1f))
        }

        /** Aim at the middle of the viewport when the input has not rendered yet. */
        fun tapBlind() {
            if (widgetRect.isBlank()) {
                widgetRect = "0,${view.height.coerceAtLeast(1) / 3}," +
                    "${view.width.coerceAtLeast(1)},${view.height.coerceAtLeast(1) / 10}," +
                    "${view.width.coerceAtLeast(1)}"
            }
            tap()
        }

        private fun send(x: Float, y: Float) {
            val down = SystemClock.uptimeMillis()
            fun event(action: Int, at: Long) {
                MotionEvent.obtain(down, at, action, x, y, 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                    view.dispatchTouchEvent(this)
                    recycle()
                }
            }
            event(MotionEvent.ACTION_DOWN, down)
            handler.postDelayed({ event(MotionEvent.ACTION_UP, SystemClock.uptimeMillis()) }, 50)
        }

        fun state(state: String, rect: String) {
            when (state) {
                "ready" -> {
                    challenged = false
                    onReady?.invoke()
                }
                else -> {
                    challenged = true
                    if (rect.isNotBlank()) widgetRect = rect
                    tap()
                }
            }
        }

        fun destroy() {
            if (destroyed) return
            destroyed = true
            handler.removeCallbacks(ticker)
            handler.removeCallbacks(idle)
            onReady = null
            onResponse = null
            if (sessions.remove(host, this)) Unit
            runCatching {
                view.stopLoading()
                view.destroy()
            }
        }
    }

    private class Bridge(private val session: Session) {
        @JavascriptInterface
        fun onState(state: String, rect: String) {
            session.handler.post { session.state(state, rect) }
        }

        @JavascriptInterface
        fun onResponse(status: Int, headers: String, body: String, url: String) {
            session.handler.post {
                session.onResponse?.invoke(status, headers, body, url)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createSession(host: String): Session {
        val handler = Handler(Looper.getMainLooper())
        val session = Session(host, handler)
        val view = WebView(applicationContext)
        session.view = view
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
        manager()?.apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(view, true)
        }
        view.addJavascriptInterface(Bridge(session), BRIDGE)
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
        handler.postDelayed(session.ticker, PROBE_INTERVAL_MS)
        handler.postDelayed(session.idle, SESSION_IDLE_MS)
        return session
    }

    private fun sessionFor(url: HttpUrl): Session {
        sessions[url.host]?.let {
            touch(it)
            return it
        }
        return createSession(url.host).also { sessions[url.host] = it }
    }

    private fun touch(session: Session) {
        if (session.destroyed) return
        session.handler.post {
            if (session.destroyed) return@post
            session.handler.removeCallbacks(session.idle)
            session.handler.postDelayed(session.idle, SESSION_IDLE_MS)
        }
    }

    /**
     * Loads one page of the host so later fetches are same-origin and any stale
     * clearance is refreshed (the challenge is tapped while it shows).
     *
     * The endpoint itself is loaded rather than the root: it is the URL whose
     * clearance matters and it saves the site's whole document.
     */
    private suspend fun prepare(session: Session, url: HttpUrl) {
        if (session.prepared) return
        session.prepared = true
        navigate(session, url, ORIGIN_TIMEOUT_MS)
    }

    /** Loads [url] and waits until the page stops being a challenge, or times out. */
    private suspend fun navigate(session: Session, url: HttpUrl, timeoutMs: Long = TIMEOUT_MS) {
        if (session.destroyed) throw IOException("Cloudflare page was closed")
        suspendCancellableCoroutine { continuation ->
            val timeout = Runnable {
                session.onReady = null
                if (continuation.isActive) continuation.resume(Unit)
            }
            session.onReady = {
                session.handler.removeCallbacks(timeout)
                session.onReady = null
                if (continuation.isActive) continuation.resume(Unit)
            }
            continuation.invokeOnCancellation {
                session.handler.post { session.onReady = null }
                session.handler.removeCallbacks(timeout)
            }
            session.handler.postDelayed(timeout, timeoutMs)
            session.view.loadUrl(url.toString(), mapOf("Accept-Language" to "en-US,en;q=0.9"))
        }
    }

    private suspend fun execute(session: Session, request: Request): Response {
        if (session.destroyed) throw IOException("Cloudflare page was closed")
        val script = fetchScript(request)
        val result = suspendCancellableCoroutine<Array<Any>> { continuation ->
            val timeout = Runnable {
                session.onResponse = null
                if (continuation.isActive) {
                    continuation.resumeWithException(IOException("Cloudflare browser fetch timed out"))
                }
            }
            session.onResponse = { status, headers, body, finalUrl ->
                session.handler.removeCallbacks(timeout)
                session.onResponse = null
                if (continuation.isActive) continuation.resume(arrayOf(status, headers, body, finalUrl))
            }
            continuation.invokeOnCancellation { session.handler.post { session.onResponse = null } }
            session.handler.postDelayed(timeout, FETCH_TIMEOUT_MS)
            session.view.evaluateJavascript(script, null)
        }
        val status = result[0] as Int
        if (status == 0) {
            val reason = result[2] as? String
            throw IOException("Cloudflare browser fetch failed${reason?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""}")
        }
        return buildResponse(request, status, result[1] as String, result[2] as String, result[3] as String)
    }

    private fun buildResponse(request: Request, code: Int, headersJson: String, bodyB64: String, finalUrl: String): Response {
        val headers = Headers.Builder().also { builder ->
            val pairs = runCatching { Json.parseToJsonElement(headersJson) }.getOrNull() as? JsonArray
            pairs?.forEach { element ->
                val pair = element as? JsonArray ?: return@forEach
                val name = (pair.getOrNull(0) as? JsonPrimitive)?.content ?: return@forEach
                val value = (pair.getOrNull(1) as? JsonPrimitive)?.content ?: return@forEach
                // The body is already decoded and re-encoded here.
                if (name.equals("content-encoding", true) || name.equals("content-length", true)) return@forEach
                builder.add(name, value)
            }
        }.build()

        val bytes = runCatching { Base64.decode(bodyB64, Base64.DEFAULT) }.getOrDefault(ByteArray(0))
        val media = headers["content-type"]?.toMediaTypeOrNull()
        val target = finalUrl.toHttpUrlOrNull() ?: request.url
        return Response.Builder()
            .request(request.newBuilder().url(target).build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("")
            .headers(headers)
            .body(bytes.toResponseBody(media))
            .build()
    }

    /** Builds the in-page `fetch` call, JSON-escaped so no header can break out of it. */
    private fun fetchScript(request: Request): String {
        val source = request.headers
        val headers = buildList {
            for (index in 0 until source.size) {
                val name = source.name(index)
                val value = source.value(index)
                // The browser owns these; passing the native copies would just be ignored
                // or, for the cookie, clash with the jar the browser itself applies.
                val owned = name.equals("user-agent", true) || name.equals("origin", true) ||
                    name.equals("cookie", true) || name.equals("host", true) ||
                    name.equals("content-length", true) || name.equals("accept-encoding", true)
                if (!owned) add(encode(name) to encode(value))
            }
        }.joinToString(",", "{", "}") { (name, value) -> "$name:$value" }

        val body = request.body?.let { requestBody ->
            val buffer = Buffer()
            requestBody.writeTo(buffer)
            encode(Base64.encodeToString(buffer.readByteArray(), Base64.NO_WRAP))
        } ?: "null"

        return "(function(){" +
            "var bridge=" + BRIDGE + ";" +
            "var ctrl=new AbortController();" +
            "var timer=setTimeout(function(){ctrl.abort();},${FETCH_TIMEOUT_MS - 5_000L});" +
            "var body=$body;" +
            "if(body!==null){body=Uint8Array.from(atob(body),function(c){return c.charCodeAt(0);});}" +
            "fetch(${encode(request.url.toString())},{method:${encode(request.method)}," +
            "headers:$headers," +
            "credentials:'include',cache:'no-store',redirect:'follow',signal:ctrl.signal,body:body})" +
            ".then(function(r){return r.arrayBuffer().then(function(buf){" +
            "clearTimeout(timer);" +
            "var bytes=new Uint8Array(buf),bin='',chunk=32768;" +
            "for(var i=0;i<bytes.length;i+=chunk){bin+=String.fromCharCode.apply(null,bytes.subarray(i,i+chunk));}" +
            "var h=[];r.headers.forEach(function(v,k){h.push([k,v]);});" +
            "bridge.onResponse(r.status,JSON.stringify(h),btoa(bin),r.url);" +
            "});})" +
            ".catch(function(e){clearTimeout(timer);bridge.onResponse(0,'[]',String(e&&e.message||e),'');});" +
            "})();"
    }

    private fun encode(value: String): String = JsonPrimitive(value).toString()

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
                    Bridge2(
                        deliverState = { state, rect ->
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
                        deliverProbe = { status -> handler.post { accept(status) } },
                    ),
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

    /** Bridge for the one-shot solver, which reports probes separately from page state. */
    private class Bridge2(
        private val deliverState: (String, String) -> Unit,
        private val deliverProbe: (Int) -> Unit,
    ) {
        @JavascriptInterface
        fun onState(state: String, rect: String) = deliverState(state, rect)

        @JavascriptInterface
        fun onProbe(status: Int) = deliverProbe(status)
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
