/**
 * <MeshScreen /> — read-only view of the local node's private-mesh
 * membership.
 *
 * Reads `mesh.status` via {@link useMeshStatus} and shows:
 *
 *   - Mode: open / private.
 *   - Mesh label (`mesh_id`) when set.
 *   - 8-byte fingerprint when private — same value `pim-daemon`
 *     emits in its startup log line and `pim mesh status` prints to
 *     stdout, so an operator can confirm two nodes share a mesh
 *     without comparing passphrases.
 *
 * The passphrase itself is never displayed. Mutating the mesh (set
 * passphrase, change mode, rename mesh_id) goes through the existing
 * Settings → Raw TOML flow because it requires a daemon restart to
 * re-derive the Argon2id-stretched secret. Until a richer Settings
 * section lands, this screen exposes a [ Edit in Settings ] hint that
 * navigates the user to the existing TOML editor.
 */

import { CliPanel } from "@/components/brand/cli-panel";
import { ScreenContainer } from "@/components/shell/screen-container";
import { useDaemonState } from "@/hooks/use-daemon-state";
import { useMeshStatus } from "@/hooks/use-mesh-status";
import { useActiveScreen } from "@/hooks/use-active-screen";
import { Button } from "@/components/ui/button";

export function MeshScreen() {
  const { snapshot } = useDaemonState();
  const { status, loading, error, refetch } = useMeshStatus();
  const { setActive } = useActiveScreen();

  // Daemon-not-running state mirrors GatewayScreen branch 1.
  if (snapshot.state !== "running") {
    return (
      <ScreenContainer density="wide">
        <CliPanel
          title="mesh"
          status={{ label: "OFFLINE", variant: "muted" }}
        >
          <p className="font-code text-sm text-muted-foreground">
            pim daemon is not running — start the daemon to inspect mesh
            membership.
          </p>
        </CliPanel>
      </ScreenContainer>
    );
  }

  if (status === null && loading) {
    return (
      <ScreenContainer density="wide">
        <CliPanel title="mesh" status={{ label: "CHECKING", variant: "muted" }}>
          <p className="font-code text-sm text-muted-foreground">
            checking mesh status…
          </p>
        </CliPanel>
      </ScreenContainer>
    );
  }

  if (status === null && error !== null) {
    return (
      <ScreenContainer density="wide">
        <CliPanel
          title="mesh"
          status={{ label: "ERROR", variant: "destructive" }}
        >
          <p className="font-code text-sm text-destructive">
            mesh.status failed: {error.message}
          </p>
          <div className="mt-3">
            <Button
              variant="secondary"
              size="sm"
              onClick={() => {
                void refetch();
              }}
            >
              [ retry ]
            </Button>
          </div>
        </CliPanel>
      </ScreenContainer>
    );
  }

  // status !== null past this point — branch on mode.
  if (status === null) {
    return null;
  }

  const isPrivate = status.mode === "private";
  const badgeLabel = isPrivate ? "PRIVATE" : "OPEN";
  const badgeVariant = isPrivate ? ("default" as const) : ("muted" as const);

  return (
    <ScreenContainer density="wide">
      <CliPanel
        title="mesh"
        status={{ label: badgeLabel, variant: badgeVariant }}
      >
        <dl className="font-code text-sm leading-[1.9] grid grid-cols-[10rem_1fr] gap-x-4 gap-y-1">
          <dt className="text-muted-foreground">mode</dt>
          <dd>{status.mode}</dd>

          <dt className="text-muted-foreground">mesh_id</dt>
          <dd>
            {status.mesh_id === null || status.mesh_id === ""
              ? "(unset)"
              : status.mesh_id}
          </dd>

          <dt className="text-muted-foreground">fingerprint</dt>
          <dd>
            {status.fingerprint === null
              ? "(none — open mesh)"
              : status.fingerprint}
          </dd>
        </dl>

        <p className="mt-4 font-code text-xs text-muted-foreground">
          {isPrivate
            ? "Two nodes share the same mesh iff their fingerprints match. The passphrase itself is never displayed."
            : "No [mesh] section configured — the daemon admits any authenticated peer."}
        </p>

        <div className="mt-4 flex gap-2">
          <Button
            variant="secondary"
            size="sm"
            onClick={() => {
              void refetch();
            }}
          >
            [ refresh ]
          </Button>
          <Button
            variant="secondary"
            size="sm"
            onClick={() => {
              setActive("settings");
            }}
          >
            [ edit in settings ]
          </Button>
        </div>
      </CliPanel>
    </ScreenContainer>
  );
}
