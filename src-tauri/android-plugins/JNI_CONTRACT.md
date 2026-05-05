# JNI contract — Android Tauri shell ↔ pim-daemon

Authoritative source of the boundary between the Kotlin shell and the
Rust daemon library. Implemented in
`kernel/crates/pim-daemon/src/jni.rs`.

## Native methods on `org.astervia.pim.PimDaemon`

```kotlin
external fun nativeStart(
    configPath: String,   // absolute path to pim.toml on app filesystem
    dataDir: String,      // absolute path to app's filesDir
    tunFd: Int,           // fd from VpnService.establish().detachFd()
): Long                   // opaque handle, 0 on failure

external fun nativeStop(handle: Long)

external fun nativeProvideProtect(socket: Int): Boolean  // future / no-op in Phase B
```

## Environment side-channel

The daemon reads three env vars set by `nativeStart` itself before
calling `app::run_in_process`:

| Env var | Value |
| --- | --- |
| `PIM_RPC_SOCKET` | `<dataDir>/pim.sock` — Tauri UI connects to the same path |
| `PIM_DATA_DIR` | `<dataDir>` — daemon stores keys, messages.db here |
| `PIM_TUN_FD` | `<tunFd>` — `pim-tun` android backend adopts this |

If `PIM_RPC_SOCKET` is set externally before `nativeStart` (e.g. for
testing), the JNI bridge does NOT overwrite it.

## Lifecycle

```
                Foreground Service (PimVpnService)
                ┌──────────────────────────────────┐
                │ onCreate                         │
                │   build VpnService.Builder       │
                │   .establish() → ParcelFileDesc  │
                │   detachFd() → int               │
                │   PimDaemon.nativeStart(...)     │
                │     ↓ jlong handle               │
                │   startForeground(NOTIFICATION)  │
                ├──────────────────────────────────┤
                │ onDestroy                        │
                │   PimDaemon.nativeStop(handle)   │
                │   stopForeground()               │
                │   pfd.close()                    │
                └──────────────────────────────────┘
```

`nativeStop` is synchronous and waits up to 5 s for the daemon's
`run_in_process` future to wind down via `CancellationToken`.

## Logging

Native side installs a `tracing-android` subscriber on first
`nativeStart`. Look for entries under tag `pim-daemon` in `adb logcat`.
The same `tracing` events also flow into the JSON-RPC `logs.event`
notification stream the UI consumes (Phase B Step 5 mobile shell).

## Errors

`nativeStart` returns 0 on any startup failure. Specific causes are
logged at `error` level; the Kotlin caller surfaces a toast / dialog.
Common failures and their root causes:

| Symptom | Likely cause |
| --- | --- |
| Returns 0 immediately | config TOML failed to load — check `adb logcat` |
| `TunError::Unavailable` | `PIM_TUN_FD` env not set or fd < 0 — VPN consent denied |
| `pim-daemon::app: pid_file open failed` | non-issue on android; see Step 5 below |
| Hang at JNI start | tokio runtime build failed (extremely unlikely) |

### Step 5 limitation: pid file write on android

`run_binary` writes a pid file before calling `run_in_process`. The
JNI bridge calls `run_in_process` directly, skipping the pid step,
so this is not a real issue today. If a future change moves the pid
write into `run_in_process`, the JNI bridge must opt out — Android
apps cannot write to `/run/`.
