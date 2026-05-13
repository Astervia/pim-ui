/**
 * Typed bridge from the React frontend to the Tauri Rust shell.
 *
 * The Rust side (src-tauri/src/rpc/*, Plan 02) owns the long-lived
 * JSON-RPC connection to `pim-daemon` over a Unix socket. The frontend
 * talks to the Rust side via Tauri `invoke` commands (request /
 * response) and Tauri event listeners (daemon → UI push).
 *
 * This module is the ONLY place the frontend should be aware of Tauri
 * command names or event names. Components import `callDaemon`,
 * `subscribeDaemon`, `startDaemon`, etc. — never `invoke` directly.
 *
 * Contract: mirrors `proximity-internet-mesh/docs/RPC.md` v1. When
 * docs/RPC.md changes, update `rpc-types.ts` first, then adjust
 * whichever Rust #[tauri::command] names match the constants below.
 *
 * ── W1: single-listener design ──
 * This module DOES NOT register any Tauri event subscription. The
 * `subscribeDaemon()` helper below only tells Rust to start forwarding
 * one of the three event streams and hands back the subscription_id.
 * The single global Tauri event subscription on DaemonEvents.rpcEvent
 * lives in `src/hooks/use-daemon-state.ts` (Plan 03) and fans out to
 * per-event subscribers via an internal `Map<eventName, Set<handler>>`.
 * This keeps exactly one Tauri subscription in the whole app regardless
 * of how many UI surfaces subscribe — otherwise every new consumer
 * would allocate a fresh OS-level subscription and we'd leak them on
 * unmount.
 */

import { invoke } from "@tauri-apps/api/core";
import type {
  RpcError,
  RpcEventName,
  RpcMethodMap,
  RpcMethodName,
} from "./rpc-types";

/**
 * Tauri command names — the EXACT strings the Rust `#[tauri::command]`
 * handlers must use. Kept in sync with `src-tauri/src/rpc/commands.rs`
 * (Plan 02). Changing a value here without changing Rust is a silent
 * runtime "command not found" — keep both sides in lockstep.
 */
const CMD = {
  /** Generic JSON-RPC request/response: `daemon_call({ method, params })`. */
  call: "daemon_call",
  /** Starts forwarding a Tauri event stream for one of the 3 v1 events. */
  subscribe: "daemon_subscribe",
  /** Cancels a prior `subscribe` by id. */
  unsubscribe: "daemon_unsubscribe",
  /** Spawns the pim-daemon sidecar (Plan 02). Resolves when ready. */
  startDaemon: "daemon_start",
  /** Kills the sidecar (Plan 02). Resolves when the child exits. */
  stopDaemon: "daemon_stop",
  /**
   * Probes the daemon socket and attaches to a pre-existing daemon
   * WITHOUT spawning. Used by useDaemonState on mount so a reload (or
   * launch with the daemon already running) re-reflects the live state
   * instead of showing "stopped" until the user clicks [TURN ON].
   * Returns true when an attach happened, false when no daemon found.
   */
  attachDaemonIfRunning: "daemon_attach_if_running",
  /** Returns the most recent `RpcError` the Rust side raised, or null. */
  getLastError: "daemon_last_error",
  /**
   * Plan 01.1-01: writes platform-correct user-scope `pim.toml` with the
   * D-16 default template, keyed on node name + role. Atomic (tmp+fsync+
   * rename per D-14). Returns { path }.
   */
  bootstrapConfig: "bootstrap_config",
  /**
   * Plan 01.1-01: stat-checks the resolved user-scope pim.toml path.
   * D-22 behavior — treats fs errors (EIO/EACCES/…) as `exists: false`
   * so the AppRoot gate always lands on first-run on a stat failure.
   */
  configExists: "config_exists",
} as const;

/**
 * Tauri event names the Rust side emits via `app.emit(...)`. Match the
 * literal strings in `src-tauri/src/daemon/events.rs` (Plan 02).
 *
 * - `stateChanged` carries a `DaemonStateChange` payload (see
 *   daemon-state.ts) on every transition of the daemon lifecycle
 *   machine.
 * - `rpcEvent` fans out the three v1 notification streams —
 *   `status.event`, `peers.event`, `logs.event` — tagged with the
 *   originating event name so a single listener can dispatch them.
 */
