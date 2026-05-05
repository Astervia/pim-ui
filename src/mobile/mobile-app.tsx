/**
 * <MobileApp /> — Android root component.
 *
 * Pairs <MobilePermissionFlow /> (first-run-only, dismissed via
 * `localStorage`) with <MobileShell />. The desktop equivalent is
 * `App.tsx`; `App.tsx` selects between the two based on
 * `detectPlatform()`.
 *
 * The first-run flag is intentionally per-install, not per-account:
 * Android uninstalls wipe `localStorage`, so re-installing the app
 * re-runs the consent flow. That matches Android's privacy model
 * where revoking permissions in Settings should also re-prompt.
 */

import { useState } from "react";
import { MobilePermissionFlow } from "./mobile-permission-flow";
import { MobileShell } from "./mobile-shell";

const FIRST_RUN_KEY = "pim:mobile-first-run-complete";

function getFirstRunComplete(): boolean {
  try {
    return localStorage.getItem(FIRST_RUN_KEY) === "true";
  } catch {
    return false;
  }
}

function setFirstRunComplete() {
  try {
    localStorage.setItem(FIRST_RUN_KEY, "true");
  } catch {
    // QuotaExceededError or no-storage browser env — fall through;
    // the user just sees the flow on every launch.
  }
}

export function MobileApp() {
  const [permissionFlowDone, setPermissionFlowDone] = useState<boolean>(() =>
    getFirstRunComplete(),
  );

  if (!permissionFlowDone) {
    return (
      <MobilePermissionFlow
        onComplete={() => {
          setFirstRunComplete();
          setPermissionFlowDone(true);
        }}
      />
    );
  }

  return <MobileShell />;
}
