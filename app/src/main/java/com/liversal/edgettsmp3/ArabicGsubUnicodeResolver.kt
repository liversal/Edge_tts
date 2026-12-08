package com.liversal.edgettsmp3

import com.tom_roush.fontbox.ttf.TrueTypeFont
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.WeakHashMap

/**
 * Recovers Unicode for shaped Arabic glyphs that a PDF ToUnicode CMap maps to U+0000.
 *
 * The reverse map is built from the embedded TrueType font's GSUB table. A glyph is
 * returned only when all valid reverse paths lead to the same normalized Arabic text;
 * ambiguous contextual/ligature glyphs are deliberately left unresolved.
 */
internal object ArabicGsubUnicodeResolver {

    private data class FontData(
        val unicodeByGlyph: Map<Int, Set<String>>,
        val sourcesByOutputGlyph: Map<Int, List<List<Int>>>
    )

    private val cache = WeakHashMap<TrueTypeFont, FontData>()

    @Synchronized
    fun resolve(font: TrueTypeFont, glyphId: Int): String? {
        val fontData = cache[font] ?: buildFontData(font)?.also { cache[font] = it } ?: return null
        val candidates = resolveCandidates(
            glyphId = glyphId,
            fontData = fontData,
            visited = emptySet(),
            depth = 0
        )
        return candidates.singleOrNull()
    }

    /** Exposed internally for deterministic unit tests of reverse-map resolution. */
    internal fun resolveForTest(
        glyphId: Int,
        unicodeByGlyph: Map<Int, Set<String>>,
        sourcesByOutputGlyph: Map<Int, List<List<Int>>>
    ): String? {
        val data = FontData(unicodeByGlyph, sourcesByOutputGlyph)
        return resolveCandidates(glyphId, data, emptySet(), 0).singleOrNull()
    }

