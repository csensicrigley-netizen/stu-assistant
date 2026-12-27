import { motion, useReducedMotion } from "motion/react";
import { lowMemory } from "../lib/finish";

// A single continuous outline. The narrow waist opens until the drops meet.
// All contours have the same control points, so no blur filter is needed.
const pair = "M2 12 C2 3 10 2 15 7 C18 11 18 11 21 7 C26 2 34 3 34 12 C34 21 26 22 21 17 C18 13 18 13 15 17 C10 22 2 21 2 12Z";
const fuse = "M4 12 C4 5 10 3 15 4 C17 4.5 19 4.5 21 4 C26 3 32 5 32 12 C32 19 26 21 21 20 C19 19.5 17 19.5 15 20 C10 21 4 19 4 12Z";
const drop = "M8 12 C8 7 11 4 15 3 C17 2.5 19 2.5 21 3 C25 4 28 7 28 12 C28 17 25 20 21 21 C19 21.5 17 21.5 15 21 C11 20 8 17 8 12Z";

export function LiquidMark({ busy = false }: { busy?: boolean }) {
  const still = useReducedMotion() || lowMemory;
  return (
    <svg className="liquid-mark" width="26" height="18" viewBox="0 0 36 24" aria-hidden="true">
      <motion.path
        fill="currentColor"
        initial={still ? false : { d: pair }}
        animate={{ d: still ? drop : [pair, fuse, drop] }}
        transition={still ? { duration: 0 } : {
          duration: busy ? 0.84 : 0.54, times: [0, 0.58, 1],
          ease: "easeInOut", repeat: busy ? Infinity : 0, repeatType: "reverse",
        }}
      />
    </svg>
  );
}
