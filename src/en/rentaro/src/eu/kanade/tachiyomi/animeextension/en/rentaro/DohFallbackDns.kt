package eu.kanade.tachiyomi.animeextension.en.rentaro

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * [Dns] implementation that delegates to the system resolver first and only falls back to
 * DNS-over-HTTPS when the local resolver fails or sinkholes a public hostname.
 *
 * Some ISP and router resolvers return `NXDOMAIN`/`EAI_NODATA` or `0.0.0.0` for streaming
 * domains such as `vumeto.live`, silently hiding working servers even though the hosts are
 * directly reachable. Falling back to Cloudflare and Google DoH (with hardcoded bootstrap IPs
 * so resolution never recurses) restores reachability without adding latency on networks where
 * system DNS already works.
 */
internal class DohFallbackDns(
    private val systemDns: Dns = Dns.SYSTEM,
) : Dns {

    private data class CachedEntry(
        val expiresAtMs: Long,
        val addresses: List<InetAddress>,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val cache = ConcurrentHashMap<String, CachedEntry>()

    private val dohClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .dns { host ->
                when (host) {
                    CLOUDFLARE_DOH_HOST -> listOf(
                        InetAddress.getByAddress(host, byteArrayOf(1, 1, 1, 1)),
                        InetAddress.getByAddress(host, byteArrayOf(1, 0, 0, 1)),
                    )
                    GOOGLE_DOH_HOST -> listOf(
                        InetAddress.getByAddress(host, byteArrayOf(8, 8, 8, 8)),
                        InetAddress.getByAddress(host, byteArrayOf(8, 8, 4, 4)),
                    )
                    else -> systemDns.lookup(host)
                }
            }
            .build()
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val systemResult = try {
            val addresses = systemDns.lookup(hostname)
            if (addresses.isNotEmpty() && !isSinkholed(hostname, addresses)) {
                return addresses
            }
            addresses
        } catch (e: UnknownHostException) {
            resolveViaDoh(hostname)?.let { return it }
            throw e
        }

        // System DNS returned only sinkhole addresses (e.g. 0.0.0.0 or 127.0.0.1) for a public host.
        return resolveViaDoh(hostname) ?: systemResult
    }

    private fun isSinkholed(hostname: String, addresses: List<InetAddress>): Boolean {
        val lower = hostname.lowercase()
        if (lower == "localhost" || lower.endsWith(".local") || lower.endsWith(".localhost")) {
            return false
        }
        return addresses.all { it.isAnyLocalAddress || it.isLoopbackAddress }
    }

    private fun resolveViaDoh(hostname: String): List<InetAddress>? {
        val key = hostname.lowercase()
        val now = System.currentTimeMillis()
        cache[key]?.takeIf { it.expiresAtMs > now }?.let { return it.addresses }

        for (endpoint in DOH_ENDPOINTS) {
            val resolved = queryRecord(endpoint, hostname, "A", RECORD_TYPE_A)
                ?: queryRecord(endpoint, hostname, "AAAA", RECORD_TYPE_AAAA)
            if (resolved != null) {
                val (addresses, ttlSeconds) = resolved
                val clampedTtlMs = ttlSeconds.coerceIn(MIN_TTL_SECONDS, MAX_TTL_SECONDS) * 1000L
                cache[key] = CachedEntry(now + clampedTtlMs, addresses)
                return addresses
            }
        }
        return null
    }

    private fun queryRecord(
        endpoint: String,
        hostname: String,
        typeName: String,
        expectedType: Int,
    ): Pair<List<InetAddress>, Long>? = runCatching {
        val url = endpoint.toHttpUrl().newBuilder()
            .addQueryParameter("name", hostname)
            .addQueryParameter("type", typeName)
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .build()
        dohClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val root = json.parseToJsonElement(response.body.string()).jsonObject
            val answers = root["Answer"]?.jsonArray ?: return null
            var minTtl = DEFAULT_TTL_SECONDS
            val addresses = buildList {
                for (element in answers) {
                    val entry = element as? JsonObject ?: continue
                    if ((entry["type"] as? JsonPrimitive)?.intOrNull != expectedType) continue
                    val data = (entry["data"] as? JsonPrimitive)?.contentOrNull?.trim() ?: continue
                    val addr = runCatching { InetAddress.getByName(data) }.getOrNull() ?: continue
                    if (addr.isAnyLocalAddress || addr.isLoopbackAddress) continue
                    add(addr)
                    (entry["TTL"] as? JsonPrimitive)?.longOrNull?.let { ttl ->
                        if (ttl > 0 && ttl < minTtl) minTtl = ttl
                    }
                }
            }
            if (addresses.isEmpty()) null else addresses to minTtl
        }
    }.getOrNull()

    companion object {
        private const val CLOUDFLARE_DOH_HOST = "cloudflare-dns.com"
        private const val GOOGLE_DOH_HOST = "dns.google"
        private const val RECORD_TYPE_A = 1
        private const val RECORD_TYPE_AAAA = 28
        private const val MIN_TTL_SECONDS = 60L
        private const val DEFAULT_TTL_SECONDS = 300L
        private const val MAX_TTL_SECONDS = 300L

        private val DOH_ENDPOINTS = listOf(
            "https://$CLOUDFLARE_DOH_HOST/dns-query",
            "https://$GOOGLE_DOH_HOST/resolve",
        )
    }
}
