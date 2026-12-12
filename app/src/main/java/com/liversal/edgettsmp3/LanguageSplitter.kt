package com.liversal.edgettsmp3

import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentifier
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.Closeable
import kotlin.coroutines.resume

/**
 * Découpeur multilingue par blocs continus (Arabe / Français / Anglais) avec
 * identification hors ligne via Google ML Kit et découpage sécurisé en octets UTF-8.
 */
class LanguageSplitter(
    private val latinDetector: LatinLanguageDetector = MlKitLatinLanguageDetector(),
    private val maxChunkUtf8Bytes: Int = DEFAULT_CHUNK_UTF8_BYTES
) : Closeable {

    enum class Script {
        AR,
        LATIN,
        NEUTRAL
    }

    enum class Language(val voice: String) {
        AR(VOICE_AR),
        FR(VOICE_FR),
        EN(VOICE_EN)
    }

    data class TtsChunk(
        val voice: String,
        val text: String
    )

    internal data class ScriptBlock(
        val script: Script,
        val tokens: List<String>
    )

    fun interface LatinLanguageDetector {
        suspend fun detect(text: String): Language
    }

    class MlKitLatinLanguageDetector : LatinLanguageDetector, Closeable {
        private val client: LanguageIdentifier by lazy {
            LanguageIdentification.getClient()
        }

        override suspend fun detect(text: String): Language {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return Language.FR

            return try {
                val code = suspendCancellableCoroutine<String> { continuation ->
                    client.identifyLanguage(trimmed)
                        .addOnSuccessListener { languageCode ->
                            if (continuation.isActive) {
                                continuation.resume(languageCode)
                            }
                        }
                        .addOnFailureListener {
                            if (continuation.isActive) {
                                continuation.resume(LanguageIdentifier.UNDETERMINED_LANGUAGE_TAG)
                            }
                        }
                }
                when (code.lowercase()) {
                    "en" -> Language.EN
                    "fr" -> Language.FR
                    else -> Language.FR
                }
            } catch (_: Throwable) {
                Language.FR
            }
        }

        override fun close() {
            try {
                client.close()
            } catch (_: Throwable) {
                // Ignore cleanup error
            }
        }
    }

    /**
     * Analyse le texte brut et retourne la liste ordonnée des sous-blocs prêts
     * pour la synthèse Edge TTS (chacun <= 1 800 octets UTF-8 et prononçable).
     */
    suspend fun split(rawText: String, forcedVoice: String? = null): List<TtsChunk> {
        val normalized = rawText
            .replace("\uFEFF", "")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
        if (normalized.isBlank()) return emptyList()

        val explicitVoice = forcedVoice?.trim()
        if (!explicitVoice.isNullOrEmpty() && !explicitVoice.equals("auto", ignoreCase = true)) {
            return splitToUtf8Chunks(normalized, maxChunkUtf8Bytes)
                .filter(::isSpeakable)
                .map { TtsChunk(voice = explicitVoice, text = it) }
        }

        // 1. Découpage en jetons en préservant les sauts de ligne comme jetons distincts
        val tokens = TOKEN_REGEX.findAll(normalized).map { it.value }.toList()
        if (tokens.isEmpty()) return emptyList()

        // 2. Classification par script (AR / LATIN / NEUTRAL)
        val rawScripts = tokens.map(::classifyToken)

        // 3. Rattachement des éléments neutres avec priorité à AR
        val resolvedScripts = attachNeutralTokens(rawScripts)

        // 4. Regroupement des jetons contigus de même script
        val scriptBlocks = groupContiguousBlocks(tokens, resolvedScripts)
        if (scriptBlocks.isEmpty()) return emptyList()

        // 5. Détection FR / EN hors ligne sur chaque bloc LATIN complet (hors sauts de ligne)
        val detectedLanguages = scriptBlocks.map { block ->
            when (block.script) {
                Script.AR -> Language.AR
                Script.LATIN, Script.NEUTRAL -> {
                    val sample = block.tokens
                        .filterNot { it.startsWith("\n") }
                        .joinToString(" ")
                    if (sample.isBlank()) Language.FR else latinDetector.detect(sample)
                }
            }
        }

        // 6. Règle d'absorption des blocs courts (<= 3 mots réels) sans effet domino
        val adjustedLanguages = absorbShortNonArabicBlocks(scriptBlocks, detectedLanguages)

        // 7. Attribution des voix et fusion des blocs consécutifs partageant la même voix
        val mergedSegments = mergeConsecutiveSameVoice(scriptBlocks, adjustedLanguages)

        // 8. Découpage sécurisé en octets UTF-8 (<= 1 800 octets) et filtrage des sous-blocs muets
        val result = mutableListOf<TtsChunk>()
        for ((voice, segmentTokens) in mergedSegments) {
            val segmentText = joinTokens(segmentTokens)
            val subChunks = splitToUtf8Chunks(segmentText, maxChunkUtf8Bytes)
            for (subChunk in subChunks) {
                if (isSpeakable(subChunk)) {
                    result.add(TtsChunk(voice = voice, text = subChunk))
                }
            }
        }
        return result
    }

    override fun close() {
        if (latinDetector is Closeable) {
            latinDetector.close()
        }
    }

    companion object {
        const val VOICE_AR = "ar-MA-JamalNeural"
        const val VOICE_FR = "fr-FR-HenriNeural"
        const val VOICE_EN = "en-US-ChristopherNeural"
        const val MAX_CHUNK_UTF8_BYTES = 2800
        const val DEFAULT_CHUNK_UTF8_BYTES = 2800

        private val TOKEN_REGEX = Regex("\\n+|\\S+")
        private val SENTENCE_SPLIT_REGEX = Regex("(?<=[.!?؟؛،])\\s+|(?<=[.!?؟؛،])(?=[^.!?؟؛،\\s])")
        private val WHITESPACE_REGEX = Regex("\\s+")

        internal fun classifyToken(token: String): Script {
            var hasLatin = false
            for (ch in token) {
                if (ch in '\u0600'..'\u06FF') {
                    return Script.AR
                }
                if (isLatinLetter(ch)) {
                    hasLatin = true
                }
            }
            return if (hasLatin) Script.LATIN else Script.NEUTRAL
        }

        private fun isLatinLetter(ch: Char): Boolean {
            return ch in 'a'..'z' ||
                ch in 'A'..'Z' ||
                (ch in '\u00C0'..'\u00FF' && ch != '\u00D7' && ch != '\u00F7') ||
                ch == 'œ' || ch == 'Œ' || ch == 'Ÿ'
        }

        internal fun attachNeutralTokens(rawScripts: List<Script>): List<Script> {
            val n = rawScripts.size
            val prevNonNeutral = arrayOfNulls<Script>(n)
            val nextNonNeutral = arrayOfNulls<Script>(n)

            var lastSeen: Script? = null
            for (i in 0 until n) {
                if (rawScripts[i] != Script.NEUTRAL) {
                    lastSeen = rawScripts[i]
                }
                prevNonNeutral[i] = lastSeen
            }

            var nextSeen: Script? = null
            for (i in n - 1 downTo 0) {
                if (rawScripts[i] != Script.NEUTRAL) {
                    nextSeen = rawScripts[i]
                }
                nextNonNeutral[i] = nextSeen
            }

            return List(n) { i ->
                val current = rawScripts[i]
                if (current != Script.NEUTRAL) {
                    current
                } else {
                    val prev = prevNonNeutral[i]
                    val next = nextNonNeutral[i]
                    when {
                        prev == Script.AR || next == Script.AR -> Script.AR
                        prev != null -> prev
                        next != null -> next
                        else -> Script.LATIN
                    }
                }
            }
        }

        internal fun groupContiguousBlocks(
            tokens: List<String>,
            scripts: List<Script>
        ): List<ScriptBlock> {
            val blocks = mutableListOf<ScriptBlock>()
            var currentScript = scripts[0]
            var currentTokens = mutableListOf(tokens[0])

            for (i in 1 until tokens.size) {
                if (scripts[i] == currentScript) {
                    currentTokens.add(tokens[i])
                } else {
                    blocks.add(ScriptBlock(currentScript, currentTokens))
                    currentScript = scripts[i]
                    currentTokens = mutableListOf(tokens[i])
                }
            }
            blocks.add(ScriptBlock(currentScript, currentTokens))
            return blocks
        }

        internal fun countRealWords(tokens: List<String>): Int {
            return tokens.count { token ->
                !token.startsWith("\n") && token.any { ch -> ch.isLetterOrDigit() }
            }
        }

        internal fun absorbShortNonArabicBlocks(
            blocks: List<ScriptBlock>,
            detectedLanguages: List<Language>
        ): List<Language> {
            // Copie préalable pour éviter tout effet domino
            val adjusted = detectedLanguages.toMutableList()
            for (i in blocks.indices) {
                if (detectedLanguages[i] != Language.AR) {
                    val realWords = countRealWords(blocks[i].tokens)
                    if (realWords <= 3) {
                        if (i > 0) {
                            adjusted[i] = detectedLanguages[i - 1]
                        } else if (i + 1 < detectedLanguages.size) {
                            adjusted[i] = detectedLanguages[i + 1]
                        }
                    }
                }
            }
            return adjusted
        }

        private fun mergeConsecutiveSameVoice(
            blocks: List<ScriptBlock>,
            languages: List<Language>
        ): List<Pair<String, List<String>>> {
            val merged = mutableListOf<Pair<String, MutableList<String>>>()
            for (i in blocks.indices) {
                val voice = languages[i].voice
                val last = merged.lastOrNull()
                if (last != null && last.first == voice) {
                    last.second.addAll(blocks[i].tokens)
                } else {
                    merged.add(voice to blocks[i].tokens.toMutableList())
                }
            }
            return merged
        }

        internal fun joinTokens(tokens: List<String>): String {
            if (tokens.isEmpty()) return ""
            val sb = StringBuilder()
            for (i in tokens.indices) {
                val token = tokens[i]
                if (i > 0 && !token.startsWith("\n") && !tokens[i - 1].endsWith("\n")) {
                    sb.append(' ')
                }
                sb.append(token)
            }
            return sb.toString()
        }

        internal fun isSpeakable(text: String): Boolean {
            return text.any { it.isLetterOrDigit() }
        }

        internal fun utf8Size(text: String): Int {
            return text.toByteArray(Charsets.UTF_8).size
        }

        internal fun ssmlSafeUtf8Size(text: String): Int {
            var rawBytes = 0
            var escapedBytes = 0
            var i = 0
            val len = text.length
            while (i < len) {
                val ch = text[i]
                if (Character.isHighSurrogate(ch) && i + 1 < len && Character.isLowSurrogate(text[i + 1])) {
                    rawBytes += 4
                    escapedBytes += 4
                    i += 2
                    continue
                }
                val code = ch.code
                when {
                    code <= 0x7F -> {
                        rawBytes += 1
                        val isInvalidControl =
                            (code in 0x00..0x08) ||
                                code == 0x0B ||
                                code == 0x0C ||
                                (code in 0x0E..0x1F)
                        if (!isInvalidControl) {
                            escapedBytes += when (ch) {
                                '&' -> 5
                                '<', '>' -> 4
                                '"', '\'' -> 6
                                else -> 1
                            }
                        }
                    }
                    code <= 0x7FF -> {
                        rawBytes += 2
                        escapedBytes += 2
                    }
                    code == 0xFEFF -> {
                        rawBytes += 3
                    }
                    else -> {
                        rawBytes += 3
                        escapedBytes += 3
                    }
                }
                i++
            }
            return maxOf(rawBytes, escapedBytes)
        }

        /**
         * Découpe un texte en sous-blocs ne dépassant jamais [maxBytes] octets UTF-8
         * (y compris après échappement XML SSML) :
         * priorité 1 : sauts de ligne (\n),
         * priorité 2 : ponctuation de fin de phrase (., !, ?, ؟, ؛, ،),
         * priorité 3 : espaces,
         * sécurité finale : découpage propre par point de code Unicode.
         */
        internal fun splitToUtf8Chunks(text: String, maxBytes: Int = DEFAULT_CHUNK_UTF8_BYTES): List<String> {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return emptyList()
            if (ssmlSafeUtf8Size(trimmed) <= maxBytes) return listOf(trimmed)

            val result = mutableListOf<String>()
            val lines = trimmed.split("\n")
            val current = StringBuilder()
            var currentBytes = 0

            fun flushCurrent() {
                if (current.isNotEmpty()) {
                    val piece = current.toString().trim()
                    if (piece.isNotEmpty()) {
                        result.add(piece)
                    }
                    current.clear()
                    currentBytes = 0
                }
            }

            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.isEmpty()) {
                    // Préserve un saut de paragraphe si on a déjà du contenu dans le bloc courant
                    if (current.isNotEmpty() && currentBytes + 1 <= maxBytes) {
                        current.append('\n')
                        currentBytes += 1
                    }
                    continue
                }

                val lineBytes = ssmlSafeUtf8Size(line)
                if (lineBytes <= maxBytes) {
                    if (current.isEmpty()) {
                        current.append(line)
                        currentBytes = lineBytes
                    } else {
                        val sepBytes = if (current.endsWith("\n")) 0 else 1
                        if (currentBytes + sepBytes + lineBytes <= maxBytes) {
                            if (sepBytes == 1) current.append('\n')
                            current.append(line)
                            currentBytes += sepBytes + lineBytes
                        } else {
                            flushCurrent()
                            current.append(line)
                            currentBytes = lineBytes
                        }
                    }
                } else {
                    flushCurrent()
                    result.addAll(splitBySentencePunctuation(line, maxBytes))
                }
            }

            flushCurrent()
            return result
        }

        private fun splitBySentencePunctuation(line: String, maxBytes: Int): List<String> {
            val sentences = SENTENCE_SPLIT_REGEX.split(line)
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            if (sentences.size <= 1) {
                return splitBySpaces(line, maxBytes)
            }

            val result = mutableListOf<String>()
            val current = StringBuilder()
            var currentBytes = 0

            fun flushCurrent() {
                if (current.isNotEmpty()) {
                    result.add(current.toString())
                    current.clear()
                    currentBytes = 0
                }
            }

            for (sentence in sentences) {
                val sentenceBytes = ssmlSafeUtf8Size(sentence)
                if (sentenceBytes <= maxBytes) {
                    if (current.isEmpty()) {
                        current.append(sentence)
                        currentBytes = sentenceBytes
                    } else if (currentBytes + 1 + sentenceBytes <= maxBytes) {
                        current.append(' ').append(sentence)
                        currentBytes += 1 + sentenceBytes
                    } else {
                        flushCurrent()
                        current.append(sentence)
                        currentBytes = sentenceBytes
                    }
                } else {
                    flushCurrent()
                    result.addAll(splitBySpaces(sentence, maxBytes))
                }
            }

            flushCurrent()
            return result
        }

        private fun splitBySpaces(sentence: String, maxBytes: Int): List<String> {
            val words = WHITESPACE_REGEX.split(sentence.trim())
                .filter { it.isNotEmpty() }

            val result = mutableListOf<String>()
            val current = StringBuilder()
            var currentBytes = 0

            fun flushCurrent() {
                if (current.isNotEmpty()) {
                    result.add(current.toString())
                    current.clear()
                    currentBytes = 0
                }
            }

            for (word in words) {
                val wordBytes = ssmlSafeUtf8Size(word)
                if (wordBytes <= maxBytes) {
                    if (current.isEmpty()) {
                        current.append(word)
                        currentBytes = wordBytes
                    } else if (currentBytes + 1 + wordBytes <= maxBytes) {
                        current.append(' ').append(word)
                        currentBytes += 1 + wordBytes
                    } else {
                        flushCurrent()
                        current.append(word)
                        currentBytes = wordBytes
                    }
                } else {
                    flushCurrent()
                    result.addAll(splitByCodePoints(word, maxBytes))
                }
            }

            flushCurrent()
            return result
        }

        private fun splitByCodePoints(word: String, maxBytes: Int): List<String> {
            val result = mutableListOf<String>()
            val current = StringBuilder()
            var currentBytes = 0
            var i = 0
            while (i < word.length) {
                val cp = word.codePointAt(i)
                val charCount = Character.charCount(cp)
                val piece = word.substring(i, i + charCount)
                val pieceBytes = ssmlSafeUtf8Size(piece)
                if (currentBytes + pieceBytes > maxBytes && current.isNotEmpty()) {
                    result.add(current.toString())
                    current.clear()
                    currentBytes = 0
                }
                current.append(piece)
                currentBytes += pieceBytes
                i += charCount
            }
            if (current.isNotEmpty()) {
                result.add(current.toString())
            }
            return result
        }
    }
}
