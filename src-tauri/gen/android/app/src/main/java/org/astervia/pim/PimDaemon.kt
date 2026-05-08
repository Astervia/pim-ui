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
}
