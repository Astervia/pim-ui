/**
 * <PeerCleanupSubsection /> — uniform "peer cleanup" sub-fieldset
 * shared by every section whose owner subsystem maintains a
 * TTL-eligible peer store. Mirrors the daemon-side
 * `pim_core::PeerCleanupConfig` schema (`enabled`,
 * `max_unreachable_lifetime_s`, `cleanup_interval_s`).
 *
 * Used by the bluetooth, bluetooth_rfcomm, wifi_direct, and
 * transport sections. Each parent's TOML keys land at
 * `<owner>.peer_cleanup.<field>`; the parent component computes the
 * `wirePrefix` ("bluetooth_rfcomm.peer_cleanup", etc.) and the
 * field-name strings on its own form values, and this component
 * renders the three controls.
 */

import type {
  Control,
  FieldPath,
  FieldValues,
  UseFormRegisterReturn,
} from "react-hook-form";
import { WireNameTooltip } from "@/components/settings/wire-name-tooltip";
import {
  FormControl,
  FormField,
  FormItem,
  FormLabel,
  FormMessage,
} from "@/components/ui/form";
import { Input } from "@/components/ui/input";
import { Switch } from "@/components/ui/switch";

export interface PeerCleanupCopy {
  /**
   * Human-readable noun for what gets dropped on cleanup. Used in
   * helper text. Examples: "BlueZ pairing" (RFCOMM/PAN), "Wi-Fi
   * Direct lifecycle row" (WFD), "discovered reconnect target"
   * (transport).
   */
  noun: string;
  /**
   * Default `max_unreachable_lifetime_s` value the daemon ships with
   * for this owner. Surfaces in helper text so a user can compare
   * their override against the default.
   */
  defaultLifetimeS: number;
  /** Default `cleanup_interval_s`. */
  defaultIntervalS: number;
}

export interface PeerCleanupSubsectionProps<
  TFieldValues extends FieldValues,
  TEnabled extends FieldPath<TFieldValues>,
  TLifetime extends FieldPath<TFieldValues>,
  TInterval extends FieldPath<TFieldValues>,
> {
  /**
   * Wire-key prefix for tooltips and aria labels. The component
   * appends `.enabled`, `.max_unreachable_lifetime_s`,
   * `.cleanup_interval_s`.
   */
  wirePrefix: string;
  control: Control<TFieldValues>;
  enabledName: TEnabled;
  lifetimeName: TLifetime;
  intervalName: TInterval;
  copy: PeerCleanupCopy;
}

export function PeerCleanupSubsection<
  TFieldValues extends FieldValues,
  TEnabled extends FieldPath<TFieldValues>,
  TLifetime extends FieldPath<TFieldValues>,
  TInterval extends FieldPath<TFieldValues>,
>({
  wirePrefix,
  control,
  enabledName,
  lifetimeName,
  intervalName,
  copy,
}: PeerCleanupSubsectionProps<
  TFieldValues,
  TEnabled,
  TLifetime,
  TInterval
>): React.ReactElement {
  return (
    <fieldset className="flex flex-col gap-4 border-l border-border/40 pl-4">
      <legend className="font-mono text-xs uppercase tracking-widest text-muted-foreground">
        Peer cleanup
      </legend>

      <FormField
        control={control}
        name={enabledName}
        render={({ field }) => {
          // react-hook-form types `field.value` as the inferred form
          // type; for booleans the cast is a no-op at runtime and
          // keeps the generic component callable from any parent
          // without per-section Switch wrappers.
          const r = field as unknown as UseFormRegisterReturn & {
            value: boolean;
            onChange: (v: boolean) => void;
          };
          return (
            <FormItem>
              <FormLabel className="flex items-center gap-2">
                <span>Auto-cleanup unreachable peers</span>
                <WireNameTooltip wireName={`${wirePrefix}.enabled`} />
              </FormLabel>
              <FormControl>
                <Switch
                  checked={r.value}
                  onCheckedChange={r.onChange}
                  aria-label={`${wirePrefix}.enabled`}
                />
              </FormControl>
              <p className="font-mono text-xs text-muted-foreground">
                Periodically drop the {copy.noun} for peers whose
                last successful contact is older than the lifetime
                below. Default <strong>on</strong> — turn off if you
                manage the peer set manually and don't want the
                daemon to remove anything.
              </p>
              <FormMessage />
            </FormItem>
          );
        }}
      />

      <FormField
        control={control}
        name={lifetimeName}
        render={({ field }) => {
          const r = field as unknown as UseFormRegisterReturn & {
            value: string;
          };
          return (
            <FormItem>
              <FormLabel className="flex items-center gap-2">
                <span>Max unreachable lifetime (s)</span>
                <WireNameTooltip
                  wireName={`${wirePrefix}.max_unreachable_lifetime_s`}
                />
              </FormLabel>
              <FormControl>
                <Input
                  type="number"
                  min={3600}
                  step={3600}
                  inputMode="numeric"
                  {...r}
                />
              </FormControl>
              <p className="font-mono text-xs text-muted-foreground">
                Threshold past which the daemon considers a peer
                unreachable. Default <code>{copy.defaultLifetimeS}</code>
                . Daemon clamps values below 1 hour up to 1 hour.
              </p>
              <FormMessage />
            </FormItem>
          );
        }}
      />

      <FormField
        control={control}
        name={intervalName}
        render={({ field }) => {
          const r = field as unknown as UseFormRegisterReturn & {
            value: string;
          };
          return (
            <FormItem>
              <FormLabel className="flex items-center gap-2">
                <span>Cleanup sweep interval (s)</span>
                <WireNameTooltip
                  wireName={`${wirePrefix}.cleanup_interval_s`}
                />
              </FormLabel>
              <FormControl>
                <Input
                  type="number"
                  min={60}
                  step={60}
                  inputMode="numeric"
                  {...r}
                />
              </FormControl>
              <p className="font-mono text-xs text-muted-foreground">
                Cadence of the cleanup sweep. Default{" "}
                <code>{copy.defaultIntervalS}</code>. Daemon clamps
                values below 60 s up to 60 s.
              </p>
              <FormMessage />
            </FormItem>
          );
        }}
      />
    </fieldset>
  );
}
