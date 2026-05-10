/**
 * Phase B Android first-run permission orchestration.
 *
 * Three sequential steps:
 *   1. VPN consent (Android system dialog via `pim-vpn|requestPermission`).
 *   2. Bluetooth permissions (BLUETOOTH_CONNECT/SCAN/ADVERTISE) — system
 *      runtime-permission flow handled by Tauri's plugin layer.
 *   3. Wi-Fi P2P permission (NEARBY_WIFI_DEVICES on api 33+, FINE_LOCATION
 *      on api ≤ 32).
 *
 * Each step shows an explainer card before triggering the OS dialog.
 * Denied steps gracefully degrade: skipping VPN means relay-only over
 * existing Wi-Fi; skipping BT or P2P removes those discovery paths.
 *
 * The overlay only renders on Android. On iOS / desktop the parent
 * shell (App.tsx) takes a different code path.
 *
 * Phase B caveat: this component is the visible contract; the actual
 * Tauri plugin invocations are stubs (`invoke` calls fall through to
 * a no-op promise on platforms where the plugin isn't registered).
 * A future session that has run `cargo tauri android init` and
 * registered the plugins from `android-plugins/` will see the system
 * dialogs flow correctly.
 */

import { invoke } from "@tauri-apps/api/core";
import { useState } from "react";
import { Button } from "@/components/ui/button";

interface Props {
  onComplete: () => void;
}

type StepId = "vpn" | "bluetooth" | "wifi-p2p" | "done";

interface StepCopy {
  title: string;
  body: string;
  ok: string;
  skip: string;
  invoke: () => Promise<void>;
}

const COPY: Record<Exclude<StepId, "done">, StepCopy> = {
  vpn: {
    title: "Allow VPN access",
    body:
      "pim creates a private network adapter on your device so apps can reach the mesh. Android requires explicit consent for that. The mesh is encrypted and never leaves your nearby peers — no traffic is sent to a remote server.",
    ok: "Continue to VPN consent",
    skip: "Skip — relay only",
    invoke: async () => {
      try {
        await invoke<boolean>("plugin:pim-vpn|requestPermission");
      } catch {
        // Plugin not registered yet (pre Phase B Step 4 wire-up). The
        // explainer still serves its purpose; user clicks Continue
        // and we proceed to the next step.
      }
    },
  },
  bluetooth: {
    title: "Allow Bluetooth",
    body:
      "pim discovers nearby paired devices over Bluetooth Classic and exchanges peer identity over an RFCOMM channel. We never read your contact list or any other Bluetooth data.",
    ok: "Allow Bluetooth",
    skip: "Skip Bluetooth",
    invoke: async () => {
      try {
        await invoke<Record<string, boolean>>(
          "plugin:pim-bluetooth|ensurePermissions",
        );
      } catch {
        // Plugin not registered yet (non-android build) — no-op.
      }
    },
  },
  "wifi-p2p": {
    title: "Allow Wi-Fi peer discovery",
    body:
      "When you're away from a known Wi-Fi network, pim can use Wi-Fi Direct to talk to nearby phones without going through a router. This requires the Nearby devices permission.",
    ok: "Allow nearby devices",
    skip: "Skip Wi-Fi Direct",
    invoke: async () => {
      try {
        await invoke<Record<string, boolean>>(
          "plugin:pim-wifi-p2p|ensurePermissions",
        );
      } catch {
        // Plugin not registered yet (non-android build) — no-op.
      }
    },
  },
};

const ORDER: Exclude<StepId, "done">[] = ["vpn", "bluetooth", "wifi-p2p"];

export function MobilePermissionFlow({ onComplete }: Props) {
  const [stepIdx, setStepIdx] = useState(0);

  if (stepIdx >= ORDER.length) {
    onComplete();
    return null;
  }

  const id = ORDER[stepIdx]!;
  const copy = COPY[id];
  const next = () => setStepIdx((n) => n + 1);

  return (
    <div
      className="fixed inset-0 z-50 flex flex-col bg-background p-6"
      style={{
        paddingTop: "max(env(safe-area-inset-top), 1.5rem)",
        paddingBottom: "max(env(safe-area-inset-bottom), 1.5rem)",
        paddingLeft: "max(env(safe-area-inset-left), 1.5rem)",
        paddingRight: "max(env(safe-area-inset-right), 1.5rem)",
      }}
    >
      <div className="flex flex-1 flex-col justify-center gap-6 max-w-md mx-auto">
        <div className="text-xs uppercase tracking-wider text-muted-foreground">
          step {stepIdx + 1} of {ORDER.length}
        </div>
        <h1 className="text-2xl font-mono">{copy.title}</h1>
        <p className="text-sm text-muted-foreground leading-relaxed">
          {copy.body}
        </p>
        <div className="flex flex-col gap-3 pt-4">
          <Button
            onClick={async () => {
              await copy.invoke();
              next();
            }}
          >
            {copy.ok}
          </Button>
          <Button variant="ghost" onClick={next}>
            {copy.skip}
          </Button>
        </div>
      </div>
    </div>
  );
}
