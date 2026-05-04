/**
 * <RoutingSection /> — ROUTING settings panel (CONF-01). Phase 3 Plan 03-06.
 *
 * Spec:
 *   - 03-UI-SPEC §S1 (collapsed summary `max_hops {n}`)
 *   - 03-UI-SPEC §Form field labels (Maximum hops, DNS servers)
 *   - 03-CONTEXT D-19 (Phase 3 routing knobs — `routing.max_hops` and
 *     `routing.dns_servers`).
 *
 * Fields (verbatim daemon wire names):
 *   - routing.max_hops    → number Input
 *   - routing.dns_servers → comma-separated text Input → string[]
 *
 * Hooks consumed (Wave 2 / 03-04 contract):
 *   - useSectionSave("routing", form) — orchestrates dry_run -> real save.
 *   - useSectionRawWins("routing") — read-only `{ rawWins }`.
 *   - useSettingsConfig() — base config for defaultValues seeding.
 *
 * Bang-free per project policy. No new Tauri listeners (W1 preserved).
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
import { useSectionRawWins } from "@/hooks/use-section-raw-wins";
import { useSectionSave } from "@/hooks/use-section-save";
import { useSettingsConfig } from "@/hooks/use-settings-config";

interface RoutingValues {
  max_hops: string;
  dns_servers: string;
}

export interface RoutingSectionProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
}

function asString(v: unknown, fallback = ""): string {
  if (typeof v === "string") return v;
  if (typeof v === "number") return String(v);
  return fallback;
}

/**
 * Format the wire-shape `string[]` as the comma-separated text the
 * Input renders. Empty list becomes empty string so users see "no
 * resolvers configured" instead of `[]`. Non-string entries (shouldn't
 * happen given the daemon schema) are stringified defensively.
 */
function formatDnsServers(v: unknown): string {
  if (!Array.isArray(v)) return "";
  return v
    .map((entry) => (typeof entry === "string" ? entry : String(entry ?? "")))
    .filter((s) => s.length > 0)
    .join(", ");
}

/**
 * Parse the comma-separated text back into the wire `string[]`. Empty
 * string => empty array (which the daemon treats as "do not manage the
 * system resolver" — useful when a corporate VPN tool / NetworkManager
 * dispatcher / hand-edited /etc/resolv.conf already owns DNS).
 */
function parseDnsServers(text: string): string[] {
  return text
    .split(",")
    .map((s) => s.trim())
    .filter((s) => s.length > 0);
}

const FIELD_KEY_MAP = {
  max_hops: "routing.max_hops",
  dns_servers: "routing.dns_servers",
} as const;

type LocalKey = keyof typeof FIELD_KEY_MAP;

export function RoutingSection({ open, onOpenChange }: RoutingSectionProps) {
  const { base } = useSettingsConfig();
  const { rawWins } = useSectionRawWins("routing");

  const defaults = useMemo<RoutingValues>(() => {
    const b = base ?? {};
    return {
      max_hops: asString(getPath(b, "routing.max_hops")),
      dns_servers: formatDnsServers(getPath(b, "routing.dns_servers")),
    };
  }, [base]);

  const form = useForm<RoutingValues>({
    defaultValues: defaults,
    values: defaults,
  });

  const composePayload = (values: RoutingValues): Record<string, unknown> => {
    const hopsNum = Number(values.max_hops);
    return {
      "routing.max_hops": Number.isFinite(hopsNum) ? hopsNum : values.max_hops,
      "routing.dns_servers": parseDnsServers(values.dns_servers),
    };
  };

  const { state, save, fieldErrors, sectionBannerError } = useSectionSave(
    "routing",
    form,
    composePayload,
  );

  // Surface daemon-mapped field errors as react-hook-form errors.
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
  const dnsCount = parseDnsServers(watched.dns_servers).length;
  const summary = (
    <span className="font-mono text-xs text-muted-foreground">
      max_hops {watched.max_hops === "" ? "—" : watched.max_hops} ·{" "}
      dns {dnsCount === 0 ? "off" : `${dnsCount} server${dnsCount === 1 ? "" : "s"}`}
    </span>
  );

  const onSave = (): void => {
    void form.handleSubmit((values) => save(composePayload(values)))();
  };

  return (
    <CollapsibleCliPanel
      id="routing"
      title="ROUTING"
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
        <div className="flex flex-col gap-4">
          <FormField
            control={form.control}
            name="max_hops"
            render={({ field }) => (
              <FormItem>
                <FormLabel className="flex items-center gap-2">
                  <span>Maximum hops</span>
                  <WireNameTooltip wireName="routing.max_hops" />
                </FormLabel>
                <FormControl>
                  <Input
                    type="number"
                    min={1}
                    max={64}
                    step={1}
                    inputMode="numeric"
                    {...field}
                  />
                </FormControl>
                <FormMessage />
              </FormItem>
            )}
          />

          <FormField
            control={form.control}
            name="dns_servers"
            render={({ field }) => (
              <FormItem>
                <FormLabel className="flex items-center gap-2">
                  <span>DNS servers</span>
                  <WireNameTooltip wireName="routing.dns_servers" />
                </FormLabel>
                <FormControl>
                  <Input
                    type="text"
                    inputMode="text"
                    autoComplete="off"
                    autoCorrect="off"
                    spellCheck={false}
                    placeholder="1.1.1.1, 1.0.0.1, 8.8.8.8"
                    {...field}
                  />
                </FormControl>
                <p className="mt-1 font-mono text-[11px] text-muted-foreground">
                  comma-separated. handed to <code>resolvectl dns pim0 …</code> while
                  routing is engaged. leave blank to skip resolver management.
                </p>
                <FormMessage />
              </FormItem>
            )}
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
