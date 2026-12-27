function canPreload() {
  const { connection } = navigator as Navigator & {
    connection?: { saveData?: boolean; effectiveType?: string };
  };
  return !document.hidden && navigator.onLine !== false && !connection?.saveData
    && connection?.effectiveType !== "2g" && connection?.effectiveType !== "slow-2g";
}

/** Warm one tab per idle period. Explicit navigation always uses its own loader. */
export function preloadTabs(loaders: readonly (() => Promise<unknown>)[]) {
  let index = 0;
  let stopped = false;
  let cancelPending: (() => void) | undefined;

  async function loadNext() {
    cancelPending = undefined;
    if (stopped || !canPreload()) return;
    try {
      await loaders[index++]();
    } catch {
      // A speculative import failure must not reject outside React.
    }
    schedule();
  }

  function schedule() {
    if (stopped || index >= loaders.length || !canPreload()) return;
    if (typeof window.requestIdleCallback === "function") {
      const id = window.requestIdleCallback(loadNext);
      cancelPending = () => window.cancelIdleCallback(id);
    } else {
      const id = window.setTimeout(loadNext, 600);
      cancelPending = () => window.clearTimeout(id);
    }
  }

  schedule();
  return () => {
    stopped = true;
    cancelPending?.();
  };
}
