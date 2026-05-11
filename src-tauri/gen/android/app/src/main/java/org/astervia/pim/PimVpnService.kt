package org.astervia.pim

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import org.json.JSONObject

/**
 * Foreground `VpnService` that owns the TUN fd and the in-process
 * daemon handle for its full lifetime.
 *
 * Why a foreground service: Android kills background apps aggressively,
 * but a service in the foreground (with a sticky notification) gets
 * the same OOM priority as the user-facing Activity. Without this,
 * the mesh dies whenever the user backgrounds the app.
 *
 * Why VpnService and not just plain Service: only `VpnService.Builder`
 * can hand the kernel a TUN fd to a userspace app. Other approaches
 * (raw `/dev/net/tun`, root, system app) are not available to a
 * normal-distribution APK.
 *
 * The Service is started by `VpnServicePlugin.start(...)` AFTER:
 *   1. The user accepts `VpnService.prepare(this)` system dialog,
 *      which sets the app as the default VPN provider.
 *   2. The Tauri Android shell has written the user's `pim.toml` to
 *      `getFilesDir()/pim.toml`.
 */
class PimVpnService : VpnService() {
    companion object {
        const val TAG = "pim-vpn-service"
        const val NOTIFICATION_ID = 1
        const val NOTIFICATION_CHANNEL_ID = "pim_mesh"
        const val ACTION_START = "org.astervia.pim.START"
        const val ACTION_STOP = "org.astervia.pim.STOP"
        const val EXTRA_CONFIG_PATH = "config_path"

        /**
         * Fallback DNS servers when `[routing].dns_servers` can't be
         * read from pim.toml. Mirrors the kernel default in
         * `pim_core::config::defaults::default_dns_servers`. Without a
         * DNS pin on the VPN, disabling Wi-Fi tears the system
         * resolver out from under apps even though the IP path through
         * the mesh is live.
         */
        val FALLBACK_DNS_SERVERS = listOf("1.1.1.1", "1.0.0.1", "8.8.8.8")
    }

