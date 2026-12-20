"""HTTP API. Thin layer: validate, delegate, shape the response.

Design rules carried over from PLAN.md:
  * the App never sees a raw stack trace or an internal code name;
  * every sync answer carries the B-machine code so the UI can branch;
  * no endpoint returns the school password, ever.
"""
from __future__ import annotations

import hashlib
import json
import logging
import time
import threading
from typing import Any

from fastapi import Body, Depends, FastAPI, Header, HTTPException, Query, Request, Response
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel, Field, field_validator

from . import auth as authlib
from . import demo
from . import version as versionlib
from .announcements import router as announcements_router
from .bind import BINDABLE, bind_manager
from .collectors import CODE_MAINTENANCE, CODE_NEED_INPUT, CODE_OK
from .config import settings
from .db import DB, now
from .push.router import build_router
from .stucompat import install as install_compat_patches
from .ratelimit import (
    bind_limiter,
    login_account_limiter,
    login_ip_limiter,
    public_bus_limiter,
    public_charging_limiter,
    public_notices_limiter,
    public_today_export_limiter,
    register_limiter,
    today_claim_limiter,
    today_export_limiter,
)
from .sync import is_syncing, start_sync
from .tenancy import purge_tenant

log = logging.getLogger("stu_app")
logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s %(levelname)s %(name)s %(message)s",
)

if not settings.demo:
    # Refuse to start with an empty or short signing secret: every token would
    # be forgeable. Demo mode generates a throwaway one (config._jwt_secret).
    settings.validate()

# scrypt 注册/登录是 CPU 密集（2^14 迭代），FastAPI 默认线程池只有 40 个槽位。
# 数千人同时注册时会被这里排队卡住，把槽位放大到 120（4 核够用）。
try:
    import anyio.to_thread

    anyio.to_thread.current_default_thread_limiter().total_tokens = 120
except Exception:  # noqa: BLE001 - 老版本 anyio 没有这个接口
    pass

install_compat_patches()

app = FastAPI(title="STU 事项助手", version="0.2.0", docs_url="/v1/docs" if settings.demo else None,
              redoc_url=None, openapi_url="/v1/openapi.json" if settings.demo else None)

# The browser version is served from this same origin and needs no CORS. Only
# the packaged App's WebView origins are allowed; tokens travel in the
# Authorization header, never in cookies.
# WebVPN 后台保活与 TOTP 种子自动重登已停用（零服务端密码/种子落盘），不再启动后台线程。
from . import keepalive as _keepalive  # noqa: E402  兼容 /v1/webvpn/state 只读返回


# /v1/webvpn/state 要认人，注册在下面的 current_user 之后（不能整包吐给任意登录用户）。


app.add_middleware(
    CORSMiddleware,
    allow_origins=list(settings.cors_origins),
    allow_credentials=False,
    # PATCH 是每日计划改条目用的。少了它，安卓 WebView 里（origin 是
    # https://localhost）改计划会被预检直接挡成 400 Disallowed CORS method，
    # 网页版因为同源反而看不出问题——所以这条必须在。
    allow_methods=["GET", "POST", "PATCH", "DELETE"],
    allow_headers=["Authorization", "Content-Type", "Accept"],
    max_age=86400,
)


@app.middleware("http")
async def _security_headers(request, call_next):
    response = await call_next(request)
    response.headers.setdefault("X-Content-Type-Options", "nosniff")
    response.headers.setdefault("Referrer-Policy", "no-referrer")
    response.headers.setdefault("X-Frame-Options", "SAMEORIGIN")
    if request.url.path.startswith("/v1/"):
        response.headers.setdefault("Cache-Control", "no-store")
    return response


# --------------------------------------------------------------------------
# auth dependency
# --------------------------------------------------------------------------

_DB_CACHE: dict[str, DB] = {}
_DB_CACHE_LOCK = threading.Lock()


def _db() -> DB:
    """Reuse one initialized DB wrapper per db_path to avoid per-request DDL locks."""
    key = str(settings.db_path)
    if key == ":memory:":
        return DB(key)
    cached = _DB_CACHE.get(key)
    if cached is not None and settings.db_path.exists():
        return cached
    with _DB_CACHE_LOCK:
        cached = _DB_CACHE.get(key)
        if cached is not None and settings.db_path.exists():
            return cached
        db = DB(settings.db_path)
        _DB_CACHE[key] = db
        return db


def current_user(authorization: str = Header(default="")) -> str:
    if not authorization.startswith("Bearer "):
        raise HTTPException(401, "missing_bearer")
    token = authorization[7:].strip()
    uid = authlib.verify_token(token)
    if not uid:
        raise HTTPException(401, "invalid_token")
    db = _db()
    row = db.user_by_id(uid)
    if not row:
        raise HTTPException(401, "user_gone")
    # 2026-11-02: 登出会 +1 users.token_version，旧 token 立刻作废。
    # 老 token 里没有 ver（按 0 算），老用户默认也是 0，升级不会把已登录的人踢下线。
    claims = authlib.token_claims(token)
    if int(claims.get("ver", 0) or 0) != int(row.get("token_version", 0) or 0):
        raise HTTPException(401, "token_revoked")
    return uid


# 实时活动推送（Huawei / OPPO 实况窗）。注册在 /v1 通配 404 之前，路由才不会被兜住。
app.include_router(build_router(current_user))
app.include_router(announcements_router)


@app.get("/v1/webvpn/state")
def webvpn_state(uid: str = Depends(current_user)) -> dict:
    """本人 WebVPN 会话状态：ok / need_input。

    只回本人这一条——保活状态里存的是全部租户，整包外发等于泄露别人的流水。
    前端据此决定通知页要不要提示「点这里现输一次数盾动态码」。
    """
    rec = _keepalive.state().get(uid) or {}
    return {
        "ok": bool(rec.get("ok")),
        "need_input": bool(rec.get("need_input")),
        "detail": rec.get("detail", ""),
        "at": rec.get("at", ""),
        "interval_minutes": _keepalive.INTERVAL_MIN,
    }


