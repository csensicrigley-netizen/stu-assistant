import { useEffect, useRef, useState } from "react";
import { motion } from "motion/react";
import { IS_NATIVE, api, apiBase, getToken, setToken, type TodayExportTicket } from "../lib/api";
import { openTodayDeepLink, todayExportErrorText } from "../lib/today-export";
import { TodayExportSheet } from "../components/TodayExportSheet";
import { clearAllSchool } from "../lib/school";
import {
  APP_VERSION_NAME,
  apkHref,
  checkAnyUpdateStatus,
  clearSkip,
  type UpdateInfo,
} from "../lib/version";

import { forgetUser, useShell, useStore } from "../lib/store";
import { agoText } from "../lib/clock";
import { PALETTE_OPTIONS, usePalette, useTheme, type ThemePref } from "../lib/useTheme";
import { mirrorChange } from "../lib/finish";
import { SOURCE_NAME } from "../lib/records";
import { Icon } from "../components/Icon";
import { Magnetic } from "../components/Magnetic";
import { rise } from "../lib/motion";
import { Notice, PageHead, Section } from "../components/Layout";
import { onRadioKey, Segmented } from "../components/Segmented";
import { FeedbackSettings } from "../components/FeedbackSettings";

const STATE: Record<string, { label: string; tone: string }> = {
  ok: { label: "正常", tone: "ok" },
  maintenance: { label: "学校系统暂不可达", tone: "warn" },
  need_login: { label: "登录已过期", tone: "bad" },
  failed: { label: "读取失败", tone: "bad" },
  keystore: { label: "服务器密钥异常", tone: "bad" },
  running: { label: "正在同步", tone: "" },
  never: { label: "还没同步过", tone: "" },
};

const SOURCE_LABEL: Record<string, string> = {
  public: "学校官网通知",
  jw: "教务系统",
  mystu: "MySTU",
};

function hostOf(base: string): string {
  try {
    return new URL(base).host;
  } catch {
    return base;
  }
}

