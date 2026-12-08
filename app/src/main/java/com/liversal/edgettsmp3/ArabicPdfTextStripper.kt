package com.liversal.edgettsmp3

import com.tom_roush.pdfbox.pdmodel.font.PDCIDFontType2
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.IOException
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * PDFTextStripper qui reconstruit les lignes arabes depuis les positions réelles
 * des glyphes, sans appliquer le tri de mots ni la correction bidi par mot.
 *
 * Les glyphes restés sans correspondance Unicode sont décrits dans
 * [diagnosticReport] (page, police, codes, GID, voisins).
 */
internal class ArabicPdfTextStripper : PDFTextStripper() {

    private val diagnostics = StringBuilder()

    init {
        sortByPosition = false
        setShouldSeparateByBeads(false)
    }

    fun diagnosticReport(): String = diagnostics.toString()

    @Throws(IOException::class)
    override fun writePage() {
        val glyphs = getCharactersByArticle()
            .flatMap { article -> article }
            .mapIndexedNotNull { index, position -> position.toPositionedGlyph(index) }

        recordDiagnostics(glyphs)

        val reconstructed = ArabicPdfTextReconstructor.reconstruct(glyphs)
        if (reconstructed.isNotBlank()) {
            getOutput().write(reconstructed)
            getOutput().write("\n\n")
        }
    }

    private fun recordDiagnostics(glyphs: List<PositionedPdfGlyph>) {
        for (index in glyphs.indices) {
            val glyph = glyphs[index]
            if (!glyph.text.contains('\uFFFD')) continue
            diagnostics.append("page=").append(getCurrentPageNo())
                .append(" stream=").append(glyph.streamIndex)
                .append(" x=").append(glyph.x)
                .append(" y=").append(glyph.y)
                .append(" w=").append(glyph.width)
                .append(' ').append(glyph.debug)
                .append(" prev=").append(codePointsOf(glyphs.getOrNull(index - 1)?.text.orEmpty()))
                .append(" next=").append(codePointsOf(glyphs.getOrNull(index + 1)?.text.orEmpty()))
                .append('\n')
        }
    }

    private fun codePointsOf(value: String): String =
        if (value.isEmpty()) "-" else value.map { "U+%04X".format(it.code) }.joinToString(" ")

    private fun TextPosition.toPositionedGlyph(streamIndex: Int): PositionedPdfGlyph? {
        val rawText = getUnicode().orEmpty()
        val recoveredText = if (rawText.isEmpty() || rawText.contains('\u0000')) {
            recoverUnicodeFromFont(getFont(), getCharacterCodes()) ?: rawText
        } else {
            rawText
        }

        val text = recoveredText.filter { character ->
            character != '\u0000' &&
                (character == '\t' || character == '\n' || character == '\r' ||
                    !Character.isISOControl(character))
        }

        val unresolved = text.isEmpty() &&
            (rawText.isNotEmpty() || getCharacterCodes().orEmpty().isNotEmpty())
        val safeText = if (unresolved) "\uFFFD" else text
        if (safeText.isEmpty()) return null

        return PositionedPdfGlyph(
            text = safeText,
            x = getX(),
            y = getY(),
            width = abs(getWidth()),
            expectedSpaceWidth = abs(getWidthOfSpace()),
            fontSize = abs(getFontSize()),
            streamIndex = streamIndex,
            debug = if (text.contains('\uFFFD') || unresolved) describeGlyph(rawText) else ""
        )
    }

    private fun TextPosition.describeGlyph(rawText: String): String {
        val font = getFont()
        val codes = getCharacterCodes().orEmpty()
        val gids = try {
            val descendant = (font as? PDType0Font)?.descendantFont as? PDCIDFontType2
            codes.map { code -> descendant?.codeToGID(code) ?: -1 }
        } catch (_: Exception) {
            emptyList()
        }
        return "font=" + (font?.name ?: "?") +
            " codes=" + codes.joinToString(",") +
            " gid=" + gids.joinToString(",") +
            " raw=" + codePointsOf(rawText)
    }

