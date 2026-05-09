/**
 * <LiveDuration /> — smooth-ticking elapsed-time text.
 *
 * Renders `formatDuration(secondsSince(since))` and re-renders every 1s.
 * Use anywhere a duration must keep ticking without forcing the parent
 * to re-render — peer "alive for", discovered "first seen ago",
 * route age, daemon uptime. The anchor is a wall-clock ms timestamp so
 * resilience to clock drift / tab sleep is just `Math.max(0, …)`.
 *
 * Pass `since === null` when no anchor is available; renders the
 * provided `placeholder` (default `"—"`) instead of zero.
 */

import { useEffect, useState } from "react";
import { formatDuration } from "@/lib/format";

export interface LiveDurationProps {
  /** Date.now() ms at the start of the duration. */
  since: number | null;
  className?: string;
  /** Rendered when `since` is null. Defaults to "—". */
  placeholder?: string;
}

export function LiveDuration({
  since,
  className,
  placeholder = "—",
}: LiveDurationProps) {
  const [now, setNow] = useState(() => Date.now());

  useEffect(() => {
    if (since === null) return;
    const id = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(id);
  }, [since]);

  if (since === null) {
    return <span className={className}>{placeholder}</span>;
  }
  const seconds = Math.max(0, Math.floor((now - since) / 1000));
  return <span className={className}>{formatDuration(seconds)}</span>;
}
