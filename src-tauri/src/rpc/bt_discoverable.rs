//! Discoverability state for the local Bluetooth adapter — the Linux
//! desktop's side of the "discovery & pair without pre-bonding" flow
//! (see `plans/android-port/phase-b-discovery-and-pair.md`).
//!
//! `pim-daemon` deliberately does NOT manage discoverable mode —
//! leaving the adapter perpetually discoverable would be a privacy
//! anti-feature, since any nearby device could attempt a pair while
//! the daemon was running. Instead the dashboard surfaces the current
//! discoverable state and exposes a one-click "Become discoverable"
//! button that delegates to `bluetoothctl discoverable on`. BlueZ's
//! own `DiscoverableTimeout` (default 180 s) bounds the exposure
//! window.
//!
//! A `persistent` flag on `bt_discoverable_set` switches the timeout
//! to `0` (no auto-off) for use cases where the operator is walking
//! around hunting new peers and wants the adapter to stay advertised
//! until they explicitly turn it off. The UI is responsible for
//! making the trade-off legible; this layer just shells the call.
//!
//! macOS / Windows are not supported here — macOS has its own
//! IOBluetooth-based sidecar (`pim-bt-rfcomm-mac`) which handles
//! discovery via paired-device polling, and the Windows daemon doesn't
//! ship a BT backend in the current Phase scope.

use serde::Serialize;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "snake_case")]
#[allow(dead_code)]
pub enum BtDiscoverablePlatform {
    Linux,
    Macos,
    Windows,
    Other,
}

#[derive(Debug, Clone, Serialize)]
pub struct BtDiscoverableState {
    /// Whether `bt_discoverable_set` is meaningful on this host. False
    /// on macOS/Windows so the UI can hide the widget cleanly.
    pub supported: bool,
    pub platform: BtDiscoverablePlatform,
    /// Current `Discoverable: yes/no` value from `bluetoothctl show`,
    /// or `null` if the call failed (no controller, bluez not running,
    /// permissions). Hide both the warning AND the success state when
    /// unknown — the operator can't act on it.
    pub discoverable: Option<bool>,
    /// `Pairable: yes/no` — surfaced because some users disable
    /// pairing globally; the widget can warn about that too.
    pub pairable: Option<bool>,
    /// `DiscoverableTimeout` (seconds, 0 = forever). Reported as-is so
    /// the UI can show "discoverable for 2:53".
    pub discoverable_timeout_seconds: Option<u32>,
    /// `Alias` from `bluetoothctl show` — usually the same as the
    /// adapter `Name`, but the alias is what other devices see in
    /// their inquiry list.
    pub controller_alias: Option<String>,
    /// Inline operator hint when something blocks the call (missing
    /// binary, command failed). Empty string on success.
    pub detail: String,
}

#[cfg(target_os = "linux")]
fn run_bluetoothctl(args: &[&str]) -> Result<String, String> {
    let output = std::process::Command::new("bluetoothctl")
        .args(args)
        .output()
        .map_err(|e| format!("bluetoothctl spawn failed: {e}"))?;
    if !output.status.success() {
        return Err(format!(
            "bluetoothctl {args:?} exited with status {}: {}",
            output.status,
            String::from_utf8_lossy(&output.stderr).trim()
        ));
    }
    Ok(String::from_utf8_lossy(&output.stdout).to_string())
}

#[cfg(target_os = "linux")]
fn parse_show(stdout: &str) -> BtDiscoverableState {
    let mut discoverable: Option<bool> = None;
    let mut pairable: Option<bool> = None;
    let mut timeout: Option<u32> = None;
    let mut alias: Option<String> = None;
    for raw in stdout.lines() {
        let line = raw.trim();
        if let Some(v) = line.strip_prefix("Discoverable:") {
            discoverable = parse_yes_no(v);
        } else if let Some(v) = line.strip_prefix("Pairable:") {
            pairable = parse_yes_no(v);
        } else if let Some(v) = line.strip_prefix("DiscoverableTimeout:") {
            // Format example: "0x000000b4 (180)"
            timeout = v.split_whitespace().find_map(|tok| {
                tok.trim_matches(|c: char| c == '(' || c == ')')
                    .parse::<u32>()
                    .ok()
            });
        } else if let Some(v) = line.strip_prefix("Alias:") {
            alias = Some(v.trim().to_string());
        }
    }
    BtDiscoverableState {
        supported: true,
        platform: BtDiscoverablePlatform::Linux,
        discoverable,
        pairable,
        discoverable_timeout_seconds: timeout,
        controller_alias: alias,
        detail: String::new(),
    }
}

#[cfg(target_os = "linux")]
fn parse_yes_no(s: &str) -> Option<bool> {
    match s.trim() {
        "yes" => Some(true),
        "no" => Some(false),
        _ => None,
    }
}

#[cfg(target_os = "linux")]
fn unsupported_linux(detail: impl Into<String>) -> BtDiscoverableState {
    BtDiscoverableState {
        supported: true,
        platform: BtDiscoverablePlatform::Linux,
        discoverable: None,
        pairable: None,
        discoverable_timeout_seconds: None,
        controller_alias: None,
        detail: detail.into(),
    }
}

