package com.liversal.edgettsmp3

import org.junit.Assert.assertEquals
import org.junit.Test

class ArabicPdfTextReconstructorTest {

    @Test
    fun `rebuilds Arabic characters from right to left coordinates`() {
        val glyphs = listOf(
            glyph("ب", 10f),
            glyph("ت", 20f),
            glyph("ث", 30f)
        )

        assertEquals("ثتب", ArabicPdfTextReconstructor.reconstructLine(glyphs))
    }

    @Test
    fun `keeps Latin and digit runs in left to right reading order`() {
        val glyphs = listOf(
            glyph("A", 10f),
            glyph("B", 20f),
            glyph("C", 30f),
            glyph(" ", 35f, width = 4f),
            glyph("1", 40f),
            glyph("2", 50f)
        )

        assertEquals("ABC 12", ArabicPdfTextReconstructor.reconstructLine(glyphs))
    }

    @Test
    fun `removes NUL controls without deleting Arabic letters`() {
        val glyphs = listOf(
            glyph("ب", 10f),
            glyph("\u0000", 15f),
            glyph("ت", 20f)
        )

        assertEquals("تب", ArabicPdfTextReconstructor.reconstructLine(glyphs))
    }

    @Test
    fun `groups glyphs into top to bottom lines`() {
        val glyphs = listOf(
            glyph("ب", 10f, y = 30f),
            glyph("ت", 20f, y = 30f),
            glyph("ث", 10f, y = 10f),
            glyph("ج", 20f, y = 10f)
        )

        assertEquals("جث\nتب", ArabicPdfTextReconstructor.reconstruct(glyphs))
    }

    private fun glyph(
        text: String,
        x: Float,
        y: Float = 10f,
        width: Float = 5f,
        streamIndex: Int = 0
    ) = PositionedPdfGlyph(
        text = text,
        x = x,
        y = y,
        width = width,
        expectedSpaceWidth = 4f,
        fontSize = 18f,
        streamIndex = streamIndex
    )

    @Test
    fun `attaches detached Arabic diacritics to the nearest base letter`() {
        val glyphs = listOf(
            glyph("ب", 10f, width = 6f),
            glyph("َ", 9.5f, width = 0f),
            glyph("ت", 30f, width = 6f),
            glyph("ِ", 29.5f, width = 0f)
        )

        assertEquals("تِبَ", ArabicPdfTextReconstructor.reconstructLine(glyphs))
    }

    @Test
    fun `attaches a diacritic to the following glyph in visual stream order`() {
        val glyphs = listOf(
            glyph("ت", 17f, width = 6f, streamIndex = 0),
            glyph("َ", 10.2f, width = 0f, streamIndex = 1),
            glyph("ب", 10f, width = 6f, streamIndex = 2)
        )

        assertEquals("تبَ", ArabicPdfTextReconstructor.reconstructLine(glyphs))
    }

    @Test
    fun `drops duplicated identical diacritics on the same base`() {
        val glyphs = listOf(
            glyph("ب", 10f, width = 6f, streamIndex = 0),
            glyph("َ", 9.5f, width = 0f, streamIndex = 1),
            glyph("َ", 10f, width = 0f, streamIndex = 2)
        )

        assertEquals("بَ", ArabicPdfTextReconstructor.reconstructLine(glyphs))
    }

    @Test
    fun `does not attach a diacritic across a meaningful word space`() {
        val glyphs = listOf(
            glyph("ب", 10f, width = 6f),
            glyph(" ", 20f, width = 5f),
            glyph("َ", 21f, width = 0f)
        )

        assertEquals("َ ب", ArabicPdfTextReconstructor.reconstructLine(glyphs))
    }

    @Test
    fun `preserves replacement marker for a glyph without Unicode mapping`() {
        assertEquals("�", ArabicPdfTextReconstructor.reconstructLine(listOf(glyph("�", 10f))))
    }

}
