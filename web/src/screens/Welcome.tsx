import { useEffect, useRef, useState } from "react";
import { AnimatePresence, motion } from "motion/react";
import { IS_NATIVE, api, apiBase, errorText, needsServer, setApiBase, setToken, type BindJob } from "../lib/api";
import { clearAllSchool } from "../lib/school";
import { onBack } from "../lib/native";
import { Icon } from "../components/Icon";
import { Logo } from "../components/Logo";
import { LiquidMark } from "../components/LiquidMark";
import { Segmented } from "../components/Segmented";

import { Landing } from "../components/Landing";


export type Step = "hello" | "account" | "bind";

/**
 * First run, sign-in, and connecting the campus account.
 */
export function Welcome({
  start,
  notice,
  fromToday,
  onPreview,
  onHome,
  onDone,
  onCancel,
}: {
  start?: Step;
  notice?: string;
  fromToday?: boolean;
  onPreview?: () => void;
  onHome?: () => void;
  onDone: () => void;
  onCancel?: () => void;
}) {
  const [step, setStep] = useState<Step>(start ?? "hello");
  /* 2026-10-31：旧的逻辑是"宽屏跳过 hello，直接进表单"——那是左右分栏时代的设计
     （左栏当介绍、右栏当表单）。现在 hello 自己就是全宽舞台，
     宽屏也该先看到它，否则用户打开就是一张注册表单。 */
  const shown: Step = step;

  useEffect(() => {
    if (start) setStep(start);
  }, [start]);

  useEffect(
    () =>
      onBack(() => {
        if (shown === "bind" && !start) return false; // already signed in; back leaves
        if (shown === "account") {
          if (onCancel) onCancel();
          else setStep("hello");
          return true;
        }
        if (onCancel) {
          onCancel();
          return true;
        }
        return false;
      }),
    [shown, start, onCancel],
  );

  /* 参考图的版式是**全宽居中**：大标题居中、六张卡横排居中、按钮居中。
     之前做成"左栏说明 + 右栏表单"，卡片只能塞进 620px 的栏里，
     叠成一叠只露边的卡片——那不是参考图，是一摞便利贴。
     现在：hello 步走全宽舞台；account/bind 步才收到窄栏里（表单不该铺满屏）。 */
  /* hello 步用全新独立落地页（Landing.tsx + landing.css），
     不套 .welcome 外壳——之前几版把落地页塞进欢迎页的容器里，
     继承了一堆旧规则，才反复出现"标题把下面截掉"。 */
  if (shown === "hello") {
    return <Landing onStart={() => setStep("account")} onPreview={onPreview} />;
  }

  const goHome = () => {
    if (onHome) onHome();
    setStep("hello");
  };

  return (
    <div className="welcome">
      <AnimatePresence mode="wait">
        <motion.div
          key={shown}
          className="welcome__inner"
          initial={{ opacity: 0, y: 14, rotateX: -7 }}
          animate={{ opacity: 1, y: 0, rotateX: 0 }}
          exit={{ opacity: 0, y: -6, rotateX: 4, transition: { duration: 0.11 } }}
          transition={{ duration: 0.28, ease: [0.22, 1, 0.36, 1] }}
        >
          {shown === "account" && (
            <Account
              notice={notice}
              backLabel={onCancel ? "返回" : "返回主页"}
              onBack={onCancel ?? goHome}
              onHome={onCancel ? goHome : undefined}
              onPreview={onPreview}
              onDone={(mode) => {
                if (fromToday && mode === "login") onDone();
                else setStep("bind");
              }}
            />
          )}
          {shown === "bind" && <Bind onDone={onDone} onCancel={onCancel} />}
        </motion.div>
      </AnimatePresence>
      <p className="welcome__credits">联合创始人 小爱 · 大象 · FKL</p>
    </div>
  );
}

/* ---------------------------------------------------------------- account */

function hostOf(base: string): string {
  try {
    return new URL(base).host;
  } catch {
    return base;
  }
}

