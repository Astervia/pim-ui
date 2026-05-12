fn main() {
    use tauri_build::{Attributes, DefaultPermissionRule, InlinedPlugin};

    let attrs = Attributes::new()
        .plugin(
            "pim-vpn",
            InlinedPlugin::new()
                .commands(&["requestPermission", "start", "stop"])
                .default_permission(DefaultPermissionRule::AllowAllCommands),
        )
        .plugin(
            "pim-bluetooth",
            InlinedPlugin::new()
                .commands(&[
                    "listBondedDevices",
                    "listenIncoming",
                    "connect",
                    "stopAll",
                    "ensurePermissions",
                    "ensurePimName",
                    "startDiscovery",
                    "stopDiscovery",
                    "requestDiscoverable",
                    // L2CAP CoC (BLE) — Android 10+ only. The Kotlin
                    // side rejects pre-29 invocations so the JS layer
                    // can fall through to the RFCOMM equivalents.
                    "listenIncomingCoc",
                    "connectCoc",
                    "stopCoc",
                    // Phase 4: LE GAP advertising + scan.
                    "startCocAdvertising",
                    "stopCocAdvertising",
                    "startCocScan",
                    "stopCocScan",
                ])
                .default_permission(DefaultPermissionRule::AllowAllCommands),
        )
        .plugin(
            "pim-wifi-p2p",
            InlinedPlugin::new()
                .commands(&["start", "stop", "connect", "ensurePermissions"])
                .default_permission(DefaultPermissionRule::AllowAllCommands),
        );

    tauri_build::try_build(attrs).expect("failed to run tauri-build");
}
