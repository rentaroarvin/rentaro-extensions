package eu.kanade.tachiyomi.animeextension.en.rentaro

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Native Protection Client v3 for VidFast (Wave).
 *
 * Replaces the retired enc-dec.app dependency with the player's own v3 handshake:
 *
 *  1. `GET /movie/{id}` (or `/tv/{id}/{s}/{e}`) yields the short-lived session token (`en`),
 *     polymorphic `artifact` id, 128-bit `material` key, and Next.js chunk paths.
 *  2. The selected artifact chunk is resolved via `page-*.js` + `webpack-*.js`, its XOR-masked
 *     config table is decoded with `material`, and the pinned ECDH key, API base, and `manifest.vfm`
 *     coordinates are extracted and cached per artifact.
 *  3. `POST {apiBase}/vm-key-v2` (signed with session ECDSA P-256 + ephemeral ECDH P-256, reply
 *     decrypted with HKDF-SHA256 + AES-256-GCM) yields section keys for the `VMC3` constant pools,
 *     revealing the current `servers` and `fetch` endpoint slugs (cached per manifest hash).
 *  4. `POST {apiBase}/{serversSlug}` and `POST {apiBase}/{fetchSlug}` use the same v3 envelope to
 *     obtain the server list and playable stream payload directly.
 */