@app.post("/v1/webvpn/connect")
def webvpn_connect(uid: str = Depends(current_user)) -> dict:
    """旧入口（1.0.26/27）：走 stu-mcp 的协议版自动登录。

    留着只为老客户端不 404。学校现在开了图形验证码，协议版在提交密码之前就放弃
    （RndImg=1 / USE_RAND_CODE=1），这条路基本走不通——新客户端走
    `/v1/webvpn/login/*` 那组，人工看图形码 + 现输动态码。
    """
    job = bind_manager.start_webvpn(uid)
    return job.snapshot() | {"job_id": job.id}


# --------------------------------------------------------------------------
# WebVPN 人工验证登录（图形码 + 数盾动态码）
# --------------------------------------------------------------------------

class WebvpnLoginIn(BaseModel):
    student_id: str | None = Field(default=None, max_length=40)
    password: str | None = Field(default=None, max_length=200)


class WebvpnCaptchaIn(BaseModel):
    token: str = Field(min_length=4, max_length=64)
    captcha: str = Field(min_length=1, max_length=12)


class WebvpnCodeIn(BaseModel):
    token: str = Field(min_length=4, max_length=64)
    code: str = Field(min_length=2, max_length=12)


@app.post("/v1/webvpn/login/start")
def webvpn_login_start(body: WebvpnLoginIn, uid: str = Depends(current_user)) -> dict:
    """开始一次带人工验证的 WebVPN 登录：先给他一张图形验证码。

    服务端不保存学校密码，每次发起登录必须在请求体中现传学号与密码，否则 409 need_credentials。
    """
    from . import webvpn_login as wv

    user = (body.student_id or "").strip()
    password = body.password or ""
    if not user or not password:
        raise HTTPException(409, "need_credentials")
    try:
        info = wv.start(uid, user, password)
    except Exception:  # noqa: BLE001 - 学校入口打不开
        raise HTTPException(502, "webvpn_unreachable") from None
    return {"ok": True, "stage": "captcha", **info}


@app.get("/v1/webvpn/login/captcha")
def webvpn_login_new_captcha(token: str = Query(min_length=4, max_length=64),
                             uid: str = Depends(current_user)) -> dict:
    """换一张验证码图（看不清或超时重来）。"""
    from . import webvpn_login as wv

    try:
        return {"ok": True, **wv.refresh_captcha(uid, token)}
    except Exception:  # noqa: BLE001
        raise HTTPException(410, "webvpn_login_expired") from None


@app.post("/v1/webvpn/login/captcha")
def webvpn_login_captcha(body: WebvpnCaptchaIn, uid: str = Depends(current_user)) -> dict:
    """交图形验证码。回 ok / need=totp / 图码不对（同时附一张新图，让他立刻重输）。"""
    from . import webvpn_login as wv

    try:
        return wv.submit_captcha(uid, body.token, body.captcha)
    except wv.WrongCaptcha as exc:
        out: dict[str, Any] = {"ok": False, "code": "captcha_rejected", "message": str(exc)}
        try:
            out.update({"stage": "captcha", **wv.refresh_captcha(uid, body.token)})
        except Exception:  # noqa: BLE001 - 会话过期就别硬撑
            out["code"] = "webvpn_login_expired"
            out["message"] = "这次登录等太久了，重新点一次「连 WebVPN」。"
        return out


@app.post("/v1/webvpn/login/totp")
def webvpn_login_totp(body: WebvpnCodeIn, uid: str = Depends(current_user)) -> dict:
    """交数盾六位动态码。错了就让他等下一个码再输，会话不销毁。"""
    from . import webvpn_login as wv

    try:
        return wv.submit_totp(uid, body.token, body.code)
    except wv.WrongCaptcha as exc:
        return {"ok": False, "code": "totp_rejected", "message": str(exc), "token": body.token}


@app.post("/v1/webvpn/login/abort")
def webvpn_login_abort(uid: str = Depends(current_user)) -> dict:
    from . import webvpn_login as wv

    wv.abort(uid)
    return {"ok": True}


# --------------------------------------------------------------------------
# WebVPN 自动续期已下线（禁止在服务端落盘数盾 TOTP 种子或学校密码）
# --------------------------------------------------------------------------

@app.get("/v1/webvpn/auto")
def webvpn_auto_status(uid: str = Depends(current_user)) -> dict:
    """已下线：服务端不再保存数盾 TOTP 种子。"""
    raise HTTPException(410, "webvpn_auto_disabled")


@app.post("/v1/webvpn/auto")
def webvpn_auto_enable(uid: str = Depends(current_user)) -> dict:
    """已下线：拒绝写入数盾 TOTP 种子，并清理该租户可能遗留的历史自动续期配置。"""
    from .tenancy import tenant_scope

    try:
        with tenant_scope(uid) as tenant:
            tenant.purge_webvpn_auto()
    except Exception:  # noqa: BLE001
        pass
    raise HTTPException(410, "webvpn_auto_disabled")


@app.delete("/v1/webvpn/auto")
def webvpn_auto_disable(uid: str = Depends(current_user)) -> dict:
    """清理该租户遗留的历史 WebVPN 自动续期配置（幂等）。"""
    from .tenancy import tenant_scope

    removed = False
    try:
        with tenant_scope(uid) as tenant:
            removed = tenant.purge_webvpn_auto()
    except Exception:  # noqa: BLE001
        pass
    return {"ok": True, "configured": False, "enabled": False, "status": "disabled", "removed": removed}


# --------------------------------------------------------------------------
# request models
# --------------------------------------------------------------------------

class RegisterIn(BaseModel):
    email: str = Field(min_length=3, max_length=200)
    passphrase: str = Field(min_length=8, max_length=200)

    @field_validator("email")
    @classmethod
    def _email_shape(cls, value: str) -> str:
        value = value.strip().lower()
        if "@" not in value or value.startswith("@") or value.endswith("@"):
            raise ValueError("邮箱格式不正确")
        return value


class LoginIn(BaseModel):
    email: str
    passphrase: str


class BindIn(BaseModel):
    services: list[str] = Field(default_factory=lambda: list(BINDABLE))
    student_id: str = Field(min_length=3, max_length=40)
    password: str = Field(min_length=1, max_length=200)

    @field_validator("services")
    @classmethod
    def _known_services(cls, value: list[str]) -> list[str]:
        kept = [s for s in value if s in BINDABLE]
        if not kept:
            raise ValueError("至少选择一个服务")
        return kept


