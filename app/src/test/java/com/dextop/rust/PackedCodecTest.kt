package com.dextop.rust

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pins the Kotlin side of the packed little-endian codec shared with the
 * Rust typed JNI fast paths (v1.15.4). Rust unit tests pin the same
 * layout from the other direction.
 */
class PackedCodecTest {

    @Test
    fun writerReader_roundTripStringsAndCounts() {
        val w = PackedWriter()
        w.putU32(2)
        w.putStr("héllo 🌍")
        w.putStr("")
        w.putStr("https://example.com/a?b=c&d=e")
        val r = PackedReader(w.toByteArray())
        assertEquals(2L, r.readU32())
        assertEquals("héllo 🌍", r.readStr())
        assertEquals("", r.readStr())
        assertEquals("https://example.com/a?b=c&d=e", r.readStr())
    }

    @Test
    fun reader_decodesLittleEndianLongsAndFlags() {
        val buf = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
        buf.putLong(-1234567890123L)
        buf.put(3)
        val r = PackedReader(buf.array())
        assertEquals(-1234567890123L, r.readLong())
        assertEquals(3, r.readU8())
    }

    @Test
    fun reader_rejectsTruncatedAndOversizedStrings() {
        // Length prefix claims 100 bytes, none follow.
        val w = PackedWriter()
        w.putU32(100)
        try {
            PackedReader(w.toByteArray()).readStr()
            fail("expected rejection of oversized string")
        } catch (expected: Exception) {
            // expected: guard in PackedReader.readStr
        }
        // Negative length.
        val neg = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(-1).array()
        try {
            PackedReader(neg).readStr()
            fail("expected rejection of negative length")
        } catch (expected: Exception) {
            // expected: guard in PackedReader.readStr
        }
    }
}
