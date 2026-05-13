package org.astervia.pim

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.annotation.RequiresApi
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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

        /**
         * Name prefix every PIM peer advertises on its BT adapter
         * (`ensurePimName` enforces this on Android). The discovery
         * loop filters ACTION_FOUND broadcasts against this prefix so
         * an unrelated nearby phone doesn't get a pair dialog popped
         * at it.
         */
        const val PIM_NAME_PREFIX = "PIM-"

        /**
         * Time between successive `adapter.startDiscovery()` cycles.
         * BR/EDR inquiry runs ~12 s per cycle and is power-hungry; we
         * idle in between so the radio (and A2DP, if any) recovers.
         * Mirrors the macOS Swift sidecar's poll interval.
         */
        private const val DISCOVERY_RESTART_INTERVAL_MS = 60_000L

        /**
         * Per-address cooldown after a declined pair dialog
         * (`BOND_BONDING → BOND_NONE` transition). Avoids spamming the
         * user with the same pair confirm dialog every inquiry cycle.
         * Matches the macOS sidecar's `COOLDOWN_DECLINED_PAIRING_SECS`
         * default.
         */
        private const val BOND_COOLDOWN_MS = 10L * 60L * 1000L

        /** Default duration the system discoverable dialog asks for. */
        private const val DEFAULT_DISCOVERABLE_DURATION_S = 180

        /**
         * Interval between outbound-reconnect sweeps. Every tick the
         * plugin iterates `BluetoothAdapter.bondedDevices` for PIM-*
         * peers and dials any that don't currently have an active
         * bridge — mirrors the desktop pim-bluetooth crate's 30 s
         * outbound poll, but tighter so a remote daemon restart
         * recovers visibly faster.
         */
        private const val OUTBOUND_RECONNECT_INTERVAL_MS = 15_000L

        /**
         * Minimum gap between successive dial attempts for the same
         * address. Prevents the reconnect sweep from hammering a
         * peer that's slow to come up.
         */
        private const val REDIAL_COOLDOWN_MS = 10_000L

        /**
         * Default L2CAP CoC PSM matching `pim_bluetooth::coc::DEFAULT_PSM`
         * on the kernel side. LE dynamic range is `0x0080..=0x00FF`;
         * `0x0001..=0x007F` is SIG-assigned. Android's
         * [BluetoothAdapter.listenUsingL2capChannel] ignores this on
         * the acceptor side (it assigns its own dynamic PSM at listen
         * time and exposes it via [BluetoothServerSocket.getPsm]); the
         * caller bridges that assigned value out to the JS layer so
         * Phase 4 GAP-advertising can publish it. On the initiator
         * side the PSM is whichever number the peer advertised.
         */
        const val PIM_COC_DEFAULT_PSM = 0x0083

        /**
         * Minimum API level required for [BluetoothDevice.createL2capChannel]
         * and [BluetoothAdapter.listenUsingL2capChannel]. The Linux
         * desktop ships CoC support unconditionally; Android 9 and
         * below stay on the RFCOMM fallback path that the rest of
         * this plugin already implements.
         */
        const val COC_MIN_SDK = 29

        /**
         * PIM LE service UUID — matches `pim_bluetooth::coc::PIM_SERVICE_UUID`
         * on the kernel side. GAP advertisements list this UUID in
         * the ServiceUUIDs field; scanners filter incoming
         * advertisements on the same UUID and read ServiceData under
         * this key to extract the PSM (and optional truncated
         * mesh-tag prefix).
         */
        val PIM_LE_SERVICE_UUID: UUID = UUID.fromString("e5c0d2a4-5b1f-4a3e-9d77-2c0a8b1f1a83")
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

    /**
     * True while the discovery loop is active. Drives both the
     * `ACTION_FOUND` filter (we only auto-bond when scanning) and the
     * periodic restart of `adapter.startDiscovery()`, which Android
     * tears down after each inquiry cycle (~12 s).
     */
    private val discovering = AtomicBoolean(false)

    /** Registered `ACTION_FOUND` receiver — null when not discovering. */
    private var foundReceiver: BroadcastReceiver? = null

    /**
     * Registered `ACTION_BOND_STATE_CHANGED` receiver. We keep this
     * separate from `foundReceiver` so the bond-state watcher stays
     * armed for the whole bridge lifetime (a bond can complete after
     * `stopDiscovery` if the user takes a while to confirm the
     * dialog). Closed by `stopAll`.
     */
    private var bondReceiver: BroadcastReceiver? = null

    /**
     * Per-address cooldown (epoch-ms). An address sits in this map if
     * its most recent `BOND_BONDING → BOND_NONE` transition (user
     * declined or timed out the pair dialog) is within
     * [BOND_COOLDOWN_MS]. The discovery filter skips devices in
     * cooldown so we don't re-pop the dialog every inquiry cycle.
     */
    private val pairCooldown = ConcurrentHashMap<String, Long>()

    /**
     * Set of addresses with a `BOND_BONDING` in flight. Prevents two
     * back-to-back ACTION_FOUND hits on the same address from
     * triggering parallel `createBond` calls — Android handles that
     * gracefully but the duplicate calls produce a confusing log
     * stream.
     */
    private val bondInFlight = ConcurrentHashMap.newKeySet<String>()

    /**
     * Main-thread handler driving the periodic
     * `adapter.startDiscovery()` restart. The platform receiver
     * machinery insists on a `Looper`-attached scheduler; the main
     * looper is the simplest available.
     */
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val discoveryRestartRunnable = Runnable { restartDiscoveryIfActive() }

    /**
     * Number of outbound RFCOMM `connect()` operations currently in
     * progress. The discovery cycle reads this and **skips** firing
     * `adapter.startDiscovery()` while any connect is in flight —
     * BR/EDR inquiry on the local controller disrupts new RFCOMM
     * links, so running both at the same time turns a working dial
     * into a 5-second-timeout `read failed, ret: -1` failure
     * (observed 2026-05-10 on Xiaomi Note 11 Pro+, Android 13).
     *
     * Bumped at the top of `connect` and `autoConnectAfterBond`,
     * dropped in their finally blocks. AtomicInteger so the two
     * worker threads + the main-handler discovery callback can read
     * + mutate safely.
     */
    private val outboundConnectsInFlight = AtomicInteger(0)

    /**
     * Addresses with currently-live RFCOMM bridges. Maintained by
     * `startBridge` (insert) and `BridgeSession.close` (remove). Used
     * by the outbound-reconnect sweep to know which bonded PIM peers
     * need a fresh dial after a disconnection.
     */
    private val activeBridges = ConcurrentHashMap<String, BridgeSession>()

    /**
     * Per-address timestamp (epoch-ms) of the most recent outbound
     * dial attempt. The reconnect sweep skips addresses whose last
     * attempt is within [REDIAL_COOLDOWN_MS], so a peer that's slow
     * to come up doesn't get hammered every 15 s.
     */
    private val redialCooldown = ConcurrentHashMap<String, Long>()

    /**
     * Runnable that drives the periodic outbound-reconnect sweep.
     * Scheduled at `listenIncoming` start, cancelled by `stopAll`.
     */
    private val outboundReconnectRunnable = Runnable { tryReconnectAllBondedPim() }

    /**
     * Live L2CAP CoC server socket. Distinct from [serverSocket] so
     * a node can run RFCOMM and CoC accept loops in parallel — the
     * Linux daemon supports both simultaneously and the Android side
     * is structurally identical.
     */
    private var cocServerSocket: BluetoothServerSocket? = null
    private val cocAccepting = AtomicBoolean(false)
    private var cocAcceptThread: Thread? = null

    /**
     * Assigned PSM exposed by [BluetoothServerSocket.getPsm] after a
     * successful [BluetoothAdapter.listenUsingL2capChannel]. Android
     * picks this dynamically; the value flows back to JS via the
     * `listenIncomingCoc` resolution payload so Phase 4 GAP-advertising
     * can publish it. `null` until the listener binds.
     */
    @Volatile
    private var cocAssignedPsm: Int? = null

    /**
     * Live LE advertise callback. Non-null while [startCocAdvertising]
     * has an advertisement active. The callback is the handle to
     * [BluetoothLeAdvertiser.stopAdvertising] — Android's `stopAdvertising`
     * keys on identity equality of the callback instance.
     */
    private var leAdvertiseCallback: AdvertiseCallback? = null

    /**
     * Live LE scan callback. Same identity-handle pattern as
     * [leAdvertiseCallback].
     */
    private var leScanCallback: ScanCallback? = null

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
        // Arm the outbound-reconnect sweep so a bonded PIM peer that
        // we lose the bridge to (e.g. remote daemon restart) gets
        // re-dialed without needing a UI-level Start Daemon press.
        try {
            mainHandler.removeCallbacks(outboundReconnectRunnable)
            mainHandler.postDelayed(
                outboundReconnectRunnable,
                OUTBOUND_RECONNECT_INTERVAL_MS,
            )
        } catch (_: Exception) {}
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
            outboundConnectsInFlight.incrementAndGet()
            try {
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
            } finally {
                outboundConnectsInFlight.decrementAndGet()
            }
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

    @InvokeArg
    class StartDiscoveryArgs {
        /** `pim.toml` path; reused on auto-connect after a fresh bond. */
        lateinit var configPath: String
    }

    @InvokeArg
    class RequestDiscoverableArgs {
        /**
         * Seconds the adapter should advertise itself. Android caps
         * this at 3 600 (1 h); any non-positive value asks for the
         * platform default. Optional.
         */
        var durationSeconds: Int? = null
    }

    /**
     * Begin scanning for nearby PIM-* devices and trigger pairing on
     * each one. The flow:
     *
     *   ACTION_FOUND (name starts with PIM-, bond != BONDED, not in
     *   cooldown, not already bonding)
     *     → device.createBond()  (Android pops the system pair dialog)
     *   ACTION_BOND_STATE_CHANGED → BOND_BONDED
     *     → connect(address, configPath)  (RFCOMM dial + Hello/HelloAck)
     *
     * Idempotent: re-calling while already discovering replaces the
     * stored `configPath` (so callers can change roles between starts)
     * but does not restart the receivers.
     *
     * Power note: BR/EDR inquiry is expensive — Android schedules its
     * own ~12 s inquiry window per `startDiscovery()` call. We
     * re-arm every [DISCOVERY_RESTART_INTERVAL_MS] (60 s default) so
     * the radio idles in between. Pair `stopDiscovery` with every
     * `startDiscovery` to avoid leaving the loop running across UI
     * navigations.
     */
    @Command
    fun startDiscovery(invoke: Invoke) {
        val a = adapter()
        if (a == null || !a.isEnabled) {
            invoke.reject("bluetooth adapter unavailable or disabled")
            return
        }
        val args = invoke.parseArgs(StartDiscoveryArgs::class.java)
        configPath = args.configPath
        if (!discovering.compareAndSet(false, true)) {
            // Already armed; reusing the live receivers is enough.
            invoke.resolve()
            return
        }
        registerBondReceiverIfAbsent()
        registerFoundReceiver()
        kickDiscoveryCycle()
        invoke.resolve()
    }

    /**
     * Stop the periodic inquiry loop and unregister the ACTION_FOUND
     * receiver. The ACTION_BOND_STATE_CHANGED receiver stays armed —
     * a bond confirmation dialog opened just before `stopDiscovery`
     * can still complete and trigger the auto-connect. `stopAll`
     * tears the bond receiver down with everything else.
     */
    @Command
    fun stopDiscovery(invoke: Invoke) {
        if (!discovering.compareAndSet(true, false)) {
            invoke.resolve()
            return
        }
        try {
            mainHandler.removeCallbacks(discoveryRestartRunnable)
        } catch (_: Exception) {}
        try {
            adapter()?.cancelDiscovery()
        } catch (_: SecurityException) {
            // BLUETOOTH_SCAN missing — best-effort.
        }
        val r = foundReceiver
        foundReceiver = null
        if (r != null) {
            try { activity.unregisterReceiver(r) } catch (_: IllegalArgumentException) {}
        }
        invoke.resolve()
    }

    /**
     * Pop the Android system "make device discoverable" dialog. Returns
     * `{ requested: true }` after firing the intent — Android does not
     * give us a synchronous yes/no answer (the result comes back on the
     * activity result channel, which Tauri 2 plugins don't expose
     * directly). The dashboard widget polls
     * `BluetoothAdapter.scanMode` afterwards to verify.
     */
    @Command
    fun requestDiscoverable(invoke: Invoke) {
        val a = adapter()
        if (a == null || !a.isEnabled) {
            invoke.reject("bluetooth adapter unavailable or disabled")
            return
        }
        val args = try {
            invoke.parseArgs(RequestDiscoverableArgs::class.java)
        } catch (_: Exception) {
            RequestDiscoverableArgs()
        }
        val secs = (args.durationSeconds ?: DEFAULT_DISCOVERABLE_DURATION_S)
            .coerceIn(0, 3600)
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
            putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, secs)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            activity.startActivity(intent)
            invoke.resolveObject(mapOf("requested" to true, "durationSeconds" to secs))
        } catch (e: Throwable) {
            Log.w(TAG, "requestDiscoverable failed: ${e.message}")
            invoke.reject("requestDiscoverable failed: ${e.message}")
        }
    }

    /**
     * Register the bond-state watcher exactly once per plugin lifetime.
     * We can't easily decide when to unregister — the auto-connect
     * after pair-accept is what makes the whole flow work, and a user
     * who taps Confirm five seconds after stopDiscovery still expects
     * the connect. `stopAll` tears it down with the rest of the
     * plugin state.
     */
    private fun registerBondReceiverIfAbsent() {
        if (bondReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
                val device: BluetoothDevice? = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                val newState = intent.getIntExtra(
                    BluetoothDevice.EXTRA_BOND_STATE,
                    BluetoothDevice.BOND_NONE,
                )
                val prevState = intent.getIntExtra(
                    BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE,
                    BluetoothDevice.BOND_NONE,
                )
                if (device == null) return
                val addr = try { device.address } catch (_: SecurityException) { return }
                val name = try { device.name ?: "" } catch (_: SecurityException) { "" }
                Log.i(TAG, "bond-state $addr name='$name' $prevState -> $newState")
                when (newState) {
                    BluetoothDevice.BOND_BONDED -> {
                        bondInFlight.remove(addr)
                        pairCooldown.remove(addr)
                        if (name.startsWith(PIM_NAME_PREFIX)) {
                            autoConnectAfterBond(addr)
                        }
                    }
                    BluetoothDevice.BOND_NONE -> {
                        bondInFlight.remove(addr)
                        if (prevState == BluetoothDevice.BOND_BONDING) {
                            // Treat as "user declined / pair timed out".
                            // Cooldown so the next inquiry cycle doesn't
                            // immediately re-pop the dialog.
                            pairCooldown[addr] = System.currentTimeMillis()
                            Log.i(TAG, "bond declined or timed out for $addr — cooldown ${BOND_COOLDOWN_MS / 1000}s")
                        }
                    }
                    else -> { /* BOND_BONDING — still in progress */ }
                }
            }
        }
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        @Suppress("UnspecifiedRegisterReceiverFlag")
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                activity.registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
            } else {
                activity.registerReceiver(r, filter)
            }
            bondReceiver = r
        } catch (e: Throwable) {
            Log.w(TAG, "registerReceiver(bond) failed: ${e.message}")
        }
    }

    /** Register the discovery-found receiver. Idempotent per call site. */
    private fun registerFoundReceiver() {
        if (foundReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != BluetoothDevice.ACTION_FOUND) return
                val device: BluetoothDevice? = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                if (device == null) return
                val name = try { device.name ?: "" } catch (_: SecurityException) { "" }
                if (!name.startsWith(PIM_NAME_PREFIX)) return
                val addr = try { device.address } catch (_: SecurityException) { return }
                val bondState = try { device.bondState } catch (_: SecurityException) { BluetoothDevice.BOND_NONE }
                Log.i(TAG, "discovered $addr name='$name' bond=$bondState")
                if (bondState == BluetoothDevice.BOND_BONDED) {
                    // Already bonded — the daemon-start dial loop in
                    // rpc.ts has already kicked `connect` for this peer.
                    return
                }
                val cooldownStarted = pairCooldown[addr]
                if (cooldownStarted != null &&
                    System.currentTimeMillis() - cooldownStarted < BOND_COOLDOWN_MS
                ) {
                    return
                }
                if (!bondInFlight.add(addr)) return
                try {
                    val ok = device.createBond()
                    Log.i(TAG, "createBond($addr) -> $ok")
                    if (!ok) bondInFlight.remove(addr)
                } catch (e: SecurityException) {
                    Log.w(TAG, "createBond($addr) SecurityException: ${e.message}")
                    bondInFlight.remove(addr)
                }
            }
        }
        val filter = IntentFilter(BluetoothDevice.ACTION_FOUND)
        @Suppress("UnspecifiedRegisterReceiverFlag")
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                activity.registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
            } else {
                activity.registerReceiver(r, filter)
            }
            foundReceiver = r
        } catch (e: Throwable) {
            Log.w(TAG, "registerReceiver(found) failed: ${e.message}")
        }
    }

    /**
     * Kick a single inquiry cycle and schedule the next restart. The
     * scheduling is unconditional: even if the current call fails
     * (BLUETOOTH_SCAN denied, adapter just turned off), we re-try
     * after the interval to recover from transient adapter state.
     *
     * Skips the inquiry call (but still reschedules the next tick)
     * when an outbound RFCOMM connect is in flight — see the comment
     * on [outboundConnectsInFlight].
     */
    private fun kickDiscoveryCycle() {
        if (outboundConnectsInFlight.get() > 0) {
            Log.i(
                TAG,
                "startDiscovery() deferred — ${outboundConnectsInFlight.get()} outbound connect(s) in flight",
            )
            mainHandler.postDelayed(discoveryRestartRunnable, DISCOVERY_RESTART_INTERVAL_MS)
            return
        }
        val a = adapter()
        if (a == null || !a.isEnabled) {
            // Try again next tick.
            mainHandler.postDelayed(discoveryRestartRunnable, DISCOVERY_RESTART_INTERVAL_MS)
            return
        }
        try {
            if (a.isDiscovering) {
                a.cancelDiscovery()
            }
            val ok = a.startDiscovery()
            Log.i(TAG, "startDiscovery() -> $ok")
        } catch (e: SecurityException) {
            Log.w(TAG, "startDiscovery SecurityException: ${e.message}")
        }
        mainHandler.postDelayed(discoveryRestartRunnable, DISCOVERY_RESTART_INTERVAL_MS)
    }

    private fun restartDiscoveryIfActive() {
        if (!discovering.get()) return
        kickDiscoveryCycle()
    }

    /**
     * After a successful pair the daemon-start dial loop has already
     * fired and returned (or never fired because the device wasn't
     * bonded at the time). Kick a fresh `connect()` for this address
     * so the post-bond RFCOMM dial happens immediately.
     */
    private fun autoConnectAfterBond(address: String) {
        val cfg = configPath
        if (cfg == null) {
            Log.w(TAG, "autoConnectAfterBond: no configPath set; skipping $address")
            return
        }
        thread(start = true, isDaemon = true, name = "pim-bt-autoconnect:$address") {
            outboundConnectsInFlight.incrementAndGet()
            try {
                val a = adapter() ?: return@thread
                try { a.cancelDiscovery() } catch (_: SecurityException) {}
                val device = try {
                    a.getRemoteDevice(address)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "autoConnectAfterBond: invalid address $address: ${e.message}")
                    return@thread
                }
                val sock = connectOnPimChannel(device)
                    ?: dialUuid(device, SPP_UUID)
                    ?: dialUuid(device, PIM_UUID)
                if (sock == null) {
                    Log.w(TAG, "autoConnectAfterBond: no RFCOMM dial path for $address")
                    return@thread
                }
                try {
                    sock.connect()
                } catch (e: IOException) {
                    Log.w(TAG, "autoConnectAfterBond: rfcomm connect $address failed: ${e.message}")
                    try { sock.close() } catch (_: IOException) {}
                    return@thread
                }
                val ok = handshakeAndBridge(sock, initiator = true)
                Log.i(TAG, "autoConnectAfterBond: $address -> success=$ok")
            } finally {
                outboundConnectsInFlight.decrementAndGet()
            }
        }
    }

    /**
     * Periodic sweep: dial every bonded `PIM-*` device that's not
     * currently bridged. Fixes the "phone never reconnects after the
     * remote daemon restarts" case where the existing connection dies
     * (BT/TCP read returns 0), `BridgeSession.close` removes the entry
     * from [activeBridges], and the JS-side dial loop already ran
     * once at daemon-start. Without this sweep, recovery requires the
     * user to manually toggle the daemon on the phone.
     *
     * Throttled per-address by [REDIAL_COOLDOWN_MS] so a slow peer
     * doesn't get hammered. Skipped entirely while an outbound
     * connect is in flight, mirroring the discovery-cycle gate that
     * keeps BR/EDR inquiry out of the way of in-progress dials.
     */
    private fun tryReconnectAllBondedPim() {
        if (!accepting.get()) return
        val a = adapter()
        if (a == null || !a.isEnabled) {
            mainHandler.postDelayed(
                outboundReconnectRunnable,
                OUTBOUND_RECONNECT_INTERVAL_MS,
            )
            return
        }
        val cfg = configPath
        if (cfg == null) {
            mainHandler.postDelayed(
                outboundReconnectRunnable,
                OUTBOUND_RECONNECT_INTERVAL_MS,
            )
            return
        }
        if (outboundConnectsInFlight.get() > 0) {
            mainHandler.postDelayed(
                outboundReconnectRunnable,
                OUTBOUND_RECONNECT_INTERVAL_MS,
            )
            return
        }
        val bonded = try {
            a.bondedDevices
        } catch (e: SecurityException) {
            Log.w(TAG, "tryReconnectAllBondedPim: bondedDevices SecurityException: ${e.message}")
            mainHandler.postDelayed(
                outboundReconnectRunnable,
                OUTBOUND_RECONNECT_INTERVAL_MS,
            )
            return
        }
        val now = System.currentTimeMillis()
        for (d in bonded) {
            val name = try { d.name ?: "" } catch (_: SecurityException) { "" }
            if (!name.startsWith(PIM_NAME_PREFIX)) continue
            val addr = try { d.address } catch (_: SecurityException) { continue }
            if (activeBridges.containsKey(addr)) continue
            val last = redialCooldown[addr] ?: 0L
            if (now - last < REDIAL_COOLDOWN_MS) continue
            redialCooldown[addr] = now
            Log.i(TAG, "reconnect sweep: re-dialing $addr (no active bridge)")
            autoConnectAfterBond(addr)
            // Only one dial per sweep — autoConnectAfterBond spawns
            // a thread that bumps outboundConnectsInFlight; running
            // multiple in parallel would race on the BT controller.
            break
        }
        mainHandler.postDelayed(outboundReconnectRunnable, OUTBOUND_RECONNECT_INTERVAL_MS)
    }

    /**
     * Tear down the accept loop and every live bridge. After this
     * call returns the plugin is back to a clean state.
     */
    @Command
    fun stopAll(invoke: Invoke) {
        accepting.set(false)
        cocAccepting.set(false)
        discovering.set(false)
        try { mainHandler.removeCallbacks(discoveryRestartRunnable) } catch (_: Exception) {}
        try { mainHandler.removeCallbacks(outboundReconnectRunnable) } catch (_: Exception) {}
        try { adapter()?.cancelDiscovery() } catch (_: SecurityException) {}
        val fr = foundReceiver
        foundReceiver = null
        if (fr != null) {
            try { activity.unregisterReceiver(fr) } catch (_: IllegalArgumentException) {}
        }
        val br = bondReceiver
        bondReceiver = null
        if (br != null) {
            try { activity.unregisterReceiver(br) } catch (_: IllegalArgumentException) {}
        }
        bondInFlight.clear()
        pairCooldown.clear()
        redialCooldown.clear()
        try { serverSocket?.close() } catch (_: IOException) {}
        serverSocket = null
        acceptThread = null
        try { cocServerSocket?.close() } catch (_: IOException) {}
        cocServerSocket = null
        cocAcceptThread = null
        cocAssignedPsm = null
        val advCb = leAdvertiseCallback
        leAdvertiseCallback = null
        if (advCb != null) {
            try { adapter()?.bluetoothLeAdvertiser?.stopAdvertising(advCb) } catch (_: Throwable) {}
        }
        val scanCb = leScanCallback
        leScanCallback = null
        if (scanCb != null) {
            try { adapter()?.bluetoothLeScanner?.stopScan(scanCb) } catch (_: Throwable) {}
        }
        for (b in bridges) {
            b.close()
        }
        bridges.clear()
        activeBridges.clear()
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
        val peerAddr = try { btSock.remoteDevice?.address ?: "" } catch (_: SecurityException) { "" }
        val session = BridgeSession(btSock, tcpSock, originLabel)
        bridges.add(session)
        if (peerAddr.isNotEmpty()) {
            activeBridges[peerAddr] = session
        }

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
                if (peerAddr.isNotEmpty()) {
                    // Only drop the address entry if THIS session is
                    // still the one registered for it — a fresh
                    // bridge for the same peer (e.g. simultaneous
                    // re-dial) may have already replaced us.
                    activeBridges.remove(peerAddr, session)
                }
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
                if (peerAddr.isNotEmpty()) {
                    activeBridges.remove(peerAddr, session)
                }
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

    @InvokeArg
    class ListenCocArgs {
        /**
         * Same `configPath` as [ListenArgs.configPath]. Required so
         * inbound CoC sessions can drive the Hello protocol with the
         * local identity baked in.
         */
        lateinit var configPath: String

        /**
         * Whether to use the insecure listen variant
         * ([BluetoothAdapter.listenUsingInsecureL2capChannel]) which
         * skips MITM-protected pairing. Defaults to `false` (secure)
         * — only enable in dev/test where the LE pair flow is in the
         * way. Production must keep this `false`.
         */
        var insecure: Boolean? = null
    }

    @InvokeArg
    class ConnectCocArgs {
        lateinit var address: String
        /** Same `configPath` semantics as [ConnectArgs.configPath]. */
        lateinit var configPath: String
        /**
         * Remote PSM to dial. Inside the LE dynamic range
         * `0x0080..=0x00FF` for application-defined channels;
         * `0x0001..=0x007F` is SIG-assigned. Defaults to
         * [PIM_COC_DEFAULT_PSM] when omitted.
         */
        var psm: Int? = null
        /** Mirrors `[bluetooth_coc].peer_bdaddr_type` on the daemon side. */
        var insecure: Boolean? = null
    }

    /**
     * Bind a listening L2CAP CoC channel and start accepting inbound
     * sessions. Idempotent — repeated calls return immediately if the
     * CoC accept loop is already running.
     *
     * Resolves with `{ psm }` where `psm` is the value Android assigned
     * via [BluetoothServerSocket.getPsm]. The Phase 4 GAP-advertising
     * code path consumes that PSM and publishes it as service-data so
     * remote initiators can dial without an out-of-band coordination
     * step. Pre-API-29 this command rejects — Android 9 and below
     * fall back to the RFCOMM path.
     */
    @Command
    fun listenIncomingCoc(invoke: Invoke) {
        if (Build.VERSION.SDK_INT < COC_MIN_SDK) {
            invoke.reject("L2CAP CoC requires Android $COC_MIN_SDK (API 29+); have ${Build.VERSION.SDK_INT}")
            return
        }
        listenIncomingCocImpl(invoke)
    }

    @RequiresApi(COC_MIN_SDK)
    private fun listenIncomingCocImpl(invoke: Invoke) {
        if (cocAccepting.get()) {
            val payload = mutableMapOf<String, Any>()
            cocAssignedPsm?.let { payload["psm"] = it }
            invoke.resolveObject(payload)
            return
        }
        val a = adapter()
        if (a == null || !a.isEnabled) {
            invoke.reject("bluetooth adapter unavailable or disabled")
            return
        }
        val args = invoke.parseArgs(ListenCocArgs::class.java)
        configPath = args.configPath
        val insecure = args.insecure == true
        val ss = try {
            if (insecure) {
                a.listenUsingInsecureL2capChannel()
            } else {
                a.listenUsingL2capChannel()
            }
        } catch (e: SecurityException) {
            invoke.reject("BLUETOOTH_CONNECT missing for L2CAP listen: ${e.message}")
            return
        } catch (e: IOException) {
            invoke.reject("listenUsingL2capChannel failed: ${e.message}")
            return
        }
        // `getPsm()` is part of the public API on 29+; it returns the
        // value the adapter picked for this listener. Phase 4 puts it
        // into the LE advertisement's service-data payload.
        val psm = try {
            ss.psm
        } catch (e: Throwable) {
            Log.w(TAG, "BluetoothServerSocket.getPsm failed: ${e.message}")
            -1
        }
        cocServerSocket = ss
        cocAssignedPsm = psm
        cocAccepting.set(true)
        cocAcceptThread = thread(start = true, isDaemon = true, name = "pim-bt-coc-accept") {
            Log.i(TAG, "coc listener bound psm=$psm")
            while (cocAccepting.get()) {
                val sock = try {
                    ss.accept()
                } catch (e: IOException) {
                    if (cocAccepting.get()) {
                        Log.w(TAG, "coc accept failed: ${e.message}")
                    }
                    null
                }
                if (sock != null) {
                    Log.i(TAG, "coc accept from ${runCatching { sock.remoteDevice?.address }.getOrNull()}")
                    handshakeAndBridgeCoc(sock, initiator = false)
                }
            }
            Log.i(TAG, "coc accept loop exited")
        }
        invoke.resolveObject(mapOf("psm" to psm))
    }

    /**
     * Open an outbound L2CAP CoC channel to [ConnectCocArgs.address]
     * on [ConnectCocArgs.psm] (or [PIM_COC_DEFAULT_PSM]) and start a
     * bridge. Returns `{ address, psm, success }`. Pre-API-29 this
     * rejects so callers can fall through to `connect` (RFCOMM).
     */
    @Command
    fun connectCoc(invoke: Invoke) {
        if (Build.VERSION.SDK_INT < COC_MIN_SDK) {
            invoke.reject("L2CAP CoC requires Android $COC_MIN_SDK (API 29+); have ${Build.VERSION.SDK_INT}")
            return
        }
        connectCocImpl(invoke)
    }

    @RequiresApi(COC_MIN_SDK)
    private fun connectCocImpl(invoke: Invoke) {
        val args = invoke.parseArgs(ConnectCocArgs::class.java)
        val a = adapter()
        val psm = args.psm ?: PIM_COC_DEFAULT_PSM
        if (a == null || !a.isEnabled) {
            invoke.resolveObject(
                mapOf("address" to args.address, "psm" to psm, "success" to false),
            )
            return
        }
        thread(start = true, isDaemon = true, name = "pim-bt-coc-connect:${args.address}") {
            outboundConnectsInFlight.incrementAndGet()
            try {
                try { a.cancelDiscovery() } catch (_: SecurityException) {}
                val device = try {
                    a.getRemoteDevice(args.address)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "coc: invalid bt address ${args.address}: ${e.message}")
                    invoke.resolveObject(
                        mapOf("address" to args.address, "psm" to psm, "success" to false),
                    )
                    return@thread
                }
                val sock = try {
                    if (args.insecure == true) {
                        device.createInsecureL2capChannel(psm)
                    } else {
                        device.createL2capChannel(psm)
                    }
                } catch (e: SecurityException) {
                    Log.w(TAG, "coc createL2capChannel security: ${e.message}")
                    invoke.resolveObject(
                        mapOf("address" to args.address, "psm" to psm, "success" to false),
                    )
                    return@thread
                } catch (e: IOException) {
                    Log.w(TAG, "coc createL2capChannel io: ${e.message}")
                    invoke.resolveObject(
                        mapOf("address" to args.address, "psm" to psm, "success" to false),
                    )
                    return@thread
                }
                try {
                    sock.connect()
                } catch (e: IOException) {
                    Log.w(TAG, "coc connect ${args.address} psm=$psm failed: ${e.message}")
                    try { sock.close() } catch (_: IOException) {}
                    invoke.resolveObject(
                        mapOf("address" to args.address, "psm" to psm, "success" to false),
                    )
                    return@thread
                }
                configPath = args.configPath
                val ok = handshakeAndBridgeCoc(sock, initiator = true)
                invoke.resolveObject(
                    mapOf("address" to args.address, "psm" to psm, "success" to ok),
                )
            } finally {
                outboundConnectsInFlight.decrementAndGet()
            }
        }
    }

    /**
     * Tear down the CoC accept loop and its bridges. RFCOMM bridges
     * survive — operators can disable one transport without touching
     * the other. `stopAll` still tears both down in one shot.
     */
    @Command
    fun stopCoc(invoke: Invoke) {
        cocAccepting.set(false)
        try { cocServerSocket?.close() } catch (_: IOException) {}
        cocServerSocket = null
        cocAcceptThread = null
        cocAssignedPsm = null
        // Bridge sessions owned by `bridges` mix RFCOMM + CoC — leave
        // them to `stopAll` rather than scanning here. Operators who
        // only want to drop CoC sessions can call `stopAll` instead.
        invoke.resolve()
    }

    @InvokeArg
    class StartCocAdvertisingArgs {
        /**
         * PSM the local CoC listener bound to (from
         * `listenIncomingCoc`'s resolution payload). Published as a
         * little-endian u16 in ServiceData under [PIM_LE_SERVICE_UUID]
         * so remote scanners can dial it. Pass `0` to advertise the
         * presence without inviting a dial (acceptor-only deployments
         * that want to be discoverable for pairing UI).
         */
        var psm: Int = 0
    }

    /**
     * Register an LE GAP advertisement that lists [PIM_LE_SERVICE_UUID]
     * in ServiceUUIDs and packs the supplied PSM into ServiceData.
     * Idempotent — repeated calls replace the previous advertisement.
     * Pre-API-26 this rejects (the advertise API is API-21+ but
     * `BluetoothLeAdvertiser` returns null on devices without LE
     * peripheral support; we still gate at `COC_MIN_SDK = 29` so the
     * UX matches `listenIncomingCoc`).
     */
    @Command
    fun startCocAdvertising(invoke: Invoke) {
        if (Build.VERSION.SDK_INT < COC_MIN_SDK) {
            invoke.reject("L2CAP CoC advertising requires Android $COC_MIN_SDK")
            return
        }
        val args = invoke.parseArgs(StartCocAdvertisingArgs::class.java)
        val a = adapter()
        if (a == null || !a.isEnabled) {
            invoke.reject("bluetooth adapter unavailable or disabled")
            return
        }
        val advertiser: BluetoothLeAdvertiser? = try {
            a.bluetoothLeAdvertiser
        } catch (e: SecurityException) {
            Log.w(TAG, "bluetoothLeAdvertiser security: ${e.message}")
            null
        }
        if (advertiser == null) {
            invoke.reject("this device does not support LE advertising")
            return
        }
        // Tear down any previous advertisement first so the caller
        // can update the PSM without first invoking stopCocAdvertising.
        leAdvertiseCallback?.let {
            try { advertiser.stopAdvertising(it) } catch (_: Throwable) {}
        }
        leAdvertiseCallback = null

        val payload = ByteArray(2)
        payload[0] = (args.psm and 0xFF).toByte()
        payload[1] = ((args.psm shr 8) and 0xFF).toByte()
        // The 31-byte legacy GAP-advertising envelope can't hold both
        // a 128-bit service UUID (18 B AD record) and a 128-bit
        // service-data AD (18 B UUID + payload) plus the 3-byte flags
        // record the controller prepends — that's ~41 B and Android
        // rejects with ADVERTISE_FAILED_DATA_TOO_LARGE. Split: put
        // the ServiceUUID alone in the primary advertising packet so
        // remote ScanFilter.setServiceUuid matches, and ship the PSM
        // bytes in the scan-response packet (separate 31-byte budget,
        // delivered to active scanners). Both Android and BlueZ merge
        // adv + scan-response when surfacing ScanResult / Device1
        // properties, so the scanner side picks up both fields as if
        // they were in one record.
        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(PIM_LE_SERVICE_UUID))
            .build()
        val scanResp = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceData(ParcelUuid(PIM_LE_SERVICE_UUID), payload)
            .build()
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()

        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                Log.i(TAG, "coc advertise started psm=${args.psm}")
            }
            override fun onStartFailure(errorCode: Int) {
                Log.w(TAG, "coc advertise start failed: $errorCode")
            }
        }
        try {
            advertiser.startAdvertising(settings, advData, scanResp, cb)
            leAdvertiseCallback = cb
            invoke.resolveObject(mapOf("psm" to args.psm))
        } catch (e: SecurityException) {
            invoke.reject("BLUETOOTH_ADVERTISE permission missing: ${e.message}")
        }
    }

    /** Stop the LE advertisement. Idempotent. */
    @Command
    fun stopCocAdvertising(invoke: Invoke) {
        if (Build.VERSION.SDK_INT < COC_MIN_SDK) {
            invoke.resolve()
            return
        }
        val a = adapter()
        val cb = leAdvertiseCallback
        leAdvertiseCallback = null
        if (a != null && cb != null) {
            try { a.bluetoothLeAdvertiser?.stopAdvertising(cb) } catch (_: Throwable) {}
        }
        invoke.resolve()
    }

    @InvokeArg
    class StartCocScanArgs {
        /** `pim.toml` path; the dial that fires on each match reuses it. */
        lateinit var configPath: String
    }

    /**
     * Start an LE GAP scan filtered by [PIM_LE_SERVICE_UUID]. Each
     * matching advertisement triggers an auto-dial via [connectCoc]
     * using the PSM packed into the advertisement's ServiceData.
     * Idempotent — repeated calls leave the existing scan in place.
     */
    @Command
    fun startCocScan(invoke: Invoke) {
        if (Build.VERSION.SDK_INT < COC_MIN_SDK) {
            invoke.reject("L2CAP CoC scan requires Android $COC_MIN_SDK")
            return
        }
        val args = invoke.parseArgs(StartCocScanArgs::class.java)
        configPath = args.configPath
        if (leScanCallback != null) {
            invoke.resolve()
            return
        }
        val a = adapter()
        if (a == null || !a.isEnabled) {
            invoke.reject("bluetooth adapter unavailable or disabled")
            return
        }
        val scanner: BluetoothLeScanner? = try {
            a.bluetoothLeScanner
        } catch (e: SecurityException) {
            Log.w(TAG, "bluetoothLeScanner security: ${e.message}")
            null
        }
        if (scanner == null) {
            invoke.reject("this device does not support LE scanning")
            return
        }
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(PIM_LE_SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val sr = result.scanRecord ?: return
                val data = sr.serviceData?.get(ParcelUuid(PIM_LE_SERVICE_UUID)) ?: return
                if (data.size < 2) return
                val psm = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
                if (psm == 0) return
                val device = try { result.device } catch (_: SecurityException) { return }
                val addr = try { device.address ?: return } catch (_: SecurityException) { return }
                val cfg = configPath ?: return
                Log.i(TAG, "coc scan match addr=$addr psm=$psm")
                // Auto-dial. Reusing the existing connectCoc thread
                // path means dedup, log-target, and lifecycle are all
                // shared — no new state machine.
                thread(start = true, isDaemon = true, name = "pim-bt-coc-scan-dial:$addr") {
                    outboundConnectsInFlight.incrementAndGet()
                    try {
                        try { a.cancelDiscovery() } catch (_: SecurityException) {}
                        // Insecure channel — Linux's kernel L2CAP CoC
                        // socket defaults to `BT_SECURITY_LOW` (no
                        // bonding required) and Android's secure
                        // `createL2capChannel` would otherwise force
                        // an LE pairing dance on first sight. The
                        // PIM Hello/HelloAck handshake carries its
                        // own auth (Ed25519 + mesh-tag) on top, so
                        // dropping link-layer pairing here is the
                        // intended posture for Phase 4 auto-dial.
                        val sock = try {
                            device.createInsecureL2capChannel(psm)
                        } catch (e: Throwable) {
                            Log.w(TAG, "coc scan-dial createInsecureL2capChannel failed: ${e.message}")
                            return@thread
                        }
                        try {
                            sock.connect()
                        } catch (e: IOException) {
                            Log.w(TAG, "coc scan-dial connect failed: ${e.message}")
                            try { sock.close() } catch (_: IOException) {}
                            return@thread
                        }
                        configPath = cfg
                        handshakeAndBridgeCoc(sock, initiator = true)
                    } finally {
                        outboundConnectsInFlight.decrementAndGet()
                    }
                }
            }
            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "coc scan failed: $errorCode")
            }
        }
        try {
            scanner.startScan(listOf(filter), settings, cb)
            leScanCallback = cb
            invoke.resolve()
        } catch (e: SecurityException) {
            invoke.reject("BLUETOOTH_SCAN permission missing: ${e.message}")
        }
    }

    /** Stop the LE GAP scan. Idempotent. */
    @Command
    fun stopCocScan(invoke: Invoke) {
        if (Build.VERSION.SDK_INT < COC_MIN_SDK) {
            invoke.resolve()
            return
        }
        val a = adapter()
        val cb = leScanCallback
        leScanCallback = null
        if (a != null && cb != null) {
            try { a.bluetoothLeScanner?.stopScan(cb) } catch (_: Throwable) {}
        }
        invoke.resolve()
    }

    /**
     * CoC counterpart to [handshakeAndBridge]. The handshake protocol
     * is identical; routes through [CocSession] so the call-site stays
     * self-describing.
     */
    private fun handshakeAndBridgeCoc(btSock: BluetoothSocket, initiator: Boolean): Boolean {
        val cfg = configPath
        if (cfg == null) {
            Log.w(TAG, "handshakeAndBridgeCoc: configPath not set; closing socket")
            try { btSock.close() } catch (_: IOException) {}
            return false
        }
        val established = try {
            CocSession.runHandshake(btSock, initiator, cfg)
        } catch (e: IOException) {
            Log.w(TAG, "coc handshake failed: ${e.message}")
            try { btSock.close() } catch (_: IOException) {}
            return false
        }
        val peerNodeId = try {
            hexToBytes(established.peer.nodeId)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "coc: peer node_id not 16-byte hex: ${e.message}")
            try { btSock.close() } catch (_: IOException) {}
            return false
        }
        val originLabel = "${if (initiator) "out" else "in"}-coc:${established.bdAddr}"
        startBridge(btSock, originLabel = originLabel, peerNodeId = peerNodeId)
        try {
            PimDaemon.nativeNotifyRfcommPeerDiscovered(established.peer.nodeId)
        } catch (e: Throwable) {
            Log.w(TAG, "nativeNotifyRfcommPeerDiscovered (coc) failed: ${e.message}")
        }
        return true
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
