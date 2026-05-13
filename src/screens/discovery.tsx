/**
 * <DiscoveryScreen /> — dedicated surface for "make-me-findable" and
 * "who's nearby" affordances.
 *
 * Hosts the BluetoothDiscoverabilityWidget (formerly inline on the
 * Dashboard) plus a small panel summarising which discovery mechanisms
 * the daemon is currently running, and the existing NearbyPanel so the
 * user can pair without leaving the page.
 *
 * Pairing flow: NearbyPanel's onPair handler routes through the
 * shell-level PairApprovalModal via usePairApproval().requestOutbound,
 * mirroring the Dashboard wiring.
 */

import { CliPanel } from "@/components/brand/cli-panel";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { ScreenContainer } from "@/components/shell/screen-container";
import { BluetoothDiscoverabilityWidget } from "@/components/dashboard/bluetooth-discoverability-widget";
import { NearbyPanel } from "@/components/peers/nearby-panel";
import { useActiveScreen } from "@/hooks/use-active-screen";
import { useDaemonState } from "@/hooks/use-daemon-state";
import { useDiscovered } from "@/hooks/use-discovered";
import { usePairApproval } from "@/hooks/use-pair-approval";
import { usePeers } from "@/hooks/use-peers";
import { useSettingsConfig } from "@/hooks/use-settings-config";
import { getPath } from "@/lib/config/assemble-toml";
import type { PeerDiscovered, DiscoveryMechanism } from "@/lib/rpc-types";
import { useMemo } from "react";

function asBool(v: unknown, fallback = false): boolean {
  if (typeof v === "boolean") return v;
  return fallback;
}

interface MechanismRow {
  label: string;
  wire: string;
  enabled: boolean;
  description: string;
  count: number;
  mechanism: DiscoveryMechanism;
}

export function DiscoveryScreen() {
  const { snapshot } = useDaemonState();
  const { setActive } = useActiveScreen();
  const { base } = useSettingsConfig();
  const { requestOutbound } = usePairApproval();
  const peers = usePeers();
  const discovered = useDiscovered();

  const limitedMode = snapshot.state !== "running";

  const nearby = useMemo(
    () =>
      discovered.filter(
        (d) =>
          d.node_id === null ||
          peers.some((p) => p.node_id === d.node_id) === false,
      ),
    [discovered, peers],
  );

  const mechanisms: MechanismRow[] = useMemo(() => {
    const b = base ?? {};
    const countBy = (m: DiscoveryMechanism): number =>
      discovered.filter((d) => d.mechanism === m).length;
    return [
      {
        label: "UDP broadcast",
        wire: "discovery.enabled",
        enabled: asBool(getPath(b, "discovery.enabled"), true),
        description:
          "PIMD advertisements on the LAN. Single broadcast domain only.",
        count: countBy("broadcast"),
        mechanism: "broadcast",
      },
      {
        label: "Bluetooth",
        wire: "bluetooth.enabled",
        enabled: asBool(getPath(b, "bluetooth.enabled"), true),
        description:
          "BlueZ adapter discovery + RFCOMM/L2CAP transport for nearby phones.",
        count: countBy("bluetooth"),
        mechanism: "bluetooth",
      },
      {
        label: "Wi-Fi Direct",
        wire: "wifi_direct.enabled",
        enabled: asBool(getPath(b, "wifi_direct.enabled"), false),
        description:
          "P2P group formation with nearby devices, no AP required.",
        count: countBy("wifi_direct"),
        mechanism: "wifi_direct",
      },
    ];
  }, [base, discovered]);

  const enabledCount = mechanisms.filter((m) => m.enabled).length;
  const mechBadge =
    enabledCount === 0
      ? { label: "ALL OFF", variant: "muted" as const }
      : { label: `${enabledCount}/${mechanisms.length} ON`, variant: "default" as const };

  const onPair = (d: PeerDiscovered) => requestOutbound(d);

  return (
    <ScreenContainer>
      {/* Make-me-findable — the Bluetooth controller discoverable toggle.
          Renders nothing on macOS/Windows where bluetoothctl isn't the
          source of truth, so the page stays useful on those platforms
          via the other widgets below. */}
      <BluetoothDiscoverabilityWidget
        limitedMode={limitedMode}
        revealDelay={0}
      />

      {/* Mechanisms summary — at-a-glance "what is this daemon actively
          listening on?" Read-only here; the Settings tab owns the real
          toggles. */}
      <CliPanel
        title="mechanisms"
        status={mechBadge}
        revealDelay={60}
        density="compact"
        className={limitedMode ? "opacity-60" : undefined}
      >
        <ul role="list" className="flex flex-col divide-y divide-border/30">
          {mechanisms.map((row) => (
            <li
              key={row.wire}
              className="flex items-start justify-between gap-3 py-2 first:pt-0 last:pb-0"
            >
              <div className="min-w-0 flex flex-col gap-1">
                <div className="flex items-center gap-2">
                  <span className="font-mono text-xs uppercase tracking-widest text-foreground">
                    {row.label}
                  </span>
                  <code className="font-mono text-[10px] text-muted-foreground">
                    {row.wire}
                  </code>
                </div>
                <p className="font-code text-[12px] text-foreground/65">
                  {row.description}
                </p>
              </div>
              <div className="flex items-center gap-2 shrink-0">
                {row.count > 0 && (
                  <Badge variant="outline" size="sm">
                    {`${row.count} seen`}
                  </Badge>
                )}
                <Badge
                  variant={row.enabled ? "default" : "muted"}
                  size="sm"
                >
                  {row.enabled ? "ON" : "OFF"}
                </Badge>
              </div>
            </li>
          ))}
        </ul>
        <div className="mt-3 flex items-center justify-between gap-2">
          <p className="font-code text-[11px] text-muted-foreground">
            Change which mechanisms run in <strong>settings</strong>.
          </p>
          <Button
            size="sm"
            variant="secondary"
            onClick={() => setActive("settings")}
          >
            Open settings
          </Button>
        </div>
      </CliPanel>

      {/* Nearby unpaired peers — same component the Dashboard uses, with
          the pair-approval handler wired in. Always rendered (even when
          empty) so the user can see "the app is listening" per the
          D-19/D-20 honesty contract. */}
      <NearbyPanel
        discovered={nearby}
        onPair={onPair}
        limitedMode={limitedMode}
        revealDelay={120}
      />
    </ScreenContainer>
  );
}