    private fun buildFontData(font: TrueTypeFont): FontData? {
        return try {
            val cmap = font.getUnicodeCmapLookup(false) ?: return null
            val unicodeByGlyph = HashMap<Int, MutableSet<String>>()

            // Build the reverse Unicode-CMap once. Arabic subset fonts generally contain
            // only a small number of mapped code points even when they contain thousands
            // of shaped glyphs, so iterating the glyph IDs is inexpensive.
            val glyphCount = font.getNumberOfGlyphs()
            for (glyphId in 0 until glyphCount) {
                val codePoints = cmap.getCharCodes(glyphId) ?: continue
                for (codePoint in codePoints) {
                    if (!Character.isValidCodePoint(codePoint) || codePoint == 0) continue
                    val value = normalizeArabicCandidate(
                        String(Character.toChars(codePoint))
                    ) ?: continue
                    unicodeByGlyph.getOrPut(glyphId) { linkedSetOf() }.add(value)
                }
            }

            val gsubTable = font.getGsub() ?: return null
            val gsubBytes = font.getTableBytes(gsubTable)
            val reverse = parseGsubReverseMap(gsubBytes)

            FontData(
                unicodeByGlyph = unicodeByGlyph.mapValues { it.value.toSet() },
                sourcesByOutputGlyph = reverse.mapValues { (_, entries) -> entries.toList() }
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveCandidates(
        glyphId: Int,
        fontData: FontData,
        visited: Set<Int>,
        depth: Int
    ): Set<String> {
        if (depth > MAX_DEPTH || glyphId in visited) return emptySet()

        val direct = fontData.unicodeByGlyph[glyphId]
        if (!direct.isNullOrEmpty()) return direct

        val sourceSequences = fontData.sourcesByOutputGlyph[glyphId].orEmpty()
        if (sourceSequences.isEmpty()) return emptySet()

        val nextVisited = visited + glyphId
        val results = linkedSetOf<String>()

        for (sourceSequence in sourceSequences) {
            if (sourceSequence.isEmpty()) continue

            var combinations = listOf("")
            var complete = true

            for (sourceGlyph in sourceSequence) {
                val sourceCandidates = resolveCandidates(
                    glyphId = sourceGlyph,
                    fontData = fontData,
                    visited = nextVisited,
                    depth = depth + 1
                )
                if (sourceCandidates.isEmpty()) {
                    complete = false
                    break
                }

                val next = ArrayList<String>()
                for (prefix in combinations) {
                    for (candidate in sourceCandidates) {
                        next += prefix + candidate
                        if (next.size >= MAX_COMBINATIONS) break
                    }
                    if (next.size >= MAX_COMBINATIONS) break
                }
                combinations = next
            }

            if (complete) {
                combinations.forEach { candidate ->
                    normalizeArabicCandidate(candidate)?.let(results::add)
                    if (results.size >= MAX_CANDIDATES) return results
                }
            }
        }

        return results
    }

    private fun normalizeArabicCandidate(value: String): String? {
        if (value.isEmpty()) return null
        val normalized = Normalizer.normalize(value, Normalizer.Form.NFKC)
        if (normalized.isEmpty()) return null

        var offset = 0
        var containsArabic = false
        while (offset < normalized.length) {
            val codePoint = normalized.codePointAt(offset)
            val isArabicRange = codePoint in 0x0600..0x06FF ||
                codePoint in 0x0750..0x077F ||
                codePoint in 0x08A0..0x08FF ||
                codePoint in 0xFB50..0xFDFF ||
                codePoint in 0xFE70..0xFEFF

            val type = Character.getType(codePoint)
            val isCombiningMark = type == Character.NON_SPACING_MARK.toInt() ||
                type == Character.COMBINING_SPACING_MARK.toInt() ||
                type == Character.ENCLOSING_MARK.toInt()

            if (!isArabicRange && !isCombiningMark) return null
            if (isArabicRange) containsArabic = true
            offset += Character.charCount(codePoint)
        }

        return normalized.takeIf { containsArabic }
    }

    /**
     * Parses the GSUB lookup list and stores reverse edges:
     * output glyph -> possible source glyph sequence(s).
     *
     * Single, Multiple, Alternate, Ligature, ReverseChainSingle and Extension lookups
     * are handled. Context lookup conditions are not guessed; ambiguous results are
     * rejected by resolveCandidates().
     */
    private fun parseGsubReverseMap(bytes: ByteArray): Map<Int, Set<List<Int>>> {
        if (bytes.size < GSUB_HEADER_SIZE) return emptyMap()
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val reverse = HashMap<Int, MutableSet<List<Int>>>()

        val lookupListOffset = readU16(data, 8)
        val lookupCount = readU16(data, lookupListOffset)
        if (lookupCount > MAX_LOOKUPS) return emptyMap()

        for (lookupIndex in 0 until lookupCount) {
            try {
                val lookupOffset = lookupListOffset +
                    readU16(data, lookupListOffset + 2 + lookupIndex * 2)
                val lookupType = readU16(data, lookupOffset)
                val subtableCount = readU16(data, lookupOffset + 4)
                if (subtableCount > MAX_SUBTABLES_PER_LOOKUP) continue

                for (subtableIndex in 0 until subtableCount) {
                    try {
                        val subtableOffset = lookupOffset +
                            readU16(data, lookupOffset + 6 + subtableIndex * 2)
                        parseSubstitution(
                            data = data,
                            lookupType = lookupType,
                            subtableOffset = subtableOffset,
                            reverse = reverse
                        )
                    } catch (_: Exception) {
                        // Ignore a malformed/unsupported subtable, not the whole font.
                    }
                }
            } catch (_: Exception) {
                // Continue with the other lookup records.
            }
        }

        return reverse.mapValues { it.value.toSet() }
    }

    private fun parseSubstitution(
        data: ByteBuffer,
        lookupType: Int,
        subtableOffset: Int,
        reverse: MutableMap<Int, MutableSet<List<Int>>>
    ) {
        var actualType = lookupType
        var actualOffset = subtableOffset

        // ExtensionSubst: the real lookup type and offset are nested in the subtable.
        if (actualType == LOOKUP_EXTENSION) {
            if (readU16(data, actualOffset) != 1) return
            actualType = readU16(data, actualOffset + 2)
            val extensionOffset = readU32(data, actualOffset + 4)
            if (extensionOffset > Int.MAX_VALUE) return
            actualOffset += extensionOffset.toInt()
        }

        when (actualType) {
            LOOKUP_SINGLE -> parseSingleSubstitution(data, actualOffset, reverse)
            LOOKUP_MULTIPLE -> parseMultipleSubstitution(data, actualOffset, reverse)
            LOOKUP_ALTERNATE -> parseAlternateSubstitution(data, actualOffset, reverse)
            LOOKUP_LIGATURE -> parseLigatureSubstitution(data, actualOffset, reverse)
            LOOKUP_REVERSE_CHAIN_SINGLE ->
                parseReverseChainSingleSubstitution(data, actualOffset, reverse)
        }
    }

    private fun parseSingleSubstitution(
        data: ByteBuffer,
        offset: Int,
        reverse: MutableMap<Int, MutableSet<List<Int>>>
    ) {
        val format = readU16(data, offset)
        val coverage = readCoverage(data, offset + readU16(data, offset + 2))
        when (format) {
            1 -> {
                val delta = readS16(data, offset + 4)
                for (source in coverage) {
                    val output = (source + delta) and 0xFFFF
                    addReverse(reverse, output, listOf(source))
                }
            }
            2 -> {
                val count = readU16(data, offset + 4)
                val usableCount = minOf(count, coverage.size)
                for (index in 0 until usableCount) {
                    val output = readU16(data, offset + 6 + index * 2)
                    addReverse(reverse, output, listOf(coverage[index]))
                }
            }
        }
    }

    private fun parseMultipleSubstitution(
        data: ByteBuffer,
        offset: Int,
        reverse: MutableMap<Int, MutableSet<List<Int>>>
    ) {
        if (readU16(data, offset) != 1) return
        val coverage = readCoverage(data, offset + readU16(data, offset + 2))
        val sequenceCount = readU16(data, offset + 4)
        val usableCount = minOf(sequenceCount, coverage.size)

        for (index in 0 until usableCount) {
            val sequenceOffset = offset + readU16(data, offset + 6 + index * 2)
            val glyphCount = readU16(data, sequenceOffset)
            if (glyphCount > MAX_GLYPHS_PER_SEQUENCE) continue
            for (glyphIndex in 0 until glyphCount) {
                val output = readU16(data, sequenceOffset + 2 + glyphIndex * 2)
                addReverse(reverse, output, listOf(coverage[index]))
            }
        }
    }

    private fun parseAlternateSubstitution(
        data: ByteBuffer,
        offset: Int,
        reverse: MutableMap<Int, MutableSet<List<Int>>>
    ) {
        if (readU16(data, offset) != 1) return
        val coverage = readCoverage(data, offset + readU16(data, offset + 2))
        val setCount = readU16(data, offset + 4)
        val usableCount = minOf(setCount, coverage.size)

        for (index in 0 until usableCount) {
            val setOffset = offset + readU16(data, offset + 6 + index * 2)
            val alternateCount = readU16(data, setOffset)
            if (alternateCount > MAX_GLYPHS_PER_SEQUENCE) continue
            for (alternateIndex in 0 until alternateCount) {
                val output = readU16(data, setOffset + 2 + alternateIndex * 2)
                addReverse(reverse, output, listOf(coverage[index]))
            }
        }
    }

    private fun parseLigatureSubstitution(
        data: ByteBuffer,
        offset: Int,
        reverse: MutableMap<Int, MutableSet<List<Int>>>
    ) {
        if (readU16(data, offset) != 1) return
        val coverage = readCoverage(data, offset + readU16(data, offset + 2))
        val setCount = readU16(data, offset + 4)
        val usableCount = minOf(setCount, coverage.size)

        for (coverageIndex in 0 until usableCount) {
            val setOffset = offset + readU16(data, offset + 6 + coverageIndex * 2)
            val ligatureCount = readU16(data, setOffset)
            if (ligatureCount > MAX_GLYPHS_PER_SEQUENCE) continue

            for (ligatureIndex in 0 until ligatureCount) {
                val ligatureOffset = setOffset + readU16(data, setOffset + 2 + ligatureIndex * 2)
                val output = readU16(data, ligatureOffset)
                val componentCount = readU16(data, ligatureOffset + 2)
                if (componentCount < 1 || componentCount > MAX_GLYPHS_PER_SEQUENCE) continue

                val source = ArrayList<Int>(componentCount)
                source += coverage[coverageIndex]
                for (componentIndex in 1 until componentCount) {
                    source += readU16(data, ligatureOffset + 2 + componentIndex * 2)
                }
                addReverse(reverse, output, source)
            }
        }
    }

    private fun parseReverseChainSingleSubstitution(
        data: ByteBuffer,
        offset: Int,
        reverse: MutableMap<Int, MutableSet<List<Int>>>
    ) {
        if (readU16(data, offset) != 1) return
        val coverage = readCoverage(data, offset + readU16(data, offset + 2))
        var cursor = offset + 4

        val backtrackCount = readU16(data, cursor)
        cursor += 2 + backtrackCount * 2

        val lookaheadCount = readU16(data, cursor)
        cursor += 2 + lookaheadCount * 2

        val substituteCount = readU16(data, cursor)
        cursor += 2
        val usableCount = minOf(substituteCount, coverage.size)

        for (index in 0 until usableCount) {
            val output = readU16(data, cursor + index * 2)
            addReverse(reverse, output, listOf(coverage[index]))
        }
    }

    private fun readCoverage(data: ByteBuffer, offset: Int): List<Int> {
        return when (val format = readU16(data, offset)) {
            1 -> {
                val count = readU16(data, offset + 2)
                if (count > MAX_COVERAGE_GLYPHS) return emptyList()
                List(count) { index -> readU16(data, offset + 4 + index * 2) }
            }
            2 -> {
                val rangeCount = readU16(data, offset + 2)
                if (rangeCount > MAX_COVERAGE_GLYPHS) return emptyList()
                val byCoverageIndex = java.util.TreeMap<Int, Int>()
                for (index in 0 until rangeCount) {
                    val entry = offset + 4 + index * 6
                    val startGlyph = readU16(data, entry)
                    val endGlyph = readU16(data, entry + 2)
                    val startIndex = readU16(data, entry + 4)
                    if (endGlyph < startGlyph) continue
                    for (glyph in startGlyph..endGlyph) {
                        byCoverageIndex[startIndex + glyph - startGlyph] = glyph
                        if (byCoverageIndex.size > MAX_COVERAGE_GLYPHS) return emptyList()
                    }
                }
                if (byCoverageIndex.isEmpty()) emptyList()
                else {
                    val lastIndex = byCoverageIndex.lastKey()
                    if (lastIndex >= MAX_COVERAGE_GLYPHS ||
                        byCoverageIndex.size != lastIndex + 1
                    ) {
                        emptyList()
                    } else {
                        (0..lastIndex).mapNotNull { byCoverageIndex[it] }
                    }
                }
            }
            else -> {
                @Suppress("UNUSED_VARIABLE")
                val ignoredFormat = format
                emptyList()
            }
        }
    }

    private fun addReverse(
        reverse: MutableMap<Int, MutableSet<List<Int>>>,
        outputGlyph: Int,
        sourceGlyphs: List<Int>
    ) {
        if (outputGlyph !in 0..0xFFFF || sourceGlyphs.isEmpty()) return
        reverse.getOrPut(outputGlyph) { linkedSetOf() }.add(sourceGlyphs)
    }

    private fun readU16(data: ByteBuffer, offset: Int): Int {
        require(offset >= 0 && offset + 2 <= data.limit()) { "GSUB offset outside table" }
        return data.getShort(offset).toInt() and 0xFFFF
    }

    private fun readS16(data: ByteBuffer, offset: Int): Int {
        require(offset >= 0 && offset + 2 <= data.limit()) { "GSUB offset outside table" }
        return data.getShort(offset).toInt()
    }

    private fun readU32(data: ByteBuffer, offset: Int): Long {
        require(offset >= 0 && offset + 4 <= data.limit()) { "GSUB offset outside table" }
        return data.getInt(offset).toLong() and 0xFFFFFFFFL
    }

    private const val GSUB_HEADER_SIZE = 10
    private const val LOOKUP_SINGLE = 1
    private const val LOOKUP_MULTIPLE = 2
    private const val LOOKUP_ALTERNATE = 3
    private const val LOOKUP_LIGATURE = 4
    private const val LOOKUP_EXTENSION = 7
    private const val LOOKUP_REVERSE_CHAIN_SINGLE = 8

    private const val MAX_LOOKUPS = 4096
    private const val MAX_SUBTABLES_PER_LOOKUP = 256
    private const val MAX_COVERAGE_GLYPHS = 65535
    private const val MAX_GLYPHS_PER_SEQUENCE = 128
    private const val MAX_DEPTH = 8
    private const val MAX_COMBINATIONS = 32
    private const val MAX_CANDIDATES = 32
}
