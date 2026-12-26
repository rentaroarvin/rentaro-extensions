package eu.kanade.tachiyomi.animeextension.en.rentaro

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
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
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Opens the four Miro embeds in a WebView and lets their own scripts produce the streams.
 *
 * Three of the sites only hand out their stream list after their page scripts have run, and
 * the fourth builds its playlists from a two-stage proof computed by its own WebAssembly.
 * Reproducing either natively would mean tracking rotating sitekeys and proof variants, so
 * this object simply runs what the page runs and reads the result back:
 * - `bang` (`bingeapi.st`): submits the welcome form, then calls the site's own
 *   `resolve(server)` for every server and keeps the URLs and captions it returns.
 * - `prime` (`embedmaster.link` -> `embdmstrplayer.com`): submits the welcome form,
 *   reads the streaming token, walks `/api/sources` and each `/play/` page and keeps
 *   the `file:` playlist and `subtitle:` list the player script builds.
 * - `lari` (`cinesrc.st`): runs the page's two proof clients for every provider and
 *   decrypts each reply with the page's own decoder.
 * - `cinemaos` (`cinemaos.tech`): opens the source panel and clicks through every
 *   server, reading the media and `<track>` entries the player mounts.
 *
 * The payload is JSON; cookies of the origins and media hosts are read from the
 * CookieManager while the view is alive and handed back for the native requests.
 */
internal object MiroSession {

    /** Origin and desktop referer a site's media hosts expect, plus how long it may take. */
    enum class Site(val origin: String, val referer: String, val timeoutMs: Long) {
        BANG("https://bingeapi.st", "https://bingeapi.st/", 90_000L),
        PRIME("https://embdmstrplayer.com", "https://embdmstrplayer.com/", 210_000L),
        LARI("https://cinesrc.st", "https://cinesrc.st/", 180_000L),
        CINEMAOS("https://cinemaos.tech", "https://cinemaos.tech/", 180_000L),
        ;

        // Lib 16 hosters can resolve independently. Queue duplicate visits to this site
        // without blocking the other sites' WebViews.
        private val sessionLock = Mutex()

        suspend fun <T> withSession(block: suspend () -> T): T = sessionLock.withLock { block() }
    }

    /** What a finished page reported, plus the cookies it set on the hosts it touched. */
    class Snapshot(val payload: String, private val cookies: Map<String, String>) {

        /** Cookie header for a media host, or null when the page never set one. */
        fun cookieFor(url: String): String? {
            val host = runCatching { java.net.URI(url).host.orEmpty().lowercase() }.getOrNull()
                ?: return null
            if (host.isEmpty()) return null
            return cookies[host] ?: cookies[host.substringAfter('.', missingDelimiterValue = "")]
        }
    }

    private const val BRIDGE = "__miro_session__"
    private const val VIEW_WIDTH = 1440
    private const val VIEW_HEIGHT = 900

    private const val DESKTOP_PROFILE =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/159.0.0.0 Safari/537.36"

