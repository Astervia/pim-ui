package org.astervia.pim

import java.io.IOException
import java.io.InputStream

/**
 * Length-prefixed frame codec for the RFCOMM Hello/HelloAck protocol.
 * Byte-for-byte equivalent to `kernel/crates/pim-bluetooth/src/rfcomm/frame.rs`.
 *
 * Wire format:
 *
 * ```
 * +----------------+-------------------------+
 * | length: u32 BE | payload: utf-8 bytes    |
 * | (4 bytes)      | (length bytes)          |
 * +----------------+-------------------------+
 * ```
 *
 * Authoritative spec:
 * `kernel/docs/architecture/transports/bt-rfcomm-protocol.md`.
 *
 * The codec is deliberately tiny — Hello/HelloAck are the only two
 * frames the Kotlin side handles. Post-handshake the bridge to TCP
 * loopback takes over and the daemon sees `pim-protocol::TransportFrame`
 * bytes that happen to use the same length-prefix convention.
 */
internal object RfcommFrame {
    /** Reject frames larger than this; mirrors `MAX_FRAME_PAYLOAD` in Rust. */
    const val MAX_FRAME_PAYLOAD: Int = 65_536

    /** Wrap [payload] with a 4-byte big-endian length prefix. */
    fun encode(payload: ByteArray): ByteArray {
        require(payload.isNotEmpty()) { "frame size 0 is reserved for future framing extensions" }
        require(payload.size <= MAX_FRAME_PAYLOAD) {
            "frame size ${payload.size} exceeds max $MAX_FRAME_PAYLOAD"
        }
        val out = ByteArray(4 + payload.size)
        val n = payload.size
        out[0] = (n ushr 24 and 0xFF).toByte()
        out[1] = (n ushr 16 and 0xFF).toByte()
        out[2] = (n ushr 8 and 0xFF).toByte()
        out[3] = (n and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 4, payload.size)
        return out
    }

    /**
     * Block until exactly one full frame has been read from [input].
     *
     * Throws [IOException] on:
     *   - EOF before the prefix or payload completes (`peer disconnected`),
     *   - `length == 0` (reserved),
     *   - `length > MAX_FRAME_PAYLOAD` (rejected by the spec).
     *
     * Doesn't keep an internal buffer between calls — the protocol only
     * exchanges two frames per session, so the simpler "one call ↔ one
     * frame" shape avoids accidental state leaks.
     */
    fun readNext(input: InputStream): ByteArray {
        val prefix = ByteArray(4)
        readFully(input, prefix, 4)
        val n = (prefix[0].toInt() and 0xFF shl 24) or
            (prefix[1].toInt() and 0xFF shl 16) or
            (prefix[2].toInt() and 0xFF shl 8) or
            (prefix[3].toInt() and 0xFF)
        if (n == 0) throw IOException("frame size 0 is reserved")
        if (n > MAX_FRAME_PAYLOAD) {
            throw IOException("frame size $n exceeds max $MAX_FRAME_PAYLOAD")
        }
        val payload = ByteArray(n)
        readFully(input, payload, n)
        return payload
    }

    /**
     * Read exactly [n] bytes into [dst] from [input], throwing on EOF.
     * Wraps `InputStream.read` (which can return short reads) the way
     * Rust's `read_exact` does.
     */
    private fun readFully(input: InputStream, dst: ByteArray, n: Int) {
        var off = 0
        while (off < n) {
            val r = input.read(dst, off, n - off)
            if (r <= 0) throw IOException("EOF after $off of $n bytes")
            off += r
        }
    }
}