internal class VidFastClient(
    private val client: OkHttpClient,
    private val baseHeaders: Headers,
    private val challengeClient: () -> OkHttpClient = { client },
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    private class CachedSlug(val value: String, val expiresAtMs: Long)

    private val scriptCache = ConcurrentHashMap<String, String>()
    private val artifactCache = ConcurrentHashMap<String, ArtifactConfig>()
    private val manifestCache = ConcurrentHashMap<String, ManifestInfo>()
    private val serversSlugCache = ConcurrentHashMap<String, CachedSlug>()
    private val fetchSlugCache = ConcurrentHashMap<String, CachedSlug>()

    internal class Session(
        val pageUrl: String,
        val token: String,
        val config: ArtifactConfig,
        private val signingPrivate: PrivateKey,
        val signingPublicB64: String,
    ) {
        fun sign(data: ByteArray): ByteArray {
            val der = Signature.getInstance("SHA256withECDSA").run {
                initSign(signingPrivate)
                update(data)
                sign()
            }
            return derToP1363(der)
        }
    }

    internal data class ArtifactConfig(
        val bindingId: String,
        val buildId: String,
        val apiBase: String,
        val vmKeyEndpoint: String,
        val manifestUrl: String,
        val manifestHash: String,
        val packageId: String,
        val serverPublicKey: ECPublicKey,
        val extraHeaders: Map<String, String> = emptyMap(),
    )

    private data class SectionDescriptor(
        val id: Long,
        val type: Int,
        val region: Int,
        val fileNum: Long,
    )

    private data class ManifestInfo(
        val packageDir: String,
        val sections: List<SectionDescriptor>,
    )

    /** Opens a VidFast embed page and prepares a signed v3 session for it. */
    suspend fun openSession(path: String): Session? {
        val pageUrl = "$ORIGIN/$path"
        val html = protectedResponse(GET(pageUrl, pageHeaders())).use { it.body.string() }
        val token = extractEscapedString(html, TOKEN_REGEX) ?: return null
        val artifact = extractEscapedString(html, ARTIFACT_REGEX) ?: return null
        val material = extractMaterial(html) ?: return null
        val webpackPath = WEBPACK_PATH_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val pagePath = PAGE_PATH_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val candidateChunks = extractCandidateChunks(html, pagePath)

        val cacheKey = "$webpackPath|$pagePath|$artifact"
        val config = artifactCache[cacheKey]
            ?: loadArtifactConfig(webpackPath, pagePath, candidateChunks, artifact, material)
                ?.also { artifactCache[cacheKey] = it }
            ?: return null

        val signingPair = generateEcKeyPair()
        val signingPublic = encodePoint((signingPair.public as ECPublicKey).w)
        return Session(
            pageUrl = pageUrl,
            token = token,
            config = config,
            signingPrivate = signingPair.private,
            signingPublicB64 = b64uEncode(signingPublic),
        )
    }

    /** Resolves the upstream server list for [session]. */
    suspend fun servers(session: Session): List<VidFastServerDto> {
        val manifestHash = session.config.manifestHash
        val cachedSlug = cachedSlug(serversSlugCache, manifestHash)
        if (cachedSlug != null) {
            val reply = try {
                callProtected(session, cachedSlug, "servers", mapOf("token" to JsonPrimitive(session.token)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProviderVerificationRequired) {
                throw e
            } catch (e: IOException) {
                if (e.isCloudflareChallengeError()) throw e
                null
            } catch (_: HttpException) {
                null
            }
            if (reply != null) return parseServers(reply)
            serversSlugCache.remove(manifestHash)
        }

        val slug = discoverRegionSlug(session, region = 1, token = session.token) ?: return emptyList()
        val reply = callProtected(session, slug, "servers", mapOf("token" to JsonPrimitive(session.token)))
            ?: return emptyList()
        serversSlugCache[manifestHash] = CachedSlug(slug, System.currentTimeMillis() + SLUG_CACHE_TTL_MS)
        return parseServers(reply)
    }

    /** Resolves one server's stream payload using its opaque [serverData] token. */
    suspend fun fetchStream(session: Session, serverData: String): VidFastStreamDto? {
        val manifestHash = session.config.manifestHash
        val cachedSlug = cachedSlug(fetchSlugCache, manifestHash)
        if (cachedSlug != null) {
            val reply = try {
                callProtected(session, cachedSlug, "fetch", mapOf("token" to JsonPrimitive(serverData)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProviderVerificationRequired) {
                throw e
            } catch (e: IOException) {
                if (e.isCloudflareChallengeError()) throw e
                return null
            } catch (_: HttpException) {
                // Non-404 status (403/405/5xx) may indicate a rotated endpoint; invalidate and rediscover.
                fetchSlugCache.remove(manifestHash)
                null
            }
            if (reply != null) return runCatching { json.decodeFromString<VidFastStreamDto>(reply) }.getOrNull()
            // A 404 on one server (e.g. Delta) is a missing source on that provider, not a rotated endpoint.
            if (fetchSlugCache.containsKey(manifestHash)) return null
        }

        val slug = discoverRegionSlug(session, region = 2, token = serverData) ?: return null
        val reply = callProtected(session, slug, "fetch", mapOf("token" to JsonPrimitive(serverData)))
            ?: return null
        fetchSlugCache[manifestHash] = CachedSlug(slug, System.currentTimeMillis() + SLUG_CACHE_TTL_MS)
        return runCatching { json.decodeFromString<VidFastStreamDto>(reply) }.getOrNull()
    }

    private fun cachedSlug(cache: ConcurrentHashMap<String, CachedSlug>, key: String): String? {
        val entry = cache[key] ?: return null
        if (System.currentTimeMillis() >= entry.expiresAtMs) {
            cache.remove(key, entry)
            return null
        }
        return entry.value
    }

    private fun parseServers(plaintext: String): List<VidFastServerDto> = runCatching {
        json.decodeFromString<List<VidFastServerDto>>(plaintext)
    }.getOrDefault(emptyList())

    // ======================== Chunk Config Extraction ========================

    private suspend fun loadArtifactConfig(
        webpackPath: String,
        pagePath: String,
        candidateChunks: List<String>,
        artifact: String,
        material: LongArray,
    ): ArtifactConfig? {
        val webpackJs = fetchScript(webpackPath)
        val searchPaths = buildList {
            add(pagePath)
            candidateChunks.forEach { if (it != pagePath) add(it) }
        }

        var loaderJs: String? = null
        var artIdx = -1
        for (path in searchPaths) {
            val js = try {
                fetchScript(path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProviderVerificationRequired) {
                throw e
            } catch (e: IOException) {
                if (e.isCloudflareChallengeError()) throw e
                null
            } catch (_: HttpException) {
                null
            } ?: continue
            val idx = js.indexOf(artifact)
            if (idx >= 0) {
                loaderJs = js
                artIdx = idx
                break
            }
        }
        val mapJs = loaderJs ?: return null
        val window = mapJs.substring(artIdx, minOf(mapJs.length, artIdx + 400))
        val promiseBlock = PROMISE_ALL_REGEX.find(window)?.groupValues?.get(1) ?: return null
        val chunkId = CHUNK_IMPORT_REGEX.findAll(promiseBlock).lastOrNull()?.groupValues?.get(1) ?: return null

        val hashMatch = Regex("""(?<![0-9A-Za-z_$])$chunkId:"([a-f0-9]+)"""").find(webpackJs)
        val chunkPath = hashMatch?.let { "/_next/static/chunks/$chunkId.${it.groupValues[1]}.js" }
            ?: candidateChunks.firstOrNull { it.startsWith("/_next/static/chunks/$chunkId.") }
            ?: return null
        val chunkJs = fetchScript(chunkPath)

        val mcIdx = chunkJs.indexOf(".mc)(")
        if (mcIdx < 0) return null

        val arrEnd = chunkJs.lastIndexOf("]]", mcIdx)
        if (arrEnd < 0) return null
        val arrStart = findTableStart(chunkJs, arrEnd) ?: return null
        val table = parseIntTable(chunkJs.substring(arrStart, arrEnd + 2)) ?: return null

        val decoderSlice = chunkJs.substring(arrEnd + 2, mcIdx)
        val fnName = DECODER_FN_REGEX.find(decoderSlice)?.groupValues?.get(1) ?: return null
        val decoded = decodeStringTable(table, decoderSlice, material) ?: return null

        val postMcRaw = chunkJs.substring(mcIdx, minOf(chunkJs.length, mcIdx + 12_000))
        val fnCallRegex = Regex("""\b${Regex.escape(fnName)}\(\)\[(\d+)]""")
        val postMc = fnCallRegex.replace(postMcRaw) { m ->
            val idx = m.groupValues[1].toIntOrNull()
            val value = idx?.let { decoded.getOrNull(it) } ?: ""
            JsonPrimitive(value).toString()
        }

        // First JWK in `[{...},{...}]` before `.MU)(` is the Server ECDH P-256 public key.
        val muCallIdx = postMc.indexOf(".MU)(")
        if (muCallIdx < 0) return null
        val jwkRegion = postMc.substring(0, muCallIdx)
        val firstJwkStart = jwkRegion.indexOf("[{")
        val firstJwkEnd = jwkRegion.indexOf('}', firstJwkStart.coerceAtLeast(0))
        if (firstJwkStart < 0 || firstJwkEnd < 0) return null
        val firstJwk = jwkRegion.substring(firstJwkStart + 1, firstJwkEnd + 1)
        val x = JWK_X_REGEX.find(firstJwk)?.groupValues?.get(1) ?: return null
        val y = JWK_Y_REGEX.find(firstJwk)?.groupValues?.get(1) ?: return null
        val serverPublicKey = importEcPublicKey(x, y)

        val muEnd = postMc.indexOf(",3e4", muCallIdx).takeIf { it > muCallIdx }
            ?: minOf(postMc.length, muCallIdx + 800)
        val muSlice = postMc.substring(muCallIdx, muEnd)
        val muStrings = QUOTED_STRING_REGEX.findAll(muSlice)
            .map { decodeJsonString(it.value) }
            .toList()
        val bindingId = muStrings.firstOrNull { BINDING_ID_REGEX.matches(it) } ?: return null
        val bindingIdx = muStrings.indexOf(bindingId)
        val buildId = muStrings.getOrNull(bindingIdx + 1)?.takeIf { it.length >= 16 } ?: return null
        val apiBase = muStrings.firstOrNull { it.startsWith("/") } ?: return null
        val extraHeaders = parseMuExtraHeaders(muSlice)
        val vmKeyEndpoint = VM_KEY_CALL_REGEX.find(postMc)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            ?: MU_ENDPOINT_ARRAY_REGEX.find(muSlice)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            ?: muStrings.indexOf("POST")
                .takeIf { it >= 0 }
                ?.let { muStrings.getOrNull(it + 1) }
                ?.takeIf { it.isNotBlank() && it !in extraHeaders }
            ?: "vm-key-v2"

        val rxCallIdx = postMc.indexOf(".RX)(")
        if (rxCallIdx < 0) return null
        val rxStrings = QUOTED_STRING_REGEX.findAll(postMc.substring(rxCallIdx, minOf(postMc.length, rxCallIdx + 600)))
            .map { decodeJsonString(it.value) }
            .toList()
        val manifestUrl = rxStrings.firstOrNull { "manifest.vfm" in it } ?: return null
        val manifestHash = rxStrings.firstOrNull { SHA256_HEX_REGEX.matches(it) } ?: return null
        val hashIdx = rxStrings.indexOf(manifestHash)
        val packageId = rxStrings.getOrNull(hashIdx + 1)?.takeIf { it.isNotBlank() } ?: return null

        return ArtifactConfig(
            bindingId = bindingId,
            buildId = buildId,
            apiBase = apiBase,
            vmKeyEndpoint = vmKeyEndpoint,
            manifestUrl = manifestUrl,
            manifestHash = manifestHash,
            packageId = packageId,
            serverPublicKey = serverPublicKey,
            extraHeaders = extraHeaders,
        )
    }

    /** Extracts static extra headers (e.g. `X-Csrf-Token`) passed as the 7th element of `.MU)([...])`. */
    private fun parseMuExtraHeaders(muSlice: String): Map<String, String> {
        val postPos = muSlice.indexOf("\"POST\"")
        if (postPos < 0) return emptyMap()
        val objStart = muSlice.indexOf('{', postPos)
        if (objStart < 0) return emptyMap()
        val objEnd = muSlice.indexOf('}', objStart)
        if (objEnd < 0) return emptyMap()
        val body = muSlice.substring(objStart + 1, objEnd)
        val out = linkedMapOf<String, String>()
        HEADER_PAIR_REGEX.findAll(body).forEach { m ->
            val key = decodeJsonString("\"${m.groupValues[1]}\"")
            val value = decodeJsonString("\"${m.groupValues[2]}\"")
            if (key.isNotBlank() && value.isNotBlank()) out[key] = value
        }
        return out
    }

    private fun extractCandidateChunks(html: String, pagePath: String): List<String> {
        val seen = linkedSetOf<String>()
        seen += pagePath
        HTML_CHUNK_REGEX.findAll(html)
            .map { it.groupValues[1] }
            .filterNot { path ->
                "webpack-" in path ||
                    "polyfills-" in path ||
                    "main-app-" in path ||
                    "framework-" in path ||
                    "/app/layout-" in path
            }
            .forEach { seen += it }
        return seen.toList()
    }

    private suspend fun fetchScript(path: String): String = scriptCache[path] ?: protectedResponse(
        GET("$ORIGIN$path", pageHeaders()),
    ).use { it.body.string() }.also { scriptCache[path] = it }

    /** Finds the matching `[[` opening the 2D integer array ending at [arrEnd]. */
    private fun findTableStart(source: String, arrEnd: Int): Int? {
        var depth = 0
        var i = arrEnd + 1
        while (i >= 0) {
            when (source[i]) {
                ']' -> depth++
                '[' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i--
        }
        return null
    }

    /** Parses a JS 2D number array (including scientific literals like `5e4`) without eval. */
    private fun parseIntTable(raw: String): List<IntArray>? {
        val rows = mutableListOf<IntArray>()
        var i = 0
        val n = raw.length
        if (n < 2 || raw[0] != '[') return null
        i++
        while (i < n) {
            when (raw[i]) {
                ' ', '\t', '\r', '\n', ',' -> i++
                ']' -> return rows
                '[' -> {
                    i++
                    val row = mutableListOf<Int>()
                    while (i < n && raw[i] != ']') {
                        while (i < n && (raw[i] == ',' || raw[i].isWhitespace())) i++
                        if (i < n && raw[i] == ']') break
                        val start = i
                        while (i < n && raw[i] != ',' && raw[i] != ']' && !raw[i].isWhitespace()) i++
                        val token = raw.substring(start, i)
                        val value = token.toIntOrNull() ?: token.toDoubleOrNull()?.toInt() ?: return null
                        row += value
                    }
                    if (i >= n || raw[i] != ']') return null
                    i++
                    rows += row.toIntArray()
                }
                else -> return null
            }
        }
        return null
    }

    /**
     * Decodes a chunk's XOR-masked string table by parsing the chunk's own mask expression
     * (e.g. `(3*e[g+E&3]^11*g^19*E)` or `B[g+E&3]+(17*g+29*E)`).
     */
    private fun decodeStringTable(
        table: List<IntArray>,
        decoderSlice: String,
        material: LongArray,
    ): List<String>? {
        val mapMatch = MAP_PARAMS_REGEX.find(decoderSlice) ?: return null
        val rowVar = mapMatch.groupValues[1]
        val colMatch = FOR_COL_REGEX.find(decoderSlice, mapMatch.range.last) ?: return null
        val colVar = colMatch.groupValues[1]
        val maskMatch = MASK_EXPR_REGEX.find(decoderSlice, colMatch.range.last) ?: return null
        val exprStr = maskMatch.groupValues[1]
        val matVar = Regex("""([A-Za-z_$][A-Za-z0-9_$]*)\[""").find(exprStr)?.groupValues?.get(1) ?: return null

        val parser = MaskExprParser(exprStr, matVar, rowVar, colVar)
        val compiled = runCatching { parser.parse() }.getOrNull() ?: return null

        return table.mapIndexed { r, row ->
            val chars = CharArray(row.size) { c ->
                val mask = compiled(material, r.toLong(), c.toLong()).toInt() and 0xFFFF
                (row[c] xor mask).toChar()
            }
            String(chars)
        }
    }

    // ======================== Manifest & VMC3 Discovery ========================

    private suspend fun loadManifest(manifestUrl: String): ManifestInfo? {
        manifestCache[manifestUrl]?.let { return it }
        val bytes = protectedResponse(GET("$ORIGIN$manifestUrl", pageHeaders()))
            .use { it.body.bytes() }
        if (bytes.size < 128) return null
        if (String(bytes, 0, 4, Charsets.US_ASCII) != "VFM3") return null

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val sectionCount = buf.getShort(14).toInt() and 0xFFFF
        val sectionsOffset = buf.getInt(112)
        if (sectionsOffset < 128 || sectionsOffset + sectionCount * 80 > bytes.size) return null

        val sections = ArrayList<SectionDescriptor>(sectionCount)
        for (i in 0 until sectionCount) {
            val off = sectionsOffset + i * 80
            val id = buf.getInt(off).toLong() and 0xFFFFFFFFL
            val type = bytes[off + 4].toInt() and 0xFF
            val region = bytes[off + 5].toInt() and 0xFF
            val fileNum = buf.getInt(off + 68).toLong() and 0xFFFFFFFFL
            sections += SectionDescriptor(id = id, type = type, region = region, fileNum = fileNum)
        }
        val pkgDir = manifestUrl.substringBeforeLast('/')
        return ManifestInfo(pkgDir, sections).also { manifestCache[manifestUrl] = it }
    }

    private suspend fun discoverRegionSlug(session: Session, region: Int, token: String): String? {
        val manifest = loadManifest(session.config.manifestUrl) ?: return null
        val vmcSection = manifest.sections.firstOrNull { it.region == region && it.type == SECTION_TYPE_VMC3 }
            ?: return null

        val keyReply = callProtected(
            session = session,
            endpoint = session.config.vmKeyEndpoint,
            opKind = "vm-key",
            payload = mapOf(
                "token" to JsonPrimitive(token),
                "entrypoint" to JsonPrimitive(region),
                "manifest" to JsonPrimitive(session.config.manifestHash),
                "packageId" to JsonPrimitive(session.config.packageId),
            ),
        ) ?: return null

        val keysObj = json.parseToJsonElement(keyReply).jsonObject
        val keysArr = keysObj["keys"] as? JsonArray ?: return null
        val keyB64 = keysArr.firstNotNullOfOrNull { el ->
            val obj = el as? JsonObject ?: return@firstNotNullOfOrNull null
            val id = obj["id"]?.jsonPrimitive?.longOrNull?.and(0xFFFFFFFFL) ?: return@firstNotNullOfOrNull null
            if (id == vmcSection.id) obj["key"]?.jsonPrimitive?.content else null
        } ?: return null

        val fileHex = vmcSection.fileNum.toString(16).padStart(4, '0')
        val vfsBytes = protectedResponse(
            GET("$ORIGIN${manifest.packageDir}/section-$fileHex.vfs", pageHeaders()),
        ).use { it.body.bytes() }
        if (vfsBytes.size <= 96 + 16) return null
        if (String(vfsBytes, 0, 4, Charsets.US_ASCII) != "VFS3") return null

        val header = vfsBytes.copyOfRange(0, 96)
        val nonce = vfsBytes.copyOfRange(24, 36)
        val ciphertext = vfsBytes.copyOfRange(96, vfsBytes.size)
        val aad = SECTION_AAD_PREFIX + header
        val keyBytes = b64uDecode(keyB64)
        val plaintext = try {
            aesGcmDecrypt(keyBytes, nonce, aad, ciphertext)
        } finally {
            keyBytes.fill(0)
        } ?: return null

        val strings = parseVmc3Strings(plaintext) ?: return null
        return selectEndpointSlug(strings)
    }

    private fun parseVmc3Strings(bytes: ByteArray): List<String>? {
        if (bytes.size < 12 || String(bytes, 0, 4, Charsets.US_ASCII) != "VMC3") return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val count = buf.getInt(8)
        if (count < 0 || count > 4096) return null

        var off = 12
        fun readVarUint(): Int {
            var value = 0
            var shift = 0
            repeat(5) {
                val b = bytes[off++].toInt() and 0xFF
                value = value or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) return value
                shift += 7
            }
            throw IllegalStateException("Oversized varint in VMC3")
        }

        val strings = mutableListOf<String>()
        return runCatching {
            repeat(count) {
                when (bytes[off++].toInt() and 0xFF) {
                    0, 1, 2, 3 -> Unit
                    4 -> off += 8
                    5 -> off += readVarUint()
                    6 -> {
                        val len = readVarUint()
                        strings += String(bytes, off, len, Charsets.UTF_8)
                        off += len
                    }
                    7 -> {
                        val chars = readVarUint()
                        strings += String(bytes, off, chars * 2, Charsets.UTF_16LE)
                        off += chars * 2
                    }
                    else -> return null
                }
            }
            strings
        }.getOrNull()
    }

    private fun selectEndpointSlug(strings: List<String>): String? {
        val candidates = strings.filter { s ->
            SLUG_REGEX.matches(s) &&
                s !in KNOWN_VM_CONSTANTS &&
                !s.startsWith("sec-", ignoreCase = true) &&
                !s.startsWith("accept-", ignoreCase = true) &&
                !s.startsWith("accelerated_", ignoreCase = true) &&
                !s.startsWith("playback", ignoreCase = true) &&
                '.' !in s
        }
        // Random opaque slugs (e.g. "2sYX823A4fc", "8ZFavsHEv8c") contain digits or underscores/hyphens.
        return candidates.firstOrNull { s -> s.any(Char::isDigit) && s.any(Char::isLetter) }
            ?: candidates.firstOrNull()
    }

    // ======================== Protection Client v3 Crypto ========================

    private suspend fun callProtected(
        session: Session,
        endpoint: String,
        opKind: String,
        payload: Map<String, JsonElement>,
    ): String? {
        val ecdhPair = generateEcKeyPair()
        val clientPublic = b64uEncode(encodePoint((ecdhPair.public as ECPublicKey).w))
        val nonce = randomB64u(16)
        val requestId = randomB64u(16)

        val unsignedMap = LinkedHashMap<String, JsonElement>(payload.size + 4).apply {
            putAll(payload)
            put("clientPublic", JsonPrimitive(clientPublic))
            put("nonce", JsonPrimitive(nonce))
            put("requestId", JsonPrimitive(requestId))
            put("signingPublic", JsonPrimitive(session.signingPublicB64))
        }
        val canonicalUnsigned = canonicalJson(JsonObject(unsignedMap))
        val signature = session.sign(canonicalUnsigned.toByteArray(Charsets.UTF_8))

        val signedMap = LinkedHashMap<String, JsonElement>(unsignedMap.size + 1).apply {
            putAll(unsignedMap)
            put("proof", JsonPrimitive(b64uEncode(signature)))
        }
        val requestBodyString = canonicalJson(JsonObject(signedMap))
        val requestUrl = "$ORIGIN${session.config.apiBase}/$endpoint"
        val postHeaders = apiHeaders(session.pageUrl, session.config.extraHeaders)

        val responseText = postWithEarlyRetry(requestUrl, postHeaders, requestBodyString) ?: return null
        val envelope = runCatching { json.parseToJsonElement(responseText).jsonObject }.getOrNull() ?: return null
        val headerObj = envelope["header"] as? JsonObject ?: return null
        val cipherB64 = envelope["cipher"]?.jsonPrimitive?.content ?: return null

        if (headerObj["v"]?.jsonPrimitive?.intOrNull != 3) return null
        val expectedLength = headerObj["length"]?.jsonPrimitive?.intOrNull ?: return null
        if (expectedLength < 0 || expectedLength > MAX_RESPONSE_BYTES) return null

        val reqHash = b64uEncode(sha256(requestBodyString.toByteArray(Charsets.UTF_8)))
        if (headerObj["request"]?.jsonPrimitive?.content != reqHash) return null

        val salt = b64uDecode(headerObj["salt"]?.jsonPrimitive?.content ?: return null)
        val iv = b64uDecode(headerObj["nonce"]?.jsonPrimitive?.content ?: return null)
        if (salt.size != 16 || iv.size != 12) return null

        val sharedSecret = deriveEcdhSharedSecret(ecdhPair.private, session.config.serverPublicKey)
        val prk = hmacSha256(salt, sharedSecret)
        val info = "vidfast/response/v3/${session.config.buildId}/${session.config.bindingId}/$opKind/$reqHash"
            .toByteArray(Charsets.UTF_8)
        val aesKey = hmacSha256(prk, info + byteArrayOf(1))
        val aad = canonicalJson(headerObj).toByteArray(Charsets.UTF_8)

        val plaintext = try {
            aesGcmDecrypt(aesKey, iv, aad, b64uDecode(cipherB64))
        } finally {
            sharedSecret.fill(0)
            prk.fill(0)
            aesKey.fill(0)
        } ?: return null

        if (plaintext.size != expectedLength) return null
        return String(plaintext, Charsets.UTF_8)
    }

    private fun Throwable.isCloudflareChallengeError(): Boolean {
        var current: Throwable? = this
        val seen = mutableSetOf<Throwable>()
        while (current != null && seen.add(current)) {
            if (current::class.java.simpleName == "CloudflareChallengeException") return true
            current = current.cause
        }
        return false
    }

    private fun checkCloudflareChallenge(response: Response) {
        if (response.code != 403 && response.code != 503) return
        val body = response.peekBody(4096).string()
        if (response.header("cf-mitigated") == "challenge" ||
            body.contains("challenges.cloudflare.com", true) ||
            body.contains("Just a moment", true) ||
            body.contains("Attention Required! | Cloudflare", true)
        ) {
            val host = response.request.url.host
            response.close()
            throw ProviderVerificationRequired(
                "Wave ($host) requires browser verification. " +
                    "Its protected API is not currently accessible; choose another Rentaro server.",
            )
        }
    }

    private suspend fun protectedResponse(request: Request): Response {
        val response = challengeClient().newCall(request).await()
        checkCloudflareChallenge(response)
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw HttpException(code)
        }
        return response
    }

    private suspend fun postWithEarlyRetry(url: String, headers: Headers, body: String): String? {
        for (attempt in 0 until 3) {
            val response = challengeClient().newCall(POST(url, headers, body.toRequestBody(JSON_MEDIA_TYPE))).await()
            val code = response.code
            if (code == 425 && attempt < 2) {
                response.close()
                delay(100L * (attempt + 1))
                continue
            }
            checkCloudflareChallenge(response)
            return response.use {
                if (!it.isSuccessful) {
                    if (code == 404) return@use null
                    throw HttpException(code)
                }
                it.body.string()
            }
        }
        return null
    }

    private fun pageHeaders(): Headers = baseHeaders.newBuilder()
        .removeAll("X-Requested-With")
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .set("Referer", "$ORIGIN/")
        .build()

    private fun apiHeaders(referer: String, extraHeaders: Map<String, String> = emptyMap()): Headers = baseHeaders.newBuilder()
        .removeAll("X-Requested-With")
        .set("Accept", "application/json, */*; q=0.1")
        .set("Origin", ORIGIN)
        .set("Referer", referer)
        .apply { extraHeaders.forEach { (k, v) -> set(k, v) } }
        .build()

    // ======================== Crypto & Encoding Helpers ========================

    private fun generateEcKeyPair() = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec(CURVE), random)
    }.generateKeyPair()

    private fun importEcPublicKey(xB64: String, yB64: String): ECPublicKey {
        val params = AlgorithmParameters.getInstance("EC").run {
            init(ECGenParameterSpec(CURVE))
            getParameterSpec(ECParameterSpec::class.java)
        }
        val point = ECPoint(
            BigInteger(1, b64uDecode(xB64)),
            BigInteger(1, b64uDecode(yB64)),
        )
        return KeyFactory.getInstance("EC")
            .generatePublic(ECPublicKeySpec(point, params)) as ECPublicKey
    }

    private fun deriveEcdhSharedSecret(privateKey: PrivateKey, serverPublicKey: ECPublicKey): ByteArray {
        val raw = KeyAgreement.getInstance("ECDH").run {
            init(privateKey)
            doPhase(serverPublicKey, true)
            generateSecret()
        }
        return normalize32Bytes(raw)
    }

    private fun aesGcmDecrypt(
        key: ByteArray,
        iv: ByteArray,
        aad: ByteArray,
        ciphertext: ByteArray,
    ): ByteArray? = runCatching {
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            updateAAD(aad)
            doFinal(ciphertext)
        }
    }.getOrNull()

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(data)
    }

    private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    private fun randomB64u(size: Int): String = b64uEncode(ByteArray(size).also(random::nextBytes))

    private fun encodePoint(point: ECPoint): ByteArray {
        val out = ByteArray(65)
        out[0] = 4
        writeCoordinate(point.affineX, out, 1)
        writeCoordinate(point.affineY, out, 33)
        return out
    }

    private fun writeCoordinate(value: BigInteger, out: ByteArray, offset: Int) {
        val bytes = value.toByteArray()
        val from = maxOf(0, bytes.size - 32)
        val length = bytes.size - from
        bytes.copyInto(out, offset + 32 - length, from, bytes.size)
    }

    private fun normalize32Bytes(bytes: ByteArray): ByteArray {
        if (bytes.size == 32) return bytes
        val out = ByteArray(32)
        val from = maxOf(0, bytes.size - 32)
        val length = bytes.size - from
        bytes.copyInto(out, 32 - length, from, bytes.size)
        return out
    }

    private fun decodeJsonString(quoted: String): String = runCatching {
        json.decodeFromString<String>(quoted)
    }.getOrElse { quoted.removeSurrounding("\"") }

    private fun extractEscapedString(html: String, regex: Regex): String? = regex.find(html)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }

    private fun extractMaterial(html: String): LongArray? {
        val raw = MATERIAL_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val nums = raw.split(',').mapNotNull { it.trim().toLongOrNull()?.and(0xFFFFFFFFL) }
        return if (nums.size == 4) nums.toLongArray() else null
    }

    /** Tiny recursive-descent parser for VidFast's per-chunk string-table mask expressions. */
    private class MaskExprParser(
        private val src: String,
        private val matVar: String,
        private val rowVar: String,
        private val colVar: String,
    ) {
        private var pos = 0

        fun parse(): (LongArray, Long, Long) -> Long {
            val expr = parseBitOr()
            skipWs()
            if (pos != src.length) throw IllegalArgumentException("Unexpected trailing token at $pos in $src")
            return expr
        }

        private fun parseBitOr(): (LongArray, Long, Long) -> Long {
            var left = parseBitXor()
            while (matchChar('|')) {
                val rhs = parseBitXor()
                val lhs = left
                left = { m, r, c -> (lhs(m, r, c) or rhs(m, r, c)) and 0xFFFFFFFFL }
            }
            return left
        }

        private fun parseBitXor(): (LongArray, Long, Long) -> Long {
            var left = parseBitAnd()
            while (matchChar('^')) {
                val rhs = parseBitAnd()
                val lhs = left
                left = { m, r, c -> (lhs(m, r, c) xor rhs(m, r, c)) and 0xFFFFFFFFL }
            }
            return left
        }

        private fun parseBitAnd(): (LongArray, Long, Long) -> Long {
            var left = parseShift()
            while (matchChar('&')) {
                val rhs = parseShift()
                val lhs = left
                left = { m, r, c -> (lhs(m, r, c) and rhs(m, r, c)) and 0xFFFFFFFFL }
            }
            return left
        }

        private fun parseShift(): (LongArray, Long, Long) -> Long {
            var left = parseAddSub()
            while (true) {
                skipWs()
                when {
                    src.startsWith(">>>", pos) -> {
                        pos += 3
                        val rhs = parseAddSub()
                        val lhs = left
                        left = { m, r, c -> (lhs(m, r, c) and 0xFFFFFFFFL) ushr (rhs(m, r, c).toInt() and 31) }
                    }
                    src.startsWith(">>", pos) -> {
                        pos += 2
                        val rhs = parseAddSub()
                        val lhs = left
                        left = { m, r, c -> (lhs(m, r, c).toInt() shr (rhs(m, r, c).toInt() and 31)).toLong() and 0xFFFFFFFFL }
                    }
                    src.startsWith("<<", pos) -> {
                        pos += 2
                        val rhs = parseAddSub()
                        val lhs = left
                        left = { m, r, c -> (lhs(m, r, c) shl (rhs(m, r, c).toInt() and 31)) and 0xFFFFFFFFL }
                    }
                    else -> return left
                }
            }
        }

        private fun parseAddSub(): (LongArray, Long, Long) -> Long {
            var left = parseMul()
            while (true) {
                when {
                    matchChar('+') -> {
                        val rhs = parseMul()
                        val lhs = left
                        left = { m, r, c -> (lhs(m, r, c) + rhs(m, r, c)) and 0xFFFFFFFFL }
                    }
                    matchChar('-') -> {
                        val rhs = parseMul()
                        val lhs = left
                        left = { m, r, c -> (lhs(m, r, c) - rhs(m, r, c)) and 0xFFFFFFFFL }
                    }
                    else -> return left
                }
            }
        }

        private fun parseMul(): (LongArray, Long, Long) -> Long {
            var left = parsePrimary()
            while (matchChar('*')) {
                val rhs = parsePrimary()
                val lhs = left
                left = { m, r, c -> (lhs(m, r, c) * rhs(m, r, c)) and 0xFFFFFFFFL }
            }
            return left
        }

        private fun parsePrimary(): (LongArray, Long, Long) -> Long {
            skipWs()
            if (matchChar('(')) {
                val inner = parseBitOr()
                if (!matchChar(')')) throw IllegalArgumentException("Missing ')'")
                return inner
            }
            if (pos < src.length && src[pos].isDigit()) {
                val start = pos
                if (src.startsWith("0x", pos, ignoreCase = true)) {
                    pos += 2
                    while (pos < src.length && src[pos] in "0123456789abcdefABCDEF") pos++
                    val value = src.substring(start + 2, pos).toLong(16) and 0xFFFFFFFFL
                    return { _, _, _ -> value }
                }
                while (pos < src.length && (src[pos].isDigit() || src[pos] == 'e' || src[pos] == 'E')) pos++
                val token = src.substring(start, pos)
                val value = (token.toLongOrNull() ?: token.toDouble().toLong()) and 0xFFFFFFFFL
                return { _, _, _ -> value }
            }
            val start = pos
            while (pos < src.length && (src[pos].isLetterOrDigit() || src[pos] == '_' || src[pos] == '$')) pos++
            val ident = src.substring(start, pos)
            if (ident == matVar && matchChar('[')) {
                val indexExpr = parseBitOr()
                if (!matchChar(']')) throw IllegalArgumentException("Missing ']'")
                return { m, r, c -> m[indexExpr(m, r, c).toInt() and 3] }
            }
            return when (ident) {
                rowVar -> { _, r, _ -> r }
                colVar -> { _, _, c -> c }
                else -> throw IllegalArgumentException("Unknown identifier $ident in $src")
            }
        }

        private fun skipWs() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun matchChar(ch: Char): Boolean {
            skipWs()
            if (pos < src.length && src[pos] == ch) {
                pos++
                return true
            }
            return false
        }
    }

    companion object {
        const val ORIGIN = "https://vidfast.vc"

        private const val CURVE = "secp256r1"
        private const val SECTION_TYPE_VMC3 = 2
        private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
        private const val SLUG_CACHE_TTL_MS = 30 * 60_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val SECTION_AAD_PREFIX = "vidfast/vm/v3/section-aad\u0000".toByteArray(Charsets.UTF_8)

        private val TOKEN_REGEX = Regex("""\\?"(?:en|token)\\?":\\?"([^"\\]+)\\?"""")
        private val ARTIFACT_REGEX = Regex("""\\?"artifact\\?":\\?"([^"\\]+)\\?"""")
        private val MATERIAL_REGEX = Regex("""\\?"material\\?":\[([0-9,\s]+)]""")
        private val WEBPACK_PATH_REGEX = Regex("""(/_next/static/chunks/webpack-[a-f0-9]+\.js)""")
        private val PAGE_PATH_REGEX = Regex("""(/_next/static/chunks/app/(?:movie|tv)/[^"'\\]+page-[a-f0-9]+\.js)""")
        private val HTML_CHUNK_REGEX = Regex("""(/_next/static/chunks/[^"'\\]+\.js)""")
        private val PROMISE_ALL_REGEX = Regex("""Promise\.all\(\[([^\]]+)]\)""")
        private val CHUNK_IMPORT_REGEX = Regex("""\.e\((\d+)\)""")
        private val DECODER_FN_REGEX = Regex("""function\s+([A-Za-z_$][A-Za-z0-9_$]*)\(""")
        private val MAP_PARAMS_REGEX = Regex("""\.map\(function\([A-Za-z_$][A-Za-z0-9_$]*,([A-Za-z_$][A-Za-z0-9_$]*)\)""")
        private val FOR_COL_REGEX = Regex("""for\(let\s+([A-Za-z_$][A-Za-z0-9_$]*)=0;""")
        private val MASK_EXPR_REGEX = Regex("""let\s+[A-Za-z_$][A-Za-z0-9_$]*=([^;]+?)&65535\b""")
        private val QUOTED_STRING_REGEX = Regex(""""(?:\\.|[^"\\])*"""")
        private val HEADER_PAIR_REGEX = Regex("""\[?"((?:\\.|[^"\\])+)"\]?\s*:\s*"((?:\\.|[^"\\])*)"""")
        private val VM_KEY_CALL_REGEX = Regex("""\(\s*"([A-Za-z0-9._~-]{4,160})"\s*,\s*"vm-key"\s*,""")
        private val MU_ENDPOINT_ARRAY_REGEX = Regex("""\}\s*,\s*\[\s*"([A-Za-z0-9._~-]{4,160})"""")
        private val JWK_X_REGEX = Regex("""\[?"x"]?\s*:\s*"([^"]+)"""")
        private val JWK_Y_REGEX = Regex("""\[?"y"]?\s*:\s*"([^"]+)"""")
        private val BINDING_ID_REGEX = Regex("""^[A-Za-z0-9_-]{22}$""")
        private val SHA256_HEX_REGEX = Regex("""^[a-f0-9]{64}$""")
        private val SLUG_REGEX = Regex("""^[A-Za-z0-9._~-]{6,160}$""")

        private val KNOWN_VM_CONSTANTS = setOf(
            "length", "cause", "token", "selected", "toLowerCase", "ok", "status",
            "clientPublic", "aborted", "servers", "name", "AbortError", "nonce",
            "requestId", "json", "pragma", "iframe", "url", "cache-control",
            "connection", "mp4", "direct", "dnt", "push", "host", "auto", "value",
            "accept", "user-agent", "fetch", "slice", "cookie", "range",
        )

        /** Recursive lexicographical canonical JSON matching module 26991's `h(t)`. */
        internal fun canonicalJson(element: JsonElement): String = when (element) {
            is JsonNull -> "null"
            is JsonPrimitive -> element.toString()
            is JsonArray -> element.joinToString(prefix = "[", postfix = "]", separator = ",") { canonicalJson(it) }
            is JsonObject ->
                element.entries
                    .sortedBy { it.key }
                    .joinToString(prefix = "{", postfix = "}", separator = ",") { (k, v) ->
                        "${JsonPrimitive(k)}:${canonicalJson(v)}"
                    }
        }

        /** Converts an ASN.1 DER ECDSA P-256 signature to WebCrypto's raw 64-byte IEEE P1363 `(R || S)`. */
        internal fun derToP1363(der: ByteArray): ByteArray {
            require(der.size >= 8 && der[0] == 0x30.toByte()) { "Invalid DER ECDSA signature" }
            var off = 1
            // Skip sequence length (short or 1-byte long form)
            val seqLenByte = der[off++].toInt() and 0xFF
            if ((seqLenByte and 0x80) != 0) off += (seqLenByte and 0x7F)

            fun readComponent(): ByteArray {
                require(der[off++] == 0x02.toByte()) { "Expected ASN.1 INTEGER" }
                val len = der[off++].toInt() and 0xFF
                val raw = der.copyOfRange(off, off + len)
                off += len
                return raw
            }

            val r = readComponent()
            val s = readComponent()
            val out = ByteArray(64)
            copyUnsigned32(r, out, 0)
            copyUnsigned32(s, out, 32)
            return out
        }

        private fun copyUnsigned32(src: ByteArray, dst: ByteArray, dstOffset: Int) {
            var start = 0
            while (start < src.size - 1 && src[start] == 0.toByte()) start++
            val len = src.size - start
            require(len <= 32) { "ECDSA coordinate exceeds 32 bytes" }
            src.copyInto(dst, dstOffset + 32 - len, start, src.size)
        }

        private fun b64uEncode(bytes: ByteArray): String = bytes.toByteString().base64Url().trimEnd('=')

        private fun b64uDecode(str: String): ByteArray {
            val standard = str.replace('-', '+').replace('_', '/')
            val padded = standard + "=".repeat((4 - standard.length % 4) % 4)
            return padded.decodeBase64()?.toByteArray()
                ?: throw IllegalArgumentException("Invalid base64url input")
        }
    }
}