    /** Fills in the desktop fields the sites read but a bare WebView does not expose. */
    private const val BROWSER_PATCH = "(function() {" +
        "  var brands = [{brand:'Google Chrome', version:'159'}, {brand:'Chromium', version:'159'}, " +
        "{brand:'Not/A)Brand', version:'8'}];" +
        "  var full = [{brand:'Google Chrome', version:'159.0.0.0'}, " +
        "{brand:'Chromium', version:'159.0.0.0'}, {brand:'Not/A)Brand', version:'8.0.0.0'}];" +
        "  if (navigator.userAgentData) {" +
        "    try { Object.defineProperty(navigator, 'userAgentData', {" +
        "      configurable: true," +
        "      get: function() { return {" +
        "        brands: brands, mobile: false, platform: 'macOS'," +
        "        getHighEntropyValues: function() { return Promise.resolve({" +
        "          brands: brands, fullVersionList: full, mobile: false, platform: 'macOS'," +
        "          platformVersion: '15.0.0', architecture: 'arm', bitness: '64'," +
        "          model: '', uaFullVersion: '159.0.0.0', wow64: false" +
        "        }); }," +
        "        toJSON: function() { return { brands: brands, mobile: false, platform: 'macOS' }; }" +
        "      }; }" +
        "    }); } catch (e) {}" +
        "  }" +
        "  try { Object.defineProperty(window, 'chrome', { configurable: true, value: { runtime: {} } }); } catch (e) {}" +
        "  try { Object.defineProperty(navigator, 'vendor', { configurable: true, get: function() { return 'Google Inc.'; } }); } catch (e) {}" +
        "  try { Object.defineProperty(window, 'outerWidth', { configurable: true, get: function() { return window.innerWidth; } }); } catch (e) {}" +
        "  try { Object.defineProperty(window, 'outerHeight', { configurable: true, get: function() { return window.innerHeight; } }); } catch (e) {}" +
        "  var nativeToString = Function.prototype.toString;" +
        "  Function.prototype.toString = function() {" +
        "    var val = nativeToString.apply(this, arguments);" +
        "    if (val.indexOf('$BRIDGE') > -1) return 'function $BRIDGE() { [native code] }';" +
        "    return val;" +
        "  };" +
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
     * Keeps the hidden view quiet. The players start on their own and the view has no visible
     * surface to mute, so every media element is held at muted / volume 0, including ones
     * created later and ones inside same-origin frames.
     */
    private const val SILENT_PATCH = "(function() {" +
        "  if (window.__miroQuiet) return;" +
        "  window.__miroQuiet = true;" +
        "  try {" +
        "    var proto = HTMLMediaElement.prototype;" +
        "    var play = proto.play;" +
        "    proto.play = function() { try { this.muted = true; this.volume = 0; } catch (e) {} return play.apply(this, arguments); };" +
        "    var desc = Object.getOwnPropertyDescriptor(proto, 'muted');" +
        "    if (desc && desc.set) {" +
        "      Object.defineProperty(proto, 'muted', {" +
        "        configurable: true," +
        "        get: desc.get," +
        "        set: function() { desc.set.call(this, true); }" +
        "      });" +
        "    }" +
        "  } catch (e) {}" +
        "  function hush(doc) {" +
        "    try {" +
        "      var list = doc.querySelectorAll('video,audio');" +
        "      for (var i = 0; i < list.length; i++) { try { list[i].muted = true; list[i].volume = 0; } catch (e) {} }" +
        "    } catch (e) {}" +
        "    try {" +
        "      var frames = doc.querySelectorAll('iframe,frame');" +
        "      for (var j = 0; j < frames.length; j++) {" +
        "        try { if (frames[j].contentDocument) hush(frames[j].contentDocument); } catch (e) {}" +
        "      }" +
        "    } catch (e) {}" +
        "  }" +
        "  function tick() { try { hush(document); } catch (e) {} }" +
        "  tick();" +
        "  setInterval(tick, 300);" +
        "})();"

