/**
 * <BluetoothDiscoverabilityWidget /> — dashboard nudge that surfaces
 * the local BT controller's discoverable state and offers a one-click
 * toggle.
 *
 * Why this exists: `plans/android-port/phase-b-discovery-and-pair.md`
 * documents the decision NOT to have the daemon auto-flip discoverable
 * on (privacy: any nearby device could try to bond while the daemon is
 * up). Instead the dashboard tells the user whether they're currently
 * advertising, and lets them flip it on for the BlueZ-default 3-minute
 * window when they want a phone to find them.
 *
 * Renders nothing on macOS / Windows (the Tauri command returns
 * `supported: false` and the Mac flow uses paired-list polling).
 */
import { useCallback, useEffect, useId, useRef, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { CliPanel } from "@/components/brand/cli-panel";
import { Button } from "@/components/ui/button";
import { Switch } from "@/components/ui/switch";

interface DiscoverableState {
  supported: boolean;
  platform: "linux" | "macos" | "windows" | "other";
  discoverable: boolean | null;
  pairable: boolean | null;
  discoverable_timeout_seconds: number | null;
  controller_alias: string | null;
  detail: string;
}

const POLL_INTERVAL_MS = 10_000;

export interface BluetoothDiscoverabilityWidgetProps {
  limitedMode?: boolean;
  revealDelay?: number | null;
}

export function BluetoothDiscoverabilityWidget({
  limitedMode = false,
  revealDelay = 0,
}: BluetoothDiscoverabilityWidgetProps) {
  const [state, setState] = useState<DiscoverableState | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  // Whether the next "Become discoverable" click should pin the
  // adapter open (DiscoverableTimeout=0). UI-local only — the
  // adapter's actual state is the source of truth, polled below.
  const [pinNext, setPinNext] = useState(false);
  const mounted = useRef(true);
  const pinSwitchId = useId();

  const refresh = useCallback(async () => {
    try {
      const next = await invoke<DiscoverableState>("bt_discoverable_get");
      if (mounted.current) {
        setState(next);
        setError(null);
      }
    } catch (e) {
      if (mounted.current) setError(String(e));
    }
  }, []);

  useEffect(() => {
    mounted.current = true;
    void refresh();
    const id = setInterval(() => void refresh(), POLL_INTERVAL_MS);
    return () => {
      mounted.current = false;
      clearInterval(id);
    };
  }, [refresh]);

  const toggle = useCallback(
    async (enable: boolean, persistent: boolean) => {
      setBusy(true);
      try {
        const next = await invoke<DiscoverableState>("bt_discoverable_set", {
          enable,
          persistent,
        });
        if (mounted.current) {
          setState(next);
          setError(null);
        }
      } catch (e) {
        if (mounted.current) setError(String(e));
      } finally {
        if (mounted.current) setBusy(false);
      }
    },
    [],
  );

  // Hide entirely on platforms where bluetoothctl isn't the source of
  // truth — saves dashboard real estate and keeps the widget honest.
  if (state !== null && state.supported === false) {
    return null;
  }

  const discoverable = state?.discoverable ?? null;
  const timeout = state?.discoverable_timeout_seconds ?? null;
  const alias = state?.controller_alias ?? null;
  // BlueZ reports timeout=0 when DiscoverableTimeout was set to 0
  // ("no auto-off"). Treat that as the "pinned" mode regardless of
  // who set it (us, another bluetoothctl session, or a leftover from
  // a previous run).
  const pinned = discoverable === true && timeout === 0;
  const badge = (() => {
    if (state === null) return { label: "CHECKING", variant: "muted" as const };
    if (state.discoverable === null) {
      return { label: "UNKNOWN", variant: "muted" as const };
    }
    if (state.discoverable === true) {
      return {
        label: pinned ? "DISCOVERABLE · PINNED" : "DISCOVERABLE",
        variant: "default" as const,
      };
    }
    return { label: "NOT DISCOVERABLE", variant: "muted" as const };
  })();

  return (
    <CliPanel
      title="bt discoverable"
      status={badge}
      revealDelay={revealDelay}
      density="compact"
      className={limitedMode ? "opacity-60" : undefined}
    >
      <div className="flex flex-col gap-2 px-3 py-2 text-[12px]">
        {error !== null && (
          <div className="text-amber-500/90">⚠ {error}</div>
        )}
        {state !== null && state.detail !== "" && (
          <div className="text-amber-500/90">⚠ {state.detail}</div>
        )}
        {alias !== null && (
          <div className="text-foreground/55">
            controller: <span className="font-medium text-foreground/80">{alias}</span>
          </div>
        )}
        {discoverable === false && (
          <div className="flex flex-col gap-2">
            <p className="text-foreground/75">
              Your bluetooth controller isn't advertising. A nearby PIM
              phone won't be able to find this desktop until you make
              it discoverable.
            </p>
            <div className="flex items-center gap-2">
              <Button
                size="sm"
                disabled={busy || state === null}
                onClick={() => void toggle(true, pinNext)}
              >
                {pinNext ? "Become discoverable (pinned)" : "Become discoverable"}
              </Button>
              <span className="text-foreground/45">
                {pinNext
                  ? "no auto-off — explicitly stop when done."
                  : "bounded by BlueZ DiscoverableTimeout (default 180s)."}
              </span>
            </div>
            <div className="flex items-start gap-2 pt-1">
              <Switch
                id={pinSwitchId}
                checked={pinNext}
                onCheckedChange={setPinNext}
                disabled={busy}
              />
              <label
                htmlFor={pinSwitchId}
                className="text-foreground/70 select-none"
              >
                Stay discoverable
                <span className="block text-foreground/45">
                  Pins DiscoverableTimeout to 0 — anyone in BT range can
                  attempt to bond while it's on. Use only when you're
                  actively roaming for new peers.
                </span>
              </label>
            </div>
          </div>
        )}
        {discoverable === true && (
          <div className="flex flex-col gap-2">
            <p className="text-foreground/75">
              Advertising
              {pinned
                ? " (pinned — no auto-off)"
                : timeout !== null && timeout > 0
                  ? ` for up to ${timeout}s, then auto-off`
                  : " (no timeout)"}
              .
            </p>
            <div className="flex items-center gap-2">
              <Button
                size="sm"
                variant="secondary"
                disabled={busy}
                onClick={() => void toggle(false, false)}
              >
                Stop being discoverable
              </Button>
              {!pinned && (
                <Button
                  size="sm"
                  variant="ghost"
                  disabled={busy}
                  onClick={() => void toggle(true, true)}
                >
                  Pin open
                </Button>
              )}
              <Button
                size="sm"
                variant="ghost"
                disabled={busy}
                onClick={() => void refresh()}
              >
                Refresh
              </Button>
            </div>
          </div>
        )}
        {state !== null && state.pairable === false && (
          <p className="text-amber-500/80">
            ⚠ Pairing is disabled on this controller (Pairable: no).
            Run <code className="text-foreground/80">bluetoothctl pairable on</code>{" "}
            to allow inbound pair requests.
          </p>
        )}
      </div>
    </CliPanel>
  );
}
