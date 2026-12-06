package eu.kanade.tachiyomi.animeextension.en.arvinkd

import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class KdDramaBoxTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val master = "0123456789abcdef"
    private val contentKey = "0f1e2d3c4b5a6978".toByteArray()

    private fun u32(value: Int) = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())

    private fun box(tag: String, body: ByteArray): ByteArray = u32(body.size + 8) + tag.toByteArray() + body

    private fun cbcEncrypt(key: ByteArray, iv: ByteArray, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(plain)
    }

    private fun b64(bytes: ByteArray) = bytes.toByteString().base64()

    /** The `AliyunPrivateKeyUri` of a file whose content key is [key]: the inverse of [KdDramaBox.contentKey]. */
    private fun uriFor(key: ByteArray, under: String): String {
        val client = "clientrandom-1234"
        val server = "server-secret-5678"
        val first = KdDramaBox.derivedKey(client)
        val second = KdDramaBox.derivedKey(client + server)
        val envelope = """{"ClientRand":"$client","ServerRand":"${b64(cbcEncrypt(first, first, server.toByteArray()))}","PlainText":"${b64(cbcEncrypt(second, first, b64(key).toByteArray()))}"}"""
        return b64(cbcEncrypt(under.toByteArray(), under.toByteArray(), envelope.toByteArray()))
    }

    private fun ecbEncrypt(key: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(data)
    }

    /** A small MP4 as the site serves one, and what its samples should read as once put right. */
    private class Built(val file: ByteArray, val plain: ByteArray)

    /**
     * A `moov` with the key item and one track of three samples in two chunks (40, 21 and 33 bytes: 32, 16
     * and 32 of them scrambled), then an `mdat` with those samples scrambled.
     */
    private fun scrambledFile(under: String = master): Built {
        val plain = ByteArray(94) { (it * 7 + 3).toByte() }
        val keys = box(
            "keys",
            byteArrayOf(0, 0, 0, 0) + u32(2) + listOf("major_brand", "AliyunPrivateKeyUri").fold(ByteArray(0)) { all, name ->
                val entry = "mdta".toByteArray() + name.toByteArray()
                all + u32(entry.size + 4) + entry
            },
        )
        fun item(index: Int, value: ByteArray): ByteArray {
            val data = box("data", byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0) + value)
            return u32(data.size + 8) + u32(index) + data
        }
        val ilst = box("ilst", item(1, "isom".toByteArray()) + item(2, uriFor(contentKey, under).toByteArray()))

        val stsz = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0) + u32(3) + u32(40) + u32(21) + u32(33)
        fun track(first: Int, second: Int): ByteArray {
            val stco = byteArrayOf(0, 0, 0, 0) + u32(2) + u32(first) + u32(second)
            val stsc = byteArrayOf(0, 0, 0, 0) + u32(2) + u32(1) + u32(2) + u32(1) + u32(2) + u32(1) + u32(1)
            val stbl = box("stsz", stsz) + box("stco", stco) + box("stsc", stsc)
            return box("trak", box("mdia", box("minf", box("stbl", stbl))))
        }
        val ftyp = box("ftyp", "isom".toByteArray() + byteArrayOf(0, 0, 0, 0) + "isom".toByteArray())
        val moovLength = box("moov", track(0, 0) + keys + ilst).size
        val dataAt = ftyp.size + moovLength + 8
        val moov = box("moov", track(dataAt, dataAt + 61) + keys + ilst)
        assertEquals(moovLength, moov.size)

        val scrambled = plain.copyOf()
        for ((from, to) in listOf(0 to 32, 40 to 56, 61 to 93)) {
            ecbEncrypt(contentKey, plain.copyOfRange(from, to)).copyInto(scrambled, from)
        }
        return Built(ftyp + moov + box("mdat", scrambled), plain)
    }

    private fun write(bytes: ByteArray): File = folder.newFile().also { it.writeBytes(bytes) }

    @Test
    fun `a scrambled file is put right and the rest of it is not touched`() {
        val built = scrambledFile()
        val file = write(built.file)
        val dataAt = built.file.size - built.plain.size
        assertFalse(built.file.copyOfRange(dataAt, built.file.size).contentEquals(built.plain))

        assertTrue(KdDramaBox.decryptInPlace(file, master))

        val after = file.readBytes()
        assertArrayEquals(built.plain, after.copyOfRange(dataAt, after.size))
        assertArrayEquals(built.file.copyOfRange(0, dataAt), after.copyOfRange(0, dataAt))
    }

    @Test
    fun `the key opens only under its own master`() {
        val file = write(scrambledFile().file)
        try {
            KdDramaBox.decryptInPlace(file, "fedcba9876543210")
            fail("a wrong master must not pass")
        } catch (e: IOException) {
            assertTrue(e.message, e.message!!.contains("rotated"))
        }
    }

    @Test
    fun `a file with no key in it is left as it is`() {
        val plain = box("ftyp", "isom".toByteArray()) + box("mdat", ByteArray(64) { 9 })
        val file = write(plain)
        assertFalse(KdDramaBox.decryptInPlace(file, master))
        assertArrayEquals(plain, file.readBytes())

        val noKey = box("moov", box("mvhd", ByteArray(20))) + box("mdat", ByteArray(64) { 9 })
        val other = write(noKey)
        assertFalse(KdDramaBox.decryptInPlace(other, master))
        assertArrayEquals(noKey, other.readBytes())
    }

    @Test
    fun `a file cut short is an error and not garbage`() {
        val built = scrambledFile()
        val file = write(built.file.copyOf(built.file.size - built.plain.size / 2))
        try {
            KdDramaBox.decryptInPlace(file, master)
            fail("a cut file must not pass")
        } catch (e: IOException) {
            assertTrue(e.message, e.message!!.contains("cut short"))
        }
    }

    @Test
    fun `only the hosts and names the sites script names are scrambled`() {
        assertEquals("6eba09062155dcd2", KdDramaBox.masterFor("https://hwztvideo.dramaboxdb.com/54/a/b/701.1080p.wz.h264.encrypt.mp4?Expires=1&Signature=x"))
        assertEquals("6eba09062155dcd2", KdDramaBox.masterFor("https://dramaboxdb.com/a/b.encrypt.mp4"))
        assertEquals("d240c6a9a2d68888", KdDramaBox.masterFor("https://cdn.storeel.app/x/y.ENCRYPT.mp4"))
        assertEquals("d240c6a9a2d68888", KdDramaBox.masterFor("https://cdn.storeel.app/x/y.mp4?etavirp_nuyila=1"))
        assertNull("not named as scrambled", KdDramaBox.masterFor("https://hwztvideo.dramaboxdb.com/x/y.mp4"))
        assertNull("another site's host", KdDramaBox.masterFor("https://notdramaboxdb.com/x/y.encrypt.mp4"))
        assertNull(KdDramaBox.masterFor("https://pl.shortdizilab.com/v1/dramabox/1.m3u8"))
        assertNull(KdDramaBox.masterFor("not an address"))
    }

    @Test
    fun `a file keeps its name while its signature changes`() {
        val one = KdDramaBox.fileName("https://h.dramaboxdb.com/a/701.1080p.encrypt.mp4?Expires=1&Signature=a")!!
        val two = KdDramaBox.fileName("https://h.dramaboxdb.com/a/701.1080p.encrypt.mp4?Expires=2&Signature=b")!!
        val other = KdDramaBox.fileName("https://h.dramaboxdb.com/a/701.720p.encrypt.mp4?Expires=1&Signature=a")!!
        assertEquals(one, two)
        assertNotEquals(one, other)
        assertTrue(one, one.startsWith("kd-dbx-") && one.endsWith(".mp4"))
    }

    @Test
    fun `a published file is whole and the folder keeps only the newest few`() {
        val dir = folder.newFolder()
        val built = scrambledFile()
        repeat(8) { i ->
            val part = File(dir, "kd-dbx-$i.mp4.part").also { it.writeBytes(built.file) }
            val saved = KdDramaBox.publish(part, dir, "kd-dbx-$i.mp4", master)
            saved.setLastModified(1_000_000L + i * 1000L)
            assertFalse(part.exists())
            assertArrayEquals(built.plain, saved.readBytes().let { it.copyOfRange(it.size - built.plain.size, it.size) })
        }
        val kept = dir.listFiles()!!.map { it.name }.sorted()
        assertTrue(kept.toString(), kept.size <= 6)
        assertTrue("the newest stays", "kd-dbx-7.mp4" in kept)
    }

    @Test
    fun `the height asked for is the one a source lists or the nearest below`() {
        val listed = mapOf("720" to "a", "1080" to "b")
        assertEquals("b", pickQualityLink(listed, 1080))
        assertEquals("a", pickQualityLink(listed, 720))
        assertEquals("the highest that does not pass it", "a", pickQualityLink(listed, 900))
        assertEquals("all are above: the lowest", "a", pickQualityLink(listed, 480))
        assertEquals("none asked for: the best", "b", pickQualityLink(listed, null))
        assertNull(pickQualityLink(emptyMap(), 1080))
        assertEquals("a height written with its p", "x", pickQualityLink(mapOf("540p" to "x"), 1080))
    }
}
