import { useLayoutEffect, useRef, useState } from "react";
import { IS_NATIVE } from "../lib/api";
import { APP_VERSION_NAME, apkHref } from "../lib/version";
import { Icon } from "./Icon";
import { LandingGallery } from "./LandingGallery";
import { LandingHeroWindow } from "./LandingHeroWindow";
import { Logo } from "./Logo";

const SITE_COLOR = "#050609";
const links = [
  ["features", "功能"],
  ["theming", "外观"],
  ["privacy", "隐私"],
  ["download", "下载"],
];

function useLandingChrome() {
  useLayoutEffect(() => {
    const meta = document.querySelector<HTMLMetaElement>('meta[name="theme-color"]');
    if (!meta) return;
    // useTheme may change the user's palette while the landing page is open.
    let saved = meta.content;
    const observer = new MutationObserver(() => {
      if (meta.content === SITE_COLOR) return;
      saved = meta.content;
      meta.content = SITE_COLOR;
    });
    meta.content = SITE_COLOR;
    observer.observe(meta, { attributes: true, attributeFilter: ["content"] });
    return () => {
      observer.disconnect();
      if (meta.content === SITE_COLOR) meta.content = saved;
    };
  }, []);
}

type Actions = { onStart: () => void; onPreview?: () => void };

function Download({ onStart, onPreview }: Actions) {
  return (
    <div className="ld-actions">
      {IS_NATIVE ? (
        <button type="button" className="ld-button ld-primary" onClick={onStart}>开始使用</button>
      ) : (
        <a className="ld-button ld-primary" href={apkHref("/download/stu-assistant.apk")}>
          <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.9" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <path d="M12 3v12m-5-5 5 5 5-5M4 15v3a3 3 0 0 0 3 3h10a3 3 0 0 0 3-3v-3"/>
          </svg>
          下载 Android 版
        </a>
      )}
      {onPreview && (
        <button type="button" className="ld-button ld-secondary" onClick={onPreview}>
          <svg width="19" height="19" viewBox="0 0 24 24" fill="none" aria-hidden="true">
            <circle cx="12" cy="12" r="9.6" stroke="currentColor" strokeWidth="1.65"/>
            <path d="M9.8 8.9q0-1.1 1-.55l5 3q.88.65 0 1.3l-5 3q-1 .55-1-.55Z" fill="currentColor"/>
          </svg>
          免登录体验
        </button>
      )}
    </div>
  );
}

