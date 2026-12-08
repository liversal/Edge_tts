package com.liversal.edgettsmp3

import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.io.IOException
import java.text.Normalizer
import java.net.URI

/**
 * Extrait le texte de fichiers locaux UTF-8 ou PDF pour la synthèse vocale.
 * Le callback initialise PDFBox uniquement lorsqu'un PDF doit être ouvert.
 */
internal object TextFileExtractor {

    fun extract(path: String, initializePdf: () -> Unit = {}): String {
        val file = resolveFile(path)
        if (!file.exists()) {
            throw IOException("Le fichier indiqué n'existe pas : ${file.absolutePath}")
        }
        if (!file.isFile) {
            throw IOException("Le chemin indiqué ne désigne pas un fichier : ${file.absolutePath}")
        }
        if (!file.canRead()) {
            throw IOException("Le fichier n'est pas lisible : ${file.absolutePath}")
        }

        val isPdf = file.extension.equals("pdf", ignoreCase = true) || hasPdfHeader(file)
        val finalText = if (isPdf) {
            val extracted = try {
                initializePdf()
                PDDocument.load(file).use { document ->
                    // L'extraction spatiale inverse souvent l'ordre des mots arabes :
                    // les coordonnées X croissantes vont de gauche à droite alors que
                    // l'ordre de lecture arabe est de droite à gauche. On utilise le
                    // flux de contenu PDF uniquement lorsque le texte est à dominante arabe.
                    val positionSortedText = PDFTextStripper().apply {
                        sortByPosition = true
                    }.getText(document)

                    if (shouldUseContentStreamOrderForArabic(positionSortedText)) {
                        // Pour l'arabe, reconstruire les lignes depuis les coordonnées
                        // de chaque glyphe. Le flux de contenu et le tri standard de
                        // PDFTextStripper ne préservent pas l'ordre de lecture de ce PDF.
                        val stripper = ArabicPdfTextStripper()
                        val arabicText = stripper.getText(document)
                        writeGlyphDiagnostics(file, stripper.diagnosticReport())
                        arabicText
                    } else {
                        positionSortedText
                    }
                }
            } catch (_: InvalidPasswordException) {
                throw IOException("Le PDF est protégé par un mot de passe et ne peut pas être lu.")
            } catch (e: IOException) {
                throw IOException(
                    "Impossible de lire le PDF : le fichier est corrompu, protégé ou illisible. Détail : ${e.message ?: "erreur inconnue"}",
                    e
                )
            } catch (e: Exception) {
                throw IOException("Erreur lors de l'extraction du texte PDF : ${e.message ?: e.javaClass.simpleName}", e)
            }
            normalizePdfText(extracted)
        } else {
            try {
                file.readText(Charsets.UTF_8).removePrefix("\uFEFF")
            } catch (e: IOException) {
                throw IOException("Impossible de lire le fichier texte : ${e.message ?: "erreur d'entrée/sortie"}", e)
            }
        }

        if (finalText.isBlank()) {
            throw IOException("Le fichier ne contient aucun texte exploitable")
        }
        return finalText
    }

    /**
     * Écrit à côté du PDF la liste des glyphes arabes non résolus (page, police,
     * codes, GID, voisins). Best effort : toute erreur d'écriture est ignorée.
     */
    private fun writeGlyphDiagnostics(pdf: File, report: String) {
        if (report.isBlank()) return
        try {
            val target = File(pdf.parentFile, pdf.nameWithoutExtension + "_glyphes_diagnostic.txt")
            target.writeText(report, Charsets.UTF_8)
        } catch (_: Exception) {
            // Ne jamais faire échouer l'extraction pour un fichier de diagnostic.
        }
    }

    internal fun normalizePdfText(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC)

    /**
     * Selects the PDF content-stream order only for Arabic-dominant documents.
     * Latin and other documents retain the existing spatially sorted extraction.
     *
     * Unicode normalization is applied before counting because PDFs may encode
     * Arabic letters using Presentation Forms-A/B. Diacritics are not counted as
     * letters, so fully vocalized Arabic remains correctly classified.
     */
    internal fun shouldUseContentStreamOrderForArabic(text: String): Boolean {
        val normalized = normalizePdfText(text)
        var letterCount = 0
        var arabicLetterCount = 0
        var offset = 0

        while (offset < normalized.length) {
            val codePoint = normalized.codePointAt(offset)
            if (Character.isLetter(codePoint)) {
                letterCount++
                if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.ARABIC) {
                    arabicLetterCount++
                }
            }
            offset += Character.charCount(codePoint)
        }

        return arabicLetterCount > 0 && arabicLetterCount * 2 >= letterCount
    }

    private fun resolveFile(path: String): File {
        val trimmed = path.trim()
        val localPath = if (trimmed.startsWith("file://", ignoreCase = true)) {
            try {
                URI(trimmed).path?.takeIf { it.isNotBlank() }
                    ?: throw IOException("L'URI file:// ne contient pas de chemin local valide.")
            } catch (e: IllegalArgumentException) {
                throw IOException("L'URI file:// n'est pas valide.", e)
            }
        } else {
            trimmed
        }
        return File(localPath)
    }

    private fun hasPdfHeader(file: File): Boolean {
        return try {
            file.inputStream().buffered().use { input ->
                val expected = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x2D) // %PDF-
                val actual = ByteArray(expected.size)
                var offset = 0
                while (offset < actual.size) {
                    val count = input.read(actual, offset, actual.size - offset)
                    if (count < 0) return@use false
                    offset += count
                }
                actual.contentEquals(expected)
            }
        } catch (e: IOException) {
            throw IOException("Impossible de lire le fichier : ${e.message ?: "erreur d'entrée/sortie"}", e)
        }
    }
}