const EVT = {
  stateChanged: "daemon://state-changed",
  rpcEvent: "daemon://rpc-event",
} as const;

/**
 * Typed request. The method name picks the correct params + result
 * types from `RpcMethodMap`, so the compiler catches wrong param
 * shapes at call sites without any runtime overhead.
 *
 * Example:
 *   const s = await callDaemon("status", null);       // s: Status
 *   await callDaemon("route.set_split_default", { on: true });
 */
export async function callDaemon<M extends RpcMethodName>(
  method: M,
  params: RpcMethodMap[M]["params"],
): Promise<RpcMethodMap[M]["result"]> {
  return invoke(CMD.call, { method, params });
}

/**
 * Handle returned from `subscribeDaemon`. The `id` is the uuid the
 * Rust side allocated; `unsubscribe` is a convenience wrapper over
 * `daemon_unsubscribe(subscription_id)` bound to this subscription.
 */
export interface DaemonSubscription {
  /** subscription_id returned by Rust; pass back to `daemon_unsubscribe`. */
  id: string;
  /** Idempotent — safe to call on cleanup even if already unsubscribed. */
  unsubscribe: () => Promise<void>;
}

/**
 * Ask Rust to start forwarding one of the 3 v1 event streams.
 *
 * This function does NOT register a Tauri subscription — see the W1
 * note at the top of the file. The caller (useDaemonState, Plan 03)
 * owns the single global Tauri subscription on DaemonEvents.rpcEvent
 * and dispatches payloads by their `event` tag to handlers registered
 * by name. Returning just the subscription_id (plus an unsubscribe
 * closure) keeps the Tauri subscription count in the whole app at
 * exactly one — verified by Plan 01 acceptance greps on this file.
 */
export async function subscribeDaemon(
  event: RpcEventName,
): Promise<DaemonSubscription> {
  const id = await invoke<string>(CMD.subscribe, { event });
  return {
    id,
    unsubscribe: async () => {
      // Matches the B1 Rust contract:
      //   daemon_unsubscribe(subscription_id: String).
      // Tauri's serde bridge maps the JS camelCase `subscriptionId`
      // argument to the Rust snake_case parameter automatically.
      await invoke(CMD.unsubscribe, { subscriptionId: id });
    },
  };
}

/**
 * Low-level unsubscribe helper. Identical to
 * `DaemonSubscription.unsubscribe` but usable when the hook is given a
 * raw subscription_id (e.g. after reload, when the handle wrapper was
 * thrown away but the id persisted).
 */
export async function unsubscribeDaemon(
  subscriptionId: string,
): Promise<void> {
  await invoke(CMD.unsubscribe, { subscriptionId });
}

/**
 * Request Rust to spawn the sidecar. Resolves when the daemon
 * completes `rpc.hello` and transitions to `running`; rejects with an
 * `RpcError` on spawn failure, handshake failure, or version mismatch.
 *
 * On android the daemon runs in-process inside `PimVpnService`. We:
 *   1. Trigger the Android system VPN consent dialog
 *      (`VpnService.prepare()`) via the `pim-vpn` plugin. If the user
 *      already granted consent the plugin resolves `true` synchronously;
 *      otherwise the system dialog appears and the call resolves with
 *      the user's choice.
 *   2. Launch the foreground `PimVpnService` (which then calls
 *      `PimDaemon.nativeStart`).
 *   3. Forward `daemon_start` to the Rust side, which on Android is a
 *      no-op spawn that just arms the watchdog and lets `connect_loop`
 *      reach the socket the service has bound.
 */