    private const val BANG = "(function() {" +
        "  var root = document.documentElement;" +
        "  if (root.getAttribute('data-miro-session') === 'bang') return;" +
        "  root.setAttribute('data-miro-session', 'bang');" +
        "  var sent = false, ticks = 0, waited = 0;" +
        "  function done(payload) { if (sent) return; sent = true; $BRIDGE.onPayload(JSON.stringify(payload)); }" +
        "  function timed(promise, ms) {" +
        "    return new Promise(function(resolve, reject) {" +
        "      var over = false;" +
        "      var timer = setTimeout(function() { if (!over) { over = true; reject(new Error('timeout')); } }, ms);" +
        "      promise.then(function(value) {" +
        "        if (over) return; over = true; clearTimeout(timer); resolve(value);" +
        "      }, function(error) {" +
        "        if (over) return; over = true; clearTimeout(timer); reject(error);" +
        "      });" +
        "    });" +
        "  }" +
        "  function press() { var b = document.querySelector('.pl-welcome-play'); if (b) { try { b.click(); } catch (e) {} } }" +
        "  function subsOf(list) {" +
        "    return (list || []).map(function(s) { return { label: s.label || s.lang || 'Subtitle', url: s.url }; });" +
        "  }" +
        "  async function run(player) {" +
        "    try {" +
        "      /* Asking before the ticket exists queues behind the page and does not answer. */" +
        "      var listing = await timed(window.BBSecureFetch(player.sourcesUrl), 15000);" +
        "      var servers = (listing && listing.servers) || [];" +
        "      if (!servers.length) { done({ error: 'no_servers' }); return; }" +
        "      var out = [];" +
        "      for (var i = 0; i < servers.length; i++) {" +
        "        try {" +
        "          var d = await timed(player.resolve(servers[i]), 12000);" +
        "          if (!d || !d.url) continue;" +
        "          out.push({ label: servers[i].label || servers[i].id, url: d.url, type: d.type || 'hls', subs: subsOf(d.subtitles) });" +
        "        } catch (e) {}" +
        "      }" +
        "      done({ servers: out });" +
        "    } catch (e) { done({ error: String((e && e.message) || e) }); }" +
        "  }" +
        "  var boot = setInterval(function() {" +
        "    var player = window.__BB_PLAYER__;" +
        "    if (player) {" +
        "      if (!player.ticket) { if (++waited > 90) { clearInterval(boot); done({ error: 'no_ticket' }); } return; }" +
        "      clearInterval(boot);" +
        "      run(player);" +
        "      return;" +
        "    }" +
        "    press();" +
        "    if (++ticks > 60) { clearInterval(boot); done({ error: 'timeout' }); }" +
        "  }, 1000);" +
        "})();"

