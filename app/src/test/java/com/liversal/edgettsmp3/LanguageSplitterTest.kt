package com.liversal.edgettsmp3

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageSplitterTest {

    private val fakeDetector = LanguageSplitter.LatinLanguageDetector { text ->
        val lower = text.lowercase()
        when {
            lower.contains("hello") || lower.contains("world") || lower.contains("english") || lower.contains("good") ->
                LanguageSplitter.Language.EN
            else -> LanguageSplitter.Language.FR
        }
    }

    @Test
    fun `neutral tokens prioritize Arabic when adjacent to Arabic`() = runTest {
        val splitter = LanguageSplitter(latinDetector = fakeDetector)
        val chunks = splitter.split("Bonjour tout le monde 2026 مرحبا بكم جميعا")

        assertEquals(2, chunks.size)
        assertEquals(LanguageSplitter.VOICE_FR, chunks[0].voice)
        assertEquals("Bonjour tout le monde", chunks[0].text)
        assertEquals(LanguageSplitter.VOICE_AR, chunks[1].voice)
        assertEquals("2026 مرحبا بكم جميعا", chunks[1].text)
    }

    @Test
    fun `short non-Arabic block absorption has no domino effect`() {
        val blocks = listOf(
            LanguageSplitter.ScriptBlock(LanguageSplitter.Script.LATIN, listOf("Hello", "world", "from", "London")),
            LanguageSplitter.ScriptBlock(LanguageSplitter.Script.LATIN, listOf("très", "bien")),
            LanguageSplitter.ScriptBlock(LanguageSplitter.Script.LATIN, listOf("good", "day")),
            LanguageSplitter.ScriptBlock(LanguageSplitter.Script.LATIN, listOf("Bonjour", "à", "tous", "ici"))
        )
        val detected = listOf(
            LanguageSplitter.Language.EN,
            LanguageSplitter.Language.FR,
            LanguageSplitter.Language.EN,
            LanguageSplitter.Language.FR
        )

        val adjusted = LanguageSplitter.absorbShortNonArabicBlocks(blocks, detected)

        assertEquals(
            listOf(
                LanguageSplitter.Language.EN,
                LanguageSplitter.Language.EN, // absorbed from original index 0 (EN)
                LanguageSplitter.Language.FR, // absorbed from original index 1 (FR), NOT modified index 1!
                LanguageSplitter.Language.FR
            ),
            adjusted
        )
    }

    @Test
    fun `arabic short blocks are never absorbed into Latin`() = runTest {
        val splitter = LanguageSplitter(latinDetector = fakeDetector)
        val chunks = splitter.split(
            "Bonjour à tous mes amis. مرحبا! Comment allez-vous bien aujourd'hui mes chers amis ?"
        )

        assertEquals(3, chunks.size)
        assertEquals(LanguageSplitter.VOICE_FR, chunks[0].voice)
        assertEquals(LanguageSplitter.VOICE_AR, chunks[1].voice)
        assertEquals(LanguageSplitter.VOICE_FR, chunks[2].voice)
    }

    @Test
    fun `short non-Arabic block of 3 words or less is absorbed into preceding block`() = runTest {
        val splitter = LanguageSplitter(latinDetector = fakeDetector)
        val chunks = splitter.split("مرحبا بكم جميعا في هذا البرنامج. OK merci beaucoup")

        assertEquals(1, chunks.size)
        assertEquals(LanguageSplitter.VOICE_AR, chunks[0].voice)
    }

    @Test
    fun `forced voice bypasses auto detection and still chunks safely`() = runTest {
        val splitter = LanguageSplitter(latinDetector = fakeDetector)
        val chunks = splitter.split(
            rawText = "Hello world\nBonjour le monde\nمرحبا بالعالم",
            forcedVoice = "ar-MA-JamalNeural"
        )

        assertEquals(1, chunks.size)
        assertEquals("ar-MA-JamalNeural", chunks[0].voice)
        assertTrue(chunks[0].text.contains("Hello world"))
        assertTrue(chunks[0].text.contains("مرحبا بالعالم"))
    }

    @Test
    fun `vocalized Arabic text splits strictly within 1800 UTF-8 bytes`() = runTest {
        val splitter = LanguageSplitter(latinDetector = fakeDetector)
        val vocalizedSentence = "بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ، الْحَمْدُ لِلَّهِ رَبِّ الْعَالَمِينَ."
        val longArabic = List(60) { vocalizedSentence }.joinToString(" ")

        assertTrue(longArabic.toByteArray(Charsets.UTF_8).size > LanguageSplitter.MAX_CHUNK_UTF8_BYTES)

        val chunks = splitter.split(longArabic)
        assertTrue(chunks.size > 1)
        for (chunk in chunks) {
            assertEquals(LanguageSplitter.VOICE_AR, chunk.voice)
            val utf8Len = chunk.text.toByteArray(Charsets.UTF_8).size
            assertTrue("Chunk exceeded 1800 UTF-8 bytes: $utf8Len", utf8Len <= LanguageSplitter.MAX_CHUNK_UTF8_BYTES)
        }
    }

    @Test
    fun `non-speakable chunks like ellipsis are silently ignored`() = runTest {
        val splitter = LanguageSplitter(latinDetector = fakeDetector)
        val chunks = splitter.split("... \n --- \n ؟؟؟")
        assertTrue(chunks.isEmpty())
    }

    @Test
    fun `long vocalized Arabic text with BOM and XML characters preserves all words within safe SSML byte budget`() = runTest {
        val splitter = LanguageSplitter(latinDetector = fakeDetector)
        val paragraphs = List(40) { idx ->
            "«الْفِقْرَةُ رَقْمُ ${idx + 1}»: قَالَ سُوبَارُو «مَا هَذَا & <تَجْرِبَة>» ثُمَّ تَقَدَّمَ بِبُطْءٍ شَدِيدٍ!"
        }
        val rawText = "\uFEFF" + paragraphs.joinToString("\r\n\r\n")

        val chunks = splitter.split(rawText)
        assertTrue(chunks.size > 1)
        for (chunk in chunks) {
            assertEquals(LanguageSplitter.VOICE_AR, chunk.voice)
            assertTrue("BOM should be stripped", !chunk.text.contains('\uFEFF'))
            val escapedLen = EdgeTtsClient.escapeXmlForSsml(chunk.text).toByteArray(Charsets.UTF_8).size
            assertTrue(
                "Escaped chunk exceeded DEFAULT_CHUNK_UTF8_BYTES: $escapedLen",
                escapedLen <= LanguageSplitter.DEFAULT_CHUNK_UTF8_BYTES
            )
        }

        val reconstructed = chunks.joinToString("\n") { it.text }
        assertTrue(reconstructed.contains("رَقْمُ 1"))
        assertTrue(reconstructed.contains("رَقْمُ 40"))
    }
}
