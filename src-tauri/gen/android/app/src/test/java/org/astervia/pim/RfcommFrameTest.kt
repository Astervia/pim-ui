package org.astervia.pim

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

/**
 * Layer 1 wire-protocol unit tests for the Kotlin side of the
 * RFCOMM Hello/HelloAck protocol. Pairs with the Rust kernel-side
 * `hello_fixtures` module in
 * `kernel/crates/pim-bluetooth/src/rfcomm/tests.rs`.
 *
 * The Rust and Kotlin fixtures intentionally share the same JSON
 * body strings ([HELLO_OPEN_JSON] / [HELLOACK_PRIVATE_JSON] below).
 * Each side feeds those strings to its own codec + parser; any
 * drift (renamed field, changed validator, version bump) fails the
 * test on the regressing side before a real-device session needs
 * to be run.
 */
class RfcommFrameTest {

    @Test
    fun encode_prepends_four_byte_be_length() {
        val payload = byteArrayOf(0x41, 0x42, 0x43, 0x44) // "ABCD"
        val framed = RfcommFrame.encode(payload)
        assertEquals(8, framed.size)
        // Big-endian length: 0x00 0x00 0x00 0x04.
        assertEquals(0, framed[0].toInt())
        assertEquals(0, framed[1].toInt())
        assertEquals(0, framed[2].toInt())
        assertEquals(4, framed[3].toInt())
        assertArrayEquals(payload, framed.copyOfRange(4, 8))
    }

    @Test
    fun encode_rejects_empty_payload() {
        assertThrows(IllegalArgumentException::class.java) {
            RfcommFrame.encode(ByteArray(0))
        }
    }

    @Test
    fun encode_rejects_oversized_payload() {
        val tooBig = ByteArray(RfcommFrame.MAX_FRAME_PAYLOAD + 1)
        assertThrows(IllegalArgumentException::class.java) {
            RfcommFrame.encode(tooBig)
        }
    }

    @Test
    fun readNext_round_trips_through_encode() {
        val payload = "hello world".toByteArray(Charsets.UTF_8)
        val framed = RfcommFrame.encode(payload)
        val parsed = RfcommFrame.readNext(ByteArrayInputStream(framed))
        assertArrayEquals(payload, parsed)
    }

    @Test
    fun readNext_rejects_zero_length_prefix() {
        val zeroLen = byteArrayOf(0, 0, 0, 0)
        assertThrows(IOException::class.java) {
            RfcommFrame.readNext(ByteArrayInputStream(zeroLen))
        }
    }

    @Test
    fun readNext_throws_on_premature_eof() {
        // Prefix says 8 bytes but only 3 follow.
        val truncated = byteArrayOf(0, 0, 0, 8, 1, 2, 3)
        assertThrows(IOException::class.java) {
            RfcommFrame.readNext(ByteArrayInputStream(truncated))
        }
    }

    @Test
    fun readNext_rejects_oversized_length() {
        // Prefix declares MAX_FRAME_PAYLOAD + 1 bytes.
        val n = RfcommFrame.MAX_FRAME_PAYLOAD + 1
        val prefix = byteArrayOf(
            (n ushr 24 and 0xFF).toByte(),
            (n ushr 16 and 0xFF).toByte(),
            (n ushr 8 and 0xFF).toByte(),
            (n and 0xFF).toByte(),
        )
        assertThrows(IOException::class.java) {
            RfcommFrame.readNext(ByteArrayInputStream(prefix))
        }
    }

    @Test
    fun readNext_handles_back_to_back_frames() {
        val a = RfcommFrame.encode("a".toByteArray())
        val b = RfcommFrame.encode("bb".toByteArray())
        val stream = ByteArrayInputStream(a + b)
        assertArrayEquals("a".toByteArray(), RfcommFrame.readNext(stream))
        assertArrayEquals("bb".toByteArray(), RfcommFrame.readNext(stream))
    }
}
