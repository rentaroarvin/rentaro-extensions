package eu.kanade.tachiyomi.animeextension.en.rentaro

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View.MeasureSpec
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import keiyoushi.utils.applicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Passes the Cloudflare Turnstile gate the vidsrc.sh player puts in front of flagged addresses.
 *
 * The player page publishes no token until its own Turnstile widget calls `/embed/verify.php` and
 * receives one; the page then stores it on `window.CONFIG.apiToken` and fires `vs:verified`. A
 * WebView runs exactly what the browser runs, and the native bridge carries the token back so the
 * rest of the resolution stays on OkHttp.
 *
 * The environment patch mirrors the current Chrome Mobile profile the page expects: it hides the
 * WebView signature (`userAgentData`, `Function.prototype.toString`) and fills a missing `flat`.
 * The module scripts also use optional chaining, which older WebViews cannot parse, so the profile
 * is not only cosmetic.
 */
internal object HaruGate {

    private const val TIMEOUT_MS = 45_000L
    private const val BRIDGE = "__core_runtime_env__"

    private const val DEVICE_PROFILE =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/118.0.0.0 Mobile Safari/537.36"

    private const val ENVIRONMENT_PATCH = "(function() {" +
        // wvdetect.js marks a WebView from the UA, the WebView brand, and known bridge globals.
        // The UA and header are already the desktop profile; these two cover the script's own checks.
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
        // disable-devtool.js calls the size probe with a detached window; keeping the outer size
        // equal to the viewport avoids a false positive that would navigate the frame to about:blank.
        "  try { Object.defineProperty(window, 'outerWidth', { configurable: true, get: function() { return window.innerWidth; } }); } catch (e) {}" +
        "  try { Object.defineProperty(window, 'outerHeight', { configurable: true, get: function() { return window.innerHeight; } }); } catch (e) {}" +
        "  const nativeToString = Function.prototype.toString;" +
        "  Function.prototype.toString = function() {" +
        "    const val = nativeToString.apply(this, arguments);" +
        "    if (val.indexOf('$BRIDGE') > -1) return 'function $BRIDGE() { [native code] }';" +
        "    return val;" +
        "  };" +
        // The hls.js loader probes flat() to choose an ES2019 build, so the stub it replaces must work.
        "  if (!Array.prototype.flat) {" +
        "    Object.defineProperty(Array.prototype, 'flat', {" +
        "      configurable: true, writable: true, value: function(depth) {" +
        "        var levels = depth === undefined ? 1 : Math.max(0, depth | 0);" +
        "        return levels < 1 ? Array.prototype.slice.call(this) : Array.prototype.reduce.call(this," +
        "          function(out, item) { Array.prototype.push.apply(out," +
        "            levels > 1 && Array.isArray(item) ? item.flat(levels - 1) : [item]); return out; }, []);" +
        "      }" +
        "    });" +
        "  }" +
        "})();"

    /**
     * The event and a poll both look for the token: the event can fire before injection on a fast
     * reply, and the poll covers a missed event. The player writes the token before dispatching it.
     */
    private const val OBSERVER = "(function() {" +
        "  if (window.__haruGateHooked) return;" +
        "  window.__haruGateHooked = true;" +
        "  var sent = false;" +
        "  function push() {" +
        "    if (sent) return;" +
        "    var token = window.CONFIG && window.CONFIG.apiToken;" +
        "    if (token) { sent = true; $BRIDGE.onPayloadSync(token); }" +
        "  }" +
        "  window.addEventListener('vs:verified', function() { setTimeout(push, 800); }, { once: true });" +
        "  var poll = setInterval(function() { push(); if (sent) clearInterval(poll); }, 250);" +
        "  push();" +
        "})();"

    private const val VIEW_WIDTH = 1080
    private const val VIEW_HEIGHT = 1920

    private class Bridge(private val deliver: (String) -> Unit) {
        @JavascriptInterface
        fun onPayloadSync(payload: String) = deliver(payload)
    }

    /** The `apiToken` the gate mints, or null when it does not finish before [TIMEOUT_MS]. */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun token(playerUrl: String, referer: String): String? = withContext(Dispatchers.Main) {
        val handler = Handler(Looper.getMainLooper())
        var webView: WebView? = null
        try {
            suspendCancellableCoroutine { continuation ->
                var settled = false
                fun finish(value: String?) {
                    if (settled) return
                    settled = true
                    handler.removeCallbacksAndMessages(null)
                    if (continuation.isActive) continuation.resume(value)
                }

                val view = WebView(applicationContext)
                webView = view
                view.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    allowFileAccess = true
                    javaScriptCanOpenWindowsAutomatically = true
                    mediaPlaybackRequiresUserGesture = false
                    userAgentString = DEVICE_PROFILE
                    cacheMode = WebSettings.LOAD_NO_CACHE
                }
                view.setBackgroundColor(Color.BLACK)
                view.measure(
                    MeasureSpec.makeMeasureSpec(VIEW_WIDTH, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(VIEW_HEIGHT, MeasureSpec.EXACTLY),
                )
                view.layout(0, 0, VIEW_WIDTH, VIEW_HEIGHT)
                view.addJavascriptInterface(Bridge { payload -> handler.post { finish(payload) } }, BRIDGE)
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
                handler.postDelayed({ finish(null) }, TIMEOUT_MS)
                view.loadUrl(playerUrl, mapOf("Referer" to referer))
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