function Account({
  notice,
  backLabel = "返回",
  onBack: back,
  onHome,
  onPreview,
  onDone,
}: {
  notice?: string;
  backLabel?: string;
  onBack?: () => void;
  onHome?: () => void;
  onPreview?: () => void;
  onDone: (mode: "login" | "register") => void;
}) {
  const [mode, setMode] = useState<"login" | "register">(notice ? "login" : "register");
  const [email, setEmail] = useState("");
  const [pass, setPass] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [editServer, setEditServer] = useState(needsServer());
  const [server, setServer] = useState(apiBase());

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      if (IS_NATIVE && (editServer || needsServer())) {
        let base = server.trim().replace(/\/+$/, "");
        if (!/^https?:\/\//i.test(base)) base = `https://${base}`;
        try {
          await api.health(base);
        } catch {
          setError("这个服务器地址连不上，检查一下拼写和网络。");
          return;
        }
        setApiBase(base);
        setServer(base);
        setEditServer(false);
      }
      const res = mode === "login" ? await api.login(email.trim(), pass) : await api.register(email.trim(), pass);
      clearAllSchool();
      setToken(res.token);
      onDone(mode);
    } catch (exc) {
      setError(errorText(exc));
    } finally {
      setBusy(false);
    }
  };

  return (
    <form className="form" onSubmit={submit}>
      {(back || onHome) && (
        <div className="form__nav">
          {back && (
            <button type="button" className="back" onClick={back}>
              <Icon name="chevron-left" size={18} />
              {backLabel}
            </button>
          )}
          {onHome && (
            <button type="button" className="link-btn" onClick={onHome}>
              返回主页
            </button>
          )}
        </div>
      )}
      <div style={{ marginBottom: 14 }}>
        <Logo size={52} />
      </div>
      <h1 className="welcome__title welcome__title--sm">{mode === "register" ? "创建助手账号" : "登录助手账号"}</h1>
      <p className="welcome__lead">这是助手自己的账号，换手机时用它找回设置。和学校账号分开。</p>
      {notice && (
        <p className="form__notice" role="status">
          <Icon name="info" size={16} />
          {notice}
        </p>
      )}
      <Segmented
        label="登录或注册"
        value={mode}
        onChange={(m) => {
          setMode(m);
          setError(null);
        }}
        options={[
          { key: "register", label: "注册" },
          { key: "login", label: "登录" },
        ]}
      />
      {IS_NATIVE &&
        (editServer ? (
          <label className="field">
            <span className="field__label">服务器地址</span>
            <input
              className="input"
              type="url"
              inputMode="url"
              autoCapitalize="off"
              spellCheck={false}
              required
              value={server}
              onChange={(e) => setServer(e.target.value)}
              placeholder="https://你的域名"
            />
            <span className="field__hint">由部署这个助手的人提供。</span>
          </label>
        ) : (
          <div className="server-row">
            <Icon name="link" size={16} />
            <span>
              连接到 <b>{hostOf(apiBase())}</b>
            </span>
            <button type="button" className="link-btn" onClick={() => setEditServer(true)}>
              更改
            </button>
          </div>
        ))}
      <label className="field">
        <span className="field__label">邮箱</span>
        <input
          className="input"
          type="email"
          inputMode="email"
          autoComplete="email"
          autoCapitalize="off"
          required
          value={email}
          onChange={(e) => setEmail(e.target.value)}
          placeholder="name@example.com"
        />
      </label>
      <label className="field">
        <span className="field__label">口令</span>
        <input
          className="input"
          type="password"
          autoComplete={mode === "login" ? "current-password" : "new-password"}
          required
          minLength={8}
          value={pass}
          onChange={(e) => setPass(e.target.value)}
          placeholder="至少 8 位"
          aria-describedby="pass-hint"
        />
        <span className="field__hint" id="pass-hint">
          {mode === "register" ? "不要用学校密码。忘记口令可以换个邮箱重新注册，课表会重新同步。" : "注册时设置的口令。"}
        </span>
      </label>
      {error && (
        <p className="field__error" role="alert">
          {error}
        </p>
      )}
      <button className="btn btn--primary btn--block btn--lg" disabled={busy}>
        {busy ? <><LiquidMark busy /> 正在连接服务器…</> : mode === "register" ? "创建并继续" : "登录"}
      </button>
      {onPreview && (
        <button type="button" className="btn btn--quiet btn--block" onClick={onPreview}>
          先看看示例
          <Icon name="arrow-right" size={16} />
        </button>
      )}
    </form>
  );
}

/* ------------------------------------------------------------------- bind */