class BindInputIn(BaseModel):
    challenge_id: str
    value: str = Field(max_length=200)


class DeviceIn(BaseModel):
    platform: str
    token: str = Field(min_length=8, max_length=4096)
    # 装机版本：注册设备时顺手报一次，服务器才知道这台要不要催更新。
    # 老客户端不发这两个字段，照样能注册。
    app_version: str | None = Field(default=None, max_length=32)
    app_code: int | None = Field(default=None, ge=0, le=10_000_000)


# --------------------------------------------------------------------------
# auth endpoints
# --------------------------------------------------------------------------

# 2026-11-02: 一个账号一天只能试少数几个不同学号。
# 正常学生只会绑自己那一个；把任意学号往服务端喂是撞库的手会有的动作。
_BIND_SID_WINDOW: dict[str, dict[str, float]] = {}
_BIND_SID_GUARD = threading.Lock()
_BIND_SID_MAX = 3
_BIND_SID_TTL = 86400.0


def _bind_sid_allowed(uid: str, sid: str) -> bool:
    import time as _time

    sid = (sid or "").strip()
    if not sid:
        return False
    now_ts = _time.time()
    with _BIND_SID_GUARD:
        seen = _BIND_SID_WINDOW.setdefault(uid, {})
        for k in [k for k, v in seen.items() if now_ts - v > _BIND_SID_TTL]:
            seen.pop(k, None)
        if sid in seen:
            seen[sid] = now_ts
            return True
        if len(seen) >= _BIND_SID_MAX:
            return False
        seen[sid] = now_ts
        return True


def _client_ip(request: Request) -> str:
    # uvicorn runs with --proxy-headers behind Caddy, so this is the real peer
    return request.client.host if request.client else "unknown"


@app.post("/v1/auth/register")
def register(body: RegisterIn, request: Request) -> dict:
    # 学校/运营商 NAT 会让成百上千个学生共用同一个出口 IP，按 IP 限 40 次/小时会把
    # 正常注册全挡掉。注册本身就是低风险写操作，这里放宽到 600/小时，防的是脚本刷量。
    if not register_limiter.allow(_client_ip(request)):
        raise HTTPException(429, "too_many_attempts")
    db = DB(settings.db_path)
    if db.user_by_email(body.email):
        raise HTTPException(409, "email_taken")
    user = db.create_user(body.email, authlib.hash_password(body.passphrase))
    return {"token": authlib.issue_token(user["id"], ver=0), "user": {"id": user["id"],
                                                              "email": user["email"]}}


@app.post("/v1/auth/login")
def login(body: LoginIn, request: Request) -> dict:
    ip = _client_ip(request)
    if not login_ip_limiter.allow(ip) or not login_account_limiter.allow(f"{ip}|{body.email.strip().lower()}"):
        raise HTTPException(429, "too_many_attempts")
    db = DB(settings.db_path)
    user = db.user_by_email(body.email)
    if not user or not authlib.verify_password(body.passphrase, user["pass_hash"]):
        raise HTTPException(401, "bad_credentials")
    if user["status"] != "active":
        raise HTTPException(403, "account_disabled")
    return {"token": authlib.issue_token(user["id"], ver=user.get("token_version", 0) or 0),
            "user": {"id": user["id"],
                                                              "email": user["email"]}}


# --------------------------------------------------------------------------
# bind (login to campus systems)
# --------------------------------------------------------------------------

@app.post("/v1/bind")
def bind_start(body: BindIn, uid: str = Depends(current_user)) -> dict:
    # Throttle repeated campus logins: the school SSO locks accounts after too
    # many failures, and a wrong password typed six times should stop here.
    if not bind_limiter.allow(uid):
        raise HTTPException(429, "login_throttled")
    if not _bind_sid_allowed(uid, body.student_id):
        raise HTTPException(429, "too_many_accounts")
    # 连 WebVPN 就是要去读 OA：没有本人授权，这一步不往下走。
    # 数盾动态口令仍然要由本人在下一步现输（bind.py 的 totp challenge），
    # 服务器不代输、不保存。
    if "webvpn" in (body.services or []) and not DB(settings.db_path).has_consent(uid, "oa"):
        raise HTTPException(403, "consent_required")
    job = bind_manager.start(uid, body.student_id, body.password, body.services)
    return job.snapshot()


# --------------------------------------------------------------------------
# 本人授权（OA 通知）
# --------------------------------------------------------------------------

class ConsentIn(BaseModel):
    scope: str = Field(default="oa", pattern="^oa$")
    version: str = Field(default="1", max_length=8)


@app.get("/v1/consent")
def consent_list(uid: str = Depends(current_user)) -> dict:
    return {"consents": DB(settings.db_path).consents_of(uid)}


@app.post("/v1/consent")
def consent_grant(body: ConsentIn, uid: str = Depends(current_user)) -> dict:
    """记录「本人同意」这件事：谁、什么范围、什么时候、同意的文案版本。

    只记这三样，不记 IP、不记设备、不记任何生物特征。
    """
    record = DB(settings.db_path).grant_consent(uid, body.scope, body.version)
    log.info("CONSENT %s scope=%s v=%s", uid[:8], body.scope, body.version)
    return {"ok": True, **record}


@app.delete("/v1/consent")
def consent_withdraw(scope: str = Query(default="oa"), uid: str = Depends(current_user)) -> dict:
    DB(settings.db_path).withdraw_consent(uid, scope)
    return {"ok": True, "withdrawn": scope}


@app.get("/v1/bind/{job_id}")
def bind_state(job_id: str, uid: str = Depends(current_user)) -> dict:
    job = bind_manager.get(job_id, uid)
    if job is None:
        raise HTTPException(404, "job_not_found")
    return job.snapshot()


