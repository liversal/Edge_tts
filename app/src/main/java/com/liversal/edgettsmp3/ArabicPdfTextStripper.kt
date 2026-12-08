package com.liversal.edgettsmp3

import com.tom_roush.pdfbox.pdmodel.font.PDCIDFontType2
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.font.PDFont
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
        // Ne jamais supprimer silencieusement un glyphe non mappé. Certains PDF
        // donnent U+0000 dans ToUnicode alors que le glyphe est présent dans la
        // police TrueType incorporée ; on tente alors la correspondance GID -> Unicode.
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

        // Si le glyphe reste sans correspondance Unicode, conserver un marqueur
        // visible plutôt que de faire disparaître un caractère sans diagnostic.
        val safeText = text.ifEmpty {
            if (rawText.isNotEmpty() || getCharacterCodes().isNotEmpty()) "\uFFFD" else ""
        }
        if (safeText.isEmpty()) return null

        return PositionedPdfGlyph(
            text = safeText,
            x = getX(),
            y = getY(),
            width = abs(getWidth()),
            expectedSpaceWidth = abs(getWidthOfSpace()),
            fontSize = abs(getFontSize())
        )
    }

    /**
     * PDFBox Android peut recevoir un U+0000 depuis le ToUnicode CMap même si
     * le glyphe existe dans la police TrueType incorporée. Pour les polices
     * composites Type0/CIDFontType2, on inverse alors le cmap Unicode de la TTF.
     */
    private fun recoverUnicodeFromFont(font: PDFont?, characterCodes: IntArray?): String? {
        if (font == null || characterCodes == null || characterCodes.size == 0) return null

        // Copie locale non nullable pour la boucle (compatibilité Kotlin/JVM du projet).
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

            // Première tentative : remonter les substitutions OpenType (GSUB).
            // C'est nécessaire pour les formes arabes contextuelles et ligatures
            // qui n'ont pas d'entrée directe dans le cmap Unicode de la police.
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

                    // Ne jamais choisir arbitrairement parmi plusieurs caractères.
                    candidates.singleOrNull()
                }
        } catch (_: Exception) {
            null
        }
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

        // Les PDF peuvent positionner les harakat comme des TextPosition distincts.
        // On les rattache à la lettre arabe la plus proche avant de réordonner les
        // glyphes ; un signe ne doit jamais être inversé comme s'il était une lettre.
        val marksByBase = mutableMapOf<Int, MutableList<String>>()
        val attachedMarks = BooleanArray(physicalOrder.size)

        for (markIndex in physicalOrder.indices) {
            val markText = cleanGlyphText(physicalOrder[markIndex].text)
            if (!isCombiningMarksOnly(markText)) continue

            val baseIndex = findNearestArabicBase(markIndex, physicalOrder)
            if (baseIndex != null) {
                marksByBase.getOrPut(baseIndex) { mutableListOf() }.add(markText)
                attachedMarks[markIndex] = true
            }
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
                // Une séquence latine peut contenir plusieurs mots (ex. "ABC 12").
                // L'espace reste dans le même tampon pour inverser toute la séquence.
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
                marksByBase[index]?.forEach { mark -> append(mark) }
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

    private fun findNearestArabicBase(
        markIndex: Int,
        glyphs: List<PositionedPdfGlyph>
    ): Int? {
        val mark = glyphs[markIndex]
        val markX = mark.x
        val candidates = glyphs.indices
            .asSequence()
            .filter { it != markIndex }
            .filter { index -> containsArabicLetter(cleanGlyphText(glyphs[index].text)) }
            .filter { index -> !hasMeaningfulSpaceBetween(markX, glyphs[index].x, glyphs) }
            .map { index ->
                val base = glyphs[index]
                // Dans une ligne arabe, TextPosition.x correspond à l'origine du
                // glyphe côté droit ; son centre est donc x - largeur/2.
                val baseCenter = base.x - (base.width / 2f)
                val horizontalDistance = abs(markX - baseCenter)
                val verticalDistance = abs(mark.y - base.y)
                val score = horizontalDistance + verticalDistance * 0.8f
                Triple(index, score, max(mark.fontSize, base.fontSize))
            }
            .filter { (_, score, fontSize) -> score <= max(6f, fontSize * 0.85f) }

        return candidates.minByOrNull { it.second }?.first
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
        // Tolérance élargie pour inclure les signes suscrits/souscrits dans la
        // même ligne que leur lettre, sans fusionner deux lignes de texte voisines.
        max(4f, min(max(fontSize, 12f) * 0.4f, 10f))
}
