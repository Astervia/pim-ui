/**
 * <InterfaceSection /> — INTERFACE (TUN device) settings panel.
 *
 * Owns the `[interface]` block of the daemon config. This is the
 * Linux/macOS TUN device that carries mesh IP traffic.
 *
 * Fields (verbatim daemon wire names):
 *   - interface.name              (text)
 *   - interface.mtu               (number, min 576 max 9216)
 *   - interface.mesh_ipv4_prefix  (text, CIDR — host bits derived from NodeId)
 *   - interface.mesh_ipv6_prefix  (text, CIDR — host bits derived from NodeId)
 *
 * The per-node mesh IPv4 / IPv6 are derived from this node's NodeId
 * inside the configured prefixes; there is no editable address field.
 * The current derived values come back from `status.mesh_ipv4` /
 * `status.mesh_ipv6` and are surfaced read-only below the form.
 */

import { useEffect, useMemo } from "react";
import { useForm } from "react-hook-form";
import { CollapsibleCliPanel } from "@/components/settings/collapsible-cli-panel";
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
import { getPath } from "@/lib/config/assemble-toml";
import { useDaemonState } from "@/hooks/use-daemon-state";
import { usePendingRestart } from "@/hooks/use-pending-restart";
import { useSectionRawWins } from "@/hooks/use-section-raw-wins";
import { useSectionSave } from "@/hooks/use-section-save";
import { useSettingsConfig } from "@/hooks/use-settings-config";

interface InterfaceValues {
  name: string;
  mtu: string;
  mesh_ipv4_prefix: string;
  mesh_ipv6_prefix: string;
}

export interface InterfaceSectionProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
}

function asString(v: unknown, fallback = ""): string {
  if (typeof v === "string") return v;
  if (typeof v === "number") return String(v);
  return fallback;
}

const FIELD_KEY_MAP = {
  name: "interface.name",
  mtu: "interface.mtu",
  mesh_ipv4_prefix: "interface.mesh_ipv4_prefix",
  mesh_ipv6_prefix: "interface.mesh_ipv6_prefix",
} as const;

type LocalKey = keyof typeof FIELD_KEY_MAP;

