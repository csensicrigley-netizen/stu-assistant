import type { ReactNode } from "react";
import { motion } from "motion/react";
import { LiquidMark } from "./LiquidMark";
import { useShell, useStore } from "../lib/store";
import { agoText, useNow } from "../lib/clock";
import { Icon } from "./Icon";

/**
 * 进场编排只有一个出口：lib/motion.ts 的 rise()。
 * 这里原来还留着一份自己的实现（y:10 / i*0.04），跟 motion.ts 那份不一致，
 * 页面上就出现了两种"落位手感"。现在统一重导出，谁 import 都拿到同一套。
 */
export { rise } from "../lib/motion";

export function PageHead({
  eyebrow,
  title,
  sub,
  aside,
}: {
  eyebrow?: ReactNode;
  title: ReactNode;
  sub?: ReactNode;
  aside?: ReactNode;
}) {
  return (
    <header className="head">
      <div className="head__row">
        <div className="head__text">
          {eyebrow && <p className="head__eyebrow">{eyebrow}</p>}
          <h1 className="head__title">{title}</h1>
        </div>
        {aside && <div className="head__aside">{aside}</div>}
      </div>
      {sub && <p className="head__sub">{sub}</p>}
    </header>
  );
}

export function Section({
  title,
  action,
  children,
  id,
  note,
}: {
  title: ReactNode;
  action?: { label: string; onClick: () => void };
  children: ReactNode;
  id?: string;
  note?: ReactNode;
}) {
  return (
    <section className="sec" id={id} aria-labelledby={id ? `${id}-h` : undefined}>
      <div className="sec__head">
        <h2 className="sec__title" id={id ? `${id}-h` : undefined}>
          {title}
        </h2>
        {note && <span className="sec__note">{note}</span>}
        {action && (
          <button type="button" className="link-btn" onClick={action.onClick}>
            {action.label}
          </button>
        )}
      </div>
      {children}
    </section>
  );
}

/**
 * Which data the screen is showing, always visible. It is also the refresh
 * control: tap to sync (signed in) or to connect an account (sample data).
 */
export function ModePill() {
  const { mode, sample, syncedAt, loading, syncing, refresh } = useStore();
  const { connect, exitPreview } = useShell();
  const now = useNow(60_000);
  const busy = syncing || loading;
  if (sample && !busy) {
    return (
      <span className="mode-pills">
        {mode === "preview" && exitPreview && (
          <button
            type="button"
            className="pill-btn mode-pills__home"
            onClick={exitPreview}
            aria-label="退出示例预览并返回主页"
          >
            <span className="pill pill--home">
              <Icon name="chevron-left" size={14} strokeWidth={2.2} />
              主页
            </span>
          </button>
        )}
        <button type="button" className="pill-btn" onClick={connect} aria-label="当前是示例数据，点按连接校园账号">
          <span className="pill pill--sample">
            <span className="pill__dot" aria-hidden="true" />
            示例数据
            <Icon name="chevron-right" size={14} strokeWidth={2.2} />
          </span>
        </button>
      </span>
    );
  }
  const age = syncedAt ? agoText(syncedAt, now.ms) : null;
  const label = syncing ? "同步中" : loading ? "读取中" : mode === "cached"
    ? (age ? `离线 · ${age}` : "未连接")
    : (age ? `${age}同步` : "立即同步");
  const kind = busy ? "busy" : mode === "cached" ? "stale" : "live";
  return (
    <button type="button" className="pill-btn sync-island" disabled={busy}
      onClick={() => void refresh("force")} aria-label={busy ? label : `${label}，点按同步`}>
      <motion.span className={`pill pill--${kind}`} layout layoutDependency={label}
        style={{ borderRadius: 40 }} transition={{ type: "spring", stiffness: 395, damping: 30, mass: 0.74 }}>
        <motion.span layout="position" className="sync-island__content" role="status">
          {busy ? <LiquidMark busy /> : <span className="pill__dot" aria-hidden="true" />}
          {label}
          {!busy && <Icon name="refresh" size={13} strokeWidth={2.2} />}
        </motion.span>
      </motion.span>
    </button>
  );
}

export function Empty({ icon, title, children }: { icon: ReactNode; title: string; children?: ReactNode }) {
  return (
    <div className="empty">
      <div className="empty__icon" aria-hidden="true">
        {icon}
      </div>
      <p className="empty__title">{title}</p>
      {children && <div className="empty__body">{children}</div>}
    </div>
  );
}

/** One-line notice at the top of a screen, e.g. an expired school session. */
export function Notice({
  tone = "warn",
  children,
  action,
}: {
  tone?: "warn" | "info";
  children: ReactNode;
  action?: { label: string; onClick: () => void };
}) {
  return (
    <div className={`notice-bar notice-bar--${tone}`} role="status">
      <Icon name={tone === "warn" ? "alert" : "info"} size={18} />
      <p>{children}</p>
      {action && (
        <button type="button" className="notice-bar__btn" onClick={action.onClick}>
          {action.label}
        </button>
      )}
    </div>
  );
}
