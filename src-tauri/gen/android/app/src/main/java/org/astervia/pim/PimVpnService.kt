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
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat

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
    }

    private var pfd: ParcelFileDescriptor? = null
    private var daemonHandle: Long = 0L
    private var multicastLock: WifiManager.MulticastLock? = null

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

        // Build the VPN: addAddress, addRoute, setMtu must be called
        // on the Builder BEFORE establish() because Android freezes
        // the config at that point. The values come from pim.toml's
        // [interface] section but the daemon also accepts an "auto"
        // mesh_ip and assigns one via IpAssign — for that case we
        // pre-populate a placeholder /32 here and let the daemon
        // re-establish the VPN once it learns its real address.
        val builder = Builder()
            .setSession("pim mesh")
            .addAddress("10.0.0.0", 32)   // placeholder, replaced on IpAssign
            .addRoute("10.0.0.0", 8)      // mesh subnet
            .setMtu(1400)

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
        } else {
            Log.i(TAG, "daemon started, handle=$daemonHandle")
        }
    }

    private fun stopDaemon() {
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

    override fun onDestroy() {
        stopDaemon()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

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