export function InterfaceSection({ open, onOpenChange }: InterfaceSectionProps) {
  const { base } = useSettingsConfig();
  const { rawWins } = useSectionRawWins("interface");
  const { fields: pendingFields } = usePendingRestart("interface");
  const status = useDaemonState().snapshot.status;

  const defaults = useMemo<InterfaceValues>(() => {
    const b = base ?? {};
    return {
      name: asString(getPath(b, "interface.name")),
      mtu: asString(getPath(b, "interface.mtu")),
      mesh_ipv4_prefix: asString(getPath(b, "interface.mesh_ipv4_prefix")),
      mesh_ipv6_prefix: asString(getPath(b, "interface.mesh_ipv6_prefix")),
    };
  }, [base]);

  const form = useForm<InterfaceValues>({
    defaultValues: defaults,
    values: defaults,
  });

  const composePayload = (values: InterfaceValues): Record<string, unknown> => {
    const mtuNum = Number(values.mtu);
    const payload: Record<string, unknown> = {
      "interface.name": values.name,
      "interface.mtu": Number.isFinite(mtuNum) ? mtuNum : values.mtu,
    };
    if (values.mesh_ipv4_prefix.trim() !== "") {
      payload["interface.mesh_ipv4_prefix"] = values.mesh_ipv4_prefix;
    }
    if (values.mesh_ipv6_prefix.trim() !== "") {
      payload["interface.mesh_ipv6_prefix"] = values.mesh_ipv6_prefix;
    }
    return payload;
  };

  const { state, save, fieldErrors, sectionBannerError } = useSectionSave(
    "interface",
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
      {watched.name === "" ? "—" : watched.name} · mtu{" "}
      {watched.mtu === "" ? "—" : watched.mtu} · v4{" "}
      {watched.mesh_ipv4_prefix === "" ? "(default)" : watched.mesh_ipv4_prefix}
    </span>
  );

  const pendingRestartToken =
    pendingFields.length > 0 ? (
      <span className="font-mono text-xs text-accent">
        · ⚠ pending restart: {pendingFields.join(", ")}
      </span>
    ) : undefined;

  const onSave = (): void => {
    void form.handleSubmit((values) => save(composePayload(values)))();
  };

  const derivedV4 = status?.mesh_ipv4 ?? status?.mesh_ip ?? "—";
  const derivedV6 = status?.mesh_ipv6 ?? "—";

  return (
    <CollapsibleCliPanel
      id="interface"
      title="INTERFACE"
      summary={summary}
      open={open}
      onOpenChange={onOpenChange}
      pendingRestartToken={pendingRestartToken}
    >
      {rawWins === true && <RawWinsBanner />}
      {sectionBannerError !== null && (
        <p className="mb-4 font-mono text-sm text-destructive">
          {sectionBannerError}
        </p>
      )}
      <Form {...form}>
        <div className="flex flex-col gap-4">
          <FormField
            control={form.control}
            name="name"
            render={({ field }) => (
              <FormItem>
                <FormLabel className="flex items-center gap-2">
                  <span>TUN interface name</span>
                  <WireNameTooltip wireName="interface.name" />
                </FormLabel>
                <FormControl>
                  <Input
                    type="text"
                    spellCheck={false}
                    autoComplete="off"
                    placeholder="pim0 (Linux) · utun8 (macOS)"
                    {...field}
                  />
                </FormControl>
                <p className="font-mono text-xs text-muted-foreground">
                  Linux daemon creates this device verbatim. macOS
                  requires a `utun*` prefix; the kernel maps to the next
                  free `utunN` if the chosen index is taken.
                </p>
                <FormMessage />
              </FormItem>
            )}
          />

          <FormField
            control={form.control}
            name="mtu"
            render={({ field }) => (
              <FormItem>
                <FormLabel className="flex items-center gap-2">
                  <span>MTU</span>
                  <WireNameTooltip wireName="interface.mtu" />
                </FormLabel>
                <FormControl>
                  <Input
                    type="number"
                    min={576}
                    max={9216}
                    step={1}
                    inputMode="numeric"
                    {...field}
                  />
                </FormControl>
                <p className="font-mono text-xs text-muted-foreground">
                  Keep aligned with the value other peers use. 1400 is
                  the canonical mesh-MTU default.
                </p>
                <FormMessage />
              </FormItem>
            )}
          />

          <FormField
            control={form.control}
            name="mesh_ipv4_prefix"
            render={({ field }) => (
              <FormItem>
                <FormLabel className="flex items-center gap-2">
                  <span>Mesh IPv4 prefix</span>
                  <WireNameTooltip wireName="interface.mesh_ipv4_prefix" />
                </FormLabel>
                <FormControl>
                  <Input
                    type="text"
                    spellCheck={false}
                    autoComplete="off"
                    placeholder="10.77.0.0/16 (default — leave blank to use)"
                    {...field}
                  />
                </FormControl>
                <p className="font-mono text-xs text-muted-foreground">
                  Mesh IPv4 prefix shared by every node in this mesh. Each
                  node's host bits inside this prefix are derived from its
                  NodeId — no manual address. Widen to /14 if a small mesh
                  hits the /16 birthday-bound (≈300 nodes for 50%).
                </p>
                <FormMessage />
              </FormItem>
            )}
          />

          <FormField
            control={form.control}
            name="mesh_ipv6_prefix"
            render={({ field }) => (
              <FormItem>
                <FormLabel className="flex items-center gap-2">
                  <span>Mesh IPv6 prefix</span>
                  <WireNameTooltip wireName="interface.mesh_ipv6_prefix" />
                </FormLabel>
                <FormControl>
                  <Input
                    type="text"
                    spellCheck={false}
                    autoComplete="off"
                    placeholder="fd77::/64 (default — leave blank to use)"
                    {...field}
                  />
                </FormControl>
                <p className="font-mono text-xs text-muted-foreground">
                  Mesh IPv6 prefix. /64 is collision-free at PIM scale.
                </p>
                <FormMessage />
              </FormItem>
            )}
          />

          <div className="flex flex-col gap-1 border-t border-border pt-3">
            <p className="font-mono text-xs uppercase tracking-wider text-muted-foreground">
              derived addresses (read-only)
            </p>
            <p className="font-mono text-xs">
              <span className="text-muted-foreground">mesh_ipv4 · </span>
              <span>{derivedV4}</span>
            </p>
            <p className="font-mono text-xs">
              <span className="text-muted-foreground">mesh_ipv6 · </span>
              <span>{derivedV6}</span>
            </p>
            <p className="font-mono text-xs text-muted-foreground">
              These are computed as <code>derive_mesh_ipv4(self_id, prefix)</code>
              {" "}/{" "}
              <code>derive_mesh_ipv6(self_id, prefix)</code> at boot. They
              stay stable for the lifetime of this node's identity key.
            </p>
          </div>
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
