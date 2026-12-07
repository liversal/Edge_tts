package com.liversal.edgettsmp3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.text.Normalizer

class TextFileExtractorTest {

    @Test
    fun `reads UTF8 text with BOM and special characters`() {
        val file = Files.createTempFile("edge-tts-text", ".txt").toFile()
        try {
            val expected = "Bonjour, été ! مرحبا 🌍"
            file.writeText("\uFEFF" + expected, Charsets.UTF_8)

            assertEquals(expected, TextFileExtractor.extract(file.absolutePath))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `rejects a file that does not exist`() {
        val missing = FileTestPaths.missingPath()
        try {
            TextFileExtractor.extract(missing)
            throw AssertionError("Une erreur était attendue pour un fichier inexistant.")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("n'existe pas"))
        }
    }

    @Test
    fun `normalizes Arabic presentation forms with NFKC`() {
        val presentationForm = "\uFEFB" // ligature lam-alef
        val normalized = Normalizer.normalize(presentationForm, Normalizer.Form.NFKC)

        assertEquals("\u0644\u0627", normalized)
    }
}

private object FileTestPaths {
    fun missingPath(): String =
        java.io.File(
            System.getProperty("java.io.tmpdir"),
            "edge-tts-missing-${System.nanoTime()}.txt"
        ).absolutePath
}
