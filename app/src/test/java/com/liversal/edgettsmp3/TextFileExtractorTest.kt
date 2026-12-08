package com.liversal.edgettsmp3

import org.junit.Assert.assertEquals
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
}