@app.post("/v1/relogin")
def relogin_now(body: BindIn, request: Request, uid: str = Depends(current_user)) -> dict:
    """Re-authenticate with a password the user's own device kept.

    学校会话会自己过期。密码留在设备上，掉线时由设备发这一次重登请求；服务端只在
    这个请求的内存里用一次，不写库、不进日志、不回传。
    """
    if (not bind_limiter.allow(uid)
            or not login_account_limiter.allow(body.student_id)
            or not login_ip_limiter.allow(_client_ip(request))):
        raise HTTPException(429, "login_throttled")
    from .relogin import login_with
    from .tenancy import tenant_scope

    done: list[str] = []
    errors: dict[str, str] = {}
    with tenant_scope(uid) as tenant:
        vault = tenant.vault()
        for service in body.services:
            try:
                login_with(vault, service, body.student_id, body.password)
                done.append(service)
            except Exception as exc:  # noqa: BLE001 - report per service
                errors[service] = getattr(exc, "code", None) or type(exc).__name__
    if not done:
        raise HTTPException(401, "login_failed")
    # 登录刚成功，立刻同步一轮：否则 /v1/status 里还是上一次的 need_login，
    # App 顶部那条"断联请重新登录"的提示就不会消失。
    try:
        from .sync import start_sync

        start_sync(uid, list(done), force=True, bypass_cooldown=True)
    except Exception:  # noqa: BLE001 - 同步排队失败也不影响"已登录"这个结论
        pass
    return {"ok": True, "services": done, "errors": errors}


@app.post("/v1/bind/{job_id}/input")
def bind_input(job_id: str, body: BindInputIn, uid: str = Depends(current_user)) -> dict:
    job = bind_manager.get(job_id, uid)
    if job is None:
        raise HTTPException(404, "job_not_found")
    job.submit(body.challenge_id, body.value)
    return job.snapshot()


@app.delete("/v1/bind/{job_id}")
def bind_cancel(job_id: str, uid: str = Depends(current_user)) -> dict:
    job = bind_manager.get(job_id, uid)
    if job is None:
        raise HTTPException(404, "job_not_found")
    job.cancel()
    return job.snapshot()


@app.get("/v1/bind")
def bind_status(uid: str = Depends(current_user)) -> dict:
    db = _db()
    return {"bound": db.bound_services(uid), "bindable": list(BINDABLE),
            "demo": settings.demo}


@app.get("/v1/me")
def me(uid: str = Depends(current_user)) -> dict:
    """Who is signed in, and which campus services are connected."""
    db = _db()
    user = db.user_by_id(uid) or {}
    return {
        "id": uid,
        "email": user.get("email", ""),
        "created_at": user.get("created_at"),
        "bound": sorted(b["service"] for b in db.bound_services(uid)),
        "demo": settings.demo,
    }


# --------------------------------------------------------------------------
# sync
# --------------------------------------------------------------------------

@app.post("/v1/sync")
def sync(force: bool = Query(default=False),
         sources: str = Query(default="public,jw,mystu"),
         uid: str = Depends(current_user)) -> dict:
    """Start a background sync and return at once; poll /v1/status for progress."""
    wanted = [s.strip() for s in sources.split(",") if s.strip() in {"public", "jw", "mystu"}]
    if settings.demo:
        _seed_demo(uid)
        return {"demo": True, "started": False, "syncing": False}
    started = start_sync(uid, wanted, force=force)
    return {"demo": False, "started": started, "syncing": True}


def _seed_demo(uid: str) -> None:
    from .sync import _flatten_timetable

    db = DB(settings.db_path)
    db.replace_kind(uid, "jw", "timetable", _flatten_timetable([demo.demo_timetable()]))
    db.upsert_items(uid, "public", "notice", demo.demo_notices())
    db.upsert_items(uid, "jw", "grade", demo.demo_grades())
    db.upsert_items(uid, "jw", "exam", demo.demo_exams())
    db.upsert_items(uid, "mystu", "task", demo.demo_tasks())
    for source in ("public", "jw", "mystu"):
        db.finish_run(db.start_run(uid, source), CODE_OK, "演示数据")


# --------------------------------------------------------------------------
# read endpoints
# --------------------------------------------------------------------------

@app.get("/v1/feed")
def feed(kinds: str = Query(default=""),
         since: float | None = Query(default=None),
         limit: int = Query(default=60, ge=1, le=200),
         uid: str = Depends(current_user)) -> dict:
    db = _db()
    if settings.demo and not db.feed(uid, limit=1):
        _seed_demo(uid)
    kind_list = [k.strip() for k in kinds.split(",") if k.strip()] or None
    rows = db.feed(uid, kinds=kind_list, since=since, limit=limit)
    return {"items": [_shape_item(r) for r in rows], "count": len(rows)}


def _shape_item(row: dict) -> dict:
    payload = row.get("payload") or {}
    return {
        "id": row["id"],
        "kind": row["kind"],
        "source": row["source"],
        "title": row.get("title") or payload.get("title") or "",
        "updated_at": row["updated_at"],
        "detail": {k: v for k, v in payload.items()
                   if k not in {"external_id", "id"}},
    }


@app.get("/v1/timetable")
def timetable(semester: str = Query(default=""), uid: str = Depends(current_user)) -> dict:
    db = _db()
    if settings.demo and not db.items_of(uid, "timetable"):
        _seed_demo(uid)
    docs = db.items_of(uid, "timetable", limit=20)
    if not docs:
        return {"semester": semester, "courses": [], "empty": True}
    if semester:
        match = [d for d in docs if d["payload"].get("semester") == semester]
        doc = (match or docs)[0]["payload"]
    else:
        doc = docs[0]["payload"]
    return {
        "semester": doc.get("semester", ""),
        "status": doc.get("status", "ok"),
        "checked_at": doc.get("checked_at"),
        "courses": doc.get("courses", []),
        "unarranged": doc.get("unarranged", []),
        "unplaced_details": doc.get("unplaced_details", []),
        "pending": doc.get("pending", []),
        "coverage": doc.get("coverage", {}),
        "empty": False,
    }


@app.get("/v1/bus")
def bus(uid: str = Depends(current_user)) -> dict:
    """到桑浦山校区的公交到站：有上游就用实时，没有就按班次推算。"""
    from .bus import snapshot

    return snapshot()