    private const val PRIME = "(function() {" +
        "  var root = document.documentElement;" +
        "  if (root.getAttribute('data-miro-session') === 'prime') return;" +
        "  root.setAttribute('data-miro-session', 'prime');" +
        "  var sent = false, tries = 0;" +
        "  function done(payload) { if (sent) return; sent = true; $BRIDGE.onPayload(JSON.stringify(payload)); }" +
        "  function press() {" +
        "    var f = document.getElementById('welcome-play-form');" +
        "    if (!f) return;" +
        "    try { if (f.requestSubmit) f.requestSubmit(); else f.submit(); } catch (e) {}" +
        "  }" +
        "  function watching() { return location.pathname.indexOf('/watch/') === 0; }" +
        "  /**" +
        "   * A `/play/` page only builds its player when its inline bundle is run, so the" +
        "   * markup goes into a hidden frame, the bundle is evaluated there, and the media" +
        "   * requests of that frame and the frame it spawns are watched." +
        "   */" +
        "  function mediaFor(src) {" +
        "    return new Promise(function(resolve) {" +
        "      var settled = false, timer = null;" +
        "      var frame = document.createElement('iframe');" +
        "      frame.style.cssText = 'position:fixed;left:-3000px;top:0;width:1280px;height:720px';" +
        "      document.body.appendChild(frame);" +
        "      var started = Date.now();" +
        "      function finish(url) {" +
        "        if (settled) return;" +
        "        settled = true;" +
        "        if (timer) clearInterval(timer);" +
        "        try { frame.remove(); } catch (e) {}" +
        "        resolve(url);" +
        "      }" +
        "      fetch('/play/' + encodeURIComponent(src))" +
        "        .then(function(r) { return r.text(); })" +
        "        .then(function(html) {" +
        "          var doc = frame.contentDocument;" +
        "          doc.open(); doc.write(html); doc.close();" +
        "          setTimeout(function() {" +
        "            try {" +
        "              if (!doc.getElementById('player')) {" +
        "                var host = doc.createElement('div'); host.id = 'player'; doc.body.appendChild(host);" +
        "              }" +
        "              /* The bundle decodes window[<name>]; its assignment can land after it. */" +
        "              var payload = html.match(/window\\['([A-Za-z0-9_-]+)'\\]\\s*=\\s*'([^']+)'/);" +
        "              if (payload && !frame.contentWindow[payload[1]]) frame.contentWindow[payload[1]] = payload[2];" +
        "              var scripts = doc.scripts, bundle = '';" +
        "              for (var i = 0; i < scripts.length; i++) {" +
        "                var text = scripts[i].src ? '' : scripts[i].textContent;" +
        "                if (text.length > bundle.length) bundle = text;" +
        "              }" +
        "              if (bundle) frame.contentWindow.eval(bundle);" +
        "            } catch (e) {}" +
        "            timer = setInterval(function() {" +
        "              var wins = [frame.contentWindow];" +
        "              var inner = doc.querySelectorAll('iframe');" +
        "              for (var j = 0; j < inner.length; j++) { try { wins.push(inner[j].contentWindow); } catch (e) {} }" +
        "              var hit = '';" +
        "              for (var k = 0; k < wins.length && !hit; k++) {" +
        "                if (!wins[k]) continue;" +
        "                try {" +
        "                  var list = wins[k].performance.getEntriesByType('resource').map(function(e) { return e.name; })" +
        "                    .filter(function(u) { return /\\.(m3u8|txt)(\\?|#|$)/i.test(u); });" +
        "                  if (list.length) hit = list[0];" +
        "                } catch (e) {}" +
        "              }" +
        "              if (hit || Date.now() - started > 9000) finish(hit);" +
        "            }, 400);" +
        "          }, 500);" +
        "        })" +
        "        .catch(function() { finish(''); });" +
        "    });" +
        "  }" +
        "  async function run() {" +
        "    try {" +
        "      var m = document.documentElement.innerHTML.match(/var\\s+token='([A-Za-z0-9_-]{16,})'/);" +
        "      var token = m ? m[1] : (location.pathname.split('/').pop() || '');" +
        "      var r = await fetch('https://embdmstr.scrapemaster.net/api/sources/' + encodeURIComponent(token));" +
        "      if (!r.ok) { done({ error: 'sources_' + r.status }); return; }" +
        "      var text = await r.text();" +
        "      var lines = text.split('\\n');" +
        "      var out = [];" +
        "      /* Every source is tried; one that produces no media in its window is skipped. */" +
        "      for (var i = 0; i < lines.length; i++) {" +
        "        var line = lines[i].trim();" +
        "        if (!line) continue;" +
        "        var src = null;" +
        "        try { src = JSON.parse(line); } catch (e) { continue; }" +
        "        if (!src || !src.source_url) continue;" +
        "        var url = await mediaFor(src.source_url);" +
        "        if (!url) continue;" +
        "        out.push({" +
        "          label: src.source_name || 'Server'," +
        "          quality: src.source_quality || ''," +
        "          url: url.replace(/\\.txt(\\?|#|$)/i, '.m3u8$1')," +
        "          type: 'hls', subs: []" +
        "        });" +
        "      }" +
        "      done({ servers: out });" +
        "    } catch (e) { done({ error: String((e && e.message) || e) }); }" +
        "  }" +
        "  function tick() {" +
        "    if (watching()) { run(); return; }" +
        "    tries++; press();" +
        "    if (tries > 70) { done({ error: 'timeout' }); return; }" +
        "    setTimeout(tick, 1200);" +
        "  }" +
        "  tick();" +
        "})();"

