import { useState } from "react";
import { AppShell } from "@/components/shell/app-shell";
import { BluetoothPermissionDialog } from "@/components/permissions/bluetooth-permission-dialog";
import { MobileApp } from "@/mobile/mobile-app";
import { detectPlatform } from "@/lib/platform";

/**
 * App — thin composition root. The Phase-1 centered <main> wrapper was
 * replaced in Phase 2 Plan 02-02 by AppShell, which owns the full
 * viewport layout (sidebar + content pane, D-01/D-02/D-03).
 *
 * Phase B Android (Plan §Step 5): Android builds load the same React
 * bundle and switch to <MobileApp /> at runtime, which renders the
 * tab-bar IA defined in REQUIREMENTS MOBILE-04. iOS will follow the
 * same path once Phase B grows an iOS backend.
 *
 * BluetoothPermissionDialog auto-opens once on macOS when the parsed
 * config has `bluetooth.enabled = true` and the user has not yet
 * dismissed the notice (localStorage flag). It pre-warms the system
 * Privacy prompt the daemon's first `blueutil --inquiry` call will
 * trigger.
 *
 * Providers (TunPermissionProvider, ReconnectToaster) stay in main.tsx
 * where Phase 1 Plan 03 mounted them — this file is intentionally
 * minimal so future screens, overlays, and providers compose above or
 * below AppShell without re-touching the root.
 */
function App() {
  // Platform detection runs once on mount — userAgent is stable for the
  // life of the React tree. useState ignores the second arg.
  const [platform] = useState(() => detectPlatform());
  const isMobile = platform === "android" || platform === "ios";

  if (isMobile) {
    return <MobileApp />;
  }

  return (
    <>
      <AppShell />
      <BluetoothPermissionDialog />
    </>
  );
}

export default App;
