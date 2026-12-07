package com.liversal.edgettsmp3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.text.Normalizer

class TextFileExtractorTest {

    @Test
    fun `reads UTF-8 text with BOM and special characters`() {
        val file = Files.createTempFile("edge-tts-text", ".txt").toFile()
        try {
            val expected = "Bonjour, été ! مرحبا — café ☕"
            file.writeText("\uFEFF$expected", Charsets.UTF_8)
            assertEquals(expected, TextFileExtractor.extract(file.absolutePath))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `reports missing file clearly`() {
        val missing = File(
            System.getProperty("java.io.tmpdir"),
            "edge-tts-missing-${System.nanoTime()}.txt"
        )
        val error = try {
            TextFileExtractor.extract(missing.absolutePath)
            null
        } catch (e: IOException) {
            e
        }
        assertTrue(error?.message?.contains("n'existe pas") == true)
    }

    @Test
    fun `normalizes Arabic presentation forms with NFKC`() {
        val presentationForm = "\uFEFB"
        val expected = Normalizer.normalize(presentationForm, Normalizer.Form.NFKC)
        assertEquals("\u0644\u0627", expected)
        assertEquals(expected, TextFileExtractor.normalizePdfText(presentationForm))
    }

    @Test
    fun `uses PDF content stream order for Arabic dominant text`() {
        val arabic = "فِي رَسْمٍ افْتِتَاحِيٍّ تَظْهَرُ فَتَاةٌ"
        assertTrue(TextFileExtractor.shouldUseContentStreamOrderForArabic(arabic))
    }

    @Test
    fun `keeps spatial order for Latin dominant text`() {
        val latin = "This is a normal English paragraph with enough letters"
        assertEquals(false, TextFileExtractor.shouldUseContentStreamOrderForArabic(latin))
    }

    @Test
    fun `detects Arabic presentation forms before choosing PDF order`() {
        val arabicPresentationForms = "\uFEFB\uFE8D\uFE91\uFEAE"
        assertTrue(TextFileExtractor.shouldUseContentStreamOrderForArabic(arabicPresentationForms))
    }

    @Test
    fun `rejects empty text files`() {
        val file = Files.createTempFile("edge-tts-empty", ".txt").toFile()
        try {
            file.writeText(" \n\t", Charsets.UTF_8)
            val error = try {
                TextFileExtractor.extract(file.absolutePath)
                null
            } catch (e: IOException) {
                e
            }
            assertEquals("Le fichier ne contient aucun texte exploitable", error?.message)
        } finally {
            file.delete()
        }
    }
    private fun positionedGlyph(
        text: String,
        x: Float,
        y: Float = 10f,
        width: Float = 5f,
        spaceWidth: Float = 4f
    ) = PositionedPdfGlyph(text, x, y, width, spaceWidth, 12f)

    @Test
    fun `rebuilds Arabic text from right to left`() {
        val result = ArabicPdfTextReconstructor.reconstructLine(
            listOf(positionedGlyph("م", 10f), positionedGlyph("س", 20f), positionedGlyph("ر", 30f))
        )
        assertEquals("رسم", result)
    }

    @Test
    fun `keeps real spaces and removes null characters`() {
        val result = ArabicPdfTextReconstructor.reconstructLine(
            listOf(
                positionedGlyph("ب", 10f),
                positionedGlyph(" ", 15f, width = 4f),
                positionedGlyph("م", 25f),
                positionedGlyph("\u0000", 30f)
            )
        )
        assertEquals("م ب", result)
        assertFalse(result.contains('\u0000'))
    }

    @Test
    fun `keeps Latin and digit sequences in left to right order`() {
        val result = ArabicPdfTextReconstructor.reconstructLine(
            listOf(
                positionedGlyph("A", 10f),
                positionedGlyph("B", 20f),
                positionedGlyph("1", 30f),
                positionedGlyph("2", 40f)
            )
        )
        assertEquals("AB12", result)
    }

    @Test
    fun `sorts reconstructed lines from top to bottom`() {
        val result = ArabicPdfTextReconstructor.reconstruct(
            listOf(
                positionedGlyph("ب", 10f, y = 30f),
                positionedGlyph("ا", 20f, y = 10f)
            )
        )
        assertTrue(result.startsWith("ا"))
        assertTrue(result.endsWith("ب"))
    }

}