    /**
     * The page exposes a generator-based challenge client per stage; both are loaded
     * here, the `x-cs-*` headers are added to the client's own requests, and each
     * reply is decoded with the page's `dr()`. Providers run concurrently, but the
     * two generators share `window.fetch`, so only that part is serialised.
     *
     * Note: `cinesrc.st` retired the `ACTION` provider-list server action (HTTP 404 as of
     * Dec 2026; the only remaining `createServerReference` in its embed chunks is
     * `getStreamUrl`), so `providers()` intentionally falls back to `FALLBACK`.
     */
    private const val LARI = "(function() {" +
        "  var root = document.documentElement;" +
        "  if (root.getAttribute('data-miro-session') === 'lari') return;" +
        "  root.setAttribute('data-miro-session', 'lari');" +
        "  var sent = false;" +
        "  function done(payload) { if (sent) return; sent = true; $BRIDGE.onPayload(JSON.stringify(payload)); }" +
        "  var ACTION = '002b8fd2ba06314f3861ef8f42c2c717e9d7456a38';" +
        "  var FALLBACK = ['nebula','light','flux','erebus','ember','comet','frost','wave','orbit','storm'," +
        "'aurora','river','surge','mist','tempest','thunder','paris','brisa'];" +
        "  function abs(url) { try { return new URL(url, location.href).toString(); } catch (e) { return url; } }" +
        "  function loadClient() {" +
        "    return new Promise(function(res, rej) {" +
        "      var ev = function(e) {" +
        "        var name = e.detail;" +
        "        window.removeEventListener('_cs', ev);" +
        "        if (name && window[name]) { var v = window[name]; try { delete window[name]; } catch (x) {} res(v); }" +
        "        else rej(new Error('client_missing'));" +
        "      };" +
        "      window.addEventListener('_cs', ev);" +
        "      setTimeout(function() { rej(new Error('client_timeout')); }, 8000);" +
        "      var s = document.createElement('script');" +
        "      s.src = '/ac-20261014-a.js?t=' + Date.now();" +
        "      s.onerror = function() { rej(new Error('client_error')); };" +
        "      document.head.appendChild(s);" +
        "    });" +
        "  }" +
        "  function providers() {" +
        "    return fetch(location.pathname, {" +
        "      method: 'POST'," +
        "      headers: { 'Next-Action': ACTION, 'Content-Type': 'text/plain;charset=UTF-8' }," +
        "      body: '[]'" +
        "    }).then(function(r) { return r.text(); }).then(function(text) {" +
        "      var line = null;" +
        "      var parts = text.split('\\n');" +
        "      for (var i = 0; i < parts.length; i++) if (parts[i].slice(0, 3) === '1:[') line = parts[i];" +
        "      if (!line) return FALLBACK.map(function(id) { return { id: id, name: id }; });" +
        "      var list = [];" +
        "      try { list = JSON.parse(line.slice(2)); } catch (e) {}" +
        "      if (!list.length) return FALLBACK.map(function(id) { return { id: id, name: id }; });" +
        "      return list;" +
        "    }).catch(function() { return FALLBACK.map(function(id) { return { id: id, name: id }; }); });" +
        "  }" +
        "  async function run() {" +
        "    try {" +
        "      var m = location.pathname.match(/^\\/embed\\/(movie|tv)\\/([^/]+)\\/?$/);" +
        "      if (!m) { done({ error: 'path' }); return; }" +
        "      var sp = new URLSearchParams(location.search);" +
        "      var season = sp.get('s') || sp.get('season');" +
        "      var episode = sp.get('e') || sp.get('episode');" +
        "      var raw = JSON.stringify([m[1], decodeURIComponent(m[2]), season, episode]);" +
        "      var enc = '';" +
        "      new TextEncoder().encode(raw).forEach(function(b) { enc += String.fromCharCode(b); });" +
        "      var q = btoa(enc).replace(/\\+/g, '-').replace(/\\//g, '_').replace(/=+$/, '');" +
        "      var stage1 = await loadClient();" +
        "      var stage2 = window.__ss2_challenge;" +
        "      if (!stage1 || !stage2) { done({ error: 'client_missing' }); return; }" +
        "      var list = await providers();" +
        "      var original = window.fetch;" +
        "      var lock = Promise.resolve();" +
        "      function serial(fn) {" +
        "        var release;" +
        "        var previous = lock;" +
        "        lock = new Promise(function(r) { release = r; });" +
        "        return previous.then(fn).finally(release);" +
        "      }" +
        "      var out = [];" +
        "      await Promise.all(list.map(async function(entry) {" +
        "        var id = entry.id;" +
        "        try {" +
        "          var b = await fetch('/api/c/bootstrap', {" +
        "            method: 'POST', headers: { 'x-cs-q': q }, credentials: 'include', cache: 'no-store'" +
        "          });" +
        "          var boot = await b.json();" +
        "          var r = boot.r, p = boot.p;" +
        "          var patched = function(u, o) {" +
        "            var url = typeof u === 'string' ? u : u.url;" +
        "            var parsed = new URL(url, location.href);" +
        "            var hdrs = new Headers(o && o.headers);" +
        "            hdrs.set('x-cs-r', r);" +
        "            hdrs.set('x-cs-q', q);" +
        "            if (parsed.pathname === '/api/c/issue') hdrs.set('x-cs-p', p);" +
        "            return original(u, Object.assign({}, o, { headers: hdrs }));" +
        "          };" +
        "          var challenge = await serial(async function() {" +
        "            window.fetch = patched;" +
        "            try {" +
        "              var pair = await Promise.all([stage1.gc(), stage2.gc()]);" +
        "              return pair[0] + '::c2::' + pair[1] + '::c3::' + r;" +
        "            } finally { window.fetch = original; }" +
        "          });" +
        "          var res = await original('/api/q0sbvslkjwk6', {" +
        "            method: 'POST'," +
        "            headers: { 'Content-Type': 'application/json' }," +
        "            body: JSON.stringify({ id: m[2], type: m[1], season: season, episode: episode, challenge: challenge, provider: id })," +
        "            cache: 'no-store', credentials: 'same-origin'" +
        "          });" +
        "          var decoded = await stage1.dr(await res.text());" +
        "          var urls = (decoded && decoded.url) || [];" +
        "          if (!urls.length) return;" +
        "          out.push({" +
        "            label: entry.name || id," +
        "            url: abs(urls[0].url || urls[0])," +
        "            type: 'hls'," +
        "            subs: ((decoded && decoded.captions) || []).map(function(c) {" +
        "              return { label: c.display || c.language || 'Subtitle', url: abs(c.url) };" +
        "            })" +
        "          });" +
        "        } catch (e) {}" +
        "      }));" +
        "      done({ servers: out });" +
        "    } catch (e) { done({ error: String((e && e.message) || e) }); }" +
        "  }" +
        "  run();" +
        "})();"