#[cfg(target_os = "linux")]
fn get_linux() -> BtDiscoverableState {
    match run_bluetoothctl(&["show"]) {
        Ok(stdout) => parse_show(&stdout),
        Err(e) => unsupported_linux(format!("bluetoothctl show failed: {e}")),
    }
}

/// BlueZ's documented default `DiscoverableTimeout` (seconds). Used
/// when the operator un-pins so the next un-pinned grant reverts to
/// the safe-by-default exposure window.
#[cfg(target_os = "linux")]
const DEFAULT_DISCOVERABLE_TIMEOUT_S: &str = "180";

#[cfg(target_os = "linux")]
fn set_linux(enable: bool, persistent: bool) -> Result<BtDiscoverableState, String> {
    // Apply timeout BEFORE flipping discoverable so BlueZ sees the
    // intended duration when the scan-mode change takes effect — the
    // other order would briefly advertise with the previous timeout.
    let timeout = if persistent {
        "0"
    } else {
        DEFAULT_DISCOVERABLE_TIMEOUT_S
    };
    run_bluetoothctl(&["discoverable-timeout", timeout])?;
    let arg = if enable { "on" } else { "off" };
    run_bluetoothctl(&["discoverable", arg])?;
    Ok(get_linux())
}

#[cfg(not(target_os = "linux"))]
fn unsupported_state() -> BtDiscoverableState {
    let platform = if cfg!(target_os = "macos") {
        BtDiscoverablePlatform::Macos
    } else if cfg!(target_os = "windows") {
        BtDiscoverablePlatform::Windows
    } else {
        BtDiscoverablePlatform::Other
    };
    BtDiscoverableState {
        supported: false,
        platform,
        discoverable: None,
        pairable: None,
        discoverable_timeout_seconds: None,
        controller_alias: None,
        detail: "Discoverability control is Linux-only (bluetoothctl).".to_string(),
    }
}

/// Read the current discoverable / pairable state of the local
/// Bluetooth controller. Synchronous internally; `async` to match the
/// Tauri command convention.
#[tauri::command]
pub async fn bt_discoverable_get() -> Result<BtDiscoverableState, String> {
    #[cfg(target_os = "linux")]
    {
        Ok(get_linux())
    }
    #[cfg(not(target_os = "linux"))]
    {
        Ok(unsupported_state())
    }
}

/// Toggle discoverable on or off via `bluetoothctl`. Returns the
/// fresh state so the UI can refresh without a second round-trip.
///
/// `persistent = Some(true)` pins `DiscoverableTimeout` to `0`
/// (advertise until explicitly turned off) — used for the dashboard's
/// "Stay discoverable" mode when the operator is roaming for new
/// peers. Defaults to `false` (BlueZ's 180 s window) so the privacy
/// stance documented at the top of this file remains the default.
#[tauri::command]
#[allow(unused_variables)]
pub async fn bt_discoverable_set(
    enable: bool,
    persistent: Option<bool>,
) -> Result<BtDiscoverableState, String> {
    #[cfg(target_os = "linux")]
    {
        set_linux(enable, persistent.unwrap_or(false))
    }
    #[cfg(not(target_os = "linux"))]
    {
        Err("Discoverability control is Linux-only (bluetoothctl).".to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(target_os = "linux")]
    #[test]
    fn parse_show_extracts_yes_and_timeout() {
        let sample = "Controller 00:15:83:3D:0A:57 (public)\n\
                      \tAlias: PIM-kufluid\n\
                      \tDiscoverable: yes\n\
                      \tDiscoverableTimeout: 0x000000b4 (180)\n\
                      \tPairable: yes\n";
        let state = parse_show(sample);
        assert_eq!(state.discoverable, Some(true));
        assert_eq!(state.pairable, Some(true));
        assert_eq!(state.discoverable_timeout_seconds, Some(180));
        assert_eq!(state.controller_alias.as_deref(), Some("PIM-kufluid"));
        assert!(state.supported);
        assert!(state.detail.is_empty());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn parse_show_extracts_no() {
        let sample = "\tDiscoverable: no\n\tPairable: no\n";
        let state = parse_show(sample);
        assert_eq!(state.discoverable, Some(false));
        assert_eq!(state.pairable, Some(false));
        assert!(state.discoverable_timeout_seconds.is_none());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn parse_show_handles_missing_fields() {
        let state = parse_show("");
        assert!(state.discoverable.is_none());
        assert!(state.pairable.is_none());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn parse_show_extracts_zero_timeout_as_pinned() {
        // BlueZ formats DiscoverableTimeout=0 as "0x00000000 (0)".
        // The widget treats Some(0) as "pinned, no auto-off" — the
        // contract this test guards.
        let sample = "\tDiscoverable: yes\n\
                      \tDiscoverableTimeout: 0x00000000 (0)\n\
                      \tPairable: yes\n";
        let state = parse_show(sample);
        assert_eq!(state.discoverable, Some(true));
        assert_eq!(state.discoverable_timeout_seconds, Some(0));
    }

    #[cfg(not(target_os = "linux"))]
    #[tokio::test]
    async fn non_linux_reports_unsupported() {
        let s = bt_discoverable_get().await.expect("ok");
        assert!(!s.supported);
        assert!(s.discoverable.is_none());
    }
}