    private fun recoverUnicodeFromFont(font: PDFont?, characterCodes: IntArray?): String? {
        if (font == null || characterCodes == null || characterCodes.size == 0) return null

        val codes = characterCodes
        val recovered = StringBuilder()
        for (code in codes) {
            val direct = try {
                font.toUnicode(code)
            } catch (_: Exception) {
                null
            }

            val mapped = direct?.takeIf { value ->
                value.isNotEmpty() && value.none { it == '\u0000' || Character.isISOControl(it) }
            } ?: recoverFromEmbeddedTrueType(font, code)

            recovered.append(mapped ?: "\uFFFD")
        }
        return recovered.takeIf { it.isNotEmpty() }?.toString()
    }

    private fun recoverFromEmbeddedTrueType(font: PDFont, code: Int): String? {
        val type0Font = font as? PDType0Font ?: return null
        val descendant = type0Font.descendantFont as? PDCIDFontType2 ?: return null
        val trueTypeFont = descendant.trueTypeFont ?: return null

        return try {
            val glyphId = descendant.codeToGID(code)

            ArabicGsubUnicodeResolver.resolve(trueTypeFont, glyphId)
                ?: run {
                    val unicodeCandidates = trueTypeFont.getUnicodeCmapLookup(false)
                        ?.getCharCodes(glyphId)
                        ?: return null

                    val candidates = unicodeCandidates
                        .filter { candidate ->
                            Character.isValidCodePoint(candidate) &&
                                candidate != 0 &&
                                !Character.isISOControl(candidate)
                        }
                        .map { candidate -> String(Character.toChars(candidate)) }
                        .distinct()

                    candidates.singleOrNull()
                }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Caractère (ou séquence Unicode d'un glyphe) et coordonnées PDF normalisées.
 * [streamIndex] = position dans le flux de contenu de la page ;
 * [debug] n'est renseigné que pour les glyphes non résolus.
 */
internal data class PositionedPdfGlyph(
    val text: String,
    val x: Float,
    val y: Float,
    val width: Float,
    val expectedSpaceWidth: Float,
    val fontSize: Float,
    val streamIndex: Int = 0,
    val debug: String = ""
)

internal object ArabicPdfTextReconstructor {

    private data class TextLine(
        val glyphs: MutableList<PositionedPdfGlyph>,
        var averageY: Float,
        var maxFontSize: Float
    )

    private enum class Direction {
        RTL,
        LTR,
        NEUTRAL
    }

    fun reconstruct(glyphs: List<PositionedPdfGlyph>): String {
        if (glyphs.isEmpty()) return ""

        val lines = mutableListOf<TextLine>()
        for (glyph in glyphs.sortedBy { it.y }) {
            val tolerance = lineTolerance(glyph.fontSize)
            val closestLine = lines
                .mapIndexed { index, line ->
                    Triple(index, abs(line.averageY - glyph.y), max(tolerance, lineTolerance(line.maxFontSize)))
                }
                .filter { candidate -> candidate.second <= candidate.third }
                .minByOrNull { candidate -> candidate.second }
                ?.first

            if (closestLine == null) {
                lines += TextLine(
                    glyphs = mutableListOf(glyph),
                    averageY = glyph.y,
                    maxFontSize = glyph.fontSize
                )
            } else {
                val line = lines[closestLine]
                val oldCount = line.glyphs.size
                line.glyphs += glyph
                line.averageY = ((line.averageY * oldCount) + glyph.y) / (oldCount + 1)
                line.maxFontSize = max(line.maxFontSize, glyph.fontSize)
            }
        }

        val orderedLines = lines.sortedBy { it.averageY }
        val result = StringBuilder()
        var previousLine: TextLine? = null

        for (line in orderedLines) {
            val lineText = reconstructLine(line.glyphs)
            if (lineText.isBlank()) continue

            val previous = previousLine
            if (previous != null) {
                val verticalGap = line.averageY - previous.averageY
                val paragraphGap = max(previous.maxFontSize, line.maxFontSize) * 1.6f
                if (verticalGap > paragraphGap && result.isNotEmpty()) {
                    result.append('\n')
                }
            }

            result.append(lineText.trimEnd()).append('\n')
            previousLine = line
        }

        return result.toString().trim()
    }

    internal fun reconstructLine(glyphs: List<PositionedPdfGlyph>): String {
        val physicalOrder = glyphs
            .sortedWith(compareByDescending<PositionedPdfGlyph> { it.x }.thenBy { it.y })

        val physicalIndex = IdentityHashMap<PositionedPdfGlyph, Int>()
        physicalOrder.forEachIndexed { index, glyph -> physicalIndex[glyph] = index }

        // Ordre du flux de contenu (tri stable : à index égal, l'ordre d'entrée reste).
        val streamOrder = glyphs.withIndex()
            .sortedWith(compareBy<IndexedValue<PositionedPdfGlyph>>({ it.value.streamIndex }, { it.index }))
            .map { it.value }

        // Un signe appartient à l'un des deux glyphes de base voisins dans le flux ;
        // on choisit celui dont l'intervalle [x, x + largeur] est le plus proche.
        val marksByBase = mutableMapOf<Int, MutableList<String>>()
        val attachedMarks = BooleanArray(physicalOrder.size)

        for (position in streamOrder.indices) {
            val mark = streamOrder[position]
            val markText = cleanGlyphText(mark.text)
            if (!isCombiningMarksOnly(markText)) continue

            val base = chooseBase(
                mark = mark,
                next = adjacentBase(streamOrder, position, 1),
                previous = adjacentBase(streamOrder, position, -1),
                glyphs = physicalOrder
            ) ?: continue

            val baseIdx = physicalIndex[base] ?: continue
            val markIdx = physicalIndex[mark] ?: continue
            marksByBase.getOrPut(baseIdx) { mutableListOf() }.add(markText)
            attachedMarks[markIdx] = true
        }

        val result = StringBuilder()
        val leftToRightRun = mutableListOf<String>()

        fun flushLeftToRightRun() {
            for (index in leftToRightRun.indices.reversed()) {
                result.append(leftToRightRun[index])
            }
            leftToRightRun.clear()
        }

        for (index in physicalOrder.indices) {
            if (attachedMarks[index]) continue

            val glyph = physicalOrder[index]
            val cleaned = cleanGlyphText(glyph.text)
            if (cleaned.isEmpty()) continue

            if (cleaned.all { it.isWhitespace() }) {
                if (isMeaningfulSpace(glyph)) {
                    if (leftToRightRun.isNotEmpty()) {
                        if (leftToRightRun.lastOrNull() != " ") {
                            leftToRightRun += " "
                        }
                    } else if (result.isNotEmpty() && result.last() != ' ') {
                        result.append(' ')
                    }
                }
                continue
            }

            val decorated = buildString {
                append(cleaned)
                // Deux fois le même signe sur une même lettre = doublon d'extraction.
                // NFKC (appliqué ensuite) remet shadda + voyelle dans l'ordre canonique.
                marksByBase[index]?.distinct()?.forEach { mark -> append(mark) }
            }

            when (directionOf(decorated)) {
                Direction.LTR -> leftToRightRun += decorated
                Direction.RTL, Direction.NEUTRAL -> {
                    flushLeftToRightRun()
                    result.append(decorated)
                }
            }
        }

        flushLeftToRightRun()
        return result.toString().replace(Regex(" {2,}"), " ").trim()
    }

    private fun adjacentBase(
        streamOrder: List<PositionedPdfGlyph>,
        from: Int,
        step: Int
    ): PositionedPdfGlyph? {
        var index = from + step
        while (index >= 0 && index < streamOrder.size) {
            val candidate = streamOrder[index]
            val text = cleanGlyphText(candidate.text)
            when {
                text.isEmpty() || isCombiningMarksOnly(text) -> index += step
                text.all { it.isWhitespace() } -> return null
                containsArabicLetter(text) -> return candidate
                else -> return null
            }
        }
        return null
    }

    private fun chooseBase(
        mark: PositionedPdfGlyph,
        next: PositionedPdfGlyph?,
        previous: PositionedPdfGlyph?,
        glyphs: List<PositionedPdfGlyph>
    ): PositionedPdfGlyph? {
        // En ordre visuel RTL, le signe précède sa base dans le flux : `next`
        // passe avant `previous` en cas d'égalité.
        return listOfNotNull(next, previous)
            .map { base -> base to horizontalDistance(mark.x, base) }
            .filter { (base, distance) ->
                distance <= max(6f, max(mark.fontSize, base.fontSize) * 0.85f) &&
                    !hasMeaningfulSpaceBetween(mark.x, nearestEdge(mark.x, base), glyphs)
            }
            .minByOrNull { it.second }
            ?.first
    }

    /**
     * TextPosition.x est le bord gauche du glyphe, quelle que soit la direction
     * du script : l'intervalle occupé est [x, x + largeur].
     * (L'ancien code utilisait x - largeur/2, du mauvais côté.)
     */
    private fun horizontalDistance(markX: Float, base: PositionedPdfGlyph): Float {
        val left = base.x
        val right = base.x + base.width
        return when {
            markX < left -> left - markX
            markX > right -> markX - right
            else -> 0f
        }
    }

    private fun nearestEdge(markX: Float, base: PositionedPdfGlyph): Float {
        val left = base.x
        val right = base.x + base.width
        return when {
            markX < left -> left
            markX > right -> right
            else -> markX
        }
    }

    private fun hasMeaningfulSpaceBetween(
        firstX: Float,
        secondX: Float,
        glyphs: List<PositionedPdfGlyph>
    ): Boolean {
        val lower = min(firstX, secondX)
        val upper = max(firstX, secondX)
        return glyphs.any { candidate ->
            val text = cleanGlyphText(candidate.text)
            text.isNotEmpty() &&
                text.all { it.isWhitespace() } &&
                isMeaningfulSpace(candidate) &&
                candidate.x > lower && candidate.x < upper
        }
    }

    private fun containsArabicLetter(value: String): Boolean =
        value.any { character ->
            Character.isLetter(character) &&
                Character.UnicodeScript.of(character.code) == Character.UnicodeScript.ARABIC
        }

    private fun isCombiningMarksOnly(value: String): Boolean =
        value.isNotEmpty() && value.all { character ->
            when (Character.getType(character)) {
                Character.NON_SPACING_MARK.toInt(),
                Character.COMBINING_SPACING_MARK.toInt(),
                Character.ENCLOSING_MARK.toInt() -> true
                else -> false
            }
        }

    private fun cleanGlyphText(value: String): String = buildString {
        for (character in value) {
            if (character != '\u0000' &&
                (character == '\t' || character == '\n' || character == '\r' ||
                    !Character.isISOControl(character))
            ) {
                append(character)
            }
        }
    }

    private fun isMeaningfulSpace(glyph: PositionedPdfGlyph): Boolean {
        val expected = glyph.expectedSpaceWidth
        val minimumWidth = if (expected > 0f) {
            expected * 0.75f
        } else {
            max(1.5f, glyph.fontSize * 0.16f)
        }
        return glyph.width >= minimumWidth
    }

    private fun directionOf(value: String): Direction {
        for (character in value) {
            if (Character.isDigit(character)) return Direction.LTR
            when (Character.getDirectionality(character)) {
                Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return Direction.LTR
                Character.DIRECTIONALITY_RIGHT_TO_LEFT,
                Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return Direction.RTL
            }
        }
        return Direction.NEUTRAL
    }

    private fun lineTolerance(fontSize: Float): Float =
        max(4f, min(max(fontSize, 12f) * 0.4f, 10f))
}
