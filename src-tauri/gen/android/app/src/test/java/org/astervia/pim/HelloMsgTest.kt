package org.astervia.pim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * Cross-language Hello / HelloAck fixture tests. The JSON body
 * strings here are byte-for-byte identical to the canonical
 * fixtures in `kernel/crates/pim-bluetooth/src/rfcomm/tests.rs`
 * (`HELLO_OPEN_JSON`, `HELLOACK_PRIVATE_JSON`). Each implementation
 * decodes its own fixture and verifies the parsed fields — if
 * either side regresses on schema, validators, or version handling,
 * the test fails on that side before any real-device session.
 *
 * We deliberately don't compare re-encoded byte outputs across
 * languages: `serde_json` and `org.json` may serialise keys in
 * different orders, which would yield byte-different but
 * semantically-identical envelopes. Decode-side equivalence is
 * what catches the drift class that actually breaks the wire.
 */
class HelloMsgTest {

    companion object {
        /** Mirror of `HELLO_OPEN_JSON` in tests.rs. */
        const val HELLO_OPEN_JSON: String =
            """{"type":"hello","v":1,"node_id":"00112233445566778899aabbccddeeff",""" +
                """"name":"PIM-fixture","platform":"linux",""" +
                """"caps":["mesh-v1","gateway-v1"]}"""

        /** Mirror of `HELLOACK_PRIVATE_JSON` in tests.rs. */
        const val HELLOACK_PRIVATE_JSON: String =
            """{"type":"hello-ack","v":1,""" +
                """"node_id":"ffeeddccbbaa99887766554433221100",""" +
                """"name":"PIM-private","platform":"android",""" +
                """"caps":["mesh-v1"],""" +
                """"mesh_tag":"00112233445566778899aabbccddeeff""" +
                """00112233445566778899aabbccddeeff"}"""
    }

    @Test
    fun parses_open_hello_fixture() {
        val msg = HelloMsg.parse(HELLO_OPEN_JSON.toByteArray(Charsets.UTF_8))
        assertEquals(HelloMsg.KIND_HELLO, msg.kind)
        assertEquals(1, msg.v)
        assertEquals("00112233445566778899aabbccddeeff", msg.nodeId)
        assertEquals("PIM-fixture", msg.name)
        assertEquals("linux", msg.platform)
        assertEquals(listOf("mesh-v1", "gateway-v1"), msg.caps)
        assertNull("open mesh fixture must not carry mesh_tag", msg.meshTag)
    }

    @Test
    fun parses_private_helloack_fixture() {
        val msg = HelloMsg.parse(HELLOACK_PRIVATE_JSON.toByteArray(Charsets.UTF_8))
        assertEquals(HelloMsg.KIND_HELLO_ACK, msg.kind)
        assertEquals(1, msg.v)
        assertEquals("ffeeddccbbaa99887766554433221100", msg.nodeId)
        assertEquals("android", msg.platform)
        assertEquals(listOf("mesh-v1"), msg.caps)
        val tag = msg.meshTag
        assertTrue("private mesh fixture must carry mesh_tag", tag != null)
        assertEquals(64, tag!!.length)
        assertTrue("mesh_tag must be lowercase hex", tag.all { it.isHex() })
    }

    @Test
    fun rejects_version_mismatch() {
        val bad =
            """{"type":"hello","v":2,"node_id":"00112233445566778899aabbccddeeff",""" +
                """"name":"PIM-x","platform":"linux","caps":["mesh-v1"]}"""
        assertThrows(IllegalArgumentException::class.java) {
            HelloMsg.parse(bad.toByteArray(Charsets.UTF_8))
        }
    }

    @Test
    fun rejects_missing_node_id() {
        val bad =
            """{"type":"hello","v":1,"name":"PIM-x","platform":"linux",""" +
                """"caps":["mesh-v1"]}"""
        assertThrows(IllegalArgumentException::class.java) {
            HelloMsg.parse(bad.toByteArray(Charsets.UTF_8))
        }
    }

    @Test
    fun rejects_malformed_node_id_length() {
        // 31 hex chars — short by one.
        val bad =
            """{"type":"hello","v":1,"node_id":"0011223344556677889aabbccddeeff",""" +
                """"name":"PIM-x","platform":"linux","caps":["mesh-v1"]}"""
        assertThrows(IllegalArgumentException::class.java) {
            HelloMsg.parse(bad.toByteArray(Charsets.UTF_8))
        }
    }

    @Test
    fun rejects_malformed_mesh_tag_length() {
        // 63 hex chars — short by one.
        val bad =
            """{"type":"hello-ack","v":1,""" +
                """"node_id":"00112233445566778899aabbccddeeff",""" +
                """"name":"PIM-x","platform":"android","caps":["mesh-v1"],""" +
                """"mesh_tag":"0011223344556677889aabbccddeeff""" +
                """00112233445566778899aabbccddeeff"}"""
        assertThrows(IllegalArgumentException::class.java) {
            HelloMsg.parse(bad.toByteArray(Charsets.UTF_8))
        }
    }

    @Test
    fun round_trip_through_frame_codec() {
        // Build a Hello locally, encode it as a length-prefixed frame,
        // decode the frame, parse the body, assert all fields match.
        // Catches regressions where encode + decode + parse drift
        // relative to each other.
        val original = HelloMsg(
            kind = HelloMsg.KIND_HELLO,
            v = HelloMsg.HELLO_VERSION,
            nodeId = "0123456789abcdef0123456789abcdef",
            name = "PIM-roundtrip",
            platform = "android",
            caps = listOf("mesh-v1"),
            meshTag = null,
        )
        val framed = RfcommFrame.encode(original.toJsonBytes())
        val payload = RfcommFrame.readNext(ByteArrayInputStream(framed))
        val parsed = HelloMsg.parse(payload)
        assertEquals(original.kind, parsed.kind)
        assertEquals(original.v, parsed.v)
        assertEquals(original.nodeId, parsed.nodeId)
        assertEquals(original.name, parsed.name)
        assertEquals(original.platform, parsed.platform)
        assertEquals(original.caps, parsed.caps)
        assertNull(parsed.meshTag)
    }

    private fun Char.isHex(): Boolean =
        (this in '0'..'9') || (this in 'a'..'f') || (this in 'A'..'F')
}
