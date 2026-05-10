package org.astervia.pim

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSArray
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import android.app.Activity
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Tauri plugin: bonded-device enumeration plus a hand-off path that
 * spawns Kotlin threads to bridge bytes between
 * `BluetoothSocket` ↔ `127.0.0.1:<transport.listen_port>` so the
 * daemon's TCP transport sees RFCOMM peers as ordinary loopback
 * connections. Mirrors Linux `pim-bluetooth::rfcomm::bridge` shape;
 * intentionally diverges in mechanism because Android exposes BT
 * only via the Java API.
 *
 * Threading model: all blocking I/O lives on dedicated
 * `kotlin.concurrent.thread`s. The plugin's lifecycle is driven by
 * three commands:
 *   - listBondedDevices() → Array<{address, name}>
 *   - listenIncoming()    → Promise<void>  (idempotent accept loop)
 *   - connect(address)    → Promise<{address, success}>
 *   - stopAll()           → Promise<void>  (cancels every bridge)
 *
 * No JNI bridge is involved. The kernel side is platform-agnostic
 * for the TCP loopback path.
 */
@TauriPlugin
class BluetoothPlugin(private val activity: Activity) : Plugin(activity) {

    companion object {
        private const val TAG = "pim-bt-plugin"

        /**
         * PIM service UUID — registered via SDP as a fallback for
         * implementations that resolve UUID → channel rather than
         * dialing the raw channel. The Linux pim-bluetooth daemon
         * dials raw channel 22 directly, so the SDP record is
         * primarily there for non-pim BT discovery tools.
         * 8e2c1d20-7b4e-4f9b-9b9d-91c4d97f8e7a
         */
        val PIM_UUID: UUID = UUID.fromString("8e2c1d20-7b4e-4f9b-9b9d-91c4d97f8e7a")

        /**
         * Bluetooth Serial Port Profile UUID. We try this on dial as
         * a second path because the Linux desktop registers an SP SDP
         * record on channel 22 (`sudo sdptool add --channel=22 SP`)
         * to advertise its raw channel-22 listener — pim-bluetooth on
         * Linux otherwise has no SDP record at all. Android dialing
         * SPP_UUID resolves to channel 22 via SDP and the connect
         * lands on the desktop's listener.
         */
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")

        const val SERVICE_NAME = "PIM Mesh"
        const val LOCAL_LOOPBACK_PORT = 9100

        /**
         * RFCOMM channel pim-bluetooth on Linux binds and dials. Must
         * match `[bluetooth_rfcomm].channel` in the daemon config. We
         * pin this channel via the hidden BluetoothAdapter API so the
         * Linux raw-channel dial reaches us.
         */
        const val PIM_RFCOMM_CHANNEL = 22

        /** Buffer size for the bridge byte-pump loops. */
        private const val BRIDGE_BUF = 8 * 1024
    }

    @InvokeArg
    class EnsureNameArgs {
        /** Optional explicit override; falls back to "PIM-android-<addr-tail>". */
        var name: String? = null
    }

    @InvokeArg
    class ConnectArgs {
        lateinit var address: String
        /**
         * Absolute path to `pim.toml`. Used by [RfcommSession] to
         * derive the local Hello envelope (node_id, name, caps, mesh
         * tag) via the JNI helper. Required.
         */
        lateinit var configPath: String
    }

    @InvokeArg
    class ListenArgs {
        /**
         * Same `configPath` as [ConnectArgs.configPath]. Required so
         * inbound RFCOMM sessions can speak the Hello protocol with
         * the local identity baked in.
         */
        lateinit var configPath: String
    }

    /** Open accept loop server socket (or null if not running). */
    private var serverSocket: BluetoothServerSocket? = null
    private val accepting = AtomicBoolean(false)
    private var acceptThread: Thread? = null

    /**
     * Absolute path to `pim.toml`. Set by `listenIncoming(configPath)`
     * and `connect(configPath)`; read from the per-session handshake
     * thread to drive [RfcommSession]. Volatile so the value the
     * accept loop sees on a fresh inbound is always the latest a
     * caller passed in.
     */
    @Volatile
    private var configPath: String? = null

    /** Live bridge sessions — closed wholesale by `stopAll`. */
    private val bridges = CopyOnWriteArrayList<BridgeSession>()

    private fun adapter(): BluetoothAdapter? {
        val bm = activity.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return bm?.adapter
    }

