package org.astervia.pim

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import app.tauri.annotation.Command
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.Plugin
import org.json.JSONObject

/**
 * Tauri plugin: drives Android's `WifiP2pManager` to discover peers
 * and form a P2P group. After group formation, emits a
 * `wifip2p://peer` event with the group-owner IP so the daemon's
 * `wifidirect` consumer can dial it on `transport.listen_port`.
 *
 * The plugin replaces the kernel's `wpa_cli` / D-Bus backend on
 * android — apps cannot reach `wpa_supplicant`'s control interface,
 * so all P2P operations go through `WifiP2pManager`.
 *
 * Commands:
 *   - start()        → Promise<void>  (registers receiver, calls discoverPeers)
 *   - stop()         → Promise<void>  (unregisters)
 *
 * Events:
 *   - wifip2p://peer  { ip: string, port: number, role: "go" | "gc" }
 */
@TauriPlugin
class WifiP2pPlugin(private val activity: Activity) : Plugin(activity) {

    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null

    @Command
    fun start(invoke: Invoke) {
        val mgr = activity.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (mgr == null) {
            invoke.reject("WifiP2pManager unavailable on this device")
            return
        }
        manager = mgr
        channel = mgr.initialize(activity, activity.mainLooper, null)

        receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                        // requestPeers is async; results come via listener
                        manager?.requestPeers(channel) { /* peers handled via connect(...) */ }
                    }
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                        manager?.requestConnectionInfo(channel) { info: WifiP2pInfo ->
                            if (info.groupFormed) {
                                val ip = info.groupOwnerAddress?.hostAddress ?: return@requestConnectionInfo
                                val role = if (info.isGroupOwner) "go" else "gc"
                                val payload = JSONObject().apply {
                                    put("ip", ip)
                                    put("port", BluetoothPlugin.LOCAL_LOOPBACK_PORT)
                                    put("role", role)
                                }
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

        // Kick off discovery. Failures are fire-and-forget; the OS
        // surfaces them via the state-changed action above.
        manager?.discoverPeers(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {}
            override fun onFailure(reason: Int) {}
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
        invoke.resolve()
    }
}
