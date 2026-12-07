package com.liversal.edgettsmp3

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class EdgeTtsClientTest {

    @Test
    fun `escapeXmlForSsml strips invalid control chars preserves whitespace slashes and escapes in exact order`() {
        val input = "A\u0000B\u0008C\u000BD\u000CE\u001FF\t\n\r & <tag> \"quote\" 'apos' path/to\\file"
        val escaped = EdgeTtsClient.escapeXmlForSsml(input)

        assertEquals(
            "ABCDEF\t\n\r &amp; &lt;tag&gt; &quot;quote&quot; &apos;apos&apos; path/to\\file",
            escaped
        )
    }

    @Test
        @Test
    fun `generateSecMsGec produces valid v2 token aligned to 5-minute windows`() {
        val t1 = EdgeTtsClient.generateSecMsGec(utcEpochSeconds = 1_700_000_100L) // floor to 1_700_000_100 % 300 == 0
        val t2 = EdgeTtsClient.generateSecMsGec(utcEpochSeconds = 1_700_000_399L) // same 5-minute window
        val t3 = EdgeTtsClient.generateSecMsGec(utcEpochSeconds = 1_700_000_400L) // next 5-minute window

        assertEquals(81, t1.length)
        assertTrue(Regex("^[0-9A-F]{16}-[0-9A-F]{64}$").matches(t1))
        assertEquals(t1, t2)
        assertTrue(t1 != t3)
    }

    @Test
    fun `adjustClockSkewFromHttpDate calculates exact skew in seconds`() {
        // Mon, 07 Dec 2026 12:00:00 GMT == 1796644800
        val localSeconds = 1_796_644_500L // 300 seconds behind
        val skew = EdgeTtsClient.adjustClockSkewFromHttpDate(
            dateHeader = "Mon, 07 Dec 2026 12:00:00 GMT",
            localEpochSeconds = localSeconds
        )

        assertNotNull(skew)
        assertEquals(300L, skew)
    }

    @Test
    fun `extractAudioPayload parses big-endian header length and extracts MP3 bytes`() {
        val headerBytes = "X-RequestId:abc\r\nContent-Type:audio/mpeg\r\nPath:audio\r\n".toByteArray(Charsets.UTF_8)
        val mp3Payload = byteArrayOf(0xFF.toByte(), 0xF3.toByte(), 0x48, 0xC4.toByte(), 0x11, 0x22)

        val frame = ByteArrayOutputStream().apply {
            write((headerBytes.size shr 8) and 0xFF)
            write(headerBytes.size and 0xFF)
            write(headerBytes)
            write(mp3Payload)
        }.toByteArray()

        val extracted = EdgeTtsClient.extractAudioPayload(frame)
        assertNotNull(extracted)
        assertArrayEquals(mp3Payload, extracted)
    }

    @Test
    fun `extractAudioPayload ignores non-audio binary frames`() {
        val headerBytes = "X-RequestId:abc\r\nPath:audio.metadata\r\n".toByteArray(Charsets.UTF_8)
        val frame = ByteArrayOutputStream().apply {
            write((headerBytes.size shr 8) and 0xFF)
            write(headerBytes.size and 0xFF)
            write(headerBytes)
            write("{}".toByteArray())
        }.toByteArray()

        // Wait: "Path:audio.metadata" contains "Path:audio"! Let's verify exact line header check!
        val extracted = EdgeTtsClient.extractAudioPayload(frame)
        assertNull(extracted)
    }

    private fun assertTrue(condition: Boolean) {
        org.junit.Assert.assertTrue(condition)
    }
}
