package org.astervia.pim

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.Plugin
import android.app.Activity
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Tauri plugin: bonded-device enumeration plus a hand-off path that
 * spawns a Kotlin coroutine to open an insecure RFCOMM
 * `BluetoothSocket` on a fixed PIM UUID. The byte stream is bridged
 * to a local TCP loopback that the daemon's `pim-transport` listens
 * on, mirroring the Linux `rfcomm/bridge.rs` model.
 *
 * Commands:
 *   - listBondedDevices()        → Array<{address, name}>
 *   - listenIncoming()           → Promise<void>  (starts accept loop)
 *   - connect(address)           → Promise<{address, success}>
 *   - stopAll()                  → Promise<void>
 *
 * Phase B caveat: the actual RFCOMM byte-bridge runs entirely in the
 * Kotlin coroutine pool. Pairs of (BluetoothSocket, java.net.Socket)
 * shuffle bytes between Bluetooth and 127.0.0.1:<transport.listen_port>.
 * No JNI hand-off required — the daemon already accepts TCP from
 * loopback. This intentionally diverges from the Linux raw-socket
 * design because Android exposes BT only via the Java API.
 */
@TauriPlugin
class BluetoothPlugin(private val activity: Activity) : Plugin(activity) {

    companion object {
        // PIM_UUID — random v4 UUID generated for the project. Both
        // sides use this for `listenUsingInsecureRfcommWithServiceRecord`
        // and `createInsecureRfcommSocketToServiceRecord`.
        // 8e2c1d20-7b4e-4f9b-9b9d-91c4d97f8e7a
        val PIM_UUID: UUID = UUID.fromString("8e2c1d20-7b4e-4f9b-9b9d-91c4d97f8e7a")
        const val SERVICE_NAME = "PIM Mesh"
        const val LOCAL_LOOPBACK_PORT = 9100
    }

    @InvokeArg
    class ConnectArgs {
        lateinit var address: String
    }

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
     * Start the RFCOMM accept loop. Runs in a background thread; spawns
     * one bridge coroutine per accepted socket. Idempotent — repeated
     * calls are no-ops if already running.
     *
     * Implementation deferred: the contract is fully defined here so
     * the Tauri Android scaffold can compile, but the accept loop +
     * bridge coroutine pair is non-trivial and lives in Phase B
     * Step 4b.
     */
    @Command
    fun listenIncoming(invoke: Invoke) {
        // TODO Phase B Step 4b: spawn an accept loop on PIM_UUID.
        invoke.resolve()
    }

    @Command
    fun connect(invoke: Invoke) {
        val args = invoke.parseArgs(ConnectArgs::class.java)
        // TODO Phase B Step 4b: open insecure RFCOMM socket to
        // args.address on PIM_UUID, bridge bytes to LOCAL_LOOPBACK_PORT.
        val out = JSONObject()
        out.put("address", args.address)
        out.put("success", false)
        invoke.resolveObject(out)
    }

    @Command
    fun stopAll(invoke: Invoke) {
        // TODO Phase B Step 4b: signal shutdown to all bridge coroutines.
        invoke.resolve()
    }
}