const BIND_ERRORS: Record<string, string> = {
  consent_required: "请先勾选「本人授权」——未授权前，助手不会读取你的学校账号数据。",
  invalid_credentials: "学校统一认证没有通过：学号或密码不对。",
  login_rejected: "学校拒绝了这次登录。可以先在浏览器登录一次学校系统，确认账号正常。",
  captcha_rejected: "验证码不对，再试一次。",
  invalid_totp: "动态码不对或已过期，等下一个码再试。",
  authentication_budget: "这次登录尝试次数太多，学校暂时不接受，稍后再试。",
  login_throttled: "这一小时里连接次数太多了，稍后再试，避免学校锁定账号。",
  source_unavailable: "学校系统暂时不可用，可能在夜间维护，白天再试。",
  network_error: "服务器连不上学校系统，可能是网络问题，或学校系统正在维护。",
  request_timeout: "学校系统响应太慢，稍后再试。",
  authentication_schema_changed: "学校登录页面改版了，助手需要更新后才能连接。",
  authentication_outcome_unknown: "没能确认登录结果，请重试一次。",
  authentication_unconfirmed: "学校没有确认这次登录，请重试一次。",
  authentication_identity_mismatch: "登录后的身份和填写的学号不一致，请检查学号。",
  invalid_authentication_input: "学号或密码格式不对，检查一下有没有多余空格。",
  interaction_required: "学校要求额外验证，但这次没能完成，请重试。",
  insecure_transport: "学校教务的登录回调走了不加密的连接，服务器拒绝了，请联系部署者。",
  insecure_authentication_route: "学校登录走了不安全的路线，服务器拒绝了，请联系部署者。",
  secure_storage_unavailable: "服务器的加密存储暂时不可用，请联系部署者。",
};

function bindError(job: BindJob | null, fallback?: string): string {
  const err = job?.error;
  let code = err?.code ?? fallback ?? "";
  if (code === "login_failed" && err?.detail && typeof err.detail === "object") {
    const first = Object.values(err.detail as Record<string, string>)[0];
    if (first) code = first;
  }
  return BIND_ERRORS[code] ?? `连接没有成功（${code || "未知原因"}）`;
}