@app.get("/v1/notices")
def notices(limit: int = Query(default=10, ge=1, le=200),
            uid: str = Depends(current_user)) -> dict:
    """学校官网消息（2026-10-29 起只管这个）。

    OA 那条线整体下线：不再读 OA、不再要 WebVPN 会话、不再要本人授权。
    这里返回的就是学校官网各公开栏目抓到的那几条。
    """
    limit = min(limit, 10)
    db = _db()
    if settings.demo and not db.items_of(uid, "notice"):
        _seed_demo(uid)
    rows = db.items_of(uid, "notice", limit=limit)
    return {"items": [_shape_item(r) for r in rows], "count": len(rows), "daily_cap": 10}


@app.get("/v1/grades")
def grades(semester: str = Query(default=""), uid: str = Depends(current_user)) -> dict:
    db = _db()
    if settings.demo and not db.items_of(uid, "grade"):
        _seed_demo(uid)
    rows = db.items_of(uid, "grade", source="jw", limit=200)
    if semester:
        rows = [r for r in rows if r["payload"].get("semester") == semester]
    return {"rows": [_shape_item(r)["detail"] for r in rows], "count": len(rows)}


@app.get("/v1/exams")
def exams(semester: str = Query(default=""), uid: str = Depends(current_user)) -> dict:
    db = _db()
    if settings.demo and not db.items_of(uid, "exam"):
        _seed_demo(uid)
    rows = db.items_of(uid, "exam", source="jw", limit=200)
    if semester:
        rows = [r for r in rows if r["payload"].get("semester") == semester]
    return {"rows": [_shape_item(r)["detail"] for r in rows], "count": len(rows)}


@app.get("/v1/status")
def status(uid: str = Depends(current_user)) -> dict:
    """Per-source health, using the B-machine code vocabulary."""
    db = _db()
    out = []
    for source in ("public", "jw", "mystu"):
        last = db.last_run(uid, source)
        out.append({
            "source": source,
            "code": last["code"] if last else None,
            "state": _code_text(last["code"]) if last else "never",
            "detail": (last or {}).get("detail", ""),
            # 排队中：这一轮没拿到执行槽位，App 上显示"排队中"而不是失败
            "queued": "queued" in str((last or {}).get("detail", "")),
            "at": last["started_at"] if last else None,
            "items": (last or {}).get("items_seen", 0),
        })
    return {"sources": out, "bound": db.bound_services(uid), "demo": settings.demo,
            "syncing": is_syncing(uid)}


def _code_text(code: int | None) -> str:
    return {
        CODE_OK: "ok",
        CODE_MAINTENANCE: "maintenance",
        CODE_NEED_INPUT: "need_login",
        1: "failed",
        4: "keystore",
        -1: "running",
    }.get(code, "unknown")


# --------------------------------------------------------------------------
# devices / account
# --------------------------------------------------------------------------

@app.post("/v1/devices")
def add_device(body: DeviceIn, uid: str = Depends(current_user)) -> dict:
    if body.platform not in {"ios", "android"}:
        raise HTTPException(400, "bad_platform")
    name, code = versionlib.parse_pair(body.app_version, body.app_code)
    DB(settings.db_path).add_device(uid, body.platform, body.token, name, code)
    # 顺手告诉这台设备：你装的是不是旧版。客户端拿到 update 就直接弹提示。
    return {"ok": True, "update": versionlib.hint_for(name, code)}


@app.delete("/v1/devices")
def del_device(body: DeviceIn, uid: str = Depends(current_user)) -> dict:
    DB(settings.db_path).remove_device(uid, body.token)
    return {"ok": True}


@app.post("/v1/account/logout")
def logout(uid: str = Depends(current_user)) -> dict:
    # Sessions stay on disk (they belong to the campus systems); only the App
    # token dies. Bumping token_version makes the token that was just used
    # unusable even if it had been copied off the device.
    DB(settings.db_path).bump_token_version(uid)
    return {"ok": True}


@app.delete("/v1/account")
def delete_account(uid: str = Depends(current_user)) -> dict:
    purge_tenant(uid)
    DB(settings.db_path).delete_user(uid)
    return {"ok": True}


# --------------------------------------------------------------------------
# charging (public, shared cache). Realtime bus arrivals are deliberately not
# served: the only provider found (车来了) forbids third-party access, and a
# made-up countdown must never reach a student waiting at a stop.
# --------------------------------------------------------------------------

def _charging_overview_payload() -> dict:
    from . import charging

    if not charging.has_client():
        raise HTTPException(503, "charging_backend_missing")
    return {
        "devices": charging.overview(),
        # 清单口径跟着 charging.py 走，别再在这里写死日期和台数
        "scope": f"已核验 {len(charging.DEVICES)} 台设备（{charging.REGISTRY_VERIFIED_ON}），不代表全校",
        "verified_on": charging.REGISTRY_VERIFIED_ON,
        "method": charging.REGISTRY_METHOD,
        "provider": "第三方充电平台",
    }


@app.get("/v1/charging")
def charging_overview() -> dict:
    """Every registered device in one call, served from a shared 60 s cache."""
    return _charging_overview_payload()


@app.get("/v1/charging/devices")
def charging_devices(q: str = Query(default="")) -> dict:
    from . import charging

    return {"devices": charging.search(q), "live": charging.has_client()}


@app.get("/v1/charging/{code}")
def charging_ports(code: str) -> dict:
    from . import charging

    dev = charging.BY_CODE.get(code)
    if dev is None:
        raise HTTPException(404, "unknown_device")
    try:
        state = charging.cached_ports(code)
    except ImportError:
        raise HTTPException(503, "charging_backend_missing") from None
    except Exception as exc:  # noqa: BLE001 - upstream failures are expected
        raise HTTPException(502, getattr(exc, "code", "charging_unavailable")) from None
    return {"device": dev, "state": state, "state_labels": charging.STATE_LABELS}


@app.get("/v1/health")
def health() -> dict:
    return {"ok": True, "ts": now(), "demo": settings.demo}


