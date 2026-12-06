package eu.kanade.tachiyomi.animeextension.en.arvinkd

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.ByteString.Companion.decodeBase64
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.GeneralSecurityException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * DramaBox's scrambled MP4s (`*.encrypt.mp4` on dramaboxdb.com, and storeel.app), put right the way
 * KiligDrama's own player does it (`decryptDramaBoxMp4` in its page scripts, read on 6 December 2026).
 *
 * The file is an ordinary MP4 whose samples are partly scrambled: the first whole 16-byte blocks of every
 * sample (its size rounded down to a multiple of 16) are AES-ECB under a content key that the file carries
 * in its own `moov`, as the `AliyunPrivateKeyUri` item. That item is an envelope, opened in three steps
 * with a master key the site's script holds per host:
 *
 * 1. AES-128-CBC (key = IV = master) of base64 gives JSON `{ClientRand, ServerRand, PlainText}`.
 * 2. `ServerRand` opens under `md5(ClientRand)[8..24]` (the characters of its hex) as key and as IV.
 * 3. `PlainText` opens under `md5(ClientRand + server)[8..24]` as key, with the first key as IV, to the
 *    base64 of the content key.
 *
 * Handed to a player as it is, such a file plays as noise and ends within a moment, which an app that goes
 * on to the next episode when one ends reads as a finished episode and skips unwatched. So it is fetched
 * whole, put right, and given to the player as a local file.
 */
internal object KdDramaBox {

    /** The master key of each host family, as the site's script lists them. */
    private val MASTERS = listOf(
        "dramaboxdb.com" to "6eba09062155dcd2",
        "storeel.app" to "d240c6a9a2d68888",
    )

    /** The largest file fetched whole, so a wrong link cannot fill the device. */
    const val MAX_BYTES = 400L * 1024 * 1024

    /** How many put-right episodes are kept: the one playing and the ones around it. */
    private const val KEEP = 6
    private const val PREFIX = "kd-dbx-"
    private const val PART_TTL_MS = 60 * 60 * 1000L
    private const val MAX_MOOV_BYTES = 16 * 1024 * 1024

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * The master key for [link] when it names a file of this kind: a host of the families above and a path
     * that ends in `encrypt.mp4` (or the query flag the site's script also takes). Null for anything else,
     * which plays as it is.
     */
    fun masterFor(link: String): String? {
        val url = link.toHttpUrlOrNull() ?: return null
        val host = url.host.lowercase()
        val master = MASTERS.firstOrNull { (domain, _) -> host == domain || host.endsWith(".$domain") }?.second
            ?: return null
        val scrambled = url.encodedPath.lowercase().endsWith("encrypt.mp4") ||
            "etavirp_nuyila" in url.queryParameterNames
        return master.takeIf { scrambled }
    }

    /** A file name for [link]: one per address, its query (a signature that changes) left out. */
    fun fileName(link: String): String? {
        val url = link.toHttpUrlOrNull() ?: return null
        var hash = 0xcbf29ce484222325UL
        for (byte in (url.host + url.encodedPath).toByteArray()) {
            hash = (hash xor byte.toUByte().toULong()) * 0x100000001b3UL
        }
        return PREFIX + "%016x".format(hash.toLong()) + ".mp4"
    }

    /** Where put-right files are kept: the app's temp folder, which the system empties. */
    fun cacheDir(): File = File(System.getProperty("java.io.tmpdir") ?: ".")

    /**
     * Puts the downloaded [part] right and keeps it as [name] in [dir], leaving no more than a few of
     * the files this makes. Written under another name first, so a player never opens half a file.
     */
    fun publish(part: File, dir: File, name: String, master: String): File {
        decryptInPlace(part, master)
        val target = File(dir, name)
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) throw IOException("the file could not be saved")
        prune(dir, target)
        return target
    }

    private fun prune(dir: File, keep: File) {
        val ours = dir.listFiles { file -> file.name.startsWith(PREFIX) }.orEmpty()
        val cutoff = System.currentTimeMillis() - PART_TTL_MS
        ours.filter { it.name.endsWith(".part") && it.lastModified() < cutoff }.forEach { it.delete() }
        ours.filter { it.name.endsWith(".mp4") && it != keep }
            .sortedByDescending { it.lastModified() }
            .drop(KEEP - 1)
            .forEach { it.delete() }
    }

    // ================================ The key ================================

