/**
 * Mobile tab IA — REQUIREMENTS MOBILE-04.
 *
 * Four tabs: Mesh / Peers / Routes / Settings. Each maps to one of the
 * existing desktop screens, with the mobile shell forcing a
 * single-column phone layout via Tailwind defaults (no sidebar).
 *
 * The bottom-tab bar is a fixed-height row at the bottom of the
 * viewport — Android is happiest with persistent navigation in the
 * gesture-area gutter. Tapping a tab updates the active screen via
 * the same atom the desktop sidebar writes (`use-active-screen`),
 * so any cross-tab state already on the desktop carries to mobile
 * unmodified.
 */

import { useActiveScreen, type ActiveScreenId } from "@/hooks/use-active-screen";
import { requestActive } from "@/hooks/use-gated-navigation";
import { cn } from "@/lib/utils";

interface TabSpec {
  id: ActiveScreenId;
  label: string;
}

const TABS: readonly TabSpec[] = [
  { id: "dashboard", label: "Mesh" },
  // "peers" no longer has a dedicated screen on desktop — Dashboard
  // owns the peer list. Mobile follows the same rule but exposes a
  // direct shortcut so users with a phone-shaped mental model still
  // see "Peers" in the tab bar; we route it to the Dashboard tab.
  { id: "dashboard", label: "Peers" },
  { id: "routing", label: "Routes" },
  { id: "settings", label: "Settings" },
];

export function MobileTabs() {
  const { active, setActive } = useActiveScreen();
  return (
    <nav
      aria-label="primary"
      className="flex h-14 shrink-0 items-stretch border-t border-border bg-background"
    >
      {TABS.map((t, i) => (
        <button
          key={`${t.id}-${i}`}
          type="button"
          onClick={() => requestActive(t.id, setActive)}
          className={cn(
            "flex-1 text-xs font-mono uppercase tracking-wide",
            "border-r border-border last:border-r-0",
            active === t.id
              ? "text-foreground bg-muted"
              : "text-muted-foreground hover:text-foreground",
          )}
        >
          {t.label}
        </button>
      ))}
    </nav>
  );
}
