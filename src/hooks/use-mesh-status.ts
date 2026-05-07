/**
 * useMeshStatus — owns the `mesh.status` RPC call.
 *
 * One-shot fetch on mount + manual `refetch`. There is no
 * `mesh.event` subscription on the kernel side: the mesh secret is
 * derived once at daemon startup and rotation requires a restart, so
 * the only times the value can change are (a) daemon up/down and (b)
 * config save + restart. Both transitions are already captured by the
 * existing `daemon.state` lifecycle and the explicit "Apply &
 * restart" affordance in Settings — a dedicated event stream would
 * just duplicate work already handled by parent state.
 *
 * W1 invariant preserved: zero new Tauri-side subscriptions in this
 * file (no `subscribeDaemon` calls, no `actions.subscribe`).
 */

import { useCallback, useEffect, useState } from "react";
import { callDaemon } from "@/lib/rpc";
import { useDaemonState } from "@/hooks/use-daemon-state";
import type { MeshStatusResult, RpcError } from "@/lib/rpc-types";

export interface UseMeshStatusResult {
  status: MeshStatusResult | null;
  loading: boolean;
  error: RpcError | null;
  refetch: () => Promise<void>;
}

export function useMeshStatus(): UseMeshStatusResult {
  const { snapshot } = useDaemonState();
  const [status, setStatus] = useState<MeshStatusResult | null>(null);
  const [loading, setLoading] = useState<boolean>(false);
  const [error, setError] = useState<RpcError | null>(null);

  const fetchStatus = useCallback(async () => {
    if (snapshot.state !== "running") {
      return;
    }
    setLoading(true);
    setError(null);
    try {
      const res = await callDaemon("mesh.status", null);
      setStatus(res);
    } catch (e) {
      setError(e as RpcError);
    } finally {
      setLoading(false);
    }
  }, [snapshot.state]);

  useEffect(() => {
    if (snapshot.state === "running") {
      void fetchStatus();
    }
  }, [snapshot.state, fetchStatus]);

  return { status, loading, error, refetch: fetchStatus };
}