    @Serializable
    private class Envelope(
        @SerialName("ClientRand") val clientRand: String,
        @SerialName("ServerRand") val serverRand: String,
        @SerialName("PlainText") val plainText: String,
    )

    private fun cbc(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    /** The 16 characters from 8 to 24 of the hex of `md5(text)`, as bytes: the key the script derives. */
    fun derivedKey(text: String): ByteArray = MessageDigest.getInstance("MD5")
        .digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }
        .substring(8, 24)
        .toByteArray()

    /** The content key [uri] (the file's `AliyunPrivateKeyUri`) holds under [master], or null. */
    fun contentKey(uri: String, master: String): ByteArray? {
        try {
            val masterBytes = master.toByteArray()
            val sealed = uri.trim().decodeBase64()?.toByteArray() ?: return null
            val envelope = json.decodeFromString<Envelope>(String(cbc(masterBytes, masterBytes, sealed)))
            val first = derivedKey(envelope.clientRand)
            val server = String(cbc(first, first, envelope.serverRand.decodeBase64()?.toByteArray() ?: return null))
            val second = derivedKey(envelope.clientRand + server)
            val text = String(cbc(second, first, envelope.plainText.decodeBase64()?.toByteArray() ?: return null))
            return text.trim().decodeBase64()?.toByteArray()
        } catch (_: GeneralSecurityException) {
            return null
        } catch (_: IllegalArgumentException) {
            // Not JSON, or not text: the master did not open it.
            return null
        }
    }

    // ================================ The MP4 ================================

    private class Box(val start: Int, val end: Int, val data: Int)

    private class Sample(val offset: Long, val size: Int)

    private fun ByteArray.u32(at: Int): Long? {
        if (at < 0 || at + 4 > size) return null
        return ((this[at].toLong() and 0xff) shl 24) or ((this[at + 1].toLong() and 0xff) shl 16) or
            ((this[at + 2].toLong() and 0xff) shl 8) or (this[at + 3].toLong() and 0xff)
    }

    private fun ByteArray.tag(at: Int): String? = if (at < 0 || at + 4 > size) null else String(this, at, 4, Charsets.ISO_8859_1)

    private fun ByteArray.indexOf(text: String, from: Int = 0): Int {
        val needle = text.toByteArray(Charsets.ISO_8859_1)
        for (i in from..size - needle.size) {
            if (needle.indices.all { this[i + it] == needle[it] }) return i
        }
        return -1
    }

    /** The first box named [tag] among those that start in `from until to`. */
    private fun findBox(buf: ByteArray, from: Int, to: Int, tag: String): Box? {
        val limit = minOf(to, buf.size)
        var at = from
        while (at + 8 <= limit) {
            val size = buf.u32(at) ?: return null
            if (size < 8) return null
            if (buf.tag(at + 4) == tag) return Box(at, minOf(at + size, limit.toLong()).toInt(), at + 8)
            if (at + size >= limit) return null
            at = (at + size).toInt()
        }
        return null
    }

    /** The text of the `PrivateKeyUri` item of a `moov`'s metadata: the names in `keys` say which `ilst` entry. */
    private fun privateKeyUri(moov: ByteArray): String? {
        val keys = moov.indexOf("keys") - 4
        if (keys < 0) return null
        val size = moov.u32(keys) ?: return null
        if (size !in 21 until 10_000) return null
        val count = moov.u32(keys + 12)?.toInt() ?: return null
        val names = mutableListOf<String>()
        var at = keys + 16
        repeat(count) {
            val item = moov.u32(at)?.toInt() ?: return null
            if (item < 8) return null
            names += String(moov, at + 8, (item - 8).coerceAtMost(moov.size - at - 8).coerceAtLeast(0), Charsets.ISO_8859_1)
            at += item
        }
        val list = moov.indexOf("ilst", keys) - 4
        if (list < 0) return null
        val end = list + (moov.u32(list)?.toInt() ?: return null)
        at = list + 8
        while (at + 8 < end) {
            val item = moov.u32(at)?.toInt() ?: return null
            if (item < 8) return null
            val index = moov.u32(at + 4)?.toInt() ?: return null
            val data = moov.u32(at + 8)?.toInt() ?: return null
            val named = names.getOrNull(index - 1)?.contains("PrivateKeyUri") == true
            if (moov.tag(at + 12) == "data" && data > 16 && named && at + 8 + data <= moov.size) {
                return String(moov, at + 24, data - 16, Charsets.UTF_8).trim()
            }
            at += item
        }
        return null
    }

