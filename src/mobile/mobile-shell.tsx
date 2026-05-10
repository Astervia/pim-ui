/**
 * <MobileShell /> — Phase B Android shell.
 *
 * Phone-shaped layout: full-bleed content pane on top, fixed bottom
 * tab bar. Reuses the existing `ActiveScreen` so all daemon-driven
 * screens render unchanged; the shell only differs in chrome.
 *
 * What's deliberately NOT here vs. desktop AppShell:
 *   - sidebar: replaced by <MobileTabs />.
 *   - command palette: a phone keyboard is the wrong input device.
 *   - tray-popover hooks: no system tray on Android.
 *   - keyboard shortcuts: desktop-only ⌘1..⌘7 + ⌘K + ⌘↑/↓.
 *   - <BluetoothPermissionDialog />: macOS-only TCC pre-warm.
 *
 * What IS preserved:
 *   - <Toaster /> for RPC errors.
 *   - <ReconnectToast /> when the daemon socket drops.
 *   - The dirty-section discard dialog (gated nav still applies; the
 *     mobile tab bar fires through `requestActive` like the desktop
 *     sidebar does).
 */

import { Toaster } from "sonner";
import { ReconnectToast } from "@/components/brand/reconnect-toast";
import { SubscriptionErrorToast } from "@/components/brand/subscription-error-toast";
import { ActiveScreen } from "@/components/shell/active-screen";
import { useLogsSubscriptionLifecycle } from "@/hooks/use-logs-stream";
import { MobileTabs } from "./mobile-tabs";

export function MobileShell() {
  // Mirror desktop AppShell — keeps `logs.event` subscribed so the
  // ring buffer fills regardless of which tab is active. Without this
  // the Logs tab renders empty.
  useLogsSubscriptionLifecycle();
  return (
    <div
      className="flex h-dvh w-screen flex-col bg-background text-foreground"
      style={{
        paddingTop: "env(safe-area-inset-top)",
        paddingLeft: "env(safe-area-inset-left)",
        paddingRight: "env(safe-area-inset-right)",
        paddingBottom: "env(safe-area-inset-bottom)",
      }}
    >
      <main
        className="flex-1 min-h-0 overflow-y-auto px-4 py-3"
        aria-label="content"
      >
        <ActiveScreen />
      </main>
      <MobileTabs />
      <Toaster richColors position="top-center" />
      <ReconnectToast />
      <SubscriptionErrorToast />
    </div>
  );
}