export function MeScreen({ onSignOut }: { onSignOut: () => void }) {
  const store = useStore();
  const { connect, go, exitPreview } = useShell();
  const { pref, choose } = useTheme();
  const { palette, choose: choosePalette } = usePalette();
  const [busy, setBusy] = useState(false);
  const busyRef = useRef(false);
  const [syncingLocal, setSyncingLocal] = useState(false);
  const syncingRef = useRef(false);

  useEffect(() => {
    clearAllSchool();
  }, []);
  const [msg, setMsg] = useState<string | null>(null);
  const [deleteErr, setDeleteErr] = useState<string | null>(null);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [exportingToday, setExportingToday] = useState(false);
  const exportingTodayRef = useRef(false);
  const [exportTodayError, setExportTodayError] = useState<string | null>(null);
  const [exportTicket, setExportTicket] = useState<TodayExportTicket | null>(null);
  const signedIn = store.mode !== "preview";
  const canExportToday =
    signedIn && Boolean(getToken()) && !store.sample && Boolean(store.timetable && store.timetable.courses.length > 0);

  const handleExportToToday = async () => {
    if (exportingTodayRef.current) return;
    exportingTodayRef.current = true;
    setExportingToday(true);
    setExportTodayError(null);
    try {
      const ticket = await api.exportToday(store.timetable?.semester || undefined);
      setExportTicket(ticket);
      openTodayDeepLink(ticket.deep_link);
    } catch (exc) {
      setExportTodayError(todayExportErrorText(exc));
    } finally {
      exportingTodayRef.current = false;
      setExportingToday(false);
    }
  };

  const sync = async () => {
    if (syncingRef.current || store.syncing) return;
    syncingRef.current = true;
    setSyncingLocal(true);
    setMsg(null);
    try {
      const ok = await store.refresh("force");
      setMsg(
        ok
          ? "同步结束，下面是每个来源这次的结果。为了不打扰学校系统，同一来源一分钟内只同步一次。"
          : "这次同步没有完成，可能是网络或学校系统暂时不可用。",
      );
    } finally {
      syncingRef.current = false;
      setSyncingLocal(false);
    }
  };

  const signOut = () => {
    if (busyRef.current) return;
    void api.logout().catch(() => undefined);
    forgetUser();
    // 退出必须连本机的校园凭据一起清。否则换个人用这台机器时，上一份
    // 校园账号密码还躺着，下一次自动续连就会拿新用户的 Bearer 去配旧账号。
    clearAllSchool();
    setToken(null);
    onSignOut();
  };

  const remove = async () => {
    if (busyRef.current) return;
    busyRef.current = true;
    setBusy(true);
    setDeleteErr(null);
    try {
      await api.deleteAccount();
      forgetUser();
      clearAllSchool();
      setToken(null);
      onSignOut();
    } catch {
      setDeleteErr("删除没有完成，请稍后再试。");
    } finally {
      busyRef.current = false;
      setBusy(false);
    }
  };

  const bound = store.me?.bound ?? [];
  const campusBound = bound.filter((s) => s === "jw" || s === "mystu");
  const hasCampusBound = campusBound.length > 0;
  const otherBound = bound.filter((s) => s !== "jw" && s !== "mystu" && s !== "public");
  const rows = (store.sources.length
    ? store.sources
    : ["public", "jw", "mystu"].map((s) => ({ source: s, state: "never", detail: "", at: null, code: null, items: 0 }))
  ).filter((s) => s.source === "public" || bound.includes(s.source));

  return (
    <>
      <PageHead eyebrow="账号 · 外观 · 关于" title="我的" />

      {!signedIn ? (
        <>
          <motion.section className="connect" {...rise(0, { y: 8 })}>
            <div className="connect__icon" aria-hidden="true">
              <Icon name="shield" size={24} />
            </div>
            <h2 className="connect__title">登录后换成你自己的课表</h2>
            <p className="connect__text">现在看到的是一份虚构示例课表和示例作业、成绩。创建账号并连接校园账号后，课表、作业、考试和成绩都会换成你的。</p>
            <button type="button" className="btn btn--primary btn--block" onClick={connect}>
              登录 / 注册
            </button>
            {exitPreview && (
              <button type="button" className="btn btn--quiet btn--block" onClick={exitPreview}>
                <Icon name="chevron-left" size={16} />
                退出示例 · 返回主页
              </button>
            )}
          </motion.section>
          <Section title="数据来源">
            <TimetableSourceActions onGo={go} />
          </Section>
        </>
      ) : (
        <>
          <motion.section className="account" {...rise(0, { y: 8 })}>
            <div className="account__avatar" aria-hidden="true">
              {(store.me?.email ?? "S").slice(0, 1).toUpperCase()}
            </div>
            <div className="account__text">
              <p className="account__name">{store.me?.email ?? "已登录"}</p>
              <p className="account__sub">
                {hasCampusBound
                  ? `已连接 ${campusBound.map((s) => SOURCE_LABEL[s] ?? s).join("、")}`
                  : store.connected
                    ? otherBound.length > 0
                      ? `已导入 ${otherBound.map((s) => SOURCE_NAME[s] ?? s).join("、")} · 未绑定本校账号`
                      : "已导入课表 · 未绑定本校账号"
                    : store.connected === false
                      ? "还没有连接校园账号"
                      : "正在读取账号信息"}
                {IS_NATIVE && apiBase() && ` · ${hostOf(apiBase())}`}
              </p>
            </div>
          </motion.section>

          {store.connected === false && (
            <motion.div {...rise(1, { y: 6 })}>
              <Magnetic pull={0.5}>
                <button type="button" className="cta" onClick={connect}>
                  <span className="cta__icon" aria-hidden="true">
                    <Icon name="shield" size={20} />
                  </span>
                  <span className="cta__text">
                    <b>连接校园账号</b>
                    <small>读取你的课表、作业、考试和成绩</small>
                  </span>
                  <Icon name="chevron-right" size={18} />
                </button>
              </Magnetic>
            </motion.div>
          )}

          {store.needsReconnect.length > 0 && (
            <Notice action={{ label: "重新连接", onClick: connect }}>
              {store.needsReconnect.map((s) => SOURCE_NAME[s] ?? s).join("、")}的学校登录已过期。为了不保存你的密码，需要重新输入一次。
            </Notice>
          )}

          <Section
            title="数据来源"
            action={{ label: store.syncing || syncingLocal ? "同步中…" : "立即同步", onClick: () => void sync() }}
            note={store.syncedAt ? `${agoText(store.syncedAt)}读取` : undefined}
          >
            {msg && (
              <p className="banner" role="status">
                {msg}
              </p>
            )}
            <ul className="card card--list">
              {rows.map((s) => {
                const st = STATE[s.state] ?? { label: s.state, tone: "" };
                return (
                  <li key={s.source} className="src-row">
                    <span className={`src-row__dot src-row__dot--${st.tone}`} aria-hidden="true" />
                    <span className="src-row__name">{SOURCE_LABEL[s.source] ?? SOURCE_NAME[s.source] ?? s.source}</span>
                    <span className="src-row__state">
                      {st.label}
                      {s.at ? <small> · {agoText(s.at * 1000)}</small> : null}
                    </span>
                  </li>
                );
              })}
            </ul>
            {store.connected && (
              <button type="button" className="download download--button" onClick={connect}>
                <span className="download__icon" aria-hidden="true">
                  <Icon name={hasCampusBound ? "refresh" : "shield"} size={20} />
                </span>
                <span className="download__text">
                  <b>{hasCampusBound ? "重新连接校园账号" : "连接校园账号"}</b>
                  <small>
                    {hasCampusBound
                      ? "网页版不保存学校密码；教务或 MySTU 会话过期时，重新登录一次就能继续同步。"
                      : "连接本部教务与 MySTU，自动同步课表、作业、考试和成绩。"}
                  </small>
                </span>
                <Icon name="arrow-right" size={18} />
              </button>
            )}
            <TimetableSourceActions onGo={go} />
            {canExportToday && (
              <button
                type="button"
                className="cta today-export-cta"
                disabled={exportingToday}
                onClick={() => void handleExportToToday()}
              >
                <span className="cta__icon" aria-hidden="true">
                  <Icon name="external" size={20} />
                </span>
                <span className="cta__text">
                  <b>{exportingToday ? "正在生成 today 导入码…" : "导入到 today"}</b>
                  <small>一键同步当前课表到 today 安排表（支持本部、医学院与手动课表）</small>
                </span>
                <Icon name="chevron-right" size={18} />
              </button>
            )}
            {exportTodayError && !exportTicket && (
              <p className="field__error" role="alert">
                {exportTodayError}
              </p>
            )}
          </Section>
        </>
      )}

      <Section title="外观">
        <div className="card card--pad stack-4">
          <div className="stack-2">
            <p className="field__label">主题</p>
            <Segmented<ThemePref>
              label="外观"
              value={pref}
              onChange={(next) => { if (next !== pref) mirrorChange(() => choose(next)); }}
              options={[
                { key: "system", label: "跟随系统" },
                { key: "light", label: "浅色" },
                { key: "dark", label: "深色" },
              ]}
            />
          </div>
          <div className="stack-2">
            <p className="field__label">校园色系</p>
            <div className="palette-grid" role="radiogroup" aria-label="校园色系" onKeyDown={onRadioKey}>
              {PALETTE_OPTIONS.map((item) => {
                const active = palette === item.key;
                return (
                  <button
                    key={item.key}
                    type="button"
                    role="radio"
                    tabIndex={active ? 0 : -1}
                    aria-checked={active}
                    className={`palette-card${active ? " is-on" : ""}`}
                    onClick={() => { if (!active) mirrorChange(() => choosePalette(item.key)); }}
                  >
                    <span
                      className="palette-swatch"
                      style={{ background: item.swatchPaper }}
                      aria-hidden="true"
                    >
                      <span className="palette-swatch__dot" style={{ background: item.swatchBrand }} />
                      <span className="palette-swatch__dot palette-swatch__dot--sm" style={{ background: item.swatchAccent }} />
                    </span>
                    <span className="palette-card__meta">
                      <b>{item.label}</b>
                      <small>{item.subtitle}</small>
                    </span>
                    {active && (
                      <span className="palette-card__check" aria-hidden="true">
                        <Icon name="check" size={15} strokeWidth={2.3} />
                      </span>
                    )}
                  </button>
                );
              })}
            </div>
          </div>
          <p className="field__hint">色系仅切换全局色彩氛围，所有动效与功能体验完全一致；深浅色可跟随手机系统。</p>
        </div>
      </Section>

      {IS_NATIVE && <FeedbackSettings />}

      {!IS_NATIVE && (
        <Section title="安卓 App">
          <Magnetic pull={0.5}>
            <a className="download" href={apkHref("/download/stu-assistant.apk")}>
              <span className="download__icon" aria-hidden="true">
                <Icon name="monitor" size={20} />
              </span>
              <span className="download__text">
                <b>下载安卓安装包（v{APP_VERSION_NAME}）</b>
                <small>
                  纯本地直连学校，无需注册助手账号；学号、密码、会话与课表仅加密保存在手机本机。iPhone 可在 Safari 里「添加到主屏幕」使用网页版。
                </small>
              </span>
              <Icon name="arrow-right" size={18} />
            </a>
          </Magnetic>
        </Section>
      )}

      <UpdateSection />

      <Section title="反馈群">
        <div className="qrcard">
          <img className="qrcard__img" src="./feedback-group.png" alt="反馈群二维码" loading="lazy" />
          <div className="qrcard__text">
            <b>扫码进反馈群</b>
            <small>遇到问题、有新点子，或者想聊聊校园日常使用体验，随时欢迎进群交流。</small>
          </div>
        </div>
      </Section>

      <Section title="隐私">
        <ul className="card card--list">
          <li className="privacy-row">
            <Icon name="shield" size={18} />
            <span>
              <b>安卓 App：纯本地直连学校</b>
              <small>
                安卓端免注册登录，直接由手机连接学校系统；学号、密码、会话与课表仅经 Android Keystore 加密存于本机，服务器仅提供公开通知、公交、充电桩与版本检查。
              </small>
            </span>
          </li>
          <li className="privacy-row">
            <Icon name="link" size={18} />
            <span>
              <b>网页版：服务器代为认证，不存密码</b>
              <small>
                受浏览器跨域策略限制，网页版登录时由服务器代为向学校认证；密码仅内存过手，不落盘、不入库，浏览器本地也不保存学校密码，成功后仅保留可吊销会话。在意服务端中转的同学建议使用安卓 App 或自行部署开源后端。
              </small>
            </span>
          </li>
          <li className="privacy-row">
            <Icon name="check" size={18} />
            <span>
              <b>只读，不代办</b>
              <small>不提交作业、不签到、不缴费、不报修。勾选完成只记在这台设备上。</small>
            </span>
          </li>
          <li className="privacy-row">
            <Icon name="trash" size={18} />
            <span>
              <b>随时删除</b>
              <small>网页版删除账号会清空服务器上的会话和缓存数据；退出登录同时清理浏览器遗留凭据。</small>
            </span>
          </li>
        </ul>
      </Section>

      <Section title="数据依据">
        <ul className="card card--list">
          <li className="cite">
            <a href="https://jwc.stu.edu.cn/info/1080/1939.htm" target="_blank" rel="noreferrer noopener">
              <span>
                <b>节次时刻</b>
                <small>教务处《课堂作息时间表》，与 2026–27 校历所附表一致</small>
              </span>
              <Icon name="external" size={16} />
            </a>
          </li>
          <li className="cite">
            <a href="https://jwc.stu.edu.cn/info/1080/3307.htm" target="_blank" rel="noreferrer noopener">
              <span>
                <b>周次与假期</b>
                <small>教务处 2026–2027 学年教学校历（2026-05-20 发布）</small>
              </span>
              <Icon name="external" size={16} />
            </a>
          </li>
          <li className="cite">
            <a href="https://github.com/0error0warning/stu-mcp" target="_blank" rel="noreferrer noopener">
              <span>
                <b>学校数据读取</b>
                <small>开源 stu-mcp v0.8.1，MIT 许可</small>
              </span>
              <Icon name="external" size={16} />
            </a>
          </li>
        </ul>
        <p className="footnote">
          <Icon name="info" size={14} />
          <span>个人项目，与学校官方无关。学校原文和通知始终优先。</span>
        </p>
      </Section>

      {signedIn && (
        <div className="stack-3">
          <button type="button" className="btn btn--ghost btn--block" onClick={signOut} disabled={busy}>
            <Icon name="logout" size={18} />
            退出登录
          </button>
          {confirmDelete ? (
            <div className="danger-box" role="alert">
              <p>删除后服务器上的会话、课表和缓存会被清空，无法恢复。</p>
              {deleteErr && <p className="field__error">{deleteErr}</p>}
              <div className="row-actions">
                <button type="button" className="btn btn--danger btn--sm" onClick={() => void remove()} disabled={busy}>
                  {busy ? "正在删除…" : "确认删除"}
                </button>
                <button
                  type="button"
                  className="btn btn--ghost btn--sm"
                  onClick={() => {
                    setConfirmDelete(false);
                    setDeleteErr(null);
                  }}
                  disabled={busy}
                >
                  取消
                </button>
              </div>
            </div>
          ) : (
            <button
              type="button"
              className="btn btn--quiet btn--block btn--danger-text"
              onClick={() => {
                setDeleteErr(null);
                setConfirmDelete(true);
              }}
              disabled={busy}
            >
              删除账号和数据
            </button>
          )}
        </div>
      )}
      {exportTicket && (
        <TodayExportSheet
          ticket={exportTicket}
          busy={exportingToday}
          error={exportTodayError}
          onRegenerate={() => void handleExportToToday()}
          onClose={() => setExportTicket(null)}
        />
      )}
    </>
  );
}