    /** Every sample of a track as (offset in the file, size), in the order of its chunks. */
    private fun trackSamples(buf: ByteArray, stbl: Box): List<Sample> {
        val stsz = findBox(buf, stbl.data, stbl.end, "stsz") ?: return emptyList()
        val stco = findBox(buf, stbl.data, stbl.end, "stco") ?: return emptyList()
        val stsc = findBox(buf, stbl.data, stbl.end, "stsc") ?: return emptyList()
        fun at(position: Int): Long = buf.u32(position) ?: throw IOException("a truncated sample table")
        val fixed = at(stsz.data + 4)
        val total = at(stsz.data + 8).toInt()
        val sizes = List(total) { i -> (if (fixed != 0L) fixed else at(stsz.data + 12 + 4 * i)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }
        val chunks = at(stco.data + 4).toInt()
        val offsets = List(chunks) { i -> at(stco.data + 8 + 4 * i) }
        val runs = at(stsc.data + 4).toInt()
        val perChunk = List(runs) { i -> at(stsc.data + 8 + 12 * i).toInt() to at(stsc.data + 12 + 12 * i).toInt() }

        val out = ArrayList<Sample>(sizes.size)
        var sample = 0
        offsets.forEachIndexed { index, start ->
            val inChunk = perChunk.lastOrNull { (first, _) -> index + 1 >= first }?.second ?: 1
            var position = start
            repeat(inChunk) {
                val size = sizes.getOrNull(sample) ?: return@repeat
                out += Sample(position, size)
                position += size
                sample++
            }
        }
        return out
    }

    /** The `moov` body of [file]: where the top-level box starts and its contents, or null when it has none. */
    private fun readMoov(raf: RandomAccessFile): ByteArray? {
        val length = raf.length()
        val head = ByteArray(16)
        var at = 0L
        while (at + 8 <= length) {
            raf.seek(at)
            raf.readFully(head, 0, 8)
            var size = head.u32(0) ?: return null
            var header = 8
            if (size == 1L) {
                if (at + 16 > length) return null
                raf.readFully(head, 8, 8)
                size = (head.u32(8)!! shl 32) or head.u32(12)!!
                header = 16
            } else if (size == 0L) {
                size = length - at
            }
            if (size < header) return null
            if (head.tag(4) == "moov") {
                val body = size - header
                if (body > MAX_MOOV_BYTES || at + size > length) throw IOException("the file's header is cut short")
                val bytes = ByteArray(body.toInt())
                raf.seek(at + header)
                raf.readFully(bytes)
                return bytes
            }
            at += size
        }
        return null
    }

    /**
     * Puts the samples of [file] (a whole MP4) right, in place. False when it was not scrambled (no `moov`,
     * or no key in it), which the site's script also plays as it is. An [IOException] says why a file that
     * is scrambled could not be put right.
     */
    fun decryptInPlace(file: File, master: String): Boolean {
        RandomAccessFile(file, "rw").use { raf ->
            val moov = readMoov(raf) ?: return false
            val uri = privateKeyUri(moov) ?: return false
            val key = contentKey(uri, master)
                ?: throw IOException("the file's key did not open (the site may have rotated it)")
            if (key.size != 16 && key.size != 24 && key.size != 32) throw IOException("the file's key is ${key.size} bytes long")

            val samples = mutableListOf<Sample>()
            var at = 0
            while (at + 8 <= moov.size) {
                val size = moov.u32(at) ?: break
                if (size < 8) break
                val end = minOf(at + size, moov.size.toLong()).toInt()
                if (moov.tag(at + 4) == "trak") {
                    val stbl = findBox(moov, at + 8, end, "mdia")
                        ?.let { findBox(moov, it.data, it.end, "minf") }
                        ?.let { findBox(moov, it.data, it.end, "stbl") }
                    if (stbl != null) samples += trackSamples(moov, stbl)
                }
                at = end
            }

            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
            val length = raf.length()
            for (sample in samples) {
                val whole = sample.size and 15.inv()
                if (whole == 0) continue
                if (sample.offset + whole > length) throw IOException("the file ends before its last sample (it was cut short)")
                val block = ByteArray(whole)
                raf.seek(sample.offset)
                raf.readFully(block)
                cipher.doFinal(block, 0, whole, block, 0)
                raf.seek(sample.offset)
                raf.write(block)
            }
            return true
        }
    }
}
