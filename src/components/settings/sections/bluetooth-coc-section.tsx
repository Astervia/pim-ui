/**
 * <BluetoothCocSection /> — BLUETOOTH L2CAP CoC settings panel.
 *
 * Owns the `[bluetooth_coc]` block of the daemon config. LE-routed
 * counterpart to `[bluetooth_rfcomm]`: same Hello/HelloAck envelope and
 * same loopback-TCP bridge, but the underlying socket is L2CAP CoC over
 * the LE controller (`BDADDR_LE_PUBLIC`/`BDADDR_LE_RANDOM`). LE has no
 * auto-registered audio profiles, so a CoC bond never pulls in
 * A2DP/HFP side-channels — this is the audio-leak fix that motivated
 * promoting CoC to the default Bluetooth transport.
 *
 * Field groups:
 *   1. Master toggle (enabled)
 *   2. PSM + filtering (psm, device_name_prefix, peer_bdaddr_type)
 *   3. Outbound dialing (outbound_enabled, poll_interval_ms)
 *   4. LE GAP advertise + scan (discovery_enabled, inquiry_interval_ms)
 *   5. Bridge to local TCP (bridge_to_tcp)
 *   6. Peer cleanup
 */

import { useEffect, useMemo } from "react";
import { useForm } from "react-hook-form";
import { CollapsibleCliPanel } from "@/components/settings/collapsible-cli-panel";
import { PeerCleanupSubsection } from "@/components/settings/peer-cleanup-subsection";
import { RawWinsBanner } from "@/components/settings/raw-wins-banner";
import { SectionSaveFooter } from "@/components/settings/section-save-footer";
import { WireNameTooltip } from "@/components/settings/wire-name-tooltip";
import {
  Form,
  FormControl,
  FormField,
  FormItem,
  FormLabel,
  FormMessage,
} from "@/components/ui/form";
import { Input } from "@/components/ui/input";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@/components/ui/select";
import { Switch } from "@/components/ui/switch";
import { getPath } from "@/lib/config/assemble-toml";
import { useSectionRawWins } from "@/hooks/use-section-raw-wins";
import { useSectionSave } from "@/hooks/use-section-save";
import { useSettingsConfig } from "@/hooks/use-settings-config";

interface BluetoothCocValues {
  enabled: boolean;
  psm: string;
  device_name_prefix: string;
  outbound_enabled: boolean;
  poll_interval_ms: string;
  bridge_to_tcp: boolean;
  discovery_enabled: boolean;
  inquiry_interval_ms: string;
  peer_bdaddr_type: string;
  // [bluetooth_coc.peer_cleanup]
  peer_cleanup_enabled: boolean;
  peer_cleanup_max_unreachable_lifetime_s: string;
  peer_cleanup_interval_s: string;
}

export interface BluetoothCocSectionProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
}

function asBool(v: unknown, fallback = false): boolean {
  if (typeof v === "boolean") return v;
  return fallback;
}

function asString(v: unknown, fallback = ""): string {
  if (typeof v === "string") return v;
  if (typeof v === "number") return String(v);
  return fallback;
}

const FIELD_KEY_MAP = {
  enabled: "bluetooth_coc.enabled",
  psm: "bluetooth_coc.psm",
  device_name_prefix: "bluetooth_coc.device_name_prefix",
  outbound_enabled: "bluetooth_coc.outbound_enabled",
  poll_interval_ms: "bluetooth_coc.poll_interval_ms",
  bridge_to_tcp: "bluetooth_coc.bridge_to_tcp",
  discovery_enabled: "bluetooth_coc.discovery_enabled",
  inquiry_interval_ms: "bluetooth_coc.inquiry_interval_ms",
  peer_bdaddr_type: "bluetooth_coc.peer_bdaddr_type",
  peer_cleanup_enabled: "bluetooth_coc.peer_cleanup.enabled",
  peer_cleanup_max_unreachable_lifetime_s:
    "bluetooth_coc.peer_cleanup.max_unreachable_lifetime_s",
  peer_cleanup_interval_s: "bluetooth_coc.peer_cleanup.cleanup_interval_s",
} as const;