/**
 * 「版本与更新」：一个随时可点的检查入口。
 *
 * 自动提示那一条可能被你点了「稍后」，也可能正好错过；这里手动查一次，
 * 查之前先把「稍后」记录清掉，保证结果一定弹给你看。
 */
function TimetableSourceActions({ onGo }: { onGo: (tab: "medbind" | "import") => void }) {
  return (
    <div className="stack-2">
      <Magnetic pull={0.5}>
        <button type="button" className="cta" onClick={() => onGo("medbind")}>
          <span className="cta__icon" aria-hidden="true">
            <Icon name="shield" size={20} />
          </span>
          <span className="cta__text">
            <b>用医学院教务账号自动同步</b>
            <small>连一次，课表成绩考试都自己来；密码只用一次，不保存</small>
          </span>
          <Icon name="chevron-right" size={18} />
        </button>
      </Magnetic>
      <Magnetic pull={0.5}>
        <button type="button" className="cta" onClick={() => onGo("import")}>
          <span className="cta__icon" aria-hidden="true">
            <Icon name="spark" size={20} />
          </span>
          <span className="cta__text">
            <b>手动导入课表</b>
            <small>不想连账号，或者那边密码改过：粘文字、导 CSV 或一条条加</small>
          </span>
          <Icon name="chevron-right" size={18} />
        </button>
      </Magnetic>
    </div>
  );
}

