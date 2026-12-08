package com.liversal.edgettsmp3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArabicGsubUnicodeResolverTest {

    @Test
    fun `recovers a character through a unique single substitution chain`() {
        val result = ArabicGsubUnicodeResolver.resolveForTest(
            glyphId = 300,
            unicodeByGlyph = mapOf(100 to setOf("أ")),
            sourcesByOutputGlyph = mapOf(
                300 to listOf(listOf(200)),
                200 to listOf(listOf(100))
            )
        )

        assertEquals("أ", result)
    }

    @Test
    fun `reconstructs a ligature from its source glyph sequence`() {
        val result = ArabicGsubUnicodeResolver.resolveForTest(
            glyphId = 400,
            unicodeByGlyph = mapOf(
                100 to setOf("ل"),
                200 to setOf("ا")
            ),
            sourcesByOutputGlyph = mapOf(
                400 to listOf(listOf(100, 200))
            )
        )

        assertEquals("لا", result)
    }

    @Test
    fun `rejects ambiguous reverse substitutions instead of guessing`() {
        val result = ArabicGsubUnicodeResolver.resolveForTest(
            glyphId = 300,
            unicodeByGlyph = mapOf(
                100 to setOf("أ"),
                200 to setOf("إ")
            ),
            sourcesByOutputGlyph = mapOf(
                300 to listOf(listOf(100), listOf(200))
            )
        )

        assertNull(result)
    }

    @Test
    fun `does not resolve a cyclic substitution graph`() {
        val result = ArabicGsubUnicodeResolver.resolveForTest(
            glyphId = 300,
            unicodeByGlyph = emptyMap(),
            sourcesByOutputGlyph = mapOf(
                300 to listOf(listOf(200)),
                200 to listOf(listOf(300))
            )
        )

        assertNull(result)
    }
}
