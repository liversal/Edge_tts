package com.liversal.edgettsmp3

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class EdgeTtsClient internal constructor(
    private val httpClient: OkHttpClient,
    private val webSocketFactory: WebSocket.Factory,
    private val chromiumFullVersion: String,
    private val maxConcurrentConnections: Int,
    private val minRequestIntervalMs: Long,
    private val chunkTimeoutMs: Long,
    private val maxAttempts: Int,
    private val retryBaseDelayMs: Long,
    private val errorCooldownMs: Long
) {
    constructor(
        httpClient: OkHttpClient = createDefaultOkHttpClient(),
        chromiumFullVersion: String = CHROMIUM_FULL_VERSION
    ) : this(
        httpClient = httpClient,
        webSocketFactory = httpClient,
        chromiumFullVersion = chromiumFullVersion,
        maxConcurrentConnections = MAX_CONCURRENT_CONNECTIONS,
        minRequestIntervalMs = MIN_REQUEST_INTERVAL_MS,
        chunkTimeoutMs = CHUNK_TIMEOUT_MS,
        maxAttempts = MAX_ATTEMPTS,
        retryBaseDelayMs = RETRY_BASE_DELAY_MS,
        errorCooldownMs = ERROR_COOLDOWN_MS
    )

    private class TruncatedAudioException(message: String) : IOException(message)

    private val clockSkewSeconds = AtomicLong(0L)
    private val secureRandom = SecureRandom()
    private val pacingMutex = Mutex()
    private var nextAllowedRequestAtMs = 0L

    private val chromiumMajorVersion: String = chromiumFullVersion.substringBefore(".")
    private val secMsGecVersion: String = "2-$chromiumFullVersion"
    private val userAgent: String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/$chromiumMajorVersion.0.0.0 " +
            "Safari/537.36 Edg/$chromiumMajorVersion.0.0.0"

    suspend fun synthesizeAll(
        chunks: List<LanguageSplitter.TtsChunk>,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> }
    ): List<ByteArray> {
        if (chunks.isEmpty()) return emptyList()

        val semaphore = Semaphore(maxConcurrentConnections)
        val completedCounter = AtomicInteger(0)
        val total = chunks.size
        val sessionMuid = generateRandomMuid()

        return coroutineScope {
            chunks.mapIndexed { index, chunk ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val audioBytes = synthesizeChunkResilient(
                            chunk = chunk,
                            chunkIndex = index,
                            sessionMuid = sessionMuid,
                            splitDepth = 0
                        )
                        val done = completedCounter.incrementAndGet()
                        onProgress(done, total)
                        audioBytes
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun awaitRequestSlot() {
        if (minRequestIntervalMs <= 0L && errorCooldownMs <= 0L) return
        val waitMs = pacingMutex.withLock {
            val now = System.currentTimeMillis()
            val scheduledAt = maxOf(now, nextAllowedRequestAtMs)
            nextAllowedRequestAtMs = scheduledAt + minRequestIntervalMs
            scheduledAt - now
        }
        if (waitMs > 0L) {
            delay(waitMs)
        }
    }

    private suspend fun applyErrorCooldown(extraMs: Long = errorCooldownMs) {
        if (extraMs <= 0L) return
        pacingMutex.withLock {
            val target = System.currentTimeMillis() + extraMs
            if (target > nextAllowedRequestAtMs) {
                nextAllowedRequestAtMs = target
            }
        }
    }

    private suspend fun synthesizeChunkResilient(
        chunk: LanguageSplitter.TtsChunk,
        chunkIndex: Int,
        sessionMuid: String,
        splitDepth: Int
    ): ByteArray {
        var lastError: Throwable? = null
        var currentMuid = sessionMuid
        var consecutiveTruncationErrors = 0

        for (attempt in 1..maxAttempts) {
            try {
                awaitRequestSlot()
                val audioBytes = withTimeout(chunkTimeoutMs) {
                    synthesizeSingleChunk(chunk, currentMuid)
                }
                validateAudioCompleteness(chunk.text, audioBytes, chunkIndex)
                return audioBytes
            } catch (e: TruncatedAudioException) {
                lastError = e
                consecutiveTruncationErrors++
                applyErrorCooldown()
                currentMuid = generateRandomMuid()

                if (consecutiveTruncationErrors >= 2 && splitDepth < MAX_BISECT_DEPTH) {
                    val halves = splitChunkInHalf(chunk)
                    if (halves != null) {
                        val firstAudio = synthesizeChunkResilient(
                            chunk = halves.first,
                            chunkIndex = chunkIndex,
                            sessionMuid = currentMuid,
                            splitDepth = splitDepth + 1
                        )
                        val secondAudio = synthesizeChunkResilient(
                            chunk = halves.second,
                            chunkIndex = chunkIndex,
                            sessionMuid = currentMuid,
                            splitDepth = splitDepth + 1
                        )
                        return concatByteArrays(firstAudio, secondAudio)
                    }
                }
            } catch (e: TimeoutCancellationException) {
                lastError = IOException(
                    "Délai d'attente dépassé (${chunkTimeoutMs / 1000} s) pour le bloc ${chunkIndex + 1}.",
                    e
                )
                applyErrorCooldown()
                currentMuid = generateRandomMuid()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                applyErrorCooldown()
                currentMuid = generateRandomMuid()
            }

            // Si un gros bloc échoue de façon répétée, tenter un découpage automatique en 2 sous-blocs.
            if (attempt == BISECT_AFTER_ATTEMPT && splitDepth < MAX_BISECT_DEPTH) {
                val halves = splitChunkInHalf(chunk)
                if (halves != null) {
                    val firstAudio = synthesizeChunkResilient(
                        chunk = halves.first,
                        chunkIndex = chunkIndex,
                        sessionMuid = currentMuid,
                        splitDepth = splitDepth + 1
                    )
                    val secondAudio = synthesizeChunkResilient(
                        chunk = halves.second,
                        chunkIndex = chunkIndex,
                        sessionMuid = currentMuid,
                        splitDepth = splitDepth + 1
                    )
                    return concatByteArrays(firstAudio, secondAudio)
                }
            }

            if (attempt < maxAttempts && retryBaseDelayMs > 0L) {
                val exponentialDelay = (retryBaseDelayMs * (1L shl (attempt - 1).coerceAtMost(4)))
                    .coerceAtMost(MAX_RETRY_DELAY_MS)
                val jitter = secureRandom.nextInt(RETRY_JITTER_MS).toLong()
                delay(exponentialDelay + jitter)
            }
        }

        throw IOException(
            "Échec de la synthèse du bloc ${chunkIndex + 1} après $maxAttempts tentatives : ${lastError?.message ?: "erreur inconnue"}",
            lastError
        )
    }

    private fun validateAudioCompleteness(
        chunkText: String,
        audioBytes: ByteArray,
        chunkIndex: Int
    ) {
        if (audioBytes.isEmpty()) {
            throw TruncatedAudioException("Flux audio vide reçu pour le bloc ${chunkIndex + 1}.")
        }
        if (!hasValidMp3AudioFrame(audioBytes)) {
            throw TruncatedAudioException(
                "Flux MP3 invalide ou corrompu reçu pour le bloc ${chunkIndex + 1} (${audioBytes.size} octets)."
            )
        }
        val baseChars = countBaseSpeakableChars(chunkText)
        if (baseChars >= MIN_CHARS_FOR_DURATION_CHECK) {
            val minExpectedBytes = baseChars * MIN_BYTES_PER_BASE_CHAR
            if (audioBytes.size < minExpectedBytes) {
                throw TruncatedAudioException(
                    "Flux audio anormalement court pour le bloc ${chunkIndex + 1} " +
                        "(${audioBytes.size} octets reçus pour $baseChars caractères prononçables)."
                )
            }
        }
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
        val audioLock = Any()
        val turnEndReceived = AtomicBoolean(false)

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                try {
                    val adjustedDate = Date(System.currentTimeMillis() + clockSkewSeconds.get() * 1000L)
                    val timestamp = formatEdgeTimestamp(adjustedDate)
                    val configSent = webSocket.send(buildSpeechConfigMessage(timestamp))
                    if (!configSent) {
                        throw IOException("Impossible d'envoyer la configuration speech.config sur le WebSocket.")
                    }
                    val ssmlSent = webSocket.send(
                        buildSsmlMessage(
                            requestId = requestId,
                            timestamp = timestamp,
                            voice = chunk.voice,
                            text = chunk.text
                        )
                    )
                    if (!ssmlSent) {
                        throw IOException("Impossible d'envoyer le message SSML sur le WebSocket.")
                    }
                } catch (t: Throwable) {
                    deferred.completeExceptionally(t)
                    webSocket.cancel()
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                try {
                    val payload = extractAudioPayload(bytes.toByteArray())
                    if (payload != null && payload.isNotEmpty()) {
                        synchronized(audioLock) {
                            audioOutput.write(payload)
                        }
                    }
                } catch (t: Throwable) {
                    deferred.completeExceptionally(t)
                    webSocket.cancel()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (isTurnEndMessage(text)) {
                    turnEndReceived.set(true)
                    val resultBytes = synchronized(audioLock) { audioOutput.toByteArray() }
                    deferred.complete(resultBytes)
                    webSocket.close(1000, "Done")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (!deferred.isCompleted && !turnEndReceived.get()) {
                    val receivedBytes = synchronized(audioLock) { audioOutput.size() }
                    deferred.completeExceptionally(
                        TruncatedAudioException(
                            "Connexion WebSocket fermée avant Path:turn.end ($code: $reason, $receivedBytes octets reçus)."
                        )
                    )
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!deferred.isCompleted && !turnEndReceived.get()) {
                    val receivedBytes = synchronized(audioLock) { audioOutput.size() }
                    deferred.completeExceptionally(
                        TruncatedAudioException(
                            "Connexion WebSocket fermée sans confirmation Path:turn.end ($code: $reason, $receivedBytes octets reçus)."
                        )
                    )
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

        val webSocket = webSocketFactory.newWebSocket(request, listener)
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
        return bytesToUpperHex(bytes)
    }

    private fun randomUuidNoDashes(): String {
        return UUID.randomUUID().toString().replace("-", "")
    }

    companion object {
        const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        const val CHROMIUM_FULL_VERSION = "143.0.3650.75"
        const val CHROMIUM_MAJOR_VERSION = "143"
        const val SEC_MS_GEC_VERSION = "2-$CHROMIUM_FULL_VERSION"
        const val ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/$CHROMIUM_MAJOR_VERSION.0.0.0 " +
                "Safari/537.36 Edg/$CHROMIUM_MAJOR_VERSION.0.0.0"

        const val OUTPUT_FORMAT = "audio-24khz-48kbitrate-mono-mp3"
        const val WSS_BASE_URL =
            "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"

        const val MAX_CONCURRENT_CONNECTIONS = 5
        const val MIN_REQUEST_INTERVAL_MS = 60L
        const val ERROR_COOLDOWN_MS = 600L
        const val CHUNK_TIMEOUT_MS = 45_000L
        const val MAX_ATTEMPTS = 6
        const val RETRY_BASE_DELAY_MS = 500L
        const val MAX_RETRY_DELAY_MS = 8_000L
        private const val RETRY_JITTER_MS = 250
        private const val BISECT_AFTER_ATTEMPT = 2
        private const val MAX_BISECT_DEPTH = 3

        internal const val MIN_CHARS_FOR_DURATION_CHECK = 80
        internal const val MIN_BYTES_PER_BASE_CHAR = 60

        private const val WIN_EPOCH_SECONDS = 11_644_473_600L
        private const val FIVE_MINUTES_SECONDS = 300L
        private const val TICKS_PER_SECOND = 10_000_000L

        // Constantes DRM v2 (portage exact de edge_tts 7.4.2)
        private val SHA256_INITIAL = intArrayOf(
            0x6A09E667, 0xBB67AE85.toInt(), 0x3C6EF372, 0xA54FF53A.toInt(),
            0x510E527F, 0x9B05688C.toInt(), 0x1F83D9AB, 0x5BE0CD19
        )

        private val SHA256_STATE = intArrayOf(
            0xFD9FBEA2.toInt(), 0x91243CE7.toInt(), 0xBE499094.toInt(), 0xCD2E1E0A.toInt(),
            0x6C006F49, 0x04BD35AB, 0xFEB0A7E4.toInt(), 0x03EFFBD2
        )

        private val SHA256_SCHEDULE = intArrayOf(
            0xEB24BF9E.toInt(), 0x1558691F, 0xA0C09EE2.toInt(), 0x0CFA32BA,
            0xA622EE8C.toInt(), 0xD1DD9491.toInt(), 0xC0DD25A0.toInt(), 0xF9E70AB6.toInt(),
            0xF0C31573.toInt(), 0x7058CE4E, 0x7188E606, 0x00E5AB33,
            0xD258B060.toInt(), 0x72766564
        )

        private val SHA256_ROUND_CONSTANTS = intArrayOf(
            0x428A2F98, 0x71374491, 0xB5C0FBCF.toInt(), 0xE9B5DBA5.toInt(),
            0x3956C25B, 0x59F111F1, 0x923F82A4.toInt(), 0xAB1C5ED5.toInt(),
            0xD807AA98.toInt(), 0x12835B01, 0x243185BE, 0x550C7DC3,
            0x72BE5D74, 0x80DEB1FE.toInt(), 0x9BDC06A7.toInt(), 0xC19BF174.toInt(),
            0xE49B69C1.toInt(), 0xEFBE4786.toInt(), 0x0FC19DC6, 0x240CA1CC,
            0x2DE92C6F, 0x4A7484AA, 0x5CB0A9DC, 0x76F988DA,
            0x983E5152.toInt(), 0xA831C66D.toInt(), 0xB00327C8.toInt(), 0xBF597FC7.toInt(),
            0xC6E00BF3.toInt(), 0xD5A79147.toInt(), 0x06CA6351, 0x14292967,
            0x27B70A85, 0x2E1B2138, 0x4D2C6DFC, 0x53380D13,
            0x650A7354, 0x766A0ABB, 0x81C2C92E.toInt(), 0x92722C85.toInt(),
            0xA2BFE8A1.toInt(), 0xA81A664B.toInt(), 0xC24B8B70.toInt(), 0xC76C51A3.toInt(),
            0xD192E819.toInt(), 0xD6990624.toInt(), 0xF40E3585.toInt(), 0x106AA070,
            0x19A4C116, 0x1E376C08, 0x2748774C, 0x34B0BCB5,
            0x391C0CB3, 0x4ED8AA4A, 0x5B9CCA4F, 0x682E6FF3,
            0x748F82EE, 0x78A5636F, 0x84C87814.toInt(), 0x8CC70208.toInt(),
            0x90BEFFFA.toInt(), 0xA4506CEB.toInt(), 0xBEF9A3F7.toInt(), 0xC67178F2.toInt()
        )

        private const val SHA256_ADJUSTMENT = 0xC9DC06A7.toInt()
        private val SHA256_BLOCK_CONSTANTS = SHA256_ROUND_CONSTANTS.copyOf().apply {
            this[14] = SHA256_ADJUSTMENT
        }

        private const val SHA256_SIGMA0_ADJUSTMENT = 0x059C0B80
        private const val SHA256_SIGMA1_ADJUSTMENT = 0x000B92C0

        private val CS64_COEFF_A = intArrayOf(
            0xE82E91B1.toInt(), 0x44DE24C6, 0x3BEB65BC, 0xC89C5933.toInt(),
            0x8D1EC211.toInt(), 0x314EF5D5, 0xE92491B1.toInt(), 0xF0A5B9D5.toInt(),
            0x06064CF3, 0xDA79FA60.toInt(), 0xBED20560.toInt(), 0x89F9C9F8.toInt(),
            0x35FA38C6, 0xCB49E3C6.toInt()
        )

        private val CS64_COEFF_B = intArrayOf(
            0xB32700D0.toInt(), 0x88DFF51D.toInt(), 0x29514038, 0xB328CBDF.toInt(),
            0xD405B4D5.toInt(), 0x26E55F3C, 0x607801C6, 0x82B2C1FB.toInt(),
            0xFA51A3DA.toInt(), 0x207CC464, 0x3C3C74F3, 0xD2D14B61.toInt(),
            0xBB04A2C1.toInt(), 0xC5626167.toInt()
        )

        private const val CS64_FACTOR = 0x82893933.toInt()
        private const val CS64_ADJUSTMENT0 = 0xF2F90B1A.toInt()
        private const val CS64_ADJUSTMENT1 = 0x0B1A0000

        private val HEX_CHARS = "0123456789ABCDEF".toCharArray()

        fun createDefaultOkHttpClient(): OkHttpClient {
            val dispatcher = Dispatcher().apply {
                maxRequests = 16
                maxRequestsPerHost = 8
            }
            return OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .protocols(listOf(Protocol.HTTP_1_1))
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .pingInterval(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        private fun bytesToUpperHex(bytes: ByteArray): String {
            val out = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                out.append(HEX_CHARS[v ushr 4])
                out.append(HEX_CHARS[v and 0x0F])
            }
            return out.toString()
        }

        private fun rotr(x: Int, n: Int): Int = (x ushr n) or (x shl (32 - n))

        private fun rol16(value: Int): Int = (value shl 16) or (value ushr 16)

        private fun sigma0(x: Int): Int = rotr(x, 7) xor rotr(x, 18) xor (x ushr 3)

        private fun sigma1(x: Int): Int = rotr(x, 17) xor rotr(x, 19) xor (x ushr 10)

        private fun expandSha256Schedule(words: IntArray, firstWord: Int = 16) {
            for (index in firstWord until 64) {
                words[index] = sigma1(words[index - 2]) +
                    words[index - 7] +
                    sigma0(words[index - 15]) +
                    words[index - 16]
            }
        }

        private fun sha256Rounds(state: IntArray, words: IntArray, firstRound: Int = 0): IntArray {
            var a = state[0]
            var b = state[1]
            var c = state[2]
            var d = state[3]
            var e = state[4]
            var f = state[5]
            var g = state[6]
            var h = state[7]

            val constants = if (firstRound == 14) SHA256_BLOCK_CONSTANTS else SHA256_ROUND_CONSTANTS

            for (index in firstRound until 64) {
                val s1 = rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)
                val ch = g xor (e and (f xor g))
                val t1 = h + s1 + ch + constants[index] + words[index]
                val s0 = rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)
                val maj = (a and b) or (c and (a or b))
                val t2 = s0 + maj

                h = g
                g = f
                f = e
                e = d + t1
                d = c
                c = b
                b = a
                a = t1 + t2
            }

            return intArrayOf(a, b, c, d, e, f, g, h)
        }

        private fun sha256Init(prefix7: ByteArray): IntArray {
            val words = IntArray(64)
            words[14] = ((prefix7[0].toInt() and 0xFF) shl 16) or
                ((prefix7[1].toInt() and 0xFF) shl 8) or
                (prefix7[2].toInt() and 0xFF)
            words[15] = ((prefix7[3].toInt() and 0xFF) shl 24) or
                ((prefix7[4].toInt() and 0xFF) shl 16) or
                ((prefix7[5].toInt() and 0xFF) shl 8) or
                (prefix7[6].toInt() and 0xFF)

            for (index in 16 until 30) {
                var value = SHA256_SCHEDULE[index - 16]
                if (index - 2 >= 14) {
                    val s1 = sigma1(words[index - 2])
                    value += if (index == 16) (s1 xor SHA256_SIGMA1_ADJUSTMENT) else s1
                }
                if (index - 7 >= 14) {
                    value += words[index - 7]
                }
                if (index - 15 >= 14) {
                    val s0 = sigma0(words[index - 15])
                    value += if (index == 29) (s0 xor SHA256_SIGMA0_ADJUSTMENT) else s0
                }
                words[index] = value
            }

            words[30] = sigma1(words[28]) +
                words[23] +
                sigma0(words[15]) +
                words[14] +
                SHA256_ADJUSTMENT -
                SHA256_ROUND_CONSTANTS[14]

            expandSha256Schedule(words, 31)
            val working = sha256Rounds(SHA256_STATE, words, 14)
            return IntArray(8) { i -> SHA256_INITIAL[i] + working[i] }
        }

        private fun customSha256Digest(data: ByteArray): ByteArray {
            require(data.size >= 7) { "Token salt must contain at least seven bytes" }

            val length = 57 + data.size
            val zeroPadLen = ((55 - length) % 64 + 64) % 64
            val tailLen = data.size - 7
            val padded = ByteArray(tailLen + 1 + zeroPadLen + 8)

            System.arraycopy(data, 7, padded, 0, tailLen)
            padded[tailLen] = 0x80.toByte()

            val bitLength = length.toLong() * 8L
            val lenPos = padded.size - 8
            for (i in 0 until 8) {
                padded[lenPos + i] = (bitLength ushr (56 - i * 8)).toByte()
            }

            var state = sha256Init(data.copyOfRange(0, 7))
            val words = IntArray(64)

            var offset = 0
            while (offset < padded.size) {
                for (i in 0 until 16) {
                    val p = offset + i * 4
                    words[i] = ((padded[p].toInt() and 0xFF) shl 24) or
                        ((padded[p + 1].toInt() and 0xFF) shl 16) or
                        ((padded[p + 2].toInt() and 0xFF) shl 8) or
                        (padded[p + 3].toInt() and 0xFF)
                }
                expandSha256Schedule(words, 16)
                val working = sha256Rounds(state, words, 0)
                state = IntArray(8) { i -> state[i] + working[i] }
                offset += 64
            }

            val out = ByteArray(32)
            for (i in 0 until 8) {
                val w = state[i]
                out[i * 4] = (w ushr 24).toByte()
                out[i * 4 + 1] = (w ushr 16).toByte()
                out[i * 4 + 2] = (w ushr 8).toByte()
                out[i * 4 + 3] = w.toByte()
            }
            return out
        }

        private fun wordsLe4Even(data: ByteArray): IntArray {
            if (data.isEmpty()) return IntArray(0)
            val padLen = (4 - (data.size % 4)) % 4
            val padded = ByteArray(data.size + padLen)
            System.arraycopy(data, 0, padded, 0, data.size)

            val rawCount = padded.size / 4
            val finalCount = if (rawCount % 2 == 1) rawCount + 1 else rawCount
            val words = IntArray(finalCount)
            for (i in 0 until rawCount) {
                val p = i * 4
                words[i] = (padded[p].toInt() and 0xFF) or
                    ((padded[p + 1].toInt() and 0xFF) shl 8) or
                    ((padded[p + 2].toInt() and 0xFF) shl 16) or
                    ((padded[p + 3].toInt() and 0xFF) shl 24)
            }
            return words
        }

        private fun cs64Digest(data: ByteArray, digest: ByteArray): ByteArray {
            var keyA = (digest[0].toInt() and 0xFF) or
                ((digest[1].toInt() and 0xFF) shl 8) or
                ((digest[2].toInt() and 0xFF) shl 16) or
                ((digest[3].toInt() and 0xFF) shl 24)
            var keyB = (digest[4].toInt() and 0xFF) or
                ((digest[5].toInt() and 0xFF) shl 8) or
                ((digest[6].toInt() and 0xFF) shl 16) or
                ((digest[7].toInt() and 0xFF) shl 24)

            keyA = keyA or 1
            keyB = keyB or 1

            val factor0 = keyA * CS64_FACTOR
            val factor1 = keyB * CS64_FACTOR

            val prefixed = ByteArray(1 + data.size)
            System.arraycopy(data, 0, prefixed, 1, data.size)
            val extraWords = wordsLe4Even(prefixed)

            val totalTerms = CS64_COEFF_A.size + extraWords.size
            val terms = IntArray(totalTerms)
            val offsets = IntArray(totalTerms)

            for (i in CS64_COEFF_A.indices) {
                terms[i] = CS64_COEFF_A[i] * if (i % 2 == 0) factor0 else factor1
                offsets[i] = CS64_COEFF_B[i]
            }

            for (i in extraWords.indices) {
                val word = extraWords[i]
                var term = word * if (i % 2 == 0) keyA else keyB
                var off = rol16(word) * if (i % 2 == 0) 0xEF0569FB.toInt() else 0xC31713DB.toInt()
                if (i == 0) {
                    term += CS64_ADJUSTMENT0 * factor0
                    off += CS64_ADJUSTMENT1
                }
                terms[CS64_COEFF_A.size + i] = term
                offsets[CS64_COEFF_A.size + i] = off
            }

            var swapAcc = 0
            var swapLast = 0
            var state = 0
            var acc = 0

            var index = 0
            while (index < totalTerms) {
                val x = terms[index]
                val y = terms[index + 1]

                var t = rol16(offsets[index] + x)
                var q = t * 0x76F50F34
                swapAcc += rol16(q) * 0xC3EFEA97.toInt() + q

                t = rol16(offsets[index + 1] + y)
                q = t * 0x1881CE3C
                swapLast = rol16(q) * 0x35BD1EC9 + q
                swapAcc += swapLast

                state = state * keyA + x
                state = rol16(state) * 0xCF98B111.toInt()
                state = rol16(state) * 0x87085B9F.toInt()
                state = rol16(state) * 0x12CEB96D
                state = rol16(state) * 0x257E1D83
                acc += state

                t = state * keyB + y
                t = rol16(t) * 0xA27416F5.toInt()
                t = rol16(t) * 0xD38396FF.toInt()
                state = rol16(rol16(t) * 0x7C932B89) * 0xBFA49F69.toInt()
                acc += state

                index += 2
            }

            val word0 = swapLast xor state
            val word1 = swapAcc xor acc

            return byteArrayOf(
                word0.toByte(),
                (word0 ushr 8).toByte(),
                (word0 ushr 16).toByte(),
                (word0 ushr 24).toByte(),
                word1.toByte(),
                (word1 ushr 8).toByte(),
                (word1 ushr 16).toByte(),
                (word1 ushr 24).toByte()
            )
        }

        /**
         * Génère le jeton Sec-MS-GEC v2 au format "<16 hex CS64>-<64 hex SHA256>".
         */
        fun generateSecMsGec(
            utcEpochSeconds: Long,
            skewSeconds: Long = 0L
        ): String {
            val fileTimeSeconds = utcEpochSeconds + skewSeconds + WIN_EPOCH_SECONDS
            val roundedSeconds = Math.floorDiv(fileTimeSeconds, FIVE_MINUTES_SECONDS) * FIVE_MINUTES_SECONDS
            val ticks = roundedSeconds * TICKS_PER_SECOND
            val raw = "$ticks$TRUSTED_CLIENT_TOKEN".toByteArray(Charsets.US_ASCII)
            val digest = customSha256Digest(raw)
            val cs64 = cs64Digest(raw, digest)
            return "${bytesToUpperHex(cs64)}-${bytesToUpperHex(digest)}"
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
            val out = StringBuilder(rawText.length + 16)
            for (ch in rawText) {
                val code = ch.code
                val isInvalidXmlControl =
                    (code in 0x00..0x08) ||
                        code == 0x0B ||
                        code == 0x0C ||
                        (code in 0x0E..0x1F) ||
                        code == 0xFEFF
                if (isInvalidXmlControl) continue
                when (ch) {
                    '&' -> out.append("&amp;")
                    '<' -> out.append("&lt;")
                    '>' -> out.append("&gt;")
                    '"' -> out.append("&quot;")
                    '\'' -> out.append("&apos;")
                    else -> out.append(ch)
                }
            }
            return out.toString()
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

        internal fun isTurnEndMessage(message: String): Boolean {
            val headerSection = message.substringBefore("\r\n\r\n")
            return headerSection.lineSequence().any { line ->
                line.trim().equals("Path:turn.end", ignoreCase = true)
            }
        }

        internal fun hasValidMp3AudioFrame(bytes: ByteArray): Boolean {
            if (bytes.size < 4) return false
            val limit = minOf(bytes.size - 3, 4096)
            for (i in 0 until limit) {
                val b0 = bytes[i].toInt() and 0xFF
                val b1 = bytes[i + 1].toInt() and 0xFF
                val b2 = bytes[i + 2].toInt() and 0xFF
                if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) {
                    val version = (b1 ushr 3) and 0x03
                    val layer = (b1 ushr 1) and 0x03
                    val bitrateIdx = (b2 ushr 4) and 0x0F
                    val sampleRateIdx = (b2 ushr 2) and 0x03
                    if (version != 1 && layer != 0 && bitrateIdx != 0x0F && sampleRateIdx != 0x03) {
                        return true
                    }
                }
            }
            return false
        }

        internal fun countBaseSpeakableChars(text: String): Int {
            var count = 0
            for (ch in text) {
                if (ch == '\u0640') continue // Tatweel arabe non prononcé
                val type = Character.getType(ch)
                if (type == Character.NON_SPACING_MARK.toInt() ||
                    type == Character.COMBINING_SPACING_MARK.toInt() ||
                    type == Character.ENCLOSING_MARK.toInt()
                ) {
                    continue
                }
                if (ch.isLetterOrDigit()) {
                    count++
                }
            }
            return count
        }

        internal fun splitChunkInHalf(
            chunk: LanguageSplitter.TtsChunk
        ): Pair<LanguageSplitter.TtsChunk, LanguageSplitter.TtsChunk>? {
            val text = chunk.text.trim()
            if (text.length < 4) return null
            val mid = text.length / 2

            fun findBestSplit(predicate: (Int) -> Boolean, includeCharInLeft: Boolean): Int {
                var bestIndex = -1
                var bestDistance = Int.MAX_VALUE
                for (i in 1 until text.length - 1) {
                    if (predicate(i)) {
                        val splitPos = if (includeCharInLeft) i + 1 else i
                        if (splitPos in 1 until text.length) {
                            val left = text.substring(0, splitPos).trim()
                            val right = text.substring(splitPos).trim()
                            if (LanguageSplitter.isSpeakable(left) && LanguageSplitter.isSpeakable(right)) {
                                val dist = kotlin.math.abs(splitPos - mid)
                                if (dist < bestDistance) {
                                    bestDistance = dist
                                    bestIndex = splitPos
                                }
                            }
                        }
                    }
                }
                return bestIndex
            }

            val splitPos = findBestSplit({ text[it] == '\n' }, includeCharInLeft = false)
                .takeIf { it > 0 }
                ?: findBestSplit(
                    { text[it] in ".!?؟؛،:" },
                    includeCharInLeft = true
                ).takeIf { it > 0 }
                ?: findBestSplit({ text[it].isWhitespace() }, includeCharInLeft = false)
                    .takeIf { it > 0 }
                ?: return null

            val leftText = text.substring(0, splitPos).trim()
            val rightText = text.substring(splitPos).trim()
            return LanguageSplitter.TtsChunk(chunk.voice, leftText) to
                LanguageSplitter.TtsChunk(chunk.voice, rightText)
        }

        private fun concatByteArrays(first: ByteArray, second: ByteArray): ByteArray {
            val out = ByteArray(first.size + second.size)
            System.arraycopy(first, 0, out, 0, first.size)
            System.arraycopy(second, 0, out, first.size, second.size)
            return out
        }
    }
}