@app.get("/v1/meta/version")
def meta_version(name: str | None = Query(default=None), code: int | None = Query(default=None)) -> dict:
    """公开的版本登记：最新版本是什么、我这一版要不要更新。

    不要求登录——装在手机里的旧包如果登录流程本身坏了，也得能先看到更新提示。
    服务端登记在 `app/latest_version.json`，发版时用 `python -m app.version bump` 改。
    """
    cur = versionlib.latest()
    client_name, client_code = versionlib.parse_pair(name, code)
    hint = versionlib.hint_for(client_name, client_code)
    latest_meta = {
        "versionName": cur["versionName"],
        "versionCode": cur["versionCode"],
        "apk": cur.get("apk") or "/download/stu-assistant.apk",
        "notes": cur.get("notes") or [],
        "mandatory": bool(cur.get("mandatory")),
        "releasedAt": cur.get("releasedAt"),
    }
    if cur.get("sha256"):
        latest_meta["sha256"] = cur["sha256"]
    if cur.get("size") is not None:
        latest_meta["size"] = cur["size"]
    return {
        "latest": latest_meta,
        "update": hint,
        "outdated": hint is not None,
    }


# --------------------------------------------------------------------------
# 每日计划（用户自己写的待办，不是学校来的 task）
# --------------------------------------------------------------------------

class PlanIn(BaseModel):
    # 这里只做类型声明，长度/范围一律交给 plan.normalize_fields：
    # pydantic 的约束会先返回 422（英文、字段级），前端拿到的错误没法用；
    # 统一走 normalize_fields 才能给出「标题不能为空」这种中文可操作提示。
    date: str | None = None
    title: str | None = None
    note: str = ""
    start: str | None = None
    end: str | None = None
    priority: int = 0
    sort: int | None = None


class PlanPatchIn(BaseModel):
    date: str | None = None
    title: str | None = None
    note: str | None = None
    start: str | None = None
    end: str | None = None
    priority: int | None = None
    sort: int | None = None


class PlanToggleIn(BaseModel):
    done: bool


class PlanReorderIn(BaseModel):
    date: str = Field(min_length=10, max_length=10)
    ids: list[str] = Field(default_factory=list, max_length=500)


@app.get("/v1/plan")
def plan_list(start: str | None = Query(default=None),
              end: str | None = Query(default=None),
              include_done: bool = Query(default=True),
              uid: str = Depends(current_user)) -> dict:
    from . import plan as planlib

    db = _db()
    items = db.plan_list(uid, start=start, end=end, include_done=include_done)
    # 概览要覆盖全部日期（逾期项可能在所选区间之外），所以第二次不带过滤
    return {"items": items, "summary": planlib.day_summary(db.plan_list(uid), planlib.today_local())}


@app.post("/v1/plan/reorder")
def plan_reorder(body: PlanReorderIn, uid: str = Depends(current_user)) -> dict:
    # 注意：必须挂在 /v1/plan/{plan_id} 之前，否则 "reorder" 会被当成 id
    from . import plan as planlib

    try:
        planlib.normalize_fields({"date": body.date}, partial=True)
    except ValueError as exc:
        raise HTTPException(400, str(exc)) from None
    moved = DB(settings.db_path).plan_reorder(uid, body.date, body.ids)
    return {"ok": True, "moved": moved}


@app.post("/v1/plan")
def plan_create(body: PlanIn, uid: str = Depends(current_user)) -> dict:
    from . import plan as planlib

    try:
        fields = planlib.normalize_fields(body.model_dump(exclude_none=True), partial=False)
    except ValueError as exc:
        raise HTTPException(400, str(exc)) from None
    return DB(settings.db_path).plan_create(uid, fields)


@app.patch("/v1/plan/{plan_id}")
def plan_update(plan_id: str, body: PlanPatchIn, uid: str = Depends(current_user)) -> dict:
    from . import plan as planlib

    try:
        fields = planlib.normalize_fields(body.model_dump(exclude_none=True), partial=True)
    except ValueError as exc:
        raise HTTPException(400, str(exc)) from None
    row = DB(settings.db_path).plan_update(uid, plan_id, fields)
    if row is None:
        raise HTTPException(404, "plan_not_found")
    return row


@app.delete("/v1/plan/{plan_id}")
def plan_delete(plan_id: str, uid: str = Depends(current_user)) -> dict:
    if not DB(settings.db_path).plan_delete(uid, plan_id):
        raise HTTPException(404, "plan_not_found")
    return {"ok": True}


@app.post("/v1/plan/{plan_id}/toggle")
def plan_toggle(plan_id: str, body: PlanToggleIn, uid: str = Depends(current_user)) -> dict:
    row = DB(settings.db_path).plan_toggle(uid, plan_id, body.done)
    if row is None:
        raise HTTPException(404, "plan_not_found")
    return row


# --------------------------------------------------------------------------
# 课表导入（手动录入 / 粘贴 / CSV）——医学院教务系统不通，自己录
#
# 设计：
#   * 解析是纯函数（timetable_import.parse_paste / parse_csv），不落库；
#   * 保存前再校验一遍（validate_doc），前端预览和后端落库用同一套规则；
#   * 落库同时写 manual_timetables 和 items 镜像，于是 GET /v1/timetable
#     拿到的和自动同步的完全同形，Week / Today 不用改一行。
# --------------------------------------------------------------------------

@app.post("/v1/timetable/import/parse")
def timetable_import_parse(body: dict, uid: str = Depends(current_user)) -> dict:
    from . import timetable_import as imp

    return imp.parse_body(body)


@app.post("/v1/timetable/import/save")
def timetable_import_save(body: dict, uid: str = Depends(current_user)) -> dict:
    from . import timetable_import as imp

    return imp.save_body(DB(settings.db_path), uid, body)


@app.get("/v1/timetable/import/template")
def timetable_import_template(uid: str = Depends(current_user)) -> Response:
    from . import timetable_import as imp

    # template_csv() 自带 BOM，Excel 才会认 UTF-8；这里原样发出去，别二次编码。
    return Response(
        content=imp.template_csv(),
        media_type="text/csv; charset=utf-8",
        headers={"Content-Disposition": 'attachment; filename="timetable-template.csv"'},
    )


@app.get("/v1/timetable/manual")
def timetable_manual_get(semester: str = Query(default=""),
                         uid: str = Depends(current_user)) -> dict:
    from . import timetable_import as imp

    return imp.load_body(DB(settings.db_path), uid, semester)


