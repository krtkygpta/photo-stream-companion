package dev.cmf.photostream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoStreamTest {

    @Test
    fun startAndDoneMatchThePythonSender() {
        val messages = PhotoStream.messages(64, 64, ByteArray(64 * 64 * 2))
        assertArrayEquals(byteArrayOf(0xB5.toByte(), 1, 64, 0, 64, 0), messages.first())
        assertArrayEquals(byteArrayOf(0xB5.toByte(), 3), messages.last())
        assertEquals(2 + (64 * 64 * 2 + 119) / 120, messages.size)
        assertEquals(messages.size, PhotoStream.messageCount(64, 64))
    }

    @Test
    fun dataChunksAreEvenBoundedAndContiguous() {
        val rgb = ByteArray(1000) { it.toByte() } // 500 px: not a multiple of CHUNK
        val messages = PhotoStream.messages(25, 20, rgb)
        var offset = 0
        for (message in messages.drop(1).dropLast(1)) {
            assertEquals(0xB5.toByte(), message[0])
            assertEquals(2, message[1].toInt())
            val at = (message[2].toInt() and 0xFF) or
                ((message[3].toInt() and 0xFF) shl 8) or
                ((message[4].toInt() and 0xFF) shl 16) or
                ((message[5].toInt() and 0xFF) shl 24)
            assertEquals(offset, at)
            assertTrue(at % 2 == 0)
            val payload = message.size - 6
            assertTrue("payload $payload", payload in 1..PhotoStream.CHUNK && payload % 2 == 0)
            offset += payload
        }
        assertEquals(rgb.size, offset)
        assertTrue(messages.all { it.size % 2 == 0 && it.size <= 126 })
    }

    @Test
    fun refusesBadGeometry() {
        assertTrue(runCatching { PhotoStream.messages(467, 1, ByteArray(934)) }.isFailure)
        assertTrue(runCatching { PhotoStream.messages(2, 2, ByteArray(7)) }.isFailure)
        assertTrue(runCatching { PhotoStream.fitSize(0, 10) }.isFailure)
    }

    @Test
    fun fitSizeKeepsAspectInsideTheDisc() {
        assertEquals(300 to 150, PhotoStream.fitSize(1000, 500))
        assertEquals(75 to 300, PhotoStream.fitSize(200, 800))
        assertEquals(100 to 50, PhotoStream.fitSize(100, 50)) // never upscales
        val (w, h) = PhotoStream.fitSize(3024, 4032)
        assertTrue(w <= 300 && h <= 300)
        assertEquals(225, w) // portrait: h hits the cap first, width keeps the aspect (3024/4032 * 300)
        assertEquals(300, h)
    }

    @Test
    fun rgb565FlattensAlphaAndPacksLittleEndian() {
        val out = PhotoStream.rgb565(
            intArrayOf(0xFFFFFFFF.toInt(), 0xFFFF0000.toInt(), 0x00FF00FF, 0x80FFFFFF.toInt()),
        )
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xFF.toByte()), out.copyOfRange(0, 2)) // white
        assertArrayEquals(byteArrayOf(0x00, 0xF8.toByte()), out.copyOfRange(2, 4)) // red
        assertArrayEquals(byteArrayOf(0x00, 0x00), out.copyOfRange(4, 6)) // transparent -> black
        // half-transparent white: r = g = b = 128 -> 0x8410
        assertArrayEquals(byteArrayOf(0x10, 0x84.toByte()), out.copyOfRange(6, 8))
    }
}