    /**
     * The source panel lists every provider as a card; each card is opened in turn and
     * the player requests its media, which is taken from the resource log. Same-origin
     * `/p/` proxies are preferred because they carry the signature the CDNs need, and
     * the `<track>` entries mounted alongside become the captions.
     */
    private const val CINEMAOS = "(function() {" +
        "  var root = document.documentElement;" +
        "  if (root.getAttribute('data-miro-session') === 'cinemaos') return;" +
        "  root.setAttribute('data-miro-session', 'cinemaos');" +
        "  var sent = false, deadline = Date.now() + 150000;" +
        "  function done(payload) { if (sent) return; sent = true; $BRIDGE.onPayload(JSON.stringify(payload)); }" +
        "  function sleep(ms) { return new Promise(function(r) { setTimeout(r, ms); }); }" +
        "  function entries() { return performance.getEntriesByType('resource').map(function(e) { return e.name; }); }" +
        "  function isMedia(url) { return url.indexOf(location.origin + '/p/') === 0 || /\\.(m3u8|mp4)(\\?|#|$)/i.test(url); }" +
        "  function sourceButton() {" +
        "    var all = document.querySelectorAll('button');" +
        "    for (var i = 0; i < all.length; i++) {" +
        "      if (all[i].getAttribute('aria-label') === 'Sources') return all[i];" +
        "    }" +
        "    return null;" +
        "  }" +
        "  /* A card reads `<initial>\\n<name>\\n<HLS|MP4> · <languages>\\n<quality>\\n<state>`; the" +
        "   * kind filter tabs only carry `<kind>\\n<count>` and are excluded by the fourth line." +
        "   */" +
        "  function cards() {" +
        "    var all = document.querySelectorAll('button');" +
        "    var out = [];" +
        "    for (var i = 0; i < all.length; i++) {" +
        "      var text = (all[i].innerText || '').split('\\n').map(function(l) { return l.trim(); })" +
        "        .filter(function(l) { return l.length > 0; });" +
        "      if (text.length < 4 || !/^(HLS|MP4)\\b/i.test(text[2])) continue;" +
        "      var label = (text[1] || 'Server').replace(/[-\\s]+$/, '') || 'Server';" +
        "      out.push({ el: all[i], label: label, type: /^mp4/i.test(text[2]) ? 'mp4' : 'hls' });" +
        "    }" +
        "    return out;" +
        "  }" +
        "  function tracks() {" +
        "    var video = document.querySelector('video');" +
        "    var out = [];" +
        "    if (!video) return out;" +
        "    var list = video.querySelectorAll('track');" +
        "    for (var i = 0; i < list.length; i++) {" +
        "      var src = list[i].src || '';" +
        "      if (!src || src.indexOf(location.origin + '/player/') === 0) continue;" +
        "      out.push({ label: list[i].label || list[i].srclang || 'Subtitle', url: src });" +
        "    }" +
        "    return out;" +
        "  }" +
        "  /* Selecting a source closes the panel, so it is reopened for every card. */" +
        "  /* One click, then a long poll: clicking again too early toggles the panel shut. */" +
        "  async function openPanel() {" +
        "    for (var i = 0; i < 6; i++) {" +
        "      var list = cards();" +
        "      if (list.length) return list;" +
        "      var button = sourceButton();" +
        "      if (button) { try { button.click(); } catch (e) {} }" +
        "      for (var w = 0; w < 7; w++) {" +
        "        await sleep(400);" +
        "        list = cards();" +
        "        if (list.length) return list;" +
        "      }" +
        "    }" +
        "    return [];" +
        "  }" +
        "  async function run() {" +
        "    try {" +
        "      if (!(await openPanel()).length) { done({ error: 'no_sources' }); return; }" +
        "      var out = [], taken = {}, tries = {};" +
        "      while (Date.now() < deadline && Object.keys(taken).length < 40) {" +
        "        /* Failed cards are retried once; a dead source only costs two windows. */" +
        "        var list = await openPanel(), card = null;" +
        "        for (var k = 0; k < list.length; k++) {" +
        "          var name = list[k].label;" +
        "          if (taken[name] || (tries[name] || 0) > 1) continue;" +
        "          card = list[k];" +
        "          break;" +
        "        }" +
        "        if (!card) break;" +
        "        tries[card.label] = (tries[card.label] || 0) + 1;" +
        "        taken[card.label] = 1;" +
        "        var knownMedia = {}, knownTracks = {};" +
        "        entries().forEach(function(u) { knownMedia[u] = 1; });" +
        "        tracks().forEach(function(t) { knownTracks[t.url] = 1; });" +
        "        try { card.el.click(); } catch (e) { continue; }" +
        "        var budget = tries[card.label] > 1 ? 3500 : 6000;" +
        "        var until = Math.min(Date.now() + budget, deadline), hit = '';" +
        "        while (Date.now() < until && !hit) {" +
        "          await sleep(400);" +
        "          var found = entries().filter(function(u) { return !knownMedia[u] && isMedia(u); });" +
        "          if (found.length) {" +
        "            var proxied = found.filter(function(u) { return u.indexOf(location.origin + '/p/') === 0; });" +
        "            hit = proxied.length ? proxied[0] : found[0];" +
        "          }" +
        "        }" +
        "        if (!hit) { delete taken[card.label]; continue; }" +
        "        await sleep(1800);" +
        "        var fresh = tracks().filter(function(t) { return !knownTracks[t.url]; });" +
        "        out.push({ label: card.label, url: hit, type: card.type, subs: fresh });" +
        "      }" +
        "      done({ servers: out });" +
        "    } catch (e) { done({ error: String((e && e.message) || e) }); }" +
        "  }" +
        "  run();" +
        "})();"

