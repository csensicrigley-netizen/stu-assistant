import { useRef, useState } from "react";
import { animate, motion, useMotionValue, useReducedMotion } from "motion/react";
import { PILL, STEP_IN } from "../lib/motion";
import { BIG_SECTIONS } from "../lib/sections";
import { Icon } from "./Icon";
import { onRadioKey } from "./Segmented";
import orbit from "../assets/meridian.webp";
import "../styles/landing-showcase.css";

const modes = [
  { label: "今天", icon: "today" },
  { label: "课表", icon: "week" },
  { label: "校园", icon: "campus" },
] as const;

const lessons = [BIG_SECTIONS[1], BIG_SECTIONS[2]];

function Today() {
  return <>
    <div className="ld-device-heading"><b>今天</b><span>11 月 3 日　周二</span></div>
    <div className="ld-scene">
      <span><Icon name="clock" size={15} />19 分钟后上课</span>
      <strong>数据结构与算法</strong>
      <span><Icon name="pin" size={16} />致知楼 C304</span>
      <span>{lessons[0].start} – {lessons[0].end}</span>
    </div>
    <div className="ld-device-label">接下来</div>
    <div className="ld-device-row">
      <Icon name="book" /><div>概率论与数理统计<small>明理楼 A305</small></div><span>{lessons[1].start}</span>
    </div>
    <div className="ld-device-row">
      <Icon name="items" /><div>二叉树遍历实验<small>MySTU 作业</small></div><span>23:59</span>
    </div>
  </>;
}

function Week() {
  return <>
    <div className="ld-device-heading"><b>课表</b><span>11 月 2 日 – 8 日</span></div>
    <div className="ld-mini-week">
      {["一","二","三","四","五"].map((day,i) => <span key={day} data-current={i===1}>{day}<b>{i+2}</b></span>)}
      {["微积分","","","算法","","","算法","交互","信息可视化","数据库","英语","概率论","","前端","","","","设计史","",""].map((title,i) =>
        <div key={i} data-color={title && i % 4}>{title}</div>
      )}
    </div>
  </>;
}

function Campus() {
  return <>
    <div className="ld-device-heading"><b>校园</b><span>桑浦山校区</span></div>
    <div className="ld-scene">
      <span><Icon name="bus" size={17} />汕大正门站</span>
      <strong>39 路</strong>
      <span>开往东厦客运站</span>
      <span>还有 2 站 · 约 4 分钟</span>
    </div>
    <div className="ld-device-label">校园服务</div>
    <div className="ld-device-row"><Icon name="bolt"/><div>充电桩<small>思源书院</small></div><span>6 口空闲</span></div>
    <div className="ld-device-row"><Icon name="book"/><div>图书馆<small>桑浦山校区</small></div><span>开放中</span></div>
  </>;
}

function Status() {
  return (
    <div className="ld-status" aria-hidden="true">
      <span>9:41</span><i/>
      <svg width="55" height="13" viewBox="0 0 55 13" fill="currentColor">
        <path d="M0 8h2.4v3H0zm3.6-2h2.4v5H3.6zm3.6-2h2.4v7H7.2zm3.6-2h2.4v9h-2.4z"/>
        <path d="M17 4.2a10.3 10.3 0 0 1 14.4 0l-1.7 1.7a8 8 0 0 0-11 0zm2.6 2.7a6.4 6.4 0 0 1 9.2 0l-1.6 1.6a4.3 4.3 0 0 0-6 0zm2.5 2.6a3 3 0 0 1 4.2 0l-2.1 2.1z"/>
        <rect x="35" y="2" rx="2" width="17" height="9" fill="none" stroke="currentColor"/>
        <rect x="36.5" y="3.5" width="14" height="6" rx="1"/><path d="M53 5h1.5v3H53z"/>
      </svg>
    </div>
  );
}

export function LandingHeroWindow() {
  const [active, setActive] = useState(0);
  const reduced = useReducedMotion();
  const offset = useMotionValue(0);
  const drag = useRef<{ id: number; x: number; y: number; width: number; base: number; time: number; locked: boolean } | null>(null);
  function select(index: number, velocity = 0) {
    drag.current = null;
    const next = Math.max(0, Math.min(modes.length - 1, index));
    setActive(next);
    // The track is one viewport wide. A fractional displacement survives resizing.
    if (reduced) offset.jump(-100 * next);
    else animate(offset, -100 * next, { ...STEP_IN, velocity });
  }

  return (
    <div className="ld-stage">
      <img src={orbit} className="ld-orbit" width="1920" height="1540" alt="" fetchPriority="high" />
      <div className="ld-device" role="group" aria-label="STU 助手交互预览，内容为示例">
        <div className="ld-screen">
          <Status />
          <div className="ld-slider"
            onPointerDown={e => {
              if (!e.isPrimary || e.button !== 0) return;
              e.currentTarget.setPointerCapture(e.pointerId);
              drag.current = { id: e.pointerId, x: e.clientX, y: e.clientY, width: e.currentTarget.clientWidth,
                time: e.timeStamp, base: offset.get(), locked: false };
            }}
            onPointerMove={e => {
              const d = drag.current;
              if (!d || d.id !== e.pointerId) return;
              const dx = e.clientX - d.x;
              if (!d.locked) {
                const dy = Math.abs(e.clientY - d.y);
                if (dy > 7 && dy > Math.abs(dx) * .8) { drag.current = null; return; }
                if (Math.abs(dx) < 7) return;
                d.locked = true;
                d.base = offset.get();
                offset.stop();
              }
              const pos = d.base + dx / d.width * 100;
              const bound = Math.min(0, Math.max(-200, pos));
              if (!reduced) offset.set(bound + (pos - bound) * .16);
            }}
            onPointerUp={e => {
              const d = drag.current;
              if (!d || d.id !== e.pointerId) return;
              drag.current = null;
              if (!d.locked) return;
              const dx = e.clientX - d.x;
              const speed = dx / Math.max(1, e.timeStamp - d.time);
              const flick = Math.abs(dx) > 18 && Math.abs(speed) > .42;
              select(active - (Math.abs(dx) > d.width * .23 || flick ? Math.sign(dx) : 0), offset.getVelocity());
            }}
            onLostPointerCapture={e => { if (drag.current?.id === e.pointerId) select(active); }}
          >
            <motion.div className="ld-track" style={{ x: offset }} transformTemplate={v => "translateX(" + parseFloat(String(v.x)) + "%)"}>
              {[Today, Week, Campus].map((Panel,i) => (
                <div key={modes[i].icon} aria-hidden={i !== active} className="ld-screen-content"><Panel /></div>
              ))}
            </motion.div>
          </div>
          <div className="ld-dock" role="radiogroup" aria-label="切换示例页面" onKeyDown={onRadioKey}>
            {modes.map(({label,icon},i) => (
              <button type="button" role="radio" key={icon} aria-checked={i===active} tabIndex={i===active ? 0 : -1}
                onClick={() => select(i)}>
                {i === active && <motion.span className="ld-marker" layoutId="ld-dock" transition={reduced ? {duration:0} : PILL} />}
                <Icon name={icon} size={19}/>{label}
              </button>
            ))}
          </div>
          <div className="ld-home-line" />
        </div>
      </div>
      <span className="ld-stage-caption">交互示例 · 左右滑动或点按底栏</span>
    </div>
  );
}