export async function startDaemon(): Promise<void> {
  if (typeof navigator !== "undefined" &&
      navigator.userAgent.toLowerCase().includes("android")) {
    const granted = await invoke<boolean>("plugin:pim-vpn|requestPermission");
    if (!granted) {
      throw new Error("VPN consent not granted — cannot start mesh.");
    }
    let { exists, path: configPath } = await invoke<{
      exists: boolean;
      path: string;
    }>(CMD.configExists);
    if (!exists) {
      // First-run on Android: write a sane-default pim.toml so
      // `nativeStart` has something to load. Gateway role is
      // unsupported on android (Phase B scope), so we always boot in
      // join-the-mesh role. The node name is only used for logs /
      // mesh-internal identification — Wi-Fi Direct / Bluetooth
      // pairing prefixes are driven by the OS-level device name, not
      // this string.
      const suffix = Math.random().toString(36).slice(2, 8);
      const { path: written } = await invoke<{ path: string }>(
        CMD.bootstrapConfig,
        { nodeName: `android-${suffix}`, role: "join_the_mesh" },
      );
      configPath = written;
    }
    await invoke<void>("plugin:pim-vpn|start", { configPath });

    // Best-effort: fire up BT RFCOMM accept loop and dial out to any
    // paired peer whose name starts with `PIM-`. Fan-out is non-fatal —
    // each invoke is wrapped so a missing permission doesn't abort
    // daemon-start. Same shape for Wi-Fi P2P discovery.
    //
    // First, rename the BT adapter so the Linux daemon's
    // `device_name_prefix = "PIM-"` filter passes. ensurePimName is
    // idempotent — adapter names already starting with "PIM-" are
    // left alone.
    void invoke("plugin:pim-bluetooth|ensurePimName").catch(() => {});
    void invoke("plugin:pim-bluetooth|listenIncoming", { configPath }).catch(() => {});
    // Bring up the L2CAP CoC acceptor in parallel. Rejects silently
    // on Android 9 and below (the Kotlin side checks SDK_INT >= 29);
    // there's no harm running both loops where supported, since the
    // daemon already dedups duplicate sessions per (bd_addr) and the
    // two transports register under distinct PSM / channel numbers.
    // The Phase 4 GAP-advertising path will consume the assigned PSM
    // returned in the resolution payload.
    // `insecure: true` selects `listenUsingInsecureL2capChannel` so
    // the channel doesn't require an LE bond first — Linux's kernel
    // L2CAP CoC socket runs at `BT_SECURITY_LOW` by default and the
    // PIM Hello/HelloAck handshake carries its own auth on top.
    // Bonded pairs still work; insecure here just removes the
    // *requirement* for one before the L2CAP CoC dial succeeds.
    void invoke<{ psm?: number }>("plugin:pim-bluetooth|listenIncomingCoc", {
      configPath,
      insecure: true,
    })
      .then((r) => {
        if (r && typeof r.psm === "number" && r.psm > 0) {
          console.info(`[pim-bt-coc] listening psm=${r.psm}`);
          // Phase 4: chain GAP advertising + scan once the acceptor
          // is up. Advertising publishes the assigned PSM so remote
          // scanners can dial without an out-of-band coordination
          // step; the scanner picks up symmetric advertisements from
          // other PIM nodes and auto-dials them.
          void invoke("plugin:pim-bluetooth|startCocAdvertising", {
            psm: r.psm,
          }).catch((e) =>
            console.warn(`[pim-bt-coc] startCocAdvertising failed: ${String(e)}`),
          );
          void invoke("plugin:pim-bluetooth|startCocScan", {
            configPath,
          }).catch((e) =>
            console.warn(`[pim-bt-coc] startCocScan failed: ${String(e)}`),
          );
        }
      })
      .catch(() => {
        // Pre-API-29 or insufficient permissions — RFCOMM stays the
        // path for those devices.
      });
    // Drive the already-bonded path so peers paired earlier still
    // come up immediately on daemon start.
    //
    // Sequencing matters: BR/EDR inquiry (startDiscovery) disrupts
    // in-flight RFCOMM connects on the same controller. We await
    // every bonded-device connect attempt before kicking the
    // discovery-and-pair loop so the existing peer-dial gets a clean
    // BT controller, then the discovery loop can scan for new PIM-*
    // peers. Reference:
    // https://developer.android.com/develop/connectivity/bluetooth/transfer-data
    // §"Connect as a client" — explicitly says cancel discovery before
    // any connect attempt.
    void (async () => {
      try {
        const devices = await invoke<Array<{ address: string; name: string }>>(
          "plugin:pim-bluetooth|listBondedDevices",
        );
        if (Array.isArray(devices)) {
          const pimPeers = devices.filter(
            (d) => typeof d?.name === "string" && d.name.startsWith("PIM-"),
          );
          // Sequential, not parallel, so two BT dials don't race
          // on the same controller. Each dial is short-lived
          // (~1 s when the desktop is reachable; ~5 s timeout when
          // not) so the user-perceived delay is bounded.
          for (const d of pimPeers) {
            try {
              const r = await invoke("plugin:pim-bluetooth|connect", {
                address: d.address,
                configPath,
              });
              console.info(`[pim-bt] connect ${d.address} -> ${JSON.stringify(r)}`);
            } catch (e) {
              console.warn(`[pim-bt] connect ${d.address} failed: ${String(e)}`);
            }
          }
        }
      } catch (e) {
        console.warn(`[pim-bt] listBondedDevices failed: ${String(e)}`);
      }
      // Discovery-and-auto-bond loop. Picks up any nearby PIM-* device
      // that isn't bonded yet, pops the Android system pair dialog,
      // and calls `connect` automatically once the bond completes.
      // Pair sub-plan: `plans/android-port/phase-b-discovery-and-pair.md`.
      // Fired AFTER bonded-device connects finish (above) so the BR/EDR
      // inquiry doesn't disrupt those dials.
      void invoke("plugin:pim-bluetooth|startDiscovery", { configPath }).catch(
        (e) => console.warn(`[pim-bt] startDiscovery failed: ${String(e)}`),
      );
    })();
    void invoke("plugin:pim-wifi-p2p|start").catch(() => {});
  }
  return invoke(CMD.startDaemon);
}

