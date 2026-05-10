package org.astervia.pim

import android.bluetooth.BluetoothSocket
import android.util.Log
import java.io.IOException
import org.json.JSONObject

/**
 * Drives the RFCOMM Hello/HelloAck handshake on a freshly connected
 * [BluetoothSocket]. Spec:
 * `kernel/docs/architecture/transports/bt-rfcomm-protocol.md`.
 *
 * The acceptor (server side) reads the peer's `hello` first and
 * replies with its own `hello-ack`. The initiator (client side) sends
 * `hello` and waits for the `hello-ack`. After the exchange both
 * peers can hand the socket off to the byte-pump bridge to TCP
 * loopback.
 *
 * Mesh-membership policy:
 *   - Local on private mesh, peer sends `mesh_tag` matching the
 *     expected HMAC → accept.
 *   - Local on private mesh, peer's `mesh_tag` missing or mismatched →
 *     reject (`mesh_mismatch`).
 *   - Local on open mesh, peer sends a `mesh_tag` → reject
 *     (`mesh_mismatch`).
 *   - Local on open mesh, peer omits `mesh_tag` → accept.
 *
 * This mirrors the Linux `pim-bluetooth-rfcomm::session::handshake`
 * behaviour byte-for-byte.
 */
internal object RfcommSession {
    private const val TAG = "pim-bt-plugin"

    /**
     * Result of a successful handshake. The caller passes [peer] into
     * the byte-pump bridge for diagnostic logging and (eventually) the
     * `bd_addr ↔ NodeId` correlation in `peer_directory`.
     */
    data class Established(val peer: HelloMsg, val bdAddr: String)

    /**
     * Run the handshake on [btSock]. [initiator] is `true` when this
     * side dialed the peer; `false` when we accepted an inbound channel.
     * [configPath] is the absolute path to `pim.toml` so the JNI
     * helpers can re-derive the local identity.
     *
     * Throws [IOException] on any wire-level failure (bad JSON,
     * version mismatch, mesh-tag mismatch, EOF, etc.). The caller is
     * expected to close the socket on throw.
     */
    fun runHandshake(
        btSock: BluetoothSocket,
        initiator: Boolean,
        configPath: String,
    ): Established {
        val bdAddr = try { btSock.remoteDevice?.address ?: "?" } catch (_: SecurityException) { "?" }

        val localJson = PimDaemon.nativeLocalIdentity(configPath)
            ?: throw IOException("nativeLocalIdentity returned null — check logcat for the error")
        val local = parseLocalJson(localJson)

        val outgoing = HelloMsg(
            kind = if (initiator) HelloMsg.KIND_HELLO else HelloMsg.KIND_HELLO_ACK,
            v = HelloMsg.HELLO_VERSION,
            nodeId = local.nodeId,
            name = local.name,
            platform = local.platform,
            caps = local.caps,
            meshTag = local.meshTag,
        )

        if (initiator) {
            sendFrame(btSock, outgoing)
        }

        val want = if (initiator) HelloMsg.KIND_HELLO_ACK else HelloMsg.KIND_HELLO
        val peerFrame = try {
            RfcommFrame.readNext(btSock.inputStream)
        } catch (e: IOException) {
            throw IOException("read peer hello: ${e.message}", e)
        }
        val peer = try {
            HelloMsg.parse(peerFrame)
        } catch (e: IllegalArgumentException) {
            throw IOException("parse peer hello: ${e.message}", e)
        }
        if (peer.kind != want) {
            throw IOException("unexpected handshake msg: ${peer.kind} (wanted $want)")
        }

        verifyMeshTag(local.meshTag, peer, configPath)

        if (!initiator) {
            sendFrame(btSock, outgoing)
        }

        Log.i(
            TAG,
            "rfcomm handshake ok bd=$bdAddr peer_node=${peer.nodeId.take(8)}.. " +
                "initiator=$initiator caps=${peer.caps}",
        )
        return Established(peer = peer, bdAddr = bdAddr)
    }

    private fun sendFrame(btSock: BluetoothSocket, msg: HelloMsg) {
        val frame = RfcommFrame.encode(msg.toJsonBytes())
        try {
            btSock.outputStream.write(frame)
            btSock.outputStream.flush()
        } catch (e: IOException) {
            throw IOException("write hello frame: ${e.message}", e)
        }
    }

    /**
     * Spec policy: open ↔ private hard-rejects at the BT layer.
     *
     *   - localTag null + peer.meshTag != null → reject
     *   - localTag != null + peer.meshTag null → reject
     *   - both non-null → expect peer.meshTag ==
     *     HMAC(local_mesh_key, peer.nodeId). Compute via JNI helper
     *     so the key never crosses to Kotlin.
     */
    private fun verifyMeshTag(
        localTag: String?,
        peer: HelloMsg,
        configPath: String,
    ) {
        if (localTag == null && peer.meshTag != null) {
            throw IOException("mesh_mismatch: local=open peer=private")
        }
        if (localTag != null && peer.meshTag == null) {
            throw IOException("mesh_mismatch: local=private peer=open")
        }
        if (localTag != null && peer.meshTag != null) {
            val expected = PimDaemon.nativeComputeMeshTag(configPath, peer.nodeId)
                ?: throw IOException("mesh_mismatch: local mesh tag derivation failed")
            if (!constantTimeEquals(expected, peer.meshTag)) {
                throw IOException("mesh_mismatch: peer.mesh_tag did not verify")
            }
        }
    }

    /**
     * Constant-time string comparison. Avoids leaking the position of
     * the first mismatch via timing for the mesh_tag check.
     */
    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].code xor b[i].code)
        }
        return diff == 0
    }

    /** Decoded view of the `nativeLocalIdentity` JSON envelope. */
    private data class LocalIdentity(
        val nodeId: String,
        val name: String,
        val platform: String,
        val caps: List<String>,
        val meshTag: String?,
    )

    private fun parseLocalJson(json: String): LocalIdentity {
        val obj = JSONObject(json)
        val capsJson = obj.optJSONArray("caps")
            ?: throw IOException("nativeLocalIdentity returned no 'caps' array")
        val caps = (0 until capsJson.length()).map { capsJson.optString(it) }
        return LocalIdentity(
            nodeId = obj.optString("node_id"),
            name = obj.optString("name"),
            platform = obj.optString("platform"),
            caps = caps,
            meshTag = if (obj.has("mesh_tag") && !obj.isNull("mesh_tag")) {
                obj.optString("mesh_tag")
            } else null,
        )
    }
}