    /**
     * Trigger Android's Nearby-devices runtime permission dialog
     * (BLUETOOTH_CONNECT/SCAN/ADVERTISE bundle on api 31+; on api ≤ 30
     * we fall back to the legacy ACCESS_FINE_LOCATION + BLUETOOTH_ADMIN
     * pair). Resolves with `{ <perm>: granted }` per Android's
     * `onRequestPermissionsResult` contract.
     */
    @Command
    fun ensurePermissions(invoke: Invoke) {
        val perms = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
            )
        } else {
            // Pre-Android-12 used BLUETOOTH + BLUETOOTH_ADMIN as install
            // perms and ACCESS_FINE_LOCATION at runtime for scans.
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        PermissionRequestRegistry.request(activity, invoke, perms)
    }

    @Command
    fun listBondedDevices(invoke: Invoke) {
        val a = adapter()
        // Use a plain Kotlin List<Map<String, String>> — Tauri's
        // Android bridge serializes that into a real JS array of
        // objects. `JSArray`/`JSObject` (Tauri's plugin types) round-
        // trip as `{ "values": [{ "nameValuePairs": { ... } }] }` on
        // the JS side because the bridge uses Jackson reflection on
        // their internal structure.
        val out = mutableListOf<Map<String, String>>()
        if (a == null || !a.isEnabled) {
            Log.w(TAG, "listBondedDevices: adapter null or disabled")
            invoke.resolveObject(out)
            return
        }
        val bonded = try {
            a.bondedDevices
        } catch (e: SecurityException) {
            Log.w(TAG, "listBondedDevices: BLUETOOTH_CONNECT not granted: ${e.message}")
            invoke.resolveObject(out)
            return
        }
        for (d: BluetoothDevice in bonded) {
            val name = try { d.name ?: "" } catch (_: SecurityException) { "" }
            val addr = try { d.address } catch (_: SecurityException) { "" }
            out.add(mapOf("address" to addr, "name" to name))
            Log.i(TAG, "  bonded: $addr name='$name' (matches PIM-: ${name.startsWith("PIM-")})")
        }
        Log.i(TAG, "listBondedDevices: ${out.size} devices bonded")
        invoke.resolveObject(out)
    }

    /**
     * Idempotent: if the accept loop is already running, returns
     * immediately. Otherwise registers an SDP record on `PIM_UUID`
     * and starts a thread that accepts inbound RFCOMM sockets.
     * Each accept spawns its own bridge thread pair after the
     * `Hello` handshake completes.
     */
    @Command
    fun listenIncoming(invoke: Invoke) {
        if (accepting.get()) {
            invoke.resolve()
            return
        }
        val a = adapter()
        if (a == null || !a.isEnabled) {
            invoke.reject("bluetooth adapter unavailable or disabled")
            return
        }
        val args = invoke.parseArgs(ListenArgs::class.java)
        configPath = args.configPath
        // Try the hidden API first to pin RFCOMM channel 22 — that's
        // the channel pim-bluetooth on Linux dials with no SDP lookup.
        // Fall back to the public listenUsingInsecureRfcommWithServiceRecord
        // (system-assigned channel + SDP UUID) so the listener still
        // works when the hidden API is locked down.
        serverSocket = bindOnPimChannel(a)
        if (serverSocket == null) {
            try {
                serverSocket = a.listenUsingInsecureRfcommWithServiceRecord(SERVICE_NAME, PIM_UUID)
                Log.w(TAG, "fell back to SDP-only listener — Linux raw-channel dial may miss us")
            } catch (e: SecurityException) {
                invoke.reject("BLUETOOTH_CONNECT permission missing: ${e.message}")
                return
            } catch (e: IOException) {
                invoke.reject("listenUsingInsecureRfcomm failed: ${e.message}")
                return
            }
        }
        accepting.set(true)
        acceptThread = thread(start = true, isDaemon = true, name = "pim-bt-accept") {
            Log.i(TAG, "rfcomm listener bound on $SERVICE_NAME")
            while (accepting.get()) {
                val ss = serverSocket ?: break
                val sock = try {
                    ss.accept()
                } catch (e: IOException) {
                    if (accepting.get()) {
                        Log.w(TAG, "accept failed: ${e.message}")
                    }
                    null
                }
                if (sock != null) {
                    Log.i(TAG, "rfcomm accept from ${sock.remoteDevice?.address}")
                    handshakeAndBridge(sock, initiator = false)
                }
            }
            Log.i(TAG, "accept loop exited")
        }
        invoke.resolve()
    }

    /**
     * Open an outbound RFCOMM socket to the given paired device and
     * start a bridge. Cancels device-discovery first per Android docs
     * (it slows down RFCOMM connect dramatically). Returns success/failure
     * after the connect completes — bridge runs after.
     */
    @Command
    fun connect(invoke: Invoke) {
        val args = invoke.parseArgs(ConnectArgs::class.java)
        val a = adapter()
        if (a == null || !a.isEnabled) {
            invoke.resolveObject(mapOf("address" to args.address, "success" to false))
            return
        }
        thread(start = true, isDaemon = true, name = "pim-bt-connect:${args.address}") {
            try {
                a.cancelDiscovery()
            } catch (_: SecurityException) {
                // BLUETOOTH_SCAN missing — non-fatal for outbound connect.
            }
            val device = try {
                a.getRemoteDevice(args.address)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "invalid bt address ${args.address}: ${e.message}")
                invoke.resolveObject(mapOf("address" to args.address, "success" to false))
                return@thread
            }
            // Dial path priority:
            //   1. Hidden raw-channel API on PIM_RFCOMM_CHANNEL — fastest
            //      when available, matches Linux pim-bluetooth's raw
            //      channel-22 listener directly.
            //   2. SDP UUID lookup on SPP_UUID — works against the
            //      `sdptool add --channel=22 SP` advertisement the
            //      Linux desktop registers as the SDP front for the
            //      raw channel-22 listener.
            //   3. SDP UUID lookup on PIM_UUID — works against
            //      Android peers (which register SDP records for
            //      this UUID via listenUsingInsecureRfcommWithServiceRecord).
            val sock = connectOnPimChannel(device)
                ?: dialUuid(device, SPP_UUID)
                ?: dialUuid(device, PIM_UUID)
            if (sock == null) {
                Log.w(TAG, "all RFCOMM dial paths failed for ${args.address}")
                invoke.resolveObject(mapOf("address" to args.address, "success" to false))
                return@thread
            }
            try {
                sock.connect()
            } catch (e: IOException) {
                Log.w(TAG, "rfcomm connect ${args.address} failed: ${e.message}")
                try { sock.close() } catch (_: IOException) {}
                invoke.resolveObject(mapOf("address" to args.address, "success" to false))
                return@thread
            }
            // Stash configPath so an inbound listener that came up
            // earlier (without one) can still drive the Hello on later
            // accepts. The connect-side path always has it.
            configPath = args.configPath
            val ok = handshakeAndBridge(sock, initiator = true)
            invoke.resolveObject(mapOf("address" to args.address, "success" to ok))
        }
    }

    /**
     * Rename the BluetoothAdapter so the Linux pim-daemon's
     * `device_name_prefix = "PIM-"` filter matches us. Idempotent: a
     * name already starting with "PIM-" is left alone.
     *
     * Returns `{ name, renamed }`. Most Androids expose
     * `BluetoothAdapter.setName` to apps holding `BLUETOOTH_CONNECT`;
     * a few OEMs deny it silently — `renamed` reflects the actual
     * adapter state after the call, not the success of the syscall.
     */
    @Command
    fun ensurePimName(invoke: Invoke) {
        val a = adapter()
        if (a == null || !a.isEnabled) {
            invoke.reject("bluetooth adapter unavailable or disabled")
            return
        }
        val args = try {
            invoke.parseArgs(EnsureNameArgs::class.java)
        } catch (_: Exception) {
            EnsureNameArgs()
        }
        val current = try { a.name ?: "" } catch (_: SecurityException) { "" }
        val target = args.name ?: run {
            // Use the bottom 6 hex of the BT MAC as a stable suffix so
            // multiple PIM phones in the same room don't collide on
            // adapter name.
            val tail = try {
                a.address.replace(":", "").takeLast(6)
            } catch (_: SecurityException) {
                "android"
            }
            "PIM-android-$tail"
        }
        if (current.startsWith("PIM-")) {
            invoke.resolveObject(mapOf("name" to current, "renamed" to false))
            return
        }
        val ok = try {
            a.setName(target)
        } catch (e: SecurityException) {
            Log.w(TAG, "setName SecurityException: ${e.message}")
            false
        }
        val after = try { a.name ?: "" } catch (_: SecurityException) { current }
        invoke.resolveObject(mapOf("name" to after, "renamed" to (ok && after.startsWith("PIM-"))))
    }

    /**
     * Tear down the accept loop and every live bridge. After this
     * call returns the plugin is back to a clean state.
     */
    @Command
    fun stopAll(invoke: Invoke) {
        accepting.set(false)
        try { serverSocket?.close() } catch (_: IOException) {}
        serverSocket = null
        acceptThread = null
        for (b in bridges) {
            b.close()
        }
        bridges.clear()
        invoke.resolve()
    }

    /**
     * Drive the RFCOMM Hello/HelloAck handshake on [btSock] and, on
     * success, wire it into the byte-pump bridge to TCP loopback.
     * Returns true when the bridge came up.
     *
     * The handshake runs synchronously on the calling thread, which
     * is either the dedicated `pim-bt-connect:<addr>` outbound thread
     * or the `pim-bt-accept` accept loop — both blocking-IO threads,
     * so the synchronous read is fine.
     *
     * On any handshake failure the BT socket is closed and the
     * bridge is NOT started. The caller's `connect` Tauri command
     * resolves with `success = false` so the JS layer can decide
     * whether to retry.
     */
    private fun handshakeAndBridge(btSock: BluetoothSocket, initiator: Boolean): Boolean {
        val cfg = configPath
        if (cfg == null) {
            Log.w(TAG, "handshakeAndBridge: configPath not set; closing inbound socket")
            try { btSock.close() } catch (_: IOException) {}
            return false
        }
        val established = try {
            RfcommSession.runHandshake(btSock, initiator, cfg)
        } catch (e: IOException) {
            Log.w(TAG, "rfcomm handshake failed: ${e.message}")
            try { btSock.close() } catch (_: IOException) {}
            return false
        }
        val peerNodeId = try {
            hexToBytes(established.peer.nodeId)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "rfcomm: peer node_id not 16-byte hex: ${e.message}")
            try { btSock.close() } catch (_: IOException) {}
            return false
        }
        val originLabel = "${if (initiator) "out" else "in"}:${established.bdAddr}"
        startBridge(btSock, originLabel = originLabel, peerNodeId = peerNodeId)
        // Tell the daemon a peer just appeared on the loopback bridge
        // so it elects itself as the Noise initiator when its NodeId
        // is lower than the peer's. Mirrors what the Linux-side
        // `RfcommEvent::Discovered` handler does in `pim-daemon::app`.
        try {
            PimDaemon.nativeNotifyRfcommPeerDiscovered(established.peer.nodeId)
        } catch (e: Throwable) {
            Log.w(TAG, "nativeNotifyRfcommPeerDiscovered failed: ${e.message}")
        }
        return true
    }

    /**
     * Decode a 32-character lowercase-hex NodeId into the 16-byte
     * representation pim-transport expects as the first message on a
     * fresh TCP connection. Throws on non-hex input or wrong length.
     */
    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length == 32) { "expected 32 hex chars, got ${hex.length}" }
        val out = ByteArray(16)
        for (i in 0 until 16) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "bad hex at offset ${i * 2}" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /**
     * Wire a connected `BluetoothSocket` to a fresh TCP loopback
     * connection on `LOCAL_LOOPBACK_PORT`. Spawns two threads —
     * one per direction — and registers the session so `stopAll`
     * can close both halves.
     *
     * Mirrors `pim-bluetooth/src/rfcomm/bridge.rs`: writes the
     * REMOTE peer's 16-byte NodeId into the local TCP socket as the
     * very first 16 bytes so the daemon's `TcpTransport::handle_incoming`
     * identifies the bridged peer correctly. Without this prefix the
     * daemon's listener stays blocked reading 16 bytes that never
     * come, the Noise handshake never starts, and the peer never
     * appears in `peers.list`.
     */
    private fun startBridge(
        btSock: BluetoothSocket,
        originLabel: String,
        peerNodeId: ByteArray,
    ) {
        require(peerNodeId.size == 16) { "peerNodeId must be 16 bytes" }
        val tcpSock: Socket = try {
            Socket("127.0.0.1", LOCAL_LOOPBACK_PORT)
        } catch (e: IOException) {
            Log.w(TAG, "bridge[$originLabel] tcp connect failed: ${e.message}")
            try { btSock.close() } catch (_: IOException) {}
            return
        }
        try {
            tcpSock.tcpNoDelay = true
        } catch (_: Exception) {
            // Non-fatal — Android sockets honour Nagle by default;
            // the loopback path is short anyway.
        }
        try {
            tcpSock.getOutputStream().write(peerNodeId)
            tcpSock.getOutputStream().flush()
        } catch (e: IOException) {
            Log.w(TAG, "bridge[$originLabel] inject peer node_id failed: ${e.message}")
            try { tcpSock.close() } catch (_: IOException) {}
            try { btSock.close() } catch (_: IOException) {}
            return
        }
        val session = BridgeSession(btSock, tcpSock, originLabel)
        bridges.add(session)

        // BT → TCP
        thread(start = true, isDaemon = true, name = "pim-bt-bridge-rx:$originLabel") {
            val buf = ByteArray(BRIDGE_BUF)
            try {
                val input = btSock.inputStream
                val output = tcpSock.getOutputStream()
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    output.flush()
                }
            } catch (_: IOException) {
                // Either side closed.
            } finally {
                session.close()
                bridges.remove(session)
            }
        }

        // TCP → BT
        thread(start = true, isDaemon = true, name = "pim-bt-bridge-tx:$originLabel") {
            val buf = ByteArray(BRIDGE_BUF)
            try {
                val input = tcpSock.getInputStream()
                val output = btSock.outputStream
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    output.flush()
                }
            } catch (_: IOException) {
                // Either side closed.
            } finally {
                session.close()
                bridges.remove(session)
            }
        }
        Log.i(TAG, "bridge[$originLabel] up")
    }

    /**
     * Dial `device` using a UUID-based RFCOMM SDP lookup. Returns
     * null on any failure so the caller can try the next path. The
     * caller still has to invoke `connect()` on the returned socket
     * to complete the link.
     */
    private fun dialUuid(device: BluetoothDevice, uuid: UUID): BluetoothSocket? {
        return try {
            device.createInsecureRfcommSocketToServiceRecord(uuid)
        } catch (e: Throwable) {
            Log.w(TAG, "dial uuid=$uuid failed: ${e.message}")
            null
        }
    }

    /**
     * Reflectively call the hidden
     * `BluetoothAdapter.listenUsingInsecureRfcommOn(int)` to bind
     * RFCOMM channel [PIM_RFCOMM_CHANNEL] directly. The public
     * variant of this method only accepts a UUID and lets the system
     * pick a channel, which doesn't match Linux pim-bluetooth's
     * raw-channel dial. Returns null if the hidden API is locked
     * down (modern Android grey/blacklist enforcement) so the caller
     * can fall back to the SDP listener.
     */
    private fun bindOnPimChannel(a: BluetoothAdapter): BluetoothServerSocket? {
        return try {
            val m = a.javaClass.getMethod(
                "listenUsingInsecureRfcommOn",
                Int::class.javaPrimitiveType,
            )
            val ss = m.invoke(a, PIM_RFCOMM_CHANNEL) as? BluetoothServerSocket
            if (ss != null) {
                Log.i(TAG, "rfcomm bound on channel $PIM_RFCOMM_CHANNEL via hidden API")
            }
            ss
        } catch (e: Throwable) {
            Log.w(
                TAG,
                "hidden listenUsingInsecureRfcommOn unavailable, falling back to SDP listener: ${e.message}",
            )
            null
        }
    }

    /**
     * Reflectively call the hidden
     * `BluetoothDevice.createInsecureRfcommSocket(int)` to dial
     * channel [PIM_RFCOMM_CHANNEL] directly. Returns null on any
     * failure so the caller can fall back to the UUID-based dial.
     */
    private fun connectOnPimChannel(device: BluetoothDevice): BluetoothSocket? {
        return try {
            val m = device.javaClass.getMethod(
                "createInsecureRfcommSocket",
                Int::class.javaPrimitiveType,
            )
            val s = m.invoke(device, PIM_RFCOMM_CHANNEL) as? BluetoothSocket
            if (s != null) {
                Log.i(TAG, "rfcomm dial channel $PIM_RFCOMM_CHANNEL via hidden API")
            }
            s
        } catch (e: Throwable) {
            Log.w(
                TAG,
                "hidden createInsecureRfcommSocket unavailable, falling back to UUID dial: ${e.message}",
            )
            null
        }
    }

    /**
     * Holds both halves of a bridge so `stopAll` can shut them in one
     * call. Closing is idempotent.
     */
    private class BridgeSession(
        private val bt: BluetoothSocket,
        private val tcp: Socket,
        val label: String,
    ) {
        private val closed = AtomicBoolean(false)
        fun close() {
            if (!closed.compareAndSet(false, true)) return
            try { bt.close() } catch (_: IOException) {}
            try { tcp.close() } catch (_: IOException) {}
        }
    }
}