type LocalKey = keyof typeof FIELD_KEY_MAP;

/**
 * Parse the operator's PSM input into a u16. Accepts:
 *   - decimal: `131`
 *   - hex with 0x prefix: `0x0083`
 * Returns the raw string back when parsing fails so the daemon's
 * validator surfaces the error verbatim. The daemon-side TOML parser
 * accepts both forms; we keep the user's representation when sending.
 */
function parsePsm(s: string): number | string {
  const trimmed = s.trim();
  if (trimmed === "") return s;
  if (/^0[xX][0-9a-fA-F]+$/.test(trimmed)) {
    const n = parseInt(trimmed, 16);
    return Number.isFinite(n) ? n : s;
  }
  if (/^[0-9]+$/.test(trimmed)) {
    const n = parseInt(trimmed, 10);
    return Number.isFinite(n) ? n : s;
  }
  return s;
}

export function BluetoothCocSection({
  open,
  onOpenChange,
}: BluetoothCocSectionProps) {
  const { base } = useSettingsConfig();
  const { rawWins } = useSectionRawWins("bluetooth_coc");

  const defaults = useMemo<BluetoothCocValues>(() => {
    const b = base ?? {};
    return {
      enabled: asBool(getPath(b, "bluetooth_coc.enabled"), true),
      psm: asString(getPath(b, "bluetooth_coc.psm"), "131"),
      device_name_prefix: asString(
        getPath(b, "bluetooth_coc.device_name_prefix"),
        "PIM-",
      ),
      outbound_enabled: asBool(
        getPath(b, "bluetooth_coc.outbound_enabled"),
        true,
      ),
      poll_interval_ms: asString(
        getPath(b, "bluetooth_coc.poll_interval_ms"),
        "30000",
      ),
      bridge_to_tcp: asBool(
        getPath(b, "bluetooth_coc.bridge_to_tcp"),
        true,
      ),
      discovery_enabled: asBool(
        getPath(b, "bluetooth_coc.discovery_enabled"),
        true,
      ),
      inquiry_interval_ms: asString(
        getPath(b, "bluetooth_coc.inquiry_interval_ms"),
        "60000",
      ),
      peer_bdaddr_type: asString(
        getPath(b, "bluetooth_coc.peer_bdaddr_type"),
        "1",
      ),
      peer_cleanup_enabled: asBool(
        getPath(b, "bluetooth_coc.peer_cleanup.enabled"),
        true,
      ),
      peer_cleanup_max_unreachable_lifetime_s: asString(
        getPath(b, "bluetooth_coc.peer_cleanup.max_unreachable_lifetime_s"),
        "7200",
      ),
      peer_cleanup_interval_s: asString(
        getPath(b, "bluetooth_coc.peer_cleanup.cleanup_interval_s"),
        "3600",
      ),
    };
  }, [base]);

  const form = useForm<BluetoothCocValues>({
    defaultValues: defaults,
    values: defaults,
  });

  const numOrString = (s: string): number | string => {
    const n = Number(s);
    return Number.isFinite(n) && s.trim() !== "" ? n : s;
  };

  const composePayload = (
    values: BluetoothCocValues,
  ): Record<string, unknown> => ({
    "bluetooth_coc.enabled": values.enabled,
    "bluetooth_coc.psm": parsePsm(values.psm),
    "bluetooth_coc.device_name_prefix": values.device_name_prefix,
    "bluetooth_coc.outbound_enabled": values.outbound_enabled,
    "bluetooth_coc.poll_interval_ms": numOrString(values.poll_interval_ms),
    "bluetooth_coc.bridge_to_tcp": values.bridge_to_tcp,
    "bluetooth_coc.discovery_enabled": values.discovery_enabled,
    "bluetooth_coc.inquiry_interval_ms": numOrString(values.inquiry_interval_ms),
    "bluetooth_coc.peer_bdaddr_type": numOrString(values.peer_bdaddr_type),
    "bluetooth_coc.peer_cleanup.enabled": values.peer_cleanup_enabled,
    "bluetooth_coc.peer_cleanup.max_unreachable_lifetime_s": numOrString(
      values.peer_cleanup_max_unreachable_lifetime_s,
    ),
    "bluetooth_coc.peer_cleanup.cleanup_interval_s": numOrString(
      values.peer_cleanup_interval_s,
    ),
  });

  const { state, save, fieldErrors, sectionBannerError } = useSectionSave(
    "bluetooth_coc",
    form,
    composePayload,
  );

  useEffect(() => {
    (Object.keys(FIELD_KEY_MAP) as LocalKey[]).forEach((local) => {
      const wire = FIELD_KEY_MAP[local];
      const msg = fieldErrors[wire];
      if (msg !== undefined) {
        form.setError(local, { type: "daemon", message: msg });
      } else {
        form.clearErrors(local);
      }
    });
  }, [fieldErrors, form]);

  const watched = form.watch();

  const summary = (
    <span className="font-mono text-xs text-muted-foreground">
      {watched.enabled ? "on" : "off"} · psm {watched.psm || "—"} ·{" "}
      advert/scan {watched.discovery_enabled ? "on" : "off"}
      {watched.bridge_to_tcp ? " · tcp bridge" : ""}
    </span>
  );

  const onSave = (): void => {
    void form.handleSubmit((values) => save(composePayload(values)))();
  };

  const off = watched.enabled === false;

  return (
    <CollapsibleCliPanel
      id="bluetooth_coc"
      title="BLUETOOTH L2CAP CoC"
      summary={summary}
      open={open}
      onOpenChange={onOpenChange}
    >
      {rawWins === true && <RawWinsBanner />}
      {sectionBannerError !== null && (
        <p className="mb-4 font-mono text-sm text-destructive">
          {sectionBannerError}
        </p>
      )}
      <Form {...form}>
        <div className="flex flex-col gap-6">
          {/* Master toggle */}
          <FormField
            control={form.control}
            name="enabled"
            render={({ field }) => (
              <FormItem>
                <FormLabel className="flex items-center gap-2">
                  <span>Bluetooth L2CAP CoC</span>
                  <WireNameTooltip wireName="bluetooth_coc.enabled" />
                </FormLabel>
                <FormControl>
                  <Switch
                    checked={field.value}
                    onCheckedChange={field.onChange}
                    aria-label="Bluetooth L2CAP CoC enabled"
                  />
                </FormControl>
                <p className="font-mono text-xs text-muted-foreground">
                  Linux only. LE-routed counterpart to{" "}
                  <code>[bluetooth_rfcomm]</code> — same Hello envelope,
                  same TCP bridge, but the socket runs over the LE
                  controller. No A2DP/HFP audio-profile side-channels.
                  ON by default.
                </p>
                <FormMessage />
              </FormItem>
            )}
          />

          {/* PSM + filtering */}
          <fieldset
            disabled={off}
            className="flex flex-col gap-4 border-l border-border/40 pl-4"
          >
            <legend className="font-mono text-xs uppercase tracking-widest text-muted-foreground">
              PSM + filter
            </legend>

            <FormField
              control={form.control}
              name="psm"
              render={({ field }) => (
                <FormItem>
                  <FormLabel className="flex items-center gap-2">
                    <span>L2CAP PSM</span>
                    <WireNameTooltip wireName="bluetooth_coc.psm" />
                  </FormLabel>
                  <FormControl>
                    <Input
                      type="text"
                      spellCheck={false}
                      autoComplete="off"
                      inputMode="numeric"
                      placeholder="0x0083"
                      {...field}
                    />
                  </FormControl>
                  <p className="font-mono text-xs text-muted-foreground">
                    LE dynamic range <code>0x0080..=0x00FF</code>{" "}
                    (decimal 128–255). Default <code>0x0083</code>{" "}
                    (=131). <code>0x0001..=0x007F</code>{" "}
                    is SIG-assigned and forbidden. Android initiators read
                    the PSM from the GAP advertisement and ignore this
                    value on the acceptor side.
                  </p>
                  <FormMessage />
                </FormItem>
              )}
            />

            <FormField
              control={form.control}
              name="device_name_prefix"
              render={({ field }) => (
                <FormItem>
                  <FormLabel className="flex items-center gap-2">
                    <span>Device-name prefix</span>
                    <WireNameTooltip wireName="bluetooth_coc.device_name_prefix" />
                  </FormLabel>
                  <FormControl>
                    <Input
                      type="text"
                      spellCheck={false}
                      autoComplete="off"
                      placeholder="PIM-"
                      {...field}
                    />
                  </FormControl>
                  <p className="font-mono text-xs text-muted-foreground">
                    Filter paired Bluetooth devices by name prefix. Only
                    devices whose name starts with this string are
                    tried.
                  </p>
                  <FormMessage />
                </FormItem>
              )}
            />

            <FormField
              control={form.control}
              name="peer_bdaddr_type"
              render={({ field }) => (
                <FormItem>
                  <FormLabel className="flex items-center gap-2">
                    <span>Peer address type</span>
                    <WireNameTooltip wireName="bluetooth_coc.peer_bdaddr_type" />
                  </FormLabel>
                  <FormControl>
                    <Select
                      value={field.value}
                      onValueChange={field.onChange}
                    >
                      <SelectTrigger>
                        <SelectValue placeholder="select address type" />
                      </SelectTrigger>
                      <SelectContent>
                        <SelectItem value="1">
                          1 — LE public (most Linux peers)
                        </SelectItem>
                        <SelectItem value="2">
                          2 — LE random (most smartphones)
                        </SelectItem>
                      </SelectContent>
                    </Select>
                  </FormControl>
                  <p className="font-mono text-xs text-muted-foreground">
                    Address type written into{" "}
                    <code>sockaddr_l2.l2_bdaddr_type</code> when dialing.
                    Public for stable controller MACs (Linux USB
                    dongles); random for privacy-rotating smartphones.
                  </p>
                  <FormMessage />
                </FormItem>
              )}
            />
          </fieldset>

          {/* Outbound dialing */}
          <fieldset
            disabled={off}
            className="flex flex-col gap-4 border-l border-border/40 pl-4"
          >
            <legend className="font-mono text-xs uppercase tracking-widest text-muted-foreground">
              Outbound dialing
            </legend>

            <FormField
              control={form.control}
              name="outbound_enabled"
              render={({ field }) => (
                <FormItem>
                  <FormLabel className="flex items-center gap-2">
                    <span>Periodic outbound dial</span>
                    <WireNameTooltip wireName="bluetooth_coc.outbound_enabled" />
                  </FormLabel>
                  <FormControl>
                    <Switch
                      checked={field.value}
                      onCheckedChange={field.onChange}
                      aria-label="Outbound CoC dialing enabled"
                    />
                  </FormControl>
                  <p className="font-mono text-xs text-muted-foreground">
                    Periodically scan paired devices and dial out over
                    L2CAP CoC. Disable for inbound-only nodes.
                  </p>
                  <FormMessage />
                </FormItem>
              )}
            />

            <FormField
              control={form.control}
              name="poll_interval_ms"
              render={({ field }) => (
                <FormItem>
                  <FormLabel className="flex items-center gap-2">
                    <span>Poll interval (ms)</span>
                    <WireNameTooltip wireName="bluetooth_coc.poll_interval_ms" />
                  </FormLabel>
                  <FormControl>
                    <Input
                      type="number"
                      min={1000}
                      step={1000}
                      inputMode="numeric"
                      {...field}
                    />
                  </FormControl>
                  <p className="font-mono text-xs text-muted-foreground">
                    How often the daemon re-scans the paired-device list
                    for outbound dial attempts.
                  </p>
                  <FormMessage />
                </FormItem>
              )}
            />
          </fieldset>

          {/* LE GAP advertise + scan (Phase 4) */}
          <fieldset
            disabled={off}
            className="flex flex-col gap-4 border-l border-border/40 pl-4"
          >
            <legend className="font-mono text-xs uppercase tracking-widest text-muted-foreground">
              LE GAP advertise + scan
            </legend>

            <FormField
              control={form.control}
              name="discovery_enabled"
              render={({ field }) => (
                <FormItem>
                  <FormLabel className="flex items-center gap-2">
                    <span>Advertise + scan</span>
                    <WireNameTooltip wireName="bluetooth_coc.discovery_enabled" />
                  </FormLabel>
                  <FormControl>
                    <Switch
                      checked={field.value}
                      onCheckedChange={field.onChange}
                      aria-label="LE GAP advertise + scan enabled"
                    />
                  </FormControl>
                  <p className="font-mono text-xs text-muted-foreground">
                    Publish the local PSM via service-data in an LE
                    advertisement, and scan for symmetric advertisements
                    from other PIM nodes. Peers find each other without
                    an out-of-band PSM exchange. ON by default.
                  </p>
                  <FormMessage />
                </FormItem>
              )}
            />

            <FormField
              control={form.control}
              name="inquiry_interval_ms"
              render={({ field }) => (
                <FormItem>
                  <FormLabel className="flex items-center gap-2">
                    <span>Scan cadence (ms)</span>
                    <WireNameTooltip wireName="bluetooth_coc.inquiry_interval_ms" />
                  </FormLabel>
                  <FormControl>
                    <Input
                      type="number"
                      min={1000}
                      step={1000}
                      inputMode="numeric"
                      {...field}
                    />
                  </FormControl>
                  <p className="font-mono text-xs text-muted-foreground">
                    LE-scan cycle cadence. Ignored when advertise + scan
                    is off.
                  </p>
                  <FormMessage />
                </FormItem>
              )}
            />
          </fieldset>

          {/* TCP bridge */}
          <fieldset
            disabled={off}
            className="flex flex-col gap-4 border-l border-border/40 pl-4"
          >
            <legend className="font-mono text-xs uppercase tracking-widest text-muted-foreground">
              Local TCP bridge
            </legend>

            <FormField
              control={form.control}
              name="bridge_to_tcp"
              render={({ field }) => (
                <FormItem>
                  <FormLabel className="flex items-center gap-2">
                    <span>Bridge to local TCP transport</span>
                    <WireNameTooltip wireName="bluetooth_coc.bridge_to_tcp" />
                  </FormLabel>
                  <FormControl>
                    <Switch
                      checked={field.value}
                      onCheckedChange={field.onChange}
                      aria-label="Bridge CoC to local TCP listener"
                    />
                  </FormControl>
                  <p className="font-mono text-xs text-muted-foreground">
                    Forward established CoC sessions to{" "}
                    <code>127.0.0.1:&lt;transport.listen_port&gt;</code> so
                    the normal PIM handshake / session pipeline is
                    reused. Turn off for discovery-only deployments.
                  </p>
                  <FormMessage />
                </FormItem>
              )}
            />
          </fieldset>

          <PeerCleanupSubsection
            wirePrefix="bluetooth_coc.peer_cleanup"
            control={form.control}
            enabledName="peer_cleanup_enabled"
            lifetimeName="peer_cleanup_max_unreachable_lifetime_s"
            intervalName="peer_cleanup_interval_s"
            copy={{
              noun: "L2CAP CoC pairing",
              defaultLifetimeS: 7200,
              defaultIntervalS: 3600,
            }}
          />
        </div>

        <SectionSaveFooter
          dirty={form.formState.isDirty}
          state={state}
          onSave={onSave}
          onDiscard={() => form.reset()}
          dirtyFieldCount={Object.keys(form.formState.dirtyFields).length}
        />
      </Form>
    </CollapsibleCliPanel>
  );
}
