import { useRef } from "react";
import { haptic } from "./haptics";

interface HorizontalSwipeOptions {
  canSwipePrevious?: boolean;
  canSwipeNext?: boolean;
  onSwipePrevious: () => void;
  onSwipeNext: () => void;
}

/**
 * Ergonomic touch/pointer horizontal swipe handler for mobile browsers & PWAs.
 * Ignores gestures originating inside horizontal scrollers, inputs, or range sliders,
 * and angle-locks strictly (`|dx| > |dy| * 1.4`) so vertical page scroll stays effortless.
 */
export function useHorizontalSwipe({
  canSwipePrevious = true,
  canSwipeNext = true,
  onSwipePrevious,
  onSwipeNext,
}: HorizontalSwipeOptions) {
  const track = useRef<{
    id: number;
    startX: number;
    startY: number;
    startTime: number;
    locked: boolean;
    rejected: boolean;
  } | null>(null);
  const swipedPointer = useRef<number | null>(null);

  return {
    onPointerDown: (e: React.PointerEvent<HTMLElement>) => {
      if (!e.isPrimary || e.button !== 0) return;
      swipedPointer.current = null;
      track.current = null;
      const target = e.target as HTMLElement | null;
      if (
        target?.closest(
          'input, textarea, select, [role="slider"], .chips--scroll, [data-no-swipe="true"]',
        )
      ) {
        return;
      }
      track.current = {
        id: e.pointerId,
        startX: e.clientX,
        startY: e.clientY,
        startTime: performance.now(),
        locked: false,
        rejected: false,
      };
    },
    onPointerMove: (e: React.PointerEvent<HTMLElement>) => {
      const state = track.current;
      if (!state || state.id !== e.pointerId || state.rejected) return;
      const dx = e.clientX - state.startX;
      const dy = e.clientY - state.startY;
      if (!state.locked) {
        if (Math.abs(dy) > 10 && Math.abs(dy) >= Math.abs(dx) * 0.85) {
          state.rejected = true;
          return;
        }
        if (Math.abs(dx) > 14 && Math.abs(dx) > Math.abs(dy) * 1.4) {
          state.locked = true;
        }
      }
    },
    onPointerUp: (e: React.PointerEvent<HTMLElement>) => {
      const state = track.current;
      if (!state || state.id !== e.pointerId) return;
      track.current = null;
      if (state.rejected || !state.locked) return;
      const dx = e.clientX - state.startX;
      const dt = Math.max(1, performance.now() - state.startTime);
      const vx = (dx / dt) * 1000; // px/s
      const previous = canSwipePrevious && (dx > 54 || (dx > 22 && vx > 460));
      const next = canSwipeNext && (dx < -54 || (dx < -22 && vx < -460));
      if (!previous && !next) return;
      swipedPointer.current = state.id;
      haptic("selection");
      if (previous) onSwipePrevious();
      else onSwipeNext();
    },
    onPointerCancel: (e: React.PointerEvent<HTMLElement>) => {
      if (track.current?.id === e.pointerId) track.current = null;
      if (swipedPointer.current === e.pointerId) swipedPointer.current = null;
    },
    // Touch browsers can synthesize a click on the original link/button after
    // pointerup. Consume only that click. Keyboard and assistive clicks use detail 0.
    onClickCapture: (e: React.MouseEvent<HTMLElement>) => {
      if (swipedPointer.current === null || e.detail === 0) return;
      const click = e.nativeEvent;
      if ("pointerId" in click && click.pointerId !== swipedPointer.current) return;
      swipedPointer.current = null;
      e.preventDefault();
      e.stopPropagation();
    },
  };
}