/**
 * Request Rust to kill the sidecar. Resolves when the child process
 * has exited and the Unix socket is removed.
 *
 * On Android we also tear down the BT and Wi-Fi P2P plugin state so
 * the next start gets a fresh accept loop / discovery cycle.
 */
export async function stopDaemon(): Promise<void> {
  if (typeof navigator !== "undefined" &&
      navigator.userAgent.toLowerCase().includes("android")) {
    void invoke("plugin:pim-bluetooth|stopDiscovery").catch(() => {});
    void invoke("plugin:pim-bluetooth|stopCocAdvertising").catch(() => {});
    void invoke("plugin:pim-bluetooth|stopCocScan").catch(() => {});
    void invoke("plugin:pim-bluetooth|stopCoc").catch(() => {});
    void invoke("plugin:pim-bluetooth|stopAll").catch(() => {});
    void invoke("plugin:pim-wifi-p2p|stop").catch(() => {});
    void invoke("plugin:pim-vpn|stop").catch(() => {});
  }
  return invoke(CMD.stopDaemon);
}

/**
 * Probe-and-attach: ask Rust to check if a pim-daemon is already
 * answering on the local socket and, if so, transition the daemon
 * state machine into Starting → Running without spawning a fresh
 * sidecar (no privileged auth dialog). Resolves with `true` when an
 * attach happened, `false` when no live daemon was found.
 *
 * Called by `useDaemonState` on listener mount so a webview reload or
 * a fresh UI launch with the daemon already running re-reflects the
 * live state immediately.
 */
export async function attachDaemonIfRunning(): Promise<boolean> {
  return invoke(CMD.attachDaemonIfRunning);
}

/**
 * Last `RpcError` the Rust side raised (for display when the UI boots
 * straight into `error` state — e.g. the user kills the daemon, quits
 * pim-ui, and reopens before the daemon is running again).
 */
export async function lastDaemonError(): Promise<RpcError | null> {
  return invoke(CMD.getLastError);
}