    private fun scriptFor(site: Site): String = when (site) {
        Site.BANG -> BANG
        Site.PRIME -> PRIME
        Site.LARI -> LARI
        Site.CINEMAOS -> CINEMAOS
    }

    /** `@JavascriptInterface` endpoint the page scripts post their result to. */
    private class Bridge(private val deliver: (String) -> Unit) {
        @JavascriptInterface
        fun onPayload(payload: String) = deliver(payload)
    }

    /**
     * Runs [pageUrl] until the page reports its servers, or null when [Site.timeoutMs]
     * expires first. [referer] is sent on the initial navigation so the embed sees the
     * same origin it would get from `movir.lol`.
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun collect(site: Site, pageUrl: String, referer: String): Snapshot? = site.withSession {
        withContext(Dispatchers.Main) {
            val handler = Handler(Looper.getMainLooper())
            var view: WebView? = null
            try {
                suspendCancellableCoroutine { continuation ->
                    var settled = false
                    fun finish(payload: String?) {
                        if (settled || !continuation.isActive) return
                        settled = true
                        handler.removeCallbacksAndMessages(null)
                        val snapshot = payload?.let { parseSnapshot(site, it) }
                        if (continuation.isActive) continuation.resume(snapshot)
                    }

                    val webView = WebView(applicationContext)
                    view = webView
                    webView.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        allowFileAccess = true
                        javaScriptCanOpenWindowsAutomatically = true
                        mediaPlaybackRequiresUserGesture = false
                        userAgentString = DESKTOP_PROFILE
                        cacheMode = WebSettings.LOAD_DEFAULT
                    }
                    webView.setBackgroundColor(Color.BLACK)
                    webView.measure(
                        MeasureSpec.makeMeasureSpec(VIEW_WIDTH, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(VIEW_HEIGHT, MeasureSpec.EXACTLY),
                    )
                    webView.layout(0, 0, VIEW_WIDTH, VIEW_HEIGHT)
                    val cookieManager = CookieManager.getInstance()
                    cookieManager.setAcceptCookie(true)
                    cookieManager.setAcceptThirdPartyCookies(webView, true)
                    webView.addJavascriptInterface(Bridge { payload -> handler.post { finish(payload) } }, BRIDGE)
                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
                            v.evaluateJavascript(BROWSER_PATCH, null)
                            v.evaluateJavascript(SILENT_PATCH, null)
                            super.onPageStarted(v, url, favicon)
                        }

                        override fun onPageFinished(v: WebView, url: String) {
                            v.evaluateJavascript(BROWSER_PATCH, null)
                            v.evaluateJavascript(SILENT_PATCH, null)
                            v.evaluateJavascript(scriptFor(site), null)
                            super.onPageFinished(v, url)
                        }
                    }

                    handler.postDelayed({ finish(null) }, site.timeoutMs)
                    webView.loadUrl(
                        pageUrl,
                        mapOf("Referer" to referer, "User-Agent" to DESKTOP_PROFILE),
                    )
                }
            } finally {
                handler.removeCallbacksAndMessages(null)
                view?.apply {
                    stopLoading()
                    destroy()
                }
            }
        }
    }

    /** Reads the cookies of every host named in the payload before the view goes away. */
    private fun parseSnapshot(site: Site, payload: String): Snapshot? {
        if ("\"servers\"" !in payload) return null
        val hosts = linkedSetOf(site.origin.toHost())
        HOST_REGEX.findAll(payload).forEach { match ->
            match.groupValues[1].lowercase().let { host ->
                if (host.isNotEmpty()) hosts.add("https://$host/")
            }
        }
        val jar = ConcurrentHashMap<String, String>()
        val cookieManager = CookieManager.getInstance()
        hosts.forEach { origin ->
            val value = runCatching { cookieManager.getCookie(origin) }.getOrNull()
            if (!value.isNullOrBlank()) jar[origin.toHost()] = value
        }
        return Snapshot(payload, jar)
    }

    private fun String.toHost(): String = substringAfter("://").substringBefore('/')

    private val HOST_REGEX = Regex("""(?:https?:)?//([a-z0-9.-]+\.[a-z]{2,})/""", RegexOption.IGNORE_CASE)
}
