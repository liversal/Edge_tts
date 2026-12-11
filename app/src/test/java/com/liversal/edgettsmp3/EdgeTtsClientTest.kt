package com.liversal.edgettsmp3

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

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
    fun `escapeXmlForSsml strips UTF-8 BOM`() {
        assertEquals("مَرْحَبًا", EdgeTtsClient.escapeXmlForSsml("\uFEFFمَرْحَبًا"))
    }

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

        val extracted = EdgeTtsClient.extractAudioPayload(frame)
        assertNull(extracted)
    }

    @Test
    fun `isTurnEndMessage requires exact Path turn end header`() {
        assertTrue(EdgeTtsClient.isTurnEndMessage("X-RequestId:123\r\nPath:turn.end\r\n\r\n{}"))
        assertFalse(EdgeTtsClient.isTurnEndMessage("X-RequestId:123\r\nPath:turn.start\r\n\r\nPath:turn.end"))
        assertFalse(EdgeTtsClient.isTurnEndMessage("X-RequestId:123\r\nPath:turn.end.extra\r\n\r\n{}"))
    }

    @Test
    fun `hasValidMp3AudioFrame validates MPEG frame sync and rejects garbage`() {
        assertTrue(EdgeTtsClient.hasValidMp3AudioFrame(fakeMp3Bytes(144)))
        assertFalse(EdgeTtsClient.hasValidMp3AudioFrame("not mp3 data".toByteArray()))
        assertFalse(EdgeTtsClient.hasValidMp3AudioFrame(ByteArray(0)))
    }

    @Test
    fun `countBaseSpeakableChars ignores Arabic harakat and tatweel`() {
        // "بِسْمِ هـ" -> 4 real Arabic letters (ب س م ه), ignoring harakat and tatweel
        assertEquals(4, EdgeTtsClient.countBaseSpeakableChars("بِسْمِ هـ"))
    }

    @Test
    fun `premature WebSocket close without Path turn end retries instead of accepting truncated audio`() = runTest {
        val attempts = AtomicInteger(0)
        val partialAudio = fakeMp3Bytes(300, marker = 0x11)
        val fullAudio = fakeMp3Bytes(900, marker = 0x22)

        val factory = WebSocket.Factory { request, listener ->
            val attempt = attempts.incrementAndGet()
            FakeWebSocket(request) { sentCount, ws ->
                if (sentCount == 2) {
                    if (attempt == 1) {
                        // Server sends partial audio then closes WITHOUT Path:turn.end
                        listener.onMessage(ws, buildAudioFrame(partialAudio))
                        listener.onClosing(ws, 1000, "Server closed early")
                        listener.onClosed(ws, 1000, "Server closed early")
                    } else {
                        listener.onMessage(ws, buildAudioFrame(fullAudio))
                        listener.onMessage(ws, "X-RequestId:abc\r\nPath:turn.end\r\n\r\n{}")
                    }
                }
            }.also { ws ->
                listener.onOpen(ws, fakeUpgradeResponse(request))
            }
        }

        val client = createTestClient(factory)
        val result = client.synthesizeAll(listOf(LanguageSplitter.TtsChunk(LanguageSplitter.VOICE_AR, "مَرْحَبًا بِكُمْ")))

        assertEquals(2, attempts.get())
        assertEquals(1, result.size)
        assertArrayEquals(fullAudio, result[0])
    }

    @Test
    fun `abnormally short audio on long Arabic chunk triggers automatic bisection and merges both halves`() = runTest {
        val sentence1 = "بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ، الْحَمْدُ لِلَّهِ رَبِّ الْعَالَمِينَ فِي كُلِّ حِينٍ وَأَوَانٍ."
        val sentence2 = "ثُمَّ تَحَرَّكَتْ الْأَرْضُ مِنْ تَحْتِهِمْ وَسَقَطَ الْجَمِيعُ فِي ظَلَامٍ دَامِسٍ طَوِيلٍ جِدًّا."
        val longChunkText = "$sentence1\n$sentence2"
        assertTrue(EdgeTtsClient.countBaseSpeakableChars(longChunkText) >= EdgeTtsClient.MIN_CHARS_FOR_DURATION_CHECK)

        val seenSsmlTexts = mutableListOf<String>()
        val leftAudio = fakeMp3Bytes(4800, marker = 0x33)
        val rightAudio = fakeMp3Bytes(5200, marker = 0x44)
        val tinyTruncatedAudio = fakeMp3Bytes(500, marker = 0x99)

        val factory = WebSocket.Factory { request, listener ->
            var lastMessage = ""
            FakeWebSocket(request, onMessageSent = { msg -> lastMessage = msg }) { sentCount, ws ->
                if (sentCount == 2) {
                    val isFullChunk = lastMessage.contains("الرَّحْمَٰنِ") && lastMessage.contains("ظَلَامٍ")
                    seenSsmlTexts.add(lastMessage)
                    if (isFullChunk) {
                        // Simulate server sending Path:turn.end with truncated tiny audio for the full chunk
                        listener.onMessage(ws, buildAudioFrame(tinyTruncatedAudio))
                        listener.onMessage(ws, "X-RequestId:abc\r\nPath:turn.end\r\n\r\n{}")
                    } else if (lastMessage.contains("الرَّحْمَٰنِ")) {
                        listener.onMessage(ws, buildAudioFrame(leftAudio))
                        listener.onMessage(ws, "X-RequestId:abc\r\nPath:turn.end\r\n\r\n{}")
                    } else {
                        listener.onMessage(ws, buildAudioFrame(rightAudio))
                        listener.onMessage(ws, "X-RequestId:abc\r\nPath:turn.end\r\n\r\n{}")
                    }
                }
            }.also { ws ->
                listener.onOpen(ws, fakeUpgradeResponse(request))
            }
        }

        val client = createTestClient(factory)
        val result = client.synthesizeAll(listOf(LanguageSplitter.TtsChunk(LanguageSplitter.VOICE_AR, longChunkText)))

        assertEquals(1, result.size)
        assertArrayEquals(leftAudio + rightAudio, result[0])
        assertTrue(seenSsmlTexts.size == 4) // 2 truncated attempts on full chunk + 2 bisected halves
    }

    @Test
    fun `failed webSocket send fails immediately and succeeds on next retry`() = runTest {
        val attempts = AtomicInteger(0)
        val expectedAudio = fakeMp3Bytes(400, marker = 0x55)

        val factory = WebSocket.Factory { request, listener ->
            val attempt = attempts.incrementAndGet()
            FakeWebSocket(
                request = request,
                acceptSend = attempt > 1
            ) { sentCount, ws ->
                if (sentCount == 2) {
                    listener.onMessage(ws, buildAudioFrame(expectedAudio))
                    listener.onMessage(ws, "X-RequestId:abc\r\nPath:turn.end\r\n\r\n{}")
                }
            }.also { ws ->
                listener.onOpen(ws, fakeUpgradeResponse(request))
            }
        }

        val client = createTestClient(factory)
        val result = client.synthesizeAll(listOf(LanguageSplitter.TtsChunk(LanguageSplitter.VOICE_FR, "Bonjour")))

        assertEquals(2, attempts.get())
        assertArrayEquals(expectedAudio, result[0])
    }

    private fun createTestClient(factory: WebSocket.Factory): EdgeTtsClient {
        return EdgeTtsClient(
            httpClient = OkHttpClient(),
            webSocketFactory = factory,
            chromiumFullVersion = EdgeTtsClient.CHROMIUM_FULL_VERSION,
            maxConcurrentConnections = 2,
            minRequestIntervalMs = 0L,
            chunkTimeoutMs = 5_000L,
            maxAttempts = 4,
            retryBaseDelayMs = 0L,
            errorCooldownMs = 0L
        )
    }

    private fun fakeMp3Bytes(size: Int, marker: Int = 0x10): ByteArray {
        val out = ByteArray(size.coerceAtLeast(4)) { marker.toByte() }
        out[0] = 0xFF.toByte()
        out[1] = 0xF3.toByte()
        out[2] = 0x48
        out[3] = 0xC4.toByte()
        return out
    }

    private fun buildAudioFrame(mp3Payload: ByteArray): ByteString {
        val headerBytes = "X-RequestId:abc\r\nContent-Type:audio/mpeg\r\nPath:audio\r\n".toByteArray(Charsets.UTF_8)
        return ByteArrayOutputStream().apply {
            write((headerBytes.size shr 8) and 0xFF)
            write(headerBytes.size and 0xFF)
            write(headerBytes)
            write(mp3Payload)
        }.toByteArray().toByteString()
    }

    private fun fakeUpgradeResponse(request: Request): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(101)
            .message("Switching Protocols")
            .build()
    }

    private class FakeWebSocket(
        private val request: Request,
        private val acceptSend: Boolean = true,
        private val onMessageSent: (String) -> Unit = {},
        private val onSent: (Int, WebSocket) -> Unit
    ) : WebSocket {
        private var sendCount = 0

        override fun request(): Request = request
        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean {
            if (!acceptSend) return false
            onMessageSent(text)
            sendCount++
            onSent(sendCount, this)
            return true
        }

        override fun send(bytes: ByteString): Boolean = acceptSend
        override fun close(code: Int, reason: String?): Boolean = true
        override fun cancel() {}
    }

    private fun assertTrue(condition: Boolean) {
        org.junit.Assert.assertTrue(condition)
    }
}