// ─── Phase 01.1 first-run config bootstrap (SETUP-01/02) ─────────────
//
// These two wrappers are Tauri commands, NOT JSON-RPC methods — they
// bridge the UI to the Rust shell's filesystem operations, not the
// pim-daemon wire. They deliberately live in rpc.ts (not rpc-types.ts)
// because they have no entry in `RpcMethodMap`.
//
// W1 contract (unchanged by this plan): rpc.ts still owns ZERO Tauri
// event subscriptions. Plan 01.1-01 routes the crash-on-boot signal
// through the EXISTING `daemon://state-changed` event whose RpcError
// payload.data carries the D-19 discriminator — see daemon-state.ts
// `DaemonLastError` + `isCrashOnBoot` helper. No new event channel
// here; `DaemonEvents` (aliased as `EVT` below) keeps its two keys.

/**
 * D-08 role union. The Rust `Role` enum
 * (`src-tauri/src/daemon/default_config.rs`) uses
 * `#[serde(rename_all = "snake_case")]`, so the wire values are
 * `"join_the_mesh"` / `"share_my_internet"` exactly. FirstRunScreen
 * (Plan 01.1-03) pre-selects `"join_the_mesh"` per D-08 and disables
 * the gateway radio on macOS/Windows per D-08 platform gate.
 */
export type FirstRunRole = "join_the_mesh" | "share_my_internet";

/**
 * Arguments to `bootstrap_config`. camelCase on the JS side; Tauri
 * serde auto-maps `nodeName` to Rust `node_name` (same pattern as the
 * existing `subscriptionId` → `subscription_id` marshal at the
 * unsubscribe wrapper above). `role` passes through the literal-union
 * string directly.
 *
 * Defined as a `type` (not `interface`) so it structurally extends
 * `Record<string, unknown>` and satisfies Tauri's `InvokeArgs`
 * constraint without a manual index signature. Same trick the
 * @tauri-apps/api types use for typed-args internally.
 */
export type BootstrapConfigArgs = {
  /** Device name, e.g. "pedro-macbook". Validated client-side per D-11. */
  nodeName: string;
  /** D-08 role; maps to `[roles] gateway = true|false` in the template. */
  role: FirstRunRole;
};

/**
 * Result of `bootstrap_config`. The absolute resolved path the Rust
 * side atomically wrote (D-14). Surfaced in the first-run footer
 * line per D-10 and in the step-2-failure copy per D-13.
 */
export interface BootstrapConfigResult {
  /** Absolute path on disk, e.g. `/Users/pedro/Library/Application Support/pim/pim.toml`. */
  path: string;
}

/**
 * D-13 step 2: write the platform-correct user-scope `pim.toml` with
 * the D-16 default template. Rust creates the parent dir at 0o700 on
 * Unix (D-06), writes atomically (tmp+fsync+rename per D-14), and
 * returns the absolute path. Structured error on each failure mode
 * (permission denied, read-only FS, etc.) — rendered by Plan 01.1-03
 * FirstRunScreen as the step-2 inline-error copy.
 */
export async function bootstrapConfig(
  args: BootstrapConfigArgs,
): Promise<BootstrapConfigResult> {
  return invoke(CMD.bootstrapConfig, args);
}

/**
 * Result of `config_exists`. Both fields are always present — on a
 * stat failure (D-22), Rust returns `{ exists: false, path: <resolved> }`
 * so the UI can still render the footer-line path even when no file
 * is on disk yet.
 */
export interface ConfigExistsResult {
  exists: boolean;
  /** Absolute path the daemon will look at — resolved even when exists=false. */
  path: string;
}

/**
 * D-01 AppRoot one-shot gate: ask Rust if the user-scope `pim.toml`
 * exists at the platform-resolved path. Returns `{ exists, path }`.
 * On any fs error, Rust swallows to `exists: false` per D-22 so the
 * gate always lands on FirstRunScreen when there is no usable config
 * (Plan 01.1-03 consumes this).
 */
export async function configExists(): Promise<ConfigExistsResult> {
  return invoke(CMD.configExists);
}

/**
 * Internal Tauri event name constants, exported for the daemon-state
 * hook (Plan 03). Components MUST NOT use these directly — always go
 * through the hook — but the hook needs them to register the one
 * global listener per event name.
 */
export const DaemonEvents = EVT;

/**
 * Internal Tauri command name constants, exported for tests and for
 * the rare Plan-02 glue that needs to invoke by raw string. Prefer
 * the typed wrappers above.
 */
export const DaemonCommands = CMD;
