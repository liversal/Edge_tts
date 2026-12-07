package com.liversal.edgettsmp3

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class EdgeTtsClient(
    private val httpClient: OkHttpClient = createDefaultOkHttpClient(),
    private val chromiumFullVersion: String = CHROMIUM_FULL_VERSION
) {
    private val clockSkewSeconds = AtomicLong(0L)
    private val secureRandom = SecureRandom()

    private val chromiumMajorVersion: String = chromiumFullVersion.substringBefore(".")
    private val secMsGecVersion: String = "1-$chromiumFullVersion"
    private val userAgent: String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/$chromiumMajorVersion.0.0.0 " +
            "Safari/537.36 Edg/$chromiumMajorVersion.0.0.0"

    suspend fun synthesizeAll(
        chunks: List<LanguageSplitter.TtsChunk>,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> }
    ): List<ByteArray> {
        if (chunks.isEmpty()) return emptyList()

        val semaphore = Semaphore(MAX_CONCURRENT_CONNECTIONS)
        val completedCounter = AtomicInteger(0)
        val total = chunks.size
        val sessionMuid = generateRandomMuid()

        return coroutineScope {
            chunks.mapIndexed { index, chunk ->
                async(Dispatchers.IO) {
                    // Léger décalage au démarrage pour éviter une rafale de connexions à la même milliseconde
                    if (index in 1 until MAX_CONCURRENT_CONNECTIONS) {
                        delay(STAGGER_DELAY_MS * index)
                    }
                    semaphore.withPermit {
                        val audioBytes = synthesizeChunkWithRetries(chunk, index, sessionMuid)
                        val done = completedCounter.incrementAndGet()
                        onProgress(done, total)
                        audioBytes
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun synthesizeChunkWithRetries(
        chunk: LanguageSplitter.TtsChunk,
        chunkIndex: Int,
        sessionMuid: String
    ): ByteArray {
        var lastError: Throwable? = null

        for (attempt in 1..MAX_ATTEMPTS) {
            try {
                val audioBytes = withTimeout(CHUNK_TIMEOUT_MS) {
                    synthesizeSingleChunk(chunk, sessionMuid)
                }
                if (audioBytes.isEmpty()) {
                    throw IOException("Flux audio vide reçu pour le bloc ${chunkIndex + 1}.")
                }
                return audioBytes
            } catch (e: TimeoutCancellationException) {
                lastError = IOException(
                    "Délai d'attente dépassé (${CHUNK_TIMEOUT_MS / 1000} s) pour le bloc ${chunkIndex + 1}.",
                    e
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
            }

            if (attempt < MAX_ATTEMPTS) {
                delay(RETRY_BASE_DELAY_MS * attempt)
            }
        }

        throw IOException(
            "Échec de la synthèse du bloc ${chunkIndex + 1} après $MAX_ATTEMPTS tentatives : ${lastError?.message ?: "erreur inconnue"}",
            lastError
        )
    }

    private suspend fun synthesizeSingleChunk(
        chunk: LanguageSplitter.TtsChunk,
        sessionMuid: String
    ): ByteArray {
        val connectionId = randomUuidNoDashes()
        val requestId = randomUuidNoDashes()
        val secMsGec = generateSecMsGec(
            utcEpochSeconds = System.currentTimeMillis() / 1000L,
            skewSeconds = clockSkewSeconds.get()
        )
        val url = buildWebSocketUrl(
            secMsGec = secMsGec,
            connectionId = connectionId,
            secMsGecVersion = secMsGecVersion
        )

        val request = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", ORIGIN)
            .header("User-Agent", userAgent)
            .header("Accept-Encoding", "gzip, deflate, br, zstd")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", "muid=$sessionMuid;")
            .build()

        val deferred = CompletableDeferred<ByteArray>()
        val audioOutput = ByteArrayOutputStream()

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                try {
                    val adjustedDate = Date(System.currentTimeMillis() + clockSkewSeconds.get() * 1000L)
                    val timestamp = formatEdgeTimestamp(adjustedDate)
                    webSocket.send(buildSpeechConfigMessage(timestamp))
                    webSocket.send(
                        buildSsmlMessage(
                            requestId = requestId,
                            timestamp = timestamp,
                            voice = chunk.voice,
                            text = chunk.text
                        )
                    )
                } catch (t: Throwable) {
                    deferred.completeExceptionally(t)
                    webSocket.cancel()
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                try {
                    val payload = extractAudioPayload(bytes.toByteArray())
                    if (payload != null && payload.isNotEmpty()) {
                        audioOutput.write(payload)
                    }
                } catch (t: Throwable) {
                    deferred.completeExceptionally(t)
                    webSocket.cancel()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    deferred.complete(audioOutput.toByteArray())
                    webSocket.close(1000, "Done")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (!deferred.isCompleted) {
                    val bytes = audioOutput.toByteArray()
                    if (bytes.isNotEmpty()) {
                        deferred.complete(bytes)
                    } else {
                        deferred.completeExceptionally(
                            IOException("Connexion WebSocket fermée prématurément ($code: $reason).")
                        )
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!deferred.isCompleted) {
                    val bytes = audioOutput.toByteArray()
                    if (bytes.isNotEmpty()) {
                        deferred.complete(bytes)
                    } else {
                        deferred.completeExceptionally(
                            IOException("Connexion WebSocket fermée sans données audio ($code: $reason).")
                        )
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val statusCode = response?.code
                val serverDate = response?.header("Date")
                if (statusCode == 403) {
                    adjustClockSkewFromHttpDate(serverDate)?.let { newSkew ->
                        clockSkewSeconds.set(newSkew)
                    }
                }
                val bodySnippet = runCatching {
                    response?.body?.string()?.trim()?.take(180)
                }.getOrNull().orEmpty()

                val message = if (statusCode != null) {
                    "Erreur HTTP $statusCode (ver=$secMsGecVersion, date=${serverDate ?: "absente"}, skew=${clockSkewSeconds.get()}s) : ${t.message ?: response.message}" +
                        if (bodySnippet.isNotEmpty()) " | body=$bodySnippet" else ""
                } else {
                    "Erreur réseau WebSocket Edge TTS : ${t.message ?: t.javaClass.simpleName}"
                }
                deferred.completeExceptionally(IOException(message, t))
            }
        }

        val webSocket = httpClient.newWebSocket(request, listener)
        try {
            return deferred.await()
        } catch (t: Throwable) {
            webSocket.cancel()
            throw t
        }
    }

    private fun generateRandomMuid(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        val sb = StringBuilder(32)
        for (b in bytes) {
            sb.append(String.format(Locale.US, "%02X", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    private fun randomUuidNoDashes(): String {
        return UUID.randomUUID().toString().replace("-", "")
    }

    companion object {
        const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"

        // À aligner avec edge_tts.constants.CHROMIUM_FULL_VERSION si Microsoft retire cette version
        const val CHROMIUM_FULL_VERSION = "143.0.3650.75"
        const val CHROMIUM_MAJOR_VERSION = "143"
        const val SEC_MS_GEC_VERSION = "1-$CHROMIUM_FULL_VERSION"
        const val ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/$CHROMIUM_MAJOR_VERSION.0.0.0 " +
                "Safari/537.36 Edg/$CHROMIUM_MAJOR_VERSION.0.0.0"

        const val OUTPUT_FORMAT = "audio-24khz-48kbitrate-mono-mp3"
        const val WSS_BASE_URL =
            "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"

        const val MAX_CONCURRENT_CONNECTIONS = 3
        const val STAGGER_DELAY_MS = 250L
        const val CHUNK_TIMEOUT_MS = 45_000L
        const val MAX_ATTEMPTS = 4
        const val RETRY_BASE_DELAY_MS = 1_500L

        private const val WIN_EPOCH_SECONDS = 11_644_473_600L
        private const val FIVE_MINUTES_SECONDS = 300L
        private const val TICKS_PER_SECOND = 10_000_000L

        fun createDefaultOkHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .protocols(listOf(Protocol.HTTP_1_1))
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        fun generateSecMsGec(
            utcEpochSeconds: Long,
            skewSeconds: Long = 0L
        ): String {
            val fileTimeSeconds = utcEpochSeconds + skewSeconds + WIN_EPOCH_SECONDS
            val roundedSeconds = Math.floorDiv(fileTimeSeconds, FIVE_MINUTES_SECONDS) * FIVE_MINUTES_SECONDS
            val ticks = roundedSeconds * TICKS_PER_SECOND
            val raw = "$ticks$TRUSTED_CLIENT_TOKEN"
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray(Charsets.US_ASCII))
            val hex = StringBuilder(digest.size * 2)
            for (byte in digest) {
                hex.append(String.format(Locale.US, "%02X", byte.toInt() and 0xFF))
            }
            return hex.toString()
        }

        fun adjustClockSkewFromHttpDate(
            dateHeader: String?,
            localEpochSeconds: Long = System.currentTimeMillis() / 1000L
        ): Long? {
            if (dateHeader.isNullOrBlank()) return null
            val trimmed = dateHeader.trim()
            val serverEpochSeconds = try {
                ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond()
            } catch (_: Throwable) {
                try {
                    val sdf = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("GMT")
                    }
                    val parsed = sdf.parse(trimmed) ?: return null
                    parsed.time / 1000L
                } catch (_: Throwable) {
                    return null
                }
            }
            return serverEpochSeconds - localEpochSeconds
        }

        fun buildWebSocketUrl(
            secMsGec: String,
            connectionId: String,
            secMsGecVersion: String = SEC_MS_GEC_VERSION
        ): String {
            return "$WSS_BASE_URL" +
                "?TrustedClientToken=$TRUSTED_CLIENT_TOKEN" +
                "&ConnectionId=$connectionId" +
                "&Sec-MS-GEC=$secMsGec" +
                "&Sec-MS-GEC-Version=$secMsGecVersion"
        }

        fun escapeXmlForSsml(rawText: String): String {
            val cleaned = StringBuilder(rawText.length)
            for (ch in rawText) {
                val code = ch.code
                val isInvalidXmlControl =
                    (code in 0x00..0x08) ||
                        code == 0x0B ||
                        code == 0x0C ||
                        (code in 0x0E..0x1F)
                if (!isInvalidXmlControl) {
                    cleaned.append(ch)
                }
            }
            return cleaned.toString()
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;")
        }

        fun formatEdgeTimestamp(date: Date = Date()): String {
            val sdf = SimpleDateFormat(
                "EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'",
                Locale.US
            )
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            return sdf.format(date)
        }

        fun buildSpeechConfigMessage(timestamp: String): String {
            return "X-Timestamp:$timestamp\r\n" +
                "Content-Type:application/json; charset=utf-8\r\n" +
                "Path:speech.config\r\n\r\n" +
                "{\"context\":{\"synthesis\":{\"audio\":{" +
                "\"metadataoptions\":{\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"}," +
                "\"outputFormat\":\"$OUTPUT_FORMAT\"" +
                "}}}}\r\n"
        }

        fun buildSsmlMessage(
            requestId: String,
            timestamp: String,
            voice: String,
            text: String
        ): String {
            val escapedText = escapeXmlForSsml(text)
            val safeVoice = escapeXmlForSsml(voice)
            return "X-RequestId:$requestId\r\n" +
                "Content-Type:application/ssml+xml\r\n" +
                "X-Timestamp:${timestamp}Z\r\n" +
                "Path:ssml\r\n\r\n" +
                "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
                "<voice name='$safeVoice'><prosody pitch='+0Hz' rate='+0%' volume='+0%'>$escapedText</prosody></voice>" +
                "</speak>"
        }

        fun extractAudioPayload(frame: ByteArray): ByteArray? {
            if (frame.size < 2) return null
            val headerLength = ((frame[0].toInt() and 0xFF) shl 8) or (frame[1].toInt() and 0xFF)
            val payloadOffset = 2 + headerLength
            if (payloadOffset > frame.size) return null

            val header = String(frame, 2, headerLength, Charsets.UTF_8)
            val isAudioPath = header.lineSequence().any { line ->
                line.trim().equals("Path:audio", ignoreCase = true)
            }
            if (!isAudioPath) return null

            return if (payloadOffset < frame.size) {
                frame.copyOfRange(payloadOffset, frame.size)
            } else {
                ByteArray(0)
            }
        }
    }
}
