package org.astervia.pim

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
         * PIM service UUID — matches the Linux pim-bluetooth side. Both
         * peers register / connect to this UUID via insecure RFCOMM.
         * 8e2c1d20-7b4e-4f9b-9b9d-91c4d97f8e7a
         */
        val PIM_UUID: UUID = UUID.fromString("8e2c1d20-7b4e-4f9b-9b9d-91c4d97f8e7a")
        const val SERVICE_NAME = "PIM Mesh"
        const val LOCAL_LOOPBACK_PORT = 9100

        /** Buffer size for the bridge byte-pump loops. */
        private const val BRIDGE_BUF = 8 * 1024
    }

    @InvokeArg
    class ConnectArgs {
        lateinit var address: String
    }

    /** Open accept loop server socket (or null if not running). */
    private var serverSocket: BluetoothServerSocket? = null
    private val accepting = AtomicBoolean(false)
    private var acceptThread: Thread? = null

    /** Live bridge sessions — closed wholesale by `stopAll`. */
    private val bridges = CopyOnWriteArrayList<BridgeSession>()

    private fun adapter(): BluetoothAdapter? {
        val bm = activity.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return bm?.adapter
    }

    @Command
    fun listBondedDevices(invoke: Invoke) {
        val a = adapter()
        if (a == null || !a.isEnabled) {
            invoke.resolveObject(JSONArray())
            return
        }
        val arr = JSONArray()
        for (d: BluetoothDevice in a.bondedDevices) {
            val o = JSONObject()
            o.put("address", d.address)
            o.put("name", d.name ?: "")
            arr.put(o)
        }
        invoke.resolveObject(arr)
    }

    /**
     * Idempotent: if the accept loop is already running, returns
     * immediately. Otherwise registers an SDP record on `PIM_UUID`
     * and starts a thread that accepts inbound RFCOMM sockets.
     * Each accept spawns its own bridge thread pair.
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
        try {
            serverSocket = a.listenUsingInsecureRfcommWithServiceRecord(SERVICE_NAME, PIM_UUID)
        } catch (e: SecurityException) {
            invoke.reject("BLUETOOTH_CONNECT permission missing: ${e.message}")
            return
        } catch (e: IOException) {
            invoke.reject("listenUsingInsecureRfcomm failed: ${e.message}")
            return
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
                    startBridge(sock, originLabel = "in:${sock.remoteDevice?.address}")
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
            val out = JSONObject().put("address", args.address).put("success", false)
            invoke.resolveObject(out)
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
                val out = JSONObject().put("address", args.address).put("success", false)
                invoke.resolveObject(out)
                return@thread
            }
            val sock = try {
                device.createInsecureRfcommSocketToServiceRecord(PIM_UUID)
            } catch (e: SecurityException) {
                Log.w(TAG, "createInsecureRfcomm: ${e.message}")
                val out = JSONObject().put("address", args.address).put("success", false)
                invoke.resolveObject(out)
                return@thread
            } catch (e: IOException) {
                Log.w(TAG, "createInsecureRfcomm: ${e.message}")
                val out = JSONObject().put("address", args.address).put("success", false)
                invoke.resolveObject(out)
                return@thread
            }
            try {
                sock.connect()
            } catch (e: IOException) {
                Log.w(TAG, "rfcomm connect ${args.address} failed: ${e.message}")
                try { sock.close() } catch (_: IOException) {}
                val out = JSONObject().put("address", args.address).put("success", false)
                invoke.resolveObject(out)
                return@thread
            }
            startBridge(sock, originLabel = "out:${args.address}")
            val out = JSONObject().put("address", args.address).put("success", true)
            invoke.resolveObject(out)
        }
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
     * Wire a connected `BluetoothSocket` to a fresh TCP loopback
     * connection on `LOCAL_LOOPBACK_PORT`. Spawns two threads —
     * one per direction — and registers the session so `stopAll`
     * can close both halves.
     */
    private fun startBridge(btSock: BluetoothSocket, originLabel: String) {
        val tcpSock: Socket = try {
            Socket("127.0.0.1", LOCAL_LOOPBACK_PORT)
        } catch (e: IOException) {
            Log.w(TAG, "bridge[$originLabel] tcp connect failed: ${e.message}")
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
