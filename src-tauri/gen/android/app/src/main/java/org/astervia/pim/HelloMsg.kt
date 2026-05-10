package org.astervia.pim

import org.json.JSONArray
import org.json.JSONObject

/**
 * Hello / HelloAck JSON envelope shared by every RFCOMM-capable PIM
 * peer. Spec: `kernel/docs/architecture/transports/bt-rfcomm-protocol.md`.
 *
 * The `type` field on the wire is `"hello"` or `"hello-ack"`. We use
 * `kind` in the Kotlin record to mirror the Rust struct that uses
 * `serde rename = "type"` — the JSON serialisation is identical.
 *
 * `meshTag` is null on the open mesh and 32-hex on a private mesh.
 * Receivers on a private mesh require it to be present and matching
 * (constant-time compare); receivers on the open mesh require it to
 * be absent. Open ↔ private is hard-rejected at the RFCOMM layer.
 */
internal data class HelloMsg(
    val kind: String,
    val v: Int,
    val nodeId: String,
    val name: String,
    val platform: String,
    val caps: List<String>,
    val meshTag: String?,
) {
    /** Serialise to the wire envelope — `type` (not `kind`), JSON UTF-8 bytes. */
    fun toJsonBytes(): ByteArray {
        val obj = JSONObject().apply {
            put("type", kind)
            put("v", v)
            put("node_id", nodeId)
            put("name", name)
            put("platform", platform)
            put("caps", JSONArray().apply { caps.forEach { put(it) } })
            // Omit `mesh_tag` entirely on the open mesh (matches the
            // Rust `#[serde(default, skip_serializing_if = "Option::is_none")]`).
            if (meshTag != null) put("mesh_tag", meshTag)
        }
        return obj.toString().toByteArray(Charsets.UTF_8)
    }

    companion object {
        const val HELLO_VERSION: Int = 1
        const val KIND_HELLO: String = "hello"
        const val KIND_HELLO_ACK: String = "hello-ack"
        const val KIND_ERROR: String = "error"

        /**
         * Parse a frame payload as a Hello envelope. Returns the parsed
         * record; throws [IllegalArgumentException] on a structurally
         * invalid envelope or when the version doesn't match.
         *
         * The caller checks [HelloMsg.kind] against what it expected
         * (`hello` for the acceptor, `hello-ack` for the initiator)
         * and rejects the channel on mismatch.
         */
        fun parse(payload: ByteArray): HelloMsg {
            val text = String(payload, Charsets.UTF_8)
            val obj = try {
                JSONObject(text)
            } catch (e: Throwable) {
                throw IllegalArgumentException("hello payload is not valid JSON: ${e.message}")
            }
            val kind = obj.optString("type")
            require(kind.isNotEmpty()) { "hello: missing 'type'" }
            val v = obj.optInt("v", -1)
            require(v == HELLO_VERSION) { "hello: version mismatch (peer=$v, ours=$HELLO_VERSION)" }
            val nodeId = obj.optString("node_id")
            require(nodeId.length == 32 && nodeId.all { isHex(it) }) {
                "hello: invalid node_id (got '$nodeId')"
            }
            val name = obj.optString("name")
            require(name.isNotEmpty()) { "hello: missing 'name'" }
            val platform = obj.optString("platform")
            require(platform.isNotEmpty()) { "hello: missing 'platform'" }
            val capsJson = obj.optJSONArray("caps")
                ?: throw IllegalArgumentException("hello: missing 'caps' array")
            val caps = (0 until capsJson.length()).map { capsJson.optString(it) }
            require(caps.all { it.isNotEmpty() }) { "hello: empty cap entry" }
            val meshTag = if (obj.has("mesh_tag") && !obj.isNull("mesh_tag")) {
                val t = obj.optString("mesh_tag")
                require(t.length == 64 && t.all { isHex(it) }) {
                    "hello: invalid mesh_tag (got '$t')"
                }
                t
            } else {
                null
            }
            return HelloMsg(
                kind = kind,
                v = v,
                nodeId = nodeId,
                name = name,
                platform = platform,
                caps = caps,
                meshTag = meshTag,
            )
        }

        private fun isHex(c: Char): Boolean =
            (c in '0'..'9') || (c in 'a'..'f') || (c in 'A'..'F')
    }
}
