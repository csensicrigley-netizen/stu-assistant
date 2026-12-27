import { useId } from "react";
import { motion } from "motion/react";
import { PILL } from "../lib/motion";
import { haptic } from "../lib/haptics";

/** Follow the focused button, even if a theme snapshot is still pending. */
export function onRadioKey(e: React.KeyboardEvent<HTMLDivElement>) {
  if (e.altKey || e.metaKey || e.ctrlKey || e.defaultPrevented) return;
  const radios = Array.from(e.currentTarget.querySelectorAll<HTMLButtonElement>('button[role="radio"]:enabled'));
  const i = radios.indexOf(e.target as HTMLButtonElement);
  if (i < 0) return;
  const next = e.key === "ArrowRight" || e.key === "ArrowDown" ? (i + 1) % radios.length
    : e.key === "ArrowLeft" || e.key === "ArrowUp" ? (i - 1 + radios.length) % radios.length
    : e.key === "Home" ? 0 : e.key === "End" ? radios.length - 1 : -1;
  if (next < 0) return;
  e.preventDefault();
  if (next === i) return;
  haptic("selection");
  radios[next].focus();
  radios[next].click();
}

/**
 * A segmented control. It switches a view in place, so it is a radio group,
 * not a tab list: arrow keys move, the pill follows with a spring.
 *
 * 药丸用的是共享布局动画（layoutId + PILL），和底栏、导入步骤条同一档参数 ——
 * 全站"选中态在动"这件事只有一种手感。
 */
export function Segmented<T extends string>({
  value,
  options,
  onChange,
  label,
}: {
  value: T;
  options: { key: T; label: string; badge?: number }[];
  onChange: (key: T) => void;
  label: string;
}) {
  const group = useId();
  return (
    <div className="seg" role="radiogroup" aria-label={label} onKeyDown={onRadioKey}>
      {options.map((o) => {
        const on = o.key === value;
        return (
          <button
            key={o.key}
            type="button"
            role="radio"
            aria-checked={on}
            tabIndex={on ? 0 : -1}
            className={`seg__btn${on ? " is-on" : ""}`}
            onClick={() => onChange(o.key)}
          >
            {on && <motion.span className="seg__pill" layoutId={`seg-${group}`} transition={PILL} />}
            <span className="seg__label">
              {o.label}
              {o.badge ? <span className="seg__badge">{o.badge}</span> : null}
            </span>
          </button>
        );
      })}
    </div>
  );
}
