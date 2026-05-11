/**
 * <ConversationMenu /> — destructive-action affordances for the
 * active conversation:
 *
 * - "delete history" → drops the per-peer message rows; the cached
 *   identity stays so the peer remains messageable.
 * - "forget peer" → drops the cached identity. The messaging plugin
 *   wipes its own per-peer history via the daemon's
 *   `on_peer_forgotten` lifecycle hook, so the conversation row is
 *   gone too.
 *
 * Each action goes through an <AlertDialog /> confirm — these are
 * destructive operations and the user should be sure.
 */

import { useCallback, useRef, useState } from "react";
import {
  AlertDialog,
  AlertDialogAction,
  AlertDialogCancel,
  AlertDialogContent,
  AlertDialogDescription,
  AlertDialogFooter,
  AlertDialogHeader,
  AlertDialogTitle,
} from "@/components/ui/alert-dialog";
import { cn } from "@/lib/utils";
import { callDaemon } from "@/lib/rpc";
import { refreshConversations } from "@/hooks/use-conversations";
import type { ConversationSummary } from "@/lib/rpc-types";

export interface ConversationMenuProps {
  conversation: ConversationSummary;
  /** Called after a successful destructive action so the parent can
   *  drop its `selected` state (the conversation no longer exists). */
  onConversationGone?: (peerNodeId: string) => void;
  /** Mobile-only menu items — desktop has dedicated header buttons for
   *  these, so the items render `md:hidden` to avoid duplication. */
  onShowIdentity?: () => void;
  onSharePeer?: () => void;
  className?: string;
}

type ConfirmKind = "delete-history" | "forget-peer";

export function ConversationMenu({
  conversation,
  onConversationGone,
  onShowIdentity,
  onSharePeer,
  className,
}: ConversationMenuProps) {
  const detailsRef = useRef<HTMLDetailsElement | null>(null);
  const [confirm, setConfirm] = useState<ConfirmKind | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const closeMenu = useCallback(() => {
    if (detailsRef.current !== null) {
      detailsRef.current.open = false;
    }
  }, []);

  const openConfirm = useCallback(
    (kind: ConfirmKind) => {
      closeMenu();
      setError(null);
      setConfirm(kind);
    },
    [closeMenu],
  );

  const runAction = useCallback(async () => {
    if (confirm === null) return;
    setBusy(true);
    setError(null);
    try {
      if (confirm === "delete-history") {
        await callDaemon("messages.delete_conversation", {
          peer_node_id: conversation.peer_node_id,
        });
      } else {
        // forget-peer — daemon drops the identity and notifies plugins
        // via `on_peer_forgotten`; the messaging plugin clears its own
        // per-peer rows + emits a `history_cleared` event.
        await callDaemon("peers.forget", {
          node_id: conversation.peer_node_id,
        });
      }
      // Daemon emits HistoryCleared / PeerSeen events that flush the
      // live caches; refresh the conversations list once for the
      // (rare) case where the live event was missed.
      void refreshConversations();
      if (onConversationGone !== undefined) {
        onConversationGone(conversation.peer_node_id);
      }
      setConfirm(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }, [confirm, conversation.peer_node_id, onConversationGone]);

  const closeConfirm = useCallback(() => {
    if (busy === true) return;
    setConfirm(null);
    setError(null);
  }, [busy]);

  return (
    <>
      <details
        ref={detailsRef}
        className={cn(
          "relative font-mono text-[10px] uppercase tracking-wider",
          className,
        )}
      >
        <summary
          className={cn(
            "list-none cursor-pointer select-none px-1",
            "text-text-secondary hover:text-primary",
            "focus-visible:outline focus-visible:outline-1 focus-visible:outline-ring focus-visible:outline-offset-2",
            "transition-colors duration-100 ease-linear",
          )}
          aria-label="conversation actions"
          title="conversation actions"
        >
          [ … ]
        </summary>
        <div
          role="menu"
          className={cn(
            "absolute right-0 top-full mt-1 z-30",
            "min-w-[12rem] flex flex-col",
            "border border-border bg-popover text-foreground",
            "font-code text-xs",
          )}
        >
          {onShowIdentity !== undefined && (
            <MenuItem
              className="md:hidden"
              onClick={() => {
                closeMenu();
                onShowIdentity();
              }}
            >
              show identity card
            </MenuItem>
          )}
          {onSharePeer !== undefined && (
            <MenuItem
              className="md:hidden"
              onClick={() => {
                closeMenu();
                onSharePeer();
              }}
            >
              share peer
            </MenuItem>
          )}
          <MenuItem onClick={() => openConfirm("delete-history")}>
            delete history
          </MenuItem>
          <MenuItem onClick={() => openConfirm("forget-peer")} destructive>
            forget peer
          </MenuItem>
        </div>
      </details>

      <AlertDialog
        open={confirm !== null}
        onOpenChange={(o) => {
          if (o === false) closeConfirm();
        }}
      >
        <AlertDialogContent>
          <AlertDialogHeader>
            <AlertDialogTitle>
              {confirm === "delete-history"
                ? "delete conversation history?"
                : "forget peer?"}
            </AlertDialogTitle>
            <AlertDialogDescription>
              {confirm === "delete-history"
                ? `every message exchanged with ${conversation.name} will be deleted from this device. their cached identity (x25519) is kept so you can still message them.`
                : `${conversation.name}'s cached x25519 will be removed and the messaging plugin will wipe the conversation history. they cannot be messaged again until re-imported or rediscovered.`}
            </AlertDialogDescription>
          </AlertDialogHeader>
          {error !== null ? (
            <p className="font-code text-xs text-destructive break-all">
              ✗ {error}
            </p>
          ) : null}
          <AlertDialogFooter>
            <AlertDialogCancel disabled={busy}>cancel</AlertDialogCancel>
            <AlertDialogAction
              onClick={(e) => {
                e.preventDefault();
                void runAction();
              }}
              disabled={busy}
            >
              {busy ? "deleting…" : "delete"}
            </AlertDialogAction>
          </AlertDialogFooter>
        </AlertDialogContent>
      </AlertDialog>
    </>
  );
}

interface MenuItemProps {
  onClick: () => void;
  destructive?: boolean;
  className?: string;
  children: React.ReactNode;
}

function MenuItem({ onClick, destructive, className, children }: MenuItemProps) {
  return (
    <button
      type="button"
      role="menuitem"
      onClick={onClick}
      className={cn(
        "text-left px-3 py-2 normal-case tracking-normal",
        "border-b border-border/40 last:border-b-0",
        "transition-colors duration-100 ease-linear",
        destructive === true
          ? "text-destructive hover:bg-destructive/10"
          : "hover:bg-popover/60 hover:text-primary",
        className,
      )}
    >
      {children}
    </button>
  );
}