@app.delete("/v1/timetable/manual")
def timetable_manual_delete(semester: str = Query(default=""),
                            uid: str = Depends(current_user)) -> dict:
    from . import timetable_import as imp

    if not semester:
        raise HTTPException(400, "请先指定学期")
    return imp.delete_body(DB(settings.db_path), uid, semester)


# --------------------------------------------------------------------------
# 医学院教务（强智「教学服务平台」，jwgl.med.stu.edu.cn）
#
# 和主校区完全是两回事：那边是正方 + HTML 抓取，这边是 JSON API + token 头，
# 而且登录强制图形验证码。所以流程是「取图 → 人看图打字 → 换 token」，
# 密码只在换 token 那一次用掉，落库的只有 token。
# --------------------------------------------------------------------------

class MedLoginIn(BaseModel):
    # mode: sso（默认，走学校统一认证，学生平时用的那组账号密码，无验证码）
    #       local（教务本地口令，需要图形验证码）
    mode: str = "sso"
    username: str = ""
    password: str = ""
    verify_code: str = ""
    yzm_code: str = ""


class MedSyncIn(BaseModel):
    # 医学院接口不返回学期号，只能由调用方告诉我们「这一份算哪个学期」。
    semester: str = ""


def _med_semester_fallback() -> str:
    """按日期推一个学期号：9–1 月算 X-(X+1)-1，2–8 月算 (X-1)-X-2。"""
    today = time.localtime()
    year, month = today.tm_year, today.tm_mon
    if month >= 9:
        return f"{year}-{year + 1}-1"
    if month == 1:
        return f"{year - 1}-{year}-1"
    return f"{year - 1}-{year}-2"


@app.get("/v1/med/captcha")
def med_captcha(uid: str = Depends(current_user)) -> dict:
    from . import med_jw as medlib

    try:
        return medlib.captcha_image(medlib.new_yzm_code())
    except medlib.MedError:
        raise HTTPException(502, "med_unreachable") from None


@app.post("/v1/med/login")
def med_login(body: MedLoginIn, uid: str = Depends(current_user)) -> dict:
    from . import med_jw as medlib

    if not body.username.strip() or not body.password:
        raise HTTPException(400, "账号和密码都要填。")
    local = body.mode.strip().lower() == "local"
    try:
        if local:
            res = medlib.login(
                body.username.strip(), body.password, body.verify_code, body.yzm_code
            )
        else:
            res = medlib.cas_login(body.username.strip(), body.password)
    except medlib.MedError as exc:
        raise HTTPException(502, str(exc)) from None

    if not res.get("ok"):
        # 验证码错、口令错都会走到这里；文案已经翻成中文了
        raise HTTPException(400, res.get("error") or "医学院没给出原因，稍后再试。")

    token = str(res.get("token") or "")
    if not token:
        raise HTTPException(400, "医学院没有返回登录凭证，稍后再试。")
    user = res.get("user") or {}
    name = str(user.get("userxm") or "")
    DB(settings.db_path).med_session_save(
        uid, username=body.username.strip(), name=name, token=token
    )
    return {"ok": True, "name": name}


@app.get("/v1/med/status")
def med_status(uid: str = Depends(current_user)) -> dict:
    row = DB(settings.db_path).med_session_get(uid)
    if row is None:
        return {"linked": False, "username": "", "name": "", "updated_at": None}
    return {
        "linked": True,
        "username": row["username"],
        "name": row["name"],
        "updated_at": row["updated_at"],
    }


@app.post("/v1/med/sync")
def med_sync(body: MedSyncIn, uid: str = Depends(current_user)) -> dict:
    from . import med_jw as medlib
    from . import timetable_import as imp

    db = DB(settings.db_path)
    row = db.med_session_get(uid)
    if row is None:
        raise HTTPException(400, "not_linked")

    semester = body.semester.strip() or _med_semester_fallback()
    try:
        doc = medlib.fetch_timetable(row["token"], semester=semester)
    except medlib.MedError as exc:
        # 凭证过期就把那份 token 清掉，前端会提示重新连一次
        code = str(getattr(exc, "code", "") or "")
        if code in {"med_expired", "unauthorized", "401"}:
            db.med_session_delete(uid)
            raise HTTPException(400, "med_expired") from None
        raise HTTPException(502, str(exc)) from None

    # 落库走手动课表同一条路：写 manual_timetables + items 镜像，
    # 于是 GET /v1/timetable 拿到的和自动同步的完全同形，前端一行不用改。
    imp.save_manual(db, uid, semester, doc, school="med", note="医学院自动同步")
    return medlib.sync_result(doc)


@app.delete("/v1/med/session")
def med_unlink(uid: str = Depends(current_user)) -> dict:
    return {"ok": DB(settings.db_path).med_session_delete(uid)}


# --------------------------------------------------------------------------
# today 一键课表导出（一次性短码，不含任何用户身份或凭据）
# --------------------------------------------------------------------------

class TodayExportIn(BaseModel):
    semester: str | None = Field(default=None, max_length=32)


class TodayClaimIn(BaseModel):
    code: str = Field(default="", max_length=64)


@app.post("/v1/export/today")
def export_today_create(
    body: TodayExportIn | None = Body(default=None),
    uid: str = Depends(current_user),
) -> dict:
    from . import today_export

    if not today_export_limiter.allow(uid):
        raise HTTPException(429, "too_many_attempts")
    db = DB(settings.db_path)
    if settings.demo and not db.items_of(uid, "timetable"):
        _seed_demo(uid)
    semester = (body.semester or "").strip() if body else ""
    ticket = today_export.create_export_ticket(db, uid, semester=semester)
    if ticket is None:
        raise HTTPException(404, "no_timetable")
    return ticket


@app.post("/v1/export/today/claim")
def export_today_claim(body: TodayClaimIn, request: Request) -> dict:
    from . import today_export

    if not today_claim_limiter.allow(_client_ip(request)):
        raise HTTPException(429, "too_many_attempts")
    snapshot = today_export.claim_export_ticket(DB(settings.db_path), body.code)
    if snapshot is None:
        raise HTTPException(404, "ticket_invalid_or_expired")
    return snapshot