export function Landing({ onStart, onPreview }: Actions) {
  useLandingChrome();
  const qr = useRef<HTMLDialogElement>(null);
  const menuButton = useRef<HTMLButtonElement>(null);
  const [open, setOpen] = useState(false);
  function showFeedback() {
    if (open) menuButton.current?.focus();
    setOpen(false);
    qr.current?.showModal();
  }
  function enter(action: () => void) {
    // Never carry the footer scroll offset into the form or preview.
    window.scrollTo({ top: 0, behavior: "instant" });
    if (links.some(([id]) => location.hash === "#" + id) || location.hash === "#top") {
      history.replaceState(history.state, "", location.pathname + location.search);
    }
    action();
  }
  const start = () => enter(onStart);
  const preview = onPreview && (() => enter(onPreview));

  return (
    <div className="ld" id="top">
      <header className="ld-header" onKeyDown={(e) => {
        if (open && e.key === "Escape") {
          setOpen(false);
          menuButton.current?.focus();
        }
      }} onBlur={(e) => {
        if (!e.currentTarget.contains(e.relatedTarget)) setOpen(false);
      }}>
        <nav className="ld-wrap ld-nav" aria-label="官网导航">
          <a className="ld-brand" href="#top" onClick={() => setOpen(false)}>
            <Logo size={32} tone="light" />STU 助手
          </a>
          <button className="ld-menu-button" type="button" ref={menuButton} aria-controls="ld-links"
            aria-expanded={open} aria-label={open ? "收起导航" : "展开导航"} onClick={() => setOpen(!open)}>
            <Icon name={open ? "close" : "more"} size={23} />
          </button>
          <div className="ld-links" id="ld-links" data-open={open}>
            {links.map(([id, label]) => (
              <a key={id} href={"#" + id} onClick={() => setOpen(false)}>{label}</a>
            ))}
            <button type="button" onClick={showFeedback}>反馈群</button>
          </div>
          <button className="ld-start" type="button" onClick={start}>
            开始使用 <Icon name="arrow-right" size={16} strokeWidth={2} />
          </button>
        </nav>
      </header>
      <main>
        <section className="ld-hero ld-wrap" aria-labelledby="ld-title">
          <div className="ld-intro">
            <h1 className="ld-display" id="ld-title">STU 助手</h1>
            <p className="ld-headline">汕大的一天，一目了然。</p>
            <p className="ld-summary">下一节课在哪，哪份作业今晚交，<br />校门口的公交还有几站到。</p>
            <Download onStart={start} onPreview={preview} />
            <div className="ld-platform">
              <span>v{APP_VERSION_NAME}</span>
              <span>Android 免注册</span>
              <button type="button" onClick={start}>打开网页版 <Icon name="external" size={14} /></button>
            </div>
          </div>
          <LandingHeroWindow />
          <a className="ld-explore" href="#features">探索功能 <Icon name="chevron-down" size={18} /></a>
        </section>
        <LandingGallery />
        <section id="download" className="ld-wrap ld-end" aria-labelledby="ld-download-title">
          <Logo size={82} tone="light" />
          <h2 id="ld-download-title">看看今天的课表。</h2>
          <p>Android 手机可直接安装，iPhone、iPad 和电脑可用网页版。</p>
          <div className="ld-actions">
            <button type="button" className="ld-button ld-secondary" onClick={start}>打开网页版 <Icon name="arrow-right" size={18} /></button>
            {!IS_NATIVE && <a className="ld-button ld-primary" href={apkHref("/download/stu-assistant.apk")}>下载 Android 版</a>}
          </div>
          <button type="button" className="ld-feedback" onClick={showFeedback}>加入校园反馈群 <Icon name="chevron-right" size={16} /></button>
        </section>
      </main>
      <footer className="ld-wrap ld-footer">
        <div>
          <a className="ld-brand" href="#top"><Logo size={25} tone="light" /> STU 助手</a>
          <span>v{APP_VERSION_NAME}</span>
          <a href="https://jwc.stu.edu.cn/info/1080/1939.htm" target="_blank" rel="noopener noreferrer">课堂作息时间表</a>
          <a href="https://jwc.stu.edu.cn/info/1080/3307.htm" target="_blank" rel="noopener noreferrer">2026–2027 教学校历</a>
          <a href="https://github.com/csensicrigley-netizen/stu-assistant" target="_blank" rel="noopener noreferrer">GitHub</a>
          <a href="https://github.com/0error0warning/stu-mcp" target="_blank" rel="noopener noreferrer">stu-mcp (MIT)</a>
        </div>
        <p>个人项目，与汕头大学官方无关。课程与通知以学校原文为准。<span>联合创始人　小爱 · 大象 · FKL</span></p>
      </footer>
      <dialog className="ld-qr" ref={qr} aria-labelledby="ld-qr-title" onClick={e => {
        if (e.target === e.currentTarget) qr.current?.close();
      }}>
        <div>
          <button type="button" aria-label="关闭二维码弹窗" onClick={() => qr.current?.close()}><Icon name="close"/></button>
          <h2 id="ld-qr-title">加入校园反馈群</h2>
          <img src="./feedback-group.png" loading="lazy" width="240" height="240" alt="STU 助手反馈群二维码" />
          <p>扫码进群，反馈课表、公交和充电桩信息，或聊聊你希望增加的功能。</p>
        </div>
      </dialog>
    </div>
  );
}