function UpdateSection() {
  const [state, setState] = useState<"idle" | "checking" | "latest" | "found" | "error">("idle");
  const [info, setInfo] = useState<UpdateInfo | null>(null);
  const checkingRef = useRef(false);

  const check = async () => {
    if (checkingRef.current) return;
    checkingRef.current = true;
    setState("checking");
    setInfo(null);
    clearSkip();
    try {
      const res = await checkAnyUpdateStatus({ ignoreSkip: true });
      if (res.status === "found") {
        setInfo(res.info);
        setState("found");
      } else if (res.status === "error") {
        setState("error");
      } else {
        setState("latest");
      }
    } finally {
      checkingRef.current = false;
    }
  };

  return (
    <Section title="版本与更新">
      <div className="card card--list">
        <ul style={{ listStyle: "none", margin: 0, padding: 0 }}>
          <li className="privacy-row">
            <Icon name="monitor" size={18} />
            <span>
              <b>当前版本 {APP_VERSION_NAME}</b>
              <small>
                {state === "checking"
                  ? "正在问服务器…"
                  : state === "latest"
                    ? "已经是最新版本。"
                    : state === "error"
                      ? "检查更新失败，请检查网络后再试。"
                      : state === "found" && info
                        ? `有新版 ${info.versionName}${info.kind === "page" ? "（刷新页面即可）" : "（装新安装包）"}`
                        : "发了新版会在这里和底部提示条上告诉你。"}
              </small>
            </span>
          </li>
        </ul>
        <div className="row-actions" style={{ padding: "0 16px 16px" }}>
          {state === "found" && info ? (
            info.kind === "page" ? (
              <button type="button" className="btn btn--primary btn--sm" onClick={() => window.location.reload()}>
                刷新页面
              </button>
            ) : (
              <a className="btn btn--primary btn--sm" href={apkHref(info.apk, info.versionCode)}>
                下载 {info.versionName}
              </a>
            )
          ) : null}
          <button type="button" className="btn btn--soft btn--sm" onClick={() => void check()} disabled={state === "checking"}>
            {state === "checking" ? "检查中…" : "检查更新"}
          </button>
        </div>
        {state === "found" && info && info.notes.length > 0 && (
          <ul className="cite-more" style={{ padding: "0 16px 16px", margin: 0, listStyle: "none", lineHeight: 1.6 }}>
            {info.notes.map((n) => (
              <li key={n}>· {n}</li>
            ))}
          </ul>
        )}
      </div>
    </Section>
  );
}