function Bind({ onDone, onCancel }: { onDone: () => void; onCancel?: () => void }) {
  const [sid, setSid] = useState("");
  const [pw, setPw] = useState("");
  // 本人授权：这一格不勾，服务端会拒绝发起学校连接（403 consent_required）
  const [agree, setAgree] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [job, setJob] = useState<BindJob | null>(null);
  const [answer, setAnswer] = useState("");
  const poll = useRef<number | null>(null);

  useEffect(() => {
    clearAllSchool();
    return () => void (poll.current && window.clearInterval(poll.current));
  }, []);

  const settle = (s: BindJob) => {
    setJob(s);
    if (s.state === "ok" || s.state === "failed" || s.state === "cancelled") {
      if (poll.current) window.clearInterval(poll.current);
      poll.current = null;
      setBusy(false);
      if (s.state === "ok") {
        clearAllSchool();
        window.setTimeout(onDone, 700);
      }
      if (s.state === "failed") setError(bindError(s));
    }
  };

  const watch = (id: string) => {
    if (poll.current) window.clearInterval(poll.current);
    // 服务端重启会丢掉内存里的 job，此时接口返回 404。以前这里把 404 也当
    // "暂时性错误"无限轮询，界面就永远停在"正在连接学校系统"——
    // iOS Safari 上尤其明显，因为它不会像桌面浏览器那样被用户手动切走。
    // 现在：404/410 立刻停表并报"这次连接已失效"，其它错误只重试有限次。
    let misses = 0;
    poll.current = window.setInterval(async () => {
      try {
        const next = await api.bindState(id);
        misses = 0;
        settle(next);
      } catch (exc) {
        const status = (exc as { status?: number }).status ?? 0;
        if (status === 404 || status === 410) {
          if (poll.current) window.clearInterval(poll.current);
          poll.current = null;
          setBusy(false);
          setJob(null);
          setError("这次连接已失效（服务器重启或会话超时），请重新点一次连接。");
          return;
        }
        misses += 1;
        if (misses >= 6) {
          if (poll.current) window.clearInterval(poll.current);
          poll.current = null;
          setBusy(false);
          setError("连接状态查不到，网络可能不稳定。请重新点一次连接。");
        }
      }
    }, 1500);
  };

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      if (!agree) {
        // 前端先拦一次，后端还会再拦一次（403 consent_required）
        setError("请先勾选下面的「本人授权」——未授权前，助手不会读取你的学校账号数据。");
        setBusy(false);
        return;
      }
      clearAllSchool();
      await api.consentGrant();
      // 只绑教务与 MySTU：官网消息是公开页面，
      // 不再需要那道登录输入（2026-10-29 起登录通道整体下线）
      const started = await api.bind(["jw", "mystu"], sid.trim(), pw);
      setPw(""); // drop it from memory the moment it is sent
      settle(started);
      if (started.state === "running" || started.state === "waiting_input") watch(started.job_id);
    } catch (exc) {
      const code = (exc as { code?: string }).code;
      setError(code && BIND_ERRORS[code] ? BIND_ERRORS[code] : errorText(exc));
      setBusy(false);
    }
  };

  const send = async (challengeId: string) => {
    if (!job || !answer.trim()) return;
    try {
      setJob(await api.bindInput(job.job_id, challengeId, answer.trim()));
      setAnswer("");
    } catch (exc) {
      setError(errorText(exc));
    }
  };

  const running = job?.state === "running" || job?.state === "waiting_input";

  return (
    <form className="form" onSubmit={submit}>
      {onCancel && !running && (
        <button type="button" className="back" onClick={onCancel}>
          <Icon name="chevron-left" size={18} />
          返回
        </button>
      )}
      <h1 className="welcome__title welcome__title--sm">连接校园账号</h1>
      <div className="assure">
        <Icon name="shield" size={18} />
        <p>
          <b>网页版认证说明</b>：受浏览器跨域策略限制，网页版登录时由服务器代为向学校统一认证；你的密码仅在本次连接时经内存使用，
          不落盘、不入库，浏览器也不会保存密码。成功后仅保留可吊销的学校会话，会话过期时需重新输入。
          在意服务端中转的同学建议使用纯本地直连学校的安卓 App。
        </p>
      </div>
      <label className="field">
        <span className="field__label">学号 / 校园账号</span>
        <input
          className="input"
          autoComplete="username"
          autoCapitalize="off"
          spellCheck={false}
          required
          value={sid}
          onChange={(e) => setSid(e.target.value)}
          disabled={running}
        />
      </label>
      <label className="field">
        <span className="field__label">学校统一认证密码</span>
        <input
          className="input"
          type="password"
          autoComplete="current-password"
          required={!running}
          value={pw}
          onChange={(e) => setPw(e.target.value)}
          disabled={running}
        />
      </label>

      <label className="credbx">
        <input type="checkbox" checked={agree} onChange={(e) => setAgree(e.target.checked)} />
        <span>
          <b>本人授权</b>：我确认用的是<b>我自己的</b>学号与密码，授权助手<b>只读</b>取我本人可见的教务与 MySTU
          数据；不代我签到、交作业、缴费或提交任何东西。
        </span>
      </label>

      <p className="field__hint">网页版不会在浏览器或服务器保存你的学校密码；后续学校会话过期时，重新输入连接即可。</p>

      {job?.challenges.map((ch) => (
        <div key={ch.id} className="challenge">
          <p className="field__label">
            {ch.kind === "captcha"
              ? "输入图中的验证码"
              : ch.kind === "totp"
                ? "输入你数盾 App 里当前的 6 位动态口令（30 秒一变，只有你本人能看到；输入后即丢弃，不保存）"
                : "用手机扫码确认"}
          </p>
          {ch.kind === "captcha" && ch.image_b64 && (
            <img className="challenge__img" src={`data:${ch.media_type ?? "image/png"};base64,${ch.image_b64}`} alt="验证码图片" />
          )}
          {ch.kind === "qr" ? (
            <p className="muted">在手机上确认后，这里会自动继续。</p>
          ) : (
            <div className="row-actions">
              <input
                className="input"
                value={answer}
                onChange={(e) => setAnswer(e.target.value)}
                inputMode={ch.kind === "totp" ? "numeric" : "text"}
                autoComplete="one-time-code"
                aria-label={ch.kind === "totp" ? "动态码" : "验证码"}
              />
              <button type="button" className="btn btn--primary" onClick={() => void send(ch.id)}>
                提交
              </button>
            </div>
          )}
        </div>
      ))}

      {job?.state === "running" && (
        <p className="status-line" role="status">
          <LiquidMark busy /> 正在连接学校系统，通常要十几秒…
        </p>
      )}
      {job?.state === "ok" && (
        <p className="status-line status-line--ok" role="status">
          <Icon name="check" size={16} /> 已连接，接下来读取你的课表
        </p>
      )}
      {error && (
        <p className="field__error" role="alert">
          {error}
        </p>
      )}

      {!running && job?.state !== "ok" && (
        <button className="btn btn--primary btn--block btn--lg" disabled={busy}>
          {busy ? "连接中…" : "连接"}
        </button>
      )}
      {!running && job?.state !== "ok" && (
        <button type="button" className="btn btn--quiet btn--block" onClick={onCancel ?? onDone}>
          稍后再连
        </button>
      )}
    </form>
  );
}
