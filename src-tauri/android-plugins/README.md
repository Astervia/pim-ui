# Android plugin staging

These Kotlin source files are the contract Phase B's Tauri Android shell
will register with the JNI bridge in `kernel/crates/pim-daemon/src/jni.rs`.

The files do **not** live in the canonical `gen/android/` Gradle project
yet because that project does not exist on disk — `cargo tauri android
init` (which generates it) needs an Android SDK + NDK, which are not
present on the host where this branch was authored.

When the next session brings up the Android toolchain, it should:

1. Run `cargo tauri android init` to generate `gen/android/`.
2. Copy the contents of this directory into the generated package
   tree (`gen/android/app/src/main/java/...`).
3. Wire the Kotlin classes into Tauri's plugin system by following
   the manifest in `MANIFEST.txt` here.
4. Delete this staging directory.

Until then, treat these files as a frozen design document. The daemon
JNI bridge (`Java_org_astervia_pim_PimDaemon_*`) is already shaped
against the contract documented in `JNI_CONTRACT.md`.

## File map

| File | Purpose |
| --- | --- |
| `org/astervia/pim/PimDaemon.kt` | JNI binding object — extern fns to native daemon |
| `org/astervia/pim/PimVpnService.kt` | Foreground `VpnService` that owns the TUN fd |
| `org/astervia/pim/VpnServicePlugin.kt` | Tauri plugin: `requestPermission` + `start` + `stop` |
| `org/astervia/pim/BluetoothPlugin.kt` | Tauri plugin: paired-device + RFCOMM bridge |
| `org/astervia/pim/WifiP2pPlugin.kt` | Tauri plugin: `WifiP2pManager` discovery + connect |
| `org/astervia/pim/ForegroundServicePlugin.kt` | Tauri plugin: notification + service lifecycle |
