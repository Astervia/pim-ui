/**
 * Best-effort platform detection.
 *
 * Tauri 2's `@tauri-apps/plugin-os` is not in the project deps yet, so
 * we read `navigator.userAgent`. The Rust side is the source of truth
 * for whether platform-gated capabilities (gateway role, RFCOMM raw
 * sockets, etc.) actually function — this helper is purely UI gating.
 *
 * Phase B introduces the `"android"` discriminant. Mobile builds
 * (`cargo tauri android dev/build`) load the same React bundle as
 * desktop; this function lets `App.tsx` choose between `<AppShell />`
 * and `<MobileApp />` at runtime.
 */
export type Platform = "linux" | "macos" | "windows" | "android" | "ios" | "unknown";

export function detectPlatform(): Platform {
  if (typeof navigator === "undefined") return "unknown";
  const ua = navigator.userAgent.toLowerCase();
  if (ua.includes("android")) return "android";
  if (ua.includes("iphone") || ua.includes("ipad")) return "ios";
  if (ua.includes("linux")) return "linux";
  if (ua.includes("mac")) return "macos";
  if (ua.includes("win")) return "windows";
  return "unknown";
}

export function isMobile(p: Platform = detectPlatform()): boolean {
  return p === "android" || p === "ios";
}

export function isDesktop(p: Platform = detectPlatform()): boolean {
  return p === "linux" || p === "macos" || p === "windows";
}