# --------------------------------------------------------------------------
# pure-public endpoints (no auth, zero user/tenant reads, IP rate-limited)
# --------------------------------------------------------------------------

def _shape_public_notice(rec: dict, *, updated_at: float) -> dict | None:
    if not isinstance(rec, dict):
        return None
    src = str(rec.get("source") or "public").strip().lower()
    if src and src != "public":
        return None
    raw_id = str(rec.get("id") or rec.get("external_id") or rec.get("url") or "").strip()
    if not raw_id:
        sig = f"{rec.get('title', '')}|{rec.get('published_at', '')}|{rec.get('category', '')}"
        raw_id = "public:notice:" + hashlib.sha256(sig.encode("utf-8")).hexdigest()[:24]
    detail = {k: v for k, v in rec.items() if k not in {"external_id", "id"}}
    detail["source"] = "public"
    detail.setdefault("kind", "notice")
    return {
        "id": raw_id,
        "kind": "notice",
        "source": "public",
        "title": str(rec.get("title") or ""),
        "updated_at": updated_at,
        "detail": detail,
    }


@app.get("/v1/public/notices")
def public_notices(
    request: Request,
    limit: int = Query(default=30, ge=1, le=100),
) -> dict:
    """学校官网公开通知（免登录、零租户读取、复用全局公开缓存）。"""
    if not public_notices_limiter.allow(_client_ip(request)):
        raise HTTPException(429, "too_many_attempts")
    if settings.demo:
        ts = now()
        records = demo.demo_notices()[:limit]
    else:
        from . import collectors

        result = collectors.collect_public_shared(None, limit=limit)
        ts = collectors.public_cache_timestamp() or now()
        records = list(result.kind_records.get("notice") or [])[:limit]

    items: list[dict] = []
    for rec in records:
        shaped = _shape_public_notice(rec, updated_at=ts)
        if shaped is not None:
            items.append(shaped)
    return {"items": items, "count": len(items)}


@app.get("/v1/public/bus")
def public_bus(request: Request) -> dict:
    """公共校园公交时刻与动态（免登录、按 IP 限流）。"""
    if not public_bus_limiter.allow(_client_ip(request)):
        raise HTTPException(429, "too_many_attempts")
    from . import bus as buslib

    return buslib.snapshot()


@app.get("/v1/public/charging")
def public_charging_overview(request: Request) -> dict:
    """公共充电桩实时状态（免登录、共享缓存、按 IP 限流）。"""
    if not public_charging_limiter.allow(_client_ip(request)):
        raise HTTPException(429, "too_many_attempts")
    return _charging_overview_payload()


@app.post("/v1/public/export/today")
async def public_export_today_create(request: Request) -> dict:
    """匿名一次性 today 课表中转码（免登录、严格体积与白名单校验、零 PII）。"""
    from . import today_export

    if not public_today_export_limiter.allow(_client_ip(request)):
        raise HTTPException(429, "too_many_attempts")

    content_length = request.headers.get("content-length")
    if content_length:
        try:
            if int(content_length) > today_export.MAX_ANONYMOUS_JSON_BYTES:
                raise HTTPException(413, "payload_too_large")
        except ValueError:
            pass

    chunks: list[bytes] = []
    total_bytes = 0
    async for chunk in request.stream():
        total_bytes += len(chunk)
        if total_bytes > today_export.MAX_ANONYMOUS_JSON_BYTES:
            raise HTTPException(413, "payload_too_large")
        chunks.append(chunk)
    raw_bytes = b"".join(chunks)
    if not raw_bytes.strip():
        raise HTTPException(404, "no_timetable")

    try:
        payload = json.loads(raw_bytes.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        raise HTTPException(400, "invalid_json") from None

    try:
        ticket = today_export.create_anonymous_export_ticket(DB(settings.db_path), payload)
    except today_export.AnonymousExportError as exc:
        raise HTTPException(exc.status_code, exc.code) from None

    if ticket is None:
        raise HTTPException(404, "no_timetable")
    return ticket


@app.api_route("/v1/{rest:path}", methods=["GET", "POST", "DELETE"], include_in_schema=False)
def api_not_found(rest: str) -> None:
    # Unknown API paths must answer JSON 404, never fall through to index.html.
    raise HTTPException(404, "not_found")


# --------------------------------------------------------------------------
# the browser version (web/dist), same origin as the API
# --------------------------------------------------------------------------

if settings.web_dir and settings.web_dir.is_dir():
    import mimetypes

    from fastapi.responses import FileResponse

    mimetypes.add_type("application/vnd.android.package-archive", ".apk")
    mimetypes.add_type("application/manifest+json", ".webmanifest")

    import os

    _WEB = os.path.abspath(str(settings.web_dir))
    _INDEX = os.path.join(_WEB, "index.html")

    def _inside_web(path: str) -> str | None:
        """The file a URL path names inside the web folder, or None.

        Pure path arithmetic (no filesystem resolve): `..` segments, other
        drives and absolute paths can never leave the folder, and a file that
        is briefly locked (antivirus scanning a fresh APK) still matches.
        """
        if not path or "\x00" in path:
            return None
        candidate = os.path.normpath(os.path.join(_WEB, path))
        try:
            if os.path.commonpath([_WEB, candidate]) != _WEB:
                return None
        except ValueError:  # another drive on Windows
            return None
        return candidate if os.path.isfile(candidate) else None

    @app.api_route("/{path:path}", methods=["GET", "HEAD"], include_in_schema=False)
    def web_app(path: str) -> FileResponse:
        target = _inside_web(path)
        if target:
            # hashed bundles never change; everything else must revalidate so a
            # deploy reaches users on their next visit
            immutable = path.startswith("assets/")
            cache = "public, max-age=31536000, immutable" if immutable else "no-cache"
            if target.endswith(".apk"):
                return FileResponse(target, filename=os.path.basename(target), headers={"Cache-Control": cache})
            return FileResponse(target, headers={"Cache-Control": cache})
        if path.startswith("download/"):
            raise HTTPException(404, "not_found")
        return FileResponse(_INDEX, headers={"Cache-Control": "no-cache"})
