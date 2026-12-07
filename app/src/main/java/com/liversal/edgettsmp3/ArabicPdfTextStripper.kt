package com.liversal.edgettsmp3

import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.IOException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * PDFTextStripper qui reconstruit les lignes arabes depuis les positions réelles
 * des glyphes, sans appliquer le tri de mots ni la correction bidi par mot.
 */
internal class ArabicPdfTextStripper : PDFTextStripper() {

    init {
        sortByPosition = false
        setShouldSeparateByBeads(false)
    }

    @Throws(IOException::class)
    override fun writePage() {
        val glyphs = getCharactersByArticle()
            .flatMap { article -> article }
            .mapNotNull { position -> position.toPositionedGlyph() }

        val reconstructed = ArabicPdfTextReconstructor.reconstruct(glyphs)
        if (reconstructed.isNotBlank()) {
            getOutput().write(reconstructed)
            getOutput().write("\n\n")
        }
    }

    private fun TextPosition.toPositionedGlyph(): PositionedPdfGlyph? {
        val text = getUnicode()
            ?.filter { character ->
                character != '\u0000' &&
                    (character == '\t' || character == '\n' || character == '\r' ||
                        !Character.isISOControl(character))
            }
            .orEmpty()

        if (text.isEmpty()) return null

        return PositionedPdfGlyph(
            text = text,
            x = getX(),
            y = getY(),
            width = abs(getWidth()),
            expectedSpaceWidth = abs(getWidthOfSpace()),
            fontSize = abs(getFontSize())
        )
    }
}

/** Caractère (ou séquence Unicode d'un glyphe) et coordonnées PDF normalisées. */
internal data class PositionedPdfGlyph(
    val text: String,
    val x: Float,
    val y: Float,
    val width: Float,
    val expectedSpaceWidth: Float,
    val fontSize: Float
)

/**
 * Reconstruction des lignes depuis les positions physiques :
 * - lignes de haut en bas ;
 * - glyphes arabes de droite à gauche ;
 * - séquences latines et numériques de gauche à droite ;
 * - espaces de mise en page trop étroits ignorés ;
 * - caractères NUL et contrôles supprimés.
 */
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

        val result = StringBuilder()
        val leftToRightRun = mutableListOf<String>()

        fun flushLeftToRightRun() {
            for (index in leftToRightRun.indices.reversed()) {
                result.append(leftToRightRun[index])
            }
            leftToRightRun.clear()
        }

        for (glyph in physicalOrder) {
            val cleaned = cleanGlyphText(glyph.text)
            if (cleaned.isEmpty()) continue

            if (cleaned.all { it.isWhitespace() }) {
                // Une séquence latine peut contenir plusieurs mots (ex. "ABC 12").
                // Comme les glyphes ont été parcourus de droite à gauche, l'espace
                // doit rester dans le même tampon pour inverser toute la séquence
                // d'un seul bloc au moment de rencontrer le texte arabe suivant.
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

            when (directionOf(cleaned)) {
                Direction.LTR -> leftToRightRun += cleaned
                Direction.RTL, Direction.NEUTRAL -> {
                    flushLeftToRightRun()
                    result.append(cleaned)
                }
            }
        }

        flushLeftToRightRun()
        return result.toString().replace(Regex(" {2,}"), " ").trim()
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
        max(2.5f, min(max(fontSize, 10f) * 0.18f, 4.5f))
}
