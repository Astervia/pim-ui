package org.astervia.pim

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.util.Log
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference

/**
 * Tauri plugin: drives Android's `WifiP2pManager` to discover peers
 * and form a P2P group. After group formation, emits a
 * `wifip2p://peer` event with the group-owner IP so the UI / daemon
 * can dial it on `transport.listen_port`. Replaces the kernel's
 * `wpa_cli` / D-Bus backend on android — apps cannot reach
 * `wpa_supplicant`'s control interface, so all P2P operations go
 * through `WifiP2pManager`.
 *
 * Commands:
 *   - start()              → Promise<void>  (registers receiver + discovers)
 *   - stop()               → Promise<void>  (unregisters + removes group)
 *   - connect(address)     → Promise<{address, success}>  (initiates GO/GC negotiation)
 *
 * Events:
 *   - wifip2p://peers      { peers: Array<{address, name, status}> }
 *   - wifip2p://peer       { ip, port, role: "go" | "gc" }
 *
 * Auto-dial: when `discoverPeers` returns devices whose name starts
 * with `PIM_PEER_PREFIX`, the receiver auto-fires `connect` so the
 * mesh forms without user input. Other devices are announced via
 * `wifip2p://peers` but never auto-connected (avoids spamming
 * "Connection request" prompts on neighbours' phones).
 */
@TauriPlugin
class WifiP2pPlugin(private val activity: Activity) : Plugin(activity) {

    companion object {
        private const val TAG = "pim-wifi-p2p"

        /**
         * Device-name prefix used to identify PIM peers in the
         * P2P discovery list. Mirrors `BluetoothPlugin`'s pairing
         * convention so the same physical peer is recognisable
         * across both link layers.
         */
        const val PIM_PEER_PREFIX = "PIM-"
    }

    @InvokeArg
    class ConnectArgs {
        lateinit var address: String
    }

    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null

    /**
     * Track addresses we've already initiated a connect to during
     * the current discovery cycle. Prevents redundant `connect()`
     * calls from PEERS_CHANGED bursts.
     */
    private val autoDialed = AtomicReference<Set<String>>(emptySet())

    /**
     * Trigger Android's Nearby-devices / location runtime permission
     * dialog needed for Wi-Fi P2P discovery. On api 33+ this maps to
     * NEARBY_WIFI_DEVICES + POST_NOTIFICATIONS; on api 32 and below
     * Wi-Fi P2P scans still need ACCESS_FINE_LOCATION (the runtime
     * gate the system enforces regardless of `neverForLocation` flag).
     */
    @Command
    fun ensurePermissions(invoke: Invoke) {
        val perms = mutableListOf<String>()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.NEARBY_WIFI_DEVICES
            perms += Manifest.permission.POST_NOTIFICATIONS
        } else {
            perms += Manifest.permission.ACCESS_FINE_LOCATION
        }
        PermissionRequestRegistry.request(activity, invoke, perms.toTypedArray())
    }

    @Command
    fun start(invoke: Invoke) {
        val mgr = activity.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (mgr == null) {
            invoke.reject("WifiP2pManager unavailable on this device")
            return
        }
        manager = mgr
        channel = mgr.initialize(activity, activity.mainLooper, null)
        autoDialed.set(emptySet())

        receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                        manager?.requestPeers(channel) { peers ->
                            handlePeers(peers.deviceList)
                        }
                    }
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                        manager?.requestConnectionInfo(channel) { info: WifiP2pInfo ->
                            if (info.groupFormed) {
                                val ip = info.groupOwnerAddress?.hostAddress
                                    ?: return@requestConnectionInfo
                                val role = if (info.isGroupOwner) "go" else "gc"
                                val payload = JSObject().apply {
                                    put("ip", ip)
                                    put("port", BluetoothPlugin.LOCAL_LOOPBACK_PORT)
                                    put("role", role)
                                }
                                Log.i(TAG, "group formed, role=$role go_ip=$ip")
                                trigger("wifip2p://peer", payload)
                            }
                        }
                    }
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        activity.registerReceiver(receiver, filter)

        manager?.discoverPeers(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.i(TAG, "discoverPeers ok")
            }
            override fun onFailure(reason: Int) {
                Log.w(TAG, "discoverPeers failed reason=$reason")
            }
        })
        invoke.resolve()
    }

    @Command
    fun stop(invoke: Invoke) {
        receiver?.let {
            try { activity.unregisterReceiver(it) } catch (_: IllegalArgumentException) {}
        }
        receiver = null
        manager?.stopPeerDiscovery(channel, null)
        manager?.removeGroup(channel, null)
        autoDialed.set(emptySet())
        invoke.resolve()
    }

    @Command
    fun connect(invoke: Invoke) {
        val args = invoke.parseArgs(ConnectArgs::class.java)
        val mgr = manager
        val ch = channel
        if (mgr == null || ch == null) {
            val out = JSONObject().put("address", args.address).put("success", false)
            invoke.resolveObject(out)
            return
        }
        val cfg = WifiP2pConfig().apply {
            deviceAddress = args.address
            // wps.setup defaults to PBC (push-button); pim peers
            // accept silently because both sides use the same prefix.
        }
        mgr.connect(ch, cfg, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.i(TAG, "connect ${args.address} ok (negotiating)")
                val out = JSONObject().put("address", args.address).put("success", true)
                invoke.resolveObject(out)
            }
            override fun onFailure(reason: Int) {
                Log.w(TAG, "connect ${args.address} failed reason=$reason")
                val out = JSONObject().put("address", args.address).put("success", false)
                invoke.resolveObject(out)
            }
        })
    }

    /**
     * Emit the current peer list to the WebView and auto-dial any
     * device whose name matches the PIM prefix exactly once per
     * discovery cycle.
     */
    private fun handlePeers(devices: Collection<WifiP2pDevice>) {
        val arr = JSONArray()
        for (d in devices) {
            arr.put(
                JSONObject()
                    .put("address", d.deviceAddress)
                    .put("name", d.deviceName ?: "")
                    .put("status", d.status),
            )
        }
        val payload = JSObject().apply { put("peers", arr) }
        trigger("wifip2p://peers", payload)

        val pim = devices.filter { it.deviceName?.startsWith(PIM_PEER_PREFIX) == true }
        if (pim.isEmpty()) return
        val mgr = manager
        val ch = channel
        if (mgr == null || ch == null) return

        val seen = autoDialed.get()
        val toDial = pim.filter { it.deviceAddress !in seen && it.status == WifiP2pDevice.AVAILABLE }
        if (toDial.isEmpty()) return
        val nextSeen = (seen + toDial.map { it.deviceAddress }).toSet()
        autoDialed.set(nextSeen)
        for (d in toDial) {
            val cfg = WifiP2pConfig().apply { deviceAddress = d.deviceAddress }
            Log.i(TAG, "auto-dial ${d.deviceName} ${d.deviceAddress}")
            mgr.connect(ch, cfg, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {}
                override fun onFailure(reason: Int) {
                    Log.w(TAG, "auto-dial ${d.deviceAddress} failed reason=$reason")
                }
            })
        }
    }
}
