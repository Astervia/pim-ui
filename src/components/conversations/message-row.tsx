/**
 * <MessageRow /> — a single line in the conversation pane.
 *
 * Sent and received variants share the same row but flip alignment +
 * prefix glyph (`>` for outbound, `<` for inbound). Status glyph for
 * outbound messages indicates lifecycle (·, ›, ✓, ✓✓, ✗).
 *
 * Body rendering is markdown by default (`<MarkdownBody />`). Bodies
 * that begin with the identity-card sentinel get the structured
 * `<IdentityCardMessage />` render with an [ Import ] action instead.
 *
 * Failed outbound messages render their `failure_reason` clipped to
 * one short line and expose a `[ details ]` button that opens a
 * modal with the full reason and a copy action — long RPC errors
 * never wrap the bubble or cut off mid-string.
 */

import { useCallback, useMemo, useState } from "react";
import {
  Dialog,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { Button } from "@/components/ui/button";
import { cn } from "@/lib/utils";
import {
  formatTimeOfDay,
  statusGlyph,
  truncateErrorMessage,
} from "@/lib/conversations/format";
import { parseIdentityCard } from "@/lib/conversations/identity-card";
import { MarkdownBody } from "./markdown-body";
import { IdentityCardMessage } from "./identity-card-message";
import type { MessageRecord } from "@/lib/rpc-types";

export interface MessageRowProps {
  message: MessageRecord;
}

export function MessageRow({ message }: MessageRowProps) {
  const isOutbound = message.direction === "sent";
  const failed = message.status === "failed";
  const pending = message.status === "pending";
  const glyph = isOutbound ? ">" : "<";
  const status = isOutbound ? statusGlyph(message.status) : "";
  const reason = failed === true ? message.failure_reason : null;
  const reasonShort = useMemo(
    () => (reason !== null ? truncateErrorMessage(reason) : null),
    [reason],
  );
  const reasonHasMore =
    reason !== null && reasonShort !== null && reason !== reasonShort;
  const [detailsOpen, setDetailsOpen] = useState(false);

  const card = useMemo(() => parseIdentityCard(message.body), [message.body]);

  const onCopyReason = useCallback(() => {
    if (reason === null) return;
    if (typeof navigator === "undefined") return;
    if (navigator.clipboard === undefined) return;
    void navigator.clipboard.writeText(reason).catch(() => {});
  }, [reason]);

  return (
    <div
      className={cn(
        "flex flex-col font-code text-sm leading-[1.6]",
        "px-2 py-1",
        isOutbound === true ? "items-end" : "items-start",
      )}
    >
      <div
        className={cn(
          "max-w-[80%] flex flex-col min-w-0",
          "border border-border bg-popover px-3 py-2",
          isOutbound === true && "border-l-2 border-l-primary",
          failed === true && "border-l-2 border-l-destructive",
          pending === true && "opacity-60",
        )}
      >
        {card !== null ? (
          <IdentityCardMessage card={card} isOutbound={isOutbound} />
        ) : (
          <div className="flex items-start gap-1 min-w-0">
            <span aria-hidden className="opacity-60 select-none shrink-0">
              {glyph}
            </span>
            <div className="min-w-0 flex-1">
              <MarkdownBody body={message.body} />
            </div>
          </div>
        )}
        <span className="mt-1 flex items-center gap-2 text-[0.65rem] tabular-nums text-muted-foreground">
          <span>{formatTimeOfDay(message.timestamp_ms)}</span>
          {status !== "" ? (
            <span
              className={cn(
                "uppercase",
                failed === true && "text-destructive",
              )}
              aria-label={`status: ${message.status}`}
            >
              {status}
            </span>
          ) : null}
          {reasonShort !== null ? (
            <span
              className="text-destructive max-w-[14rem] truncate"
              title={reason ?? undefined}
            >
              {reasonShort}
            </span>
          ) : null}
          {reason !== null ? (
            <button
              type="button"
              onClick={() => setDetailsOpen(true)}
              aria-label="show full error details"
              className={cn(
                "uppercase tracking-wider text-text-secondary",
                "hover:text-primary focus-visible:outline focus-visible:outline-1",
                "focus-visible:outline-ring focus-visible:outline-offset-2",
                "transition-colors duration-100 ease-linear",
              )}
            >
              [ details{reasonHasMore === true ? " …" : ""} ]
            </button>
          ) : null}
        </span>
      </div>
      {reason !== null ? (
        <Dialog open={detailsOpen} onOpenChange={setDetailsOpen}>
          <DialogContent className="max-w-xl">
            <DialogHeader>
              <DialogTitle>send failed</DialogTitle>
              <DialogDescription>
                the daemon rejected this message. full error below — copy
                and share with support if it keeps recurring.
              </DialogDescription>
            </DialogHeader>
            <pre
              className={cn(
                "font-code text-xs text-destructive whitespace-pre-wrap break-all",
                "border border-border bg-popover/40 p-3",
                "max-h-[60vh] overflow-auto",
              )}
            >
              {reason}
            </pre>
            <DialogFooter>
              <DialogClose asChild>
                <Button type="button" variant="secondary">
                  close
                </Button>
              </DialogClose>
              <Button type="button" onClick={onCopyReason}>
                copy
              </Button>
            </DialogFooter>
          </DialogContent>
        </Dialog>
      ) : null}
    </div>
  );
}
