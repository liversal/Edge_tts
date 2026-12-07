package com.liversal.edgettsmp3

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class Mp3FileWriterTest {

    @Test
    fun `writes a non-empty MP3 and leaves no temporary file`() {
        val directory = Files.createTempDirectory("edge-tts-writer").toFile()
        try {
            val target = directory.resolve("audio.mp3")
            val expected = byteArrayOf(0x49, 0x44, 0x33, 0x01, 0x02, 0x03)

            Mp3FileWriter.writeAtomically(target, listOf(expected.copyOfRange(0, 3), expected.copyOfRange(3, 6)))

            assertTrue(target.isFile)
            assertArrayEquals(expected, target.readBytes())
            assertFalse(directory.listFiles().orEmpty().any { it.name.endsWith(".tmp") })
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `replaces an existing MP3`() {
        val directory = Files.createTempDirectory("edge-tts-replace").toFile()
        try {
            val target = directory.resolve("audio.mp3")
            target.writeBytes(byteArrayOf(1, 2, 3))
            val expected = byteArrayOf(9, 8, 7, 6)

            Mp3FileWriter.writeAtomically(target, listOf(expected))

            assertArrayEquals(expected, target.readBytes())
            assertFalse(directory.listFiles().orEmpty().any { it.name.endsWith(".tmp") })
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `copies temporary file when rename fails`() {
        val directory = Files.createTempDirectory("edge-tts-copy-fallback").toFile()
        try {
            val temp = directory.resolve("audio.mp3.tmp")
            val target = directory.resolve("audio.mp3")
            val expected = byteArrayOf(4, 5, 6, 7)
            temp.writeBytes(expected)
            target.writeBytes(byteArrayOf(1, 1, 1))

            Mp3FileWriter.moveTempFile(temp, target) { _, _ -> false }

            assertArrayEquals(expected, target.readBytes())
            assertFalse(temp.exists())
        } finally {
            directory.deleteRecursively()
        }
    }
}