    private var pfd: ParcelFileDescriptor? = null
    private var daemonHandle: Long = 0L
    private var multicastLock: WifiManager.MulticastLock? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var discoveryProtectRunnable: Runnable? = null
    /** True after a successful `protect()` call on the discovery fd. */
    private var discoverySocketProtected: Boolean = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startDaemon(intent)
            ACTION_STOP -> stopDaemon()
            else -> Log.w(TAG, "unknown action: ${intent?.action}")
        }
        // START_STICKY: if the OS kills us under memory pressure it
        // will recreate the service, which lets the user keep mesh
        // connectivity even after a low-memory event.
        return START_STICKY
    }

    private fun startDaemon(intent: Intent) {
        // Android 12+ kills the app if startForeground() is not called
        // within ~5 s of startForegroundService(). Hoist the foreground
        // notification to the very top so VPN.establish() and the
        // tokio runtime spin-up cannot blow the deadline.
        startForeground(NOTIFICATION_ID, buildNotification())

        val configPath = intent.getStringExtra(EXTRA_CONFIG_PATH)
            ?: run {
                Log.e(TAG, "missing $EXTRA_CONFIG_PATH extra")
                stopSelf()
                return
            }

        // Build the VPN: addAddress, addRoute, setMtu, addDnsServer
        // must all be called on the Builder BEFORE establish() because
        // Android freezes the config at that point. The TUN address
        // comes from `PimDaemon.nativeRoutingConfig`, which derives it
        // deterministically from the node's identity via
        // `pim_core::derive_mesh_ipv4(self_id, mesh_ipv4_prefix)` —
        // same value the daemon installs as `state.mesh_ipv4` at boot,
        // so the TUN and the daemon agree from the first packet.
        //
        // Mesh subnet route (10.0.0.0/8) directs peer-to-peer mesh
        // traffic through the TUN. Split-default routes (0.0.0.0/1 +
        // 128.0.0.0/1) cover the entire IPv4 internet with a longer
        // prefix than the system default `0.0.0.0/0`, so the device's
        // internet traffic flows through the mesh — matching the
        // Linux `route_installer`'s `ip route replace 0.0.0.0/1 via
        // <gw_mesh_ip>` + `128.0.0.0/1` pair.
        //
        // DNS pin: `addDnsServer` for each `[routing].dns_servers`
        // entry so Android's system resolver keeps working once the
        // user disables Wi-Fi. Without this, the system loses its
        // DHCP-derived nameserver, apps see "no internet" even though
        // the IP path through the mesh is live (`ping 8.8.8.8` works,
        // `curl gmail.com` doesn't).
        //
        // Caveat: VpnService.Builder is frozen at establish() so this
        // is effectively "always route through mesh" for the lifetime
        // of the daemon on Android — the UI's `route.set_split_default`
        // toggle has no live effect here (it would on Linux).
        val routing = readRoutingConfig(configPath)
        if (routing.tunIp == null || routing.tunPrefix == null) {
            Log.e(
                TAG,
                "nativeRoutingConfig did not return a derived mesh IP — " +
                    "identity load failed? Cannot bring the VPN up."
            )
            stopSelf()
            return
        }
        val tunIp = routing.tunIp
        val tunPrefix = routing.tunPrefix
        Log.i(TAG, "vpn tun address (derived from NodeId): $tunIp/$tunPrefix")
        val builder = Builder()
            .setSession("pim mesh")
            .addAddress(tunIp, tunPrefix)
            .addRoute("10.0.0.0", 8)      // mesh subnet
            .addRoute("0.0.0.0", 1)       // split-default low half
            .addRoute("128.0.0.0", 1)     // split-default high half
            .setMtu(1400)
        for (dns in routing.dnsServers) {
            try {
                builder.addDnsServer(dns)
                Log.i(TAG, "vpn dns pin: $dns")
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "ignoring invalid dns server '$dns': ${e.message}")
            }
        }

        val pfd = builder.establish()
        if (pfd == null) {
            Log.e(TAG, "VpnService.establish() returned null — VPN consent revoked?")
            stopSelf()
            return
        }
        this.pfd = pfd
        val tunFd = pfd.detachFd()

        // Acquire a MulticastLock so `pim-discovery`'s UDP broadcast
        // listener actually receives packets on Wi-Fi. Without this,
        // Android filters multicast/broadcast frames at the link
        // layer when the screen is off (and on some OEMs always).
        // Released in `stopDaemon` so the lock's lifetime matches the
        // daemon's.
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifi?.createMulticastLock("pim-discovery")?.also {
                it.setReferenceCounted(false)
                it.acquire()
                Log.i(TAG, "multicast lock acquired")
            }
        } catch (e: Exception) {
            Log.w(TAG, "multicast lock acquire failed: ${e.message}")
        }

        val dataDir = filesDir.absolutePath
        daemonHandle = PimDaemon.nativeStart(configPath, dataDir, tunFd)
        if (daemonHandle == 0L) {
            Log.e(TAG, "nativeStart returned 0 — daemon failed to boot, see logcat")
            stopSelf()
            return
        }
        Log.i(TAG, "daemon started, handle=$daemonHandle")

        // Mark pim-discovery's UDP socket as VPN-bypassing so its
        // 255.255.255.255 PIMD broadcasts go out via Wi-Fi / cellular
        // rather than leaking onto the split-default routes that
        // funnel internet traffic through the mesh. See
        // [scheduleProtectDiscoverySocket].
        scheduleProtectDiscoverySocket()
    }

    private fun stopDaemon() {
        discoveryProtectRunnable?.let { mainHandler.removeCallbacks(it) }
        discoveryProtectRunnable = null
        discoverySocketProtected = false
        if (daemonHandle != 0L) {
            PimDaemon.nativeStop(daemonHandle)
            daemonHandle = 0L
        }
        try {
            multicastLock?.takeIf { it.isHeld }?.release()
        } catch (e: Exception) {
            Log.w(TAG, "multicast lock release failed: ${e.message}")
        }
        multicastLock = null
        pfd?.close()
        pfd = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * Schedule a poll that grabs `pim-discovery`'s UDP socket fd from
     * the daemon as soon as it's bound, and calls `VpnService.protect`
     * on it.
     *
     * After protect, the socket sends/receives via the underlying
     * network (Wi-Fi / cellular) and bypasses our own VPN TUN —
     * exactly what we want for PIMD broadcasts: they're LAN-local
     * peer discovery, never internet payload, and should never go
     * through the mesh's gateway.
     *
     * Bounded retry budget: discovery binds within milliseconds of
     * `nativeStart` in practice, but on a slow first launch the
     * daemon's tokio runtime can take a few seconds to get going.
     * 30 retries × 500 ms = 15 s, after which we give up — the
     * daemon's gateway-side non-unicast filter still catches the
     * leak as defence-in-depth, just less efficient.
     */
    private fun scheduleProtectDiscoverySocket() {
        if (discoverySocketProtected) return
        val maxAttempts = 30
        val intervalMs = 500L
        val runnable = object : Runnable {
            var attemptsLeft = maxAttempts
            override fun run() {
                if (daemonHandle == 0L || discoverySocketProtected) return
                val fd = try {
                    PimDaemon.nativeDiscoverySocketFd()
                } catch (e: Throwable) {
                    Log.w(TAG, "nativeDiscoverySocketFd threw: ${e.message}")
                    0
                }
                if (fd > 0) {
                    val ok = try {
                        this@PimVpnService.protect(fd)
                    } catch (e: Throwable) {
                        Log.w(TAG, "VpnService.protect($fd) threw: ${e.message}")
                        false
                    }
                    if (ok) {
                        discoverySocketProtected = true
                        Log.i(TAG, "discovery socket protected: fd=$fd")
                        return
                    } else {
                        Log.w(TAG, "VpnService.protect($fd) returned false")
                        return
                    }
                }
                attemptsLeft -= 1
                if (attemptsLeft > 0) {
                    mainHandler.postDelayed(this, intervalMs)
                } else {
                    Log.w(
                        TAG,
                        "gave up waiting for nativeDiscoverySocketFd (15s); " +
                            "discovery may leak onto the mesh TUN " +
                            "(gateway's non-unicast filter is the fallback)"
                    )
                }
            }
        }
        discoveryProtectRunnable = runnable
        mainHandler.post(runnable)
    }

    override fun onDestroy() {
        stopDaemon()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Parsed view of the JNI `nativeRoutingConfig(configPath)` JSON.
     * `tunIp`/`tunPrefix` are `null` only when the kernel-side
     * derivation failed (e.g. corrupted identity file). In normal
     * operation both are populated with the derived mesh IPv4
     * address + prefix length.
     */
    private data class RoutingConfig(
        val dnsServers: List<String>,
        val tunIp: String?,
        val tunPrefix: Int?,
    )

    private fun readRoutingConfig(configPath: String): RoutingConfig {
        val json = try {
            PimDaemon.nativeRoutingConfig(configPath)
        } catch (e: Throwable) {
            Log.w(TAG, "nativeRoutingConfig failed: ${e.message}")
            null
        }
        if (json.isNullOrEmpty()) {
            Log.i(TAG, "vpn config: nativeRoutingConfig empty, using fallbacks")
            return RoutingConfig(FALLBACK_DNS_SERVERS, null, null)
        }
        return try {
            val obj = JSONObject(json)
            val dns = run {
                val arr = obj.optJSONArray("dns_servers")
                if (arr == null) {
                    FALLBACK_DNS_SERVERS
                } else {
                    val out = mutableListOf<String>()
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i, "")
                        if (s.isNotEmpty()) out.add(s)
                    }
                    if (out.isEmpty()) {
                        // Empty dns_servers explicitly opts out of DNS
                        // management on Linux. We honour the same
                        // opt-out here.
                        Log.i(TAG, "vpn dns pin: opted out (empty dns_servers in config)")
                        emptyList()
                    } else {
                        out
                    }
                }
            }
            val tunIp = obj.optString("tun_ip", "").takeIf { it.isNotEmpty() }
            val tunPrefix = if (obj.has("tun_prefix") && !obj.isNull("tun_prefix")) {
                obj.optInt("tun_prefix").takeIf { it in 0..32 }
            } else null
            RoutingConfig(dns, tunIp, tunPrefix)
        } catch (e: Exception) {
            Log.w(TAG, "parse routing config json failed: ${e.message}")
            RoutingConfig(FALLBACK_DNS_SERVERS, null, null)
        }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "PIM mesh",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Active proximity mesh connection"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
        // Tap the notification to open the main activity.
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)
        val pi = openIntent?.let {
            PendingIntent.getActivity(
                this, 0, it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("pim mesh active")
            .setContentText("Tap to open")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }
}
