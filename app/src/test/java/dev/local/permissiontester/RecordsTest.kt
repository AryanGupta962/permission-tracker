package dev.local.permissiontester

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class RecordsTest {
    private val encoder: (ByteArray) -> String = { bytes ->
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
    private val decoder: (String) -> ByteArray = { text ->
        Base64.getUrlDecoder().decode(text)
    }

    private fun decryptPacket(packet: EncryptedPacket, key: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, decoder(packet.iv)))
        val compressed = cipher.doFinal(decoder(packet.data))
        return GZIPInputStream(ByteArrayInputStream(compressed)).bufferedReader(Charsets.UTF_8).readText()
    }

    @Test fun jsonEscapeHandlesSpecialCharacters() {
        val escaped = jsonEscape("hi \"user\"\nline\\2\t\u0001")
        assertEquals("\"hi \\\"user\\\"\\nline\\\\2\\t\\u0001\"", escaped)
    }

    @Test fun packRecordPacketsHandlesEmptyAndCleared() {
        val key = ByteArray(32) { it.toByte() }
        val cleared = packRecordPackets("calls", emptyList(), key, encoder, now = 12345L, batchId = "b1", cleared = true)
        assertEquals(1, cleared.size)
        val json = decryptPacket(cleared.first(), key)
        assertTrue(json.contains("\"kind\":\"calls\""))
        assertTrue(json.contains("\"cleared\":true"))
        assertTrue(json.contains("\"items\":[]"))
    }

    @Test fun packRecordPacketsSplitsLargeSmsBatchWithinLimit() {
        val key = ByteArray(32) { (it * 3).toByte() }
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789!@#$"
        val rng = java.util.Random(42)
        val items = (1..50).map { i ->
            val body = buildString {
                repeat(900) { append(alphabet[rng.nextInt(alphabet.length)]) }
            }
            SmsRecord("+1555000$i", "Contact $i", body, "Received", 1700000000000L + i, i % 2 == 0).toJson()
        }
        val packets = packRecordPackets("sms", items, key, encoder, now = 1700000099000L, batchId = "batch50")
        assertTrue("Expected multiple packets for 50 dense SMS items", packets.size > 1)
        packets.forEachIndexed { index, packet ->
            assertTrue("Packet $index exceeded size budget: ${packet.data.length}", packet.data.length <= 8600)
            val json = decryptPacket(packet, key)
            assertTrue(json.contains("\"index\":$index"))
            assertTrue(json.contains("\"total\":${packets.size}"))
            assertTrue(json.contains("\"batch\":\"batch50\""))
        }
    }

    @Test fun serializeNewResourceRecordsProducesValidJsonFields() {
        val contact = ContactRecord("Alex", listOf("+15551234"), listOf("alex@example.com")).toJson()
        assertTrue(contact.contains("\"name\":\"Alex\""))
        assertTrue(contact.contains("\"+15551234\""))
        assertTrue(contact.contains("\"alex@example.com\""))

        val location = LocationRecord(28.6139, 77.209, 25.0, "gps", 1700000000003L).toJson()
        assertTrue(location.contains("\"latitude\":28.6139"))
        assertTrue(location.contains("\"provider\":\"gps\""))

        // Coarse network fix shortly after an accurate GPS fix must not replace it.
        val t0 = 1_700_000_000_000L
        assertFalse(shouldReplaceLocation(t0, 6f, "gps", t0 + 10_000L, 250f, "network"))
        // More accurate GPS fix replaces a coarse network fix even if slightly older.
        assertTrue(shouldReplaceLocation(t0 + 10_000L, 250f, "network", t0, 8f, "gps"))
        // Much newer fix (>2 min) replaces a stale GPS fix.
        assertTrue(shouldReplaceLocation(t0, 6f, "gps", t0 + 180_000L, 250f, "network"))
        // Newer fix from the same provider replaces the older one.
        assertTrue(shouldReplaceLocation(t0, 6f, "gps", t0 + 5_000L, 65f, "gps"))

        val notif = NotificationRecord("Messages", "com.android.mms", "Sam", "Hi\nthere", 1700000000004L).toJson()
        assertTrue(notif.contains("\"app\":\"Messages\""))
        assertTrue(notif.contains("\"text\":\"Hi\\nthere\""))

        val file = FileRecord("file", "notes.txt", "text/plain", 128L, "text", "hello").toJson()
        assertTrue(file.contains("\"mimeType\":\"text/plain\""))
        assertTrue(file.contains("\"size\":128"))
    }

    @Test fun packAudioPacketEncodesChunkWithinRelayBudget() {
        val key = ByteArray(32) { (it + 7).toByte() }
        val samples = ShortArray(AUDIO_CHUNK_SAMPLES) { i ->
            ((kotlin.math.sin(i * 0.1) * 8000).toInt()).toShort()
        }
        val packet = packAudioPacket(samples, samples.size, AUDIO_SAMPLE_RATE, key, encoder, time = 1700000000500L)
        assertEquals(16, packet.iv.length)
        assertTrue("Audio packet exceeded 9200 char relay limit: ${packet.data.length}", packet.data.length <= 9200)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, decoder(packet.iv)))
        val json = cipher.doFinal(decoder(packet.data)).toString(Charsets.UTF_8)
        assertTrue(json.contains("\"sr\":$AUDIO_SAMPLE_RATE"))
        assertTrue(json.contains("\"n\":$AUDIO_CHUNK_SAMPLES"))
        assertTrue(json.contains("\"t\":1700000000500"))
    }

    @Test fun packPhotoPacketsSplitsJpegWithinRelayBudget() {
        val key = ByteArray(32) { (it + 11).toByte() }
        val fakeJpeg = ByteArray(10_500) { (it % 251).toByte() }
        val packets = packPhotoPackets(fakeJpeg, "front", key, encoder, time = 1700000000900L, photoId = "p1")
        assertEquals(3, packets.size)
        packets.forEachIndexed { index, packet ->
            assertTrue("Photo chunk $index exceeded 9200 char limit", packet.data.length <= 9200)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, decoder(packet.iv)))
            val json = cipher.doFinal(decoder(packet.data)).toString(Charsets.UTF_8)
            assertTrue(json.contains("\"id\":\"p1\""))
            assertTrue(json.contains("\"facing\":\"front\""))
            assertTrue(json.contains("\"index\":$index"))
            assertTrue(json.contains("\"total\":3"))
        }
    }

    @Test fun packRecordPacketsSupportsAppendAndHasMoreFlags() {
        val key = ByteArray(32) { (it + 19).toByte() }
        val items = listOf(FileRecord("photo", "p1.jpg", "image/jpeg", 1024L, "image", "data:image/jpeg;base64,AAAA").toJson())
        val packets = packRecordPackets(
            "photos",
            items,
            key,
            encoder,
            now = 1700000099000L,
            batchId = "pg1",
            append = true,
            hasMore = true
        )
        assertEquals(1, packets.size)
        val json = decryptPacket(packets.first(), key)
        assertTrue(json.contains("\"append\":true"))
        assertTrue(json.contains("\"hasMore\":true"))
    }

    @Test fun packPhotoErrorPacketProducesValidEncryptedError() {
        val key = ByteArray(32) { (it + 23).toByte() }
        val packet = packPhotoErrorPacket("back", "Camera disabled", key, encoder, time = 1700000001000L, photoId = "err1")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, decoder(packet.iv)))
        val json = cipher.doFinal(decoder(packet.data)).toString(Charsets.UTF_8)
        assertTrue(json.contains("\"id\":\"err1\""))
        assertTrue(json.contains("\"facing\":\"back\""))
        assertTrue(json.contains("\"error\":\"Camera disabled\""))
    }

    @Test fun computeFeedDigestTracksChangesWithoutFullConcat() {
        val d1 = computeFeedDigest(true, 10, listOf("{\"a\":1}", "{\"b\":2}"))
        val d2 = computeFeedDigest(true, 10, listOf("{\"a\":1}", "{\"b\":2}"))
        val d3 = computeFeedDigest(false, 10, listOf("{\"a\":1}", "{\"b\":2}"))
        val d4 = computeFeedDigest(true, 10, listOf("{\"a\":1}", "{\"b\":3}"))
        assertEquals(64, d1.length)
        assertEquals(d1, d2)
        assertNotEquals(d1, d3)
        assertNotEquals(d1, d4)
    }
}
