import { flushSync } from "react-dom";

// No permanent canvas, page clones, or frame callbacks. Keep bursts independent
// of the checklist row, which can disappear on the same React commit.
export const lowMemory = typeof navigator !== "undefined" &&
  ((navigator as Navigator & { deviceMemory?: number }).deviceMemory ?? 8) <= 4;
const quiet = () => lowMemory || document.hidden || matchMedia("(prefers-reduced-motion: reduce)").matches;

export function completeBurst(button: HTMLElement) {
  if (quiet() || !button.isConnected) return;
  const rect = button.getBoundingClientRect();
  if (!rect.width || rect.bottom < 0 || rect.top > innerHeight) return;
  const origin = document.createElement("span");
  origin.className = "completion-burst";
  origin.setAttribute("aria-hidden", "true");
  origin.style.left = `${rect.left + rect.width / 2}px`;
  origin.style.top = `${rect.top + rect.height / 2}px`;
  // The radial paths share the same lift, with a slightly staggered finish.
  for (let i = 0; i < 9; i++) {
    const angle = (i / 9) * Math.PI * 2;
    const radius = 21 + ((i * 5) % 11);
    const spark = document.createElement("i");
    spark.style.setProperty("--x", `${Math.cos(angle) * radius}px`);
    spark.style.setProperty("--y", `${Math.sin(angle) * radius - 9}px`);
    spark.style.animationDelay = `${(i % 3) * 18}ms`;
    origin.append(spark);
  }
  const active = document.querySelectorAll(".completion-burst");
  if (active.length >= 2) active[0].remove();
  document.body.append(origin);
  window.setTimeout(() => origin.remove(), 520);
}

let activeMirror: ViewTransition | undefined;

/** Only a deliberate theme/palette change captures a pair of viewport images.
 * New selections win even if a previous snapshot is still pending. */
export function mirrorChange(change: () => void) {
  if (!document.startViewTransition || quiet() || innerWidth * innerHeight * devicePixelRatio ** 2 > 5_000_000) {
    change();
    return;
  }
  activeMirror?.skipTransition();
  const root = document.documentElement;
  root.classList.add("theme-mirror");
  let next: ViewTransition;
  try {
    next = document.startViewTransition(() => flushSync(change));
  } catch {
    root.classList.remove("theme-mirror");
    change();
    return;
  }
  activeMirror = next;
  const clear = () => {
    if (next !== activeMirror) return;
    activeMirror = undefined;
    root.classList.remove("theme-mirror");
  };
  void next.ready.catch(() => {}); // Interrupted captures skip only the animation.
  void next.finished.then(clear, clear);
}
