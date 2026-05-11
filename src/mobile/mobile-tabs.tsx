/**
 * Mobile tab IA.
 *
 * Four primary tabs: Mesh · Messages · Settings · More. The first three
 * map directly to a single screen each; "More" opens a bottom sheet
 * listing the secondary screens (Peers, Routing, Mesh privacy, Gateway,
 * Logs, About). Tapping any item navigates and closes the sheet.
 *
 * Tap routes through `requestActive` so the dirty-section discard
 * dialog still gates navigation, matching the desktop sidebar.
 *
 * The "More" button is highlighted when the active screen is one of
 * the secondary entries — so the user always sees where they are.
 */

import { useState } from "react";

import { useActiveScreen, type ActiveScreenId } from "@/hooks/use-active-screen";
import { requestActive } from "@/hooks/use-gated-navigation";
import { cn } from "@/lib/utils";
import {
  Sheet,
  SheetContent,
  SheetTitle,
} from "@/components/ui/sheet";

interface TabSpec {
  /** Screen the tap navigates to. */
  id: ActiveScreenId;
  /** Display label. */
  label: string;
  /** Active-state predicate. Lets a tab claim the highlight even when
   *  the active id differs (e.g. "Mesh" stays lit on the Dashboard
   *  screen, "More" lights up on any secondary screen). */
  isActive: (active: ActiveScreenId) => boolean;
}

interface MoreItem {
  id: ActiveScreenId;
  label: string;
}

/** Secondary screens reachable through the "More" sheet. */
const MORE_ITEMS: readonly MoreItem[] = [
  { id: "dashboard", label: "Peers" },
  { id: "routing", label: "Routing" },
  { id: "mesh", label: "Mesh privacy" },
  { id: "gateway", label: "Gateway" },
  { id: "logs", label: "Logs" },
  { id: "about", label: "About" },
];

const SECONDARY_IDS: ReadonlySet<ActiveScreenId> = new Set(
  MORE_ITEMS.map((m) => m.id).filter((id) => id !== "dashboard"),
);

export function MobileTabs() {
  const { active, setActive } = useActiveScreen();
  const [moreOpen, setMoreOpen] = useState(false);

  const tabs: readonly TabSpec[] = [
    {
      id: "dashboard",
      label: "Mesh",
      isActive: (a) => a === "dashboard",
    },
    {
      id: "messages",
      label: "Messages",
      isActive: (a) => a === "messages",
    },
    {
      id: "settings",
      label: "Settings",
      isActive: (a) => a === "settings",
    },
  ];

  const moreActive = SECONDARY_IDS.has(active);

  const navigate = (id: ActiveScreenId) => {
    setMoreOpen(false);
    requestActive(id, setActive);
  };

  return (
    <>
      <nav
        aria-label="primary"
        className="flex h-14 shrink-0 items-stretch border-t border-border bg-background"
      >
        {tabs.map((t) => (
          <button
            key={t.label}
            type="button"
            onClick={() => navigate(t.id)}
            className={cn(
              "flex-1 text-xs font-mono uppercase tracking-wide",
              "border-r border-border",
              t.isActive(active)
                ? "text-foreground bg-muted"
                : "text-muted-foreground hover:text-foreground",
            )}
          >
            {t.label}
          </button>
        ))}
        <button
          type="button"
          aria-label="more"
          aria-haspopup="menu"
          aria-expanded={moreOpen}
          onClick={() => setMoreOpen(true)}
          className={cn(
            "flex-1 text-xs font-mono uppercase tracking-wide",
            moreActive || moreOpen
              ? "text-foreground bg-muted"
              : "text-muted-foreground hover:text-foreground",
          )}
        >
          More
        </button>
      </nav>

      <Sheet open={moreOpen} onOpenChange={setMoreOpen}>
        {/* `max-h-[85vh]` + scrollable list so the last entry isn't
            clipped under the bottom-nav on shorter phones. Default
            shadcn SheetContent has no height bound and pushes content
            past the viewport when it doesn't fit. */}
        <SheetContent
          side="bottom"
          className="max-h-[85vh] flex flex-col"
        >
          <SheetTitle>More</SheetTitle>
          <ul className="flex flex-col overflow-y-auto min-h-0 -mx-6 px-6 pb-[env(safe-area-inset-bottom)]">
            {MORE_ITEMS.map((m) => {
              const isActive = active === m.id;
              return (
                <li key={m.label}>
                  <button
                    type="button"
                    onClick={() => navigate(m.id)}
                    className={cn(
                      "w-full text-left font-mono text-sm uppercase tracking-wide",
                      "py-3 border-b border-border last:border-b-0",
                      isActive
                        ? "text-foreground"
                        : "text-muted-foreground hover:text-foreground",
                    )}
                  >
                    {m.label}
                  </button>
                </li>
              );
            })}
          </ul>
        </SheetContent>
      </Sheet>
    </>
  );
}
