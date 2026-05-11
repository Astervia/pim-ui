package org.astervia.pim

/**
 * JNI binding to the kernel's `pim-daemon` library. Loaded once on
 * first reference. The native library is `libpim_daemon.so`, produced
 * by the Rust kernel build with `crate-type = ["cdylib"]` and dropped
 * into `gen/android/app/src/main/jniLibs/<abi>/` by the cargo-ndk
 * task that runs as part of `cargo tauri android build`.
 *
 * See `android-plugins/JNI_CONTRACT.md` for the full method contract.
 */
object PimDaemon {
    init {
        System.loadLibrary("pim_daemon")
    }

    /**
     * Boot the daemon in-process. Reads the config from `configPath`,
     * stores transient runtime state under `dataDir`, and adopts the
     * `tunFd` returned by `VpnService.establish().detachFd()`.
     *
     * @return opaque handle to be passed to [nativeStop]; 0 on failure.
     */
    external fun nativeStart(
        configPath: String,
        dataDir: String,
        tunFd: Int,
    ): Long

    /**
     * Cancel the daemon. Synchronous; waits up to ~5 s for the run
     * loop to wind down. Idempotent on `0`.
     */
    external fun nativeStop(handle: Long)

    /**
     * Reserved for Phase C+ (gateway role on android). Returns false
     * unconditionally in Phase B because android nodes are
     * relay+client only.
     */
    external fun nativeProvideProtect(socket: Int): Boolean

    /**
     * Re-load the config + identity at [configPath] and return the
     * local Hello envelope as a JSON string:
     * `{"node_id":"…","name":"…","platform":"android","caps":[…],"mesh_tag":…}`.
     *
     * Used by [RfcommSession] to assemble the outgoing Hello before
     * the byte-pump bridge to TCP loopback starts. Returns null on
     * any failure; the cause is logged at error level via the
     * `tracing-android` logcat layer. Stateless: no global state on
     * the Rust side, the call re-derives everything per invocation.
     *
     * Spec: `kernel/docs/architecture/transports/bt-rfcomm-protocol.md`.
     */
    external fun nativeLocalIdentity(configPath: String): String?

    /**
     * Compute the 32-hex `HMAC-SHA256(mesh_handshake_key, peerNodeIdHex)`
     * for verifying an inbound Hello's `mesh_tag`. Returns null on the
     * open mesh (no handshake key derived) or on any failure.
     *
     * Used by [RfcommSession] for constant-time mesh-tag verification.
     * The Rust side never exposes the raw mesh handshake key — only
     * the per-peer HMAC.
     */
    external fun nativeComputeMeshTag(configPath: String, peerNodeIdHex: String): String?

    /**
     * Notify the running daemon that a Kotlin RFCOMM session has
     * completed its Hello handshake with [peerNodeIdHex] (32-char hex)
     * and stood the byte-bridge to TCP loopback up. Mirrors what the
     * Linux-side `RfcommEvent::Discovered` path does — spawns the
     * Noise initiator election so the side with the lower NodeId
     * starts the Noise handshake. Without this call, both daemons
     * sit as responders and never establish a Noise session.
     *
     * No-op when the daemon hasn't published its state yet (race
     * between `nativeStart` and the first BT accept; the Linux-side
     * path has the same guard).
     */
    external fun nativeNotifyRfcommPeerDiscovered(peerNodeIdHex: String)

    /**
     * Read the daemon's routing knobs from [configPath] (`[routing]`
     * section) and return them as a JSON string:
     * `{"dns_servers":["1.1.1.1","1.0.0.1","8.8.8.8"]}`.
     *
     * Used by [PimVpnService] to feed `VpnService.Builder.addDnsServer`
     * and decide whether to add the split-default `0.0.0.0/1` +
     * `128.0.0.0/1` routes before `establish()` freezes the VPN config.
     * The Linux-side `route_installer` does this dynamically with
     * `resolvectl dns` + `ip route replace`; on Android the config is
     * locked at establish time so we read it once at start.
     *
     * Returns null on any failure (missing pim.toml, malformed
     * `[routing]` section); callers fall back to the kernel-side
     * defaults (`1.1.1.1`, `1.0.0.1`, `8.8.8.8`).
     */
    external fun nativeRoutingConfig(configPath: String): String?

    /**
     * Return the bound `pim-discovery` UDP socket's raw fd, or `0`
     * when discovery is disabled in pim.toml or the daemon hasn't
     * started the discovery service yet.
     *
     * Polled by [PimVpnService] post-`nativeStart` so it can call
     * `VpnService.protect(fd)` and mark the socket as "bypass our
     * own VPN" — otherwise PIMD broadcasts to 255.255.255.255 leak
     * onto the split-default routes that put internet traffic
     * through the mesh, generating EACCES spam on the gateway and
     * wasting battery routing local-LAN discovery through Bluetooth.
     */
    external fun nativeDiscoverySocketFd(): Int
}
