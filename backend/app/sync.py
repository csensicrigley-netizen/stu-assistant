"""Sync orchestration: rate limit -> collect -> persist -> notify.

A sync runs on a background thread, one per user, so the request that starts
it returns at once and the App polls /v1/status. Sources run in order of
importance (timetable first) and each result is saved the moment it is in, so
the App can show the timetable before MySTU has finished.

Being a good neighbour to the school systems:
  * each source is refreshed at most every 10 minutes per user (1 minute when
    the user taps "sync now");
  * at most a few users talk to one school system at the same moment;
  * the public notice listings are shared by all users (collectors.py).
"""
from __future__ import annotations

import threading
import time

from .collectors import CODE_MAINTENANCE, CODE_NEED_INPUT, CODE_OK, collect
from .config import settings
from .db import DB
from .tenancy import tenant_scope

# Which collected kind is a snapshot (replace) vs a stream (upsert-new).
SNAPSHOT_KINDS = {"timetable"}

# 采集源 -> 它在租户 vault 里用的会话名。
# OA 通知挂在 public 源上，但它读的是 WebVPN 会话，所以重登时要认 "webvpn"。
SESSION_FOR = {"jw": "jw", "mystu": "mystu"}

ORDER = ("jw", "mystu", "public")
FORCE_MIN_INTERVAL = 60
FAILED_RETRY_INTERVAL = 5

_SLOTS = {
    "jw": threading.BoundedSemaphore(3),
    "mystu": threading.BoundedSemaphore(3),
    "public": threading.BoundedSemaphore(2),
}

_RUNNING: dict[str, threading.Thread] = {}
_PENDING_BYPASS: dict[str, set[str]] = {}
_RUNNING_GUARD = threading.Lock()


def _cooldown_ok(db: DB, uid: str, source: str, *, force: bool = False,
                 bypass_cooldown: bool = False) -> tuple[bool, float]:
    if bypass_cooldown:
        return True, 0.0
    last = db.last_run(uid, source)
    if not last:
        return True, 0.0
    elapsed = time.time() - (last["started_at"] or 0)
    if force:
        # 上一轮失败/会话过期（如刚重新登录完）：只留极短防连点间隔，不能被 60s 冷却吞掉。
        min_wait = FORCE_MIN_INTERVAL if last["code"] == CODE_OK else FAILED_RETRY_INTERVAL
        return elapsed >= min_wait, max(0.0, min_wait - elapsed)
    return elapsed >= settings.sync_min_interval, max(0.0, settings.sync_min_interval - elapsed)


def sync_user(uid: str, sources: list[str] | None = None, *, force: bool = False,
              bypass_cooldown: bool = False) -> list[dict]:
    db = DB(settings.db_path)
    wanted = set(sources or ORDER)
    report: list[dict] = []

    for source in [s for s in ORDER if s in wanted]:
        allowed, wait = _cooldown_ok(db, uid, source, force=force, bypass_cooldown=bypass_cooldown)
        if not allowed:
            report.append({"source": source, "code": -1, "skipped": True, "retry_after": round(wait)})
            continue

        bound = {b["service"] for b in db.bound_services(uid)}
        if source in {"jw", "mystu"} and source not in bound:
            report.append({"source": source, "code": -1, "skipped": True, "reason": "not_bound"})
            continue

        # public 源现在只读学校官网的公开栏目：网站公开页面，不需要登录、
        # 不需要授权、也不需要 WebVPN 会话（OA 那条线已整体下线）。

        # 数千人同时首同步时，直接排队挤 3 个槽位会让请求线程堆满。
        # 拿不到槽位就先告诉 App"在排队"，下轮再来，不阻塞。
        if not _SLOTS[source].acquire(blocking=False):
            report.append({"source": source, "code": -1, "skipped": True, "reason": "queued",
                           "retry_after": 20})
            continue

        run_id = db.start_run(uid, source)
        try:
            with tenant_scope(uid) as tenant:
                vault = tenant.vault()
                result = collect(vault, source)
        except Exception as exc:  # noqa: BLE001 - never let one source kill the sweep
            db.finish_run(run_id, 1, type(exc).__name__)
            report.append({"source": source, "code": 1, "detail": type(exc).__name__})
            continue
        finally:
            _SLOTS[source].release()

        fresh_total = 0
        if result.code == CODE_OK:
            for kind, records in result.kind_records.items():
                if kind in SNAPSHOT_KINDS:
                    db.replace_kind(uid, source, kind, _flatten_timetable(records))
                    continue
                if source == "mystu" and kind in {"course", "task"}:
                    db.reconcile_legacy_mystu(
                        uid,
                        kind,
                        records,
                        prune_unmatched=bool(getattr(result, "can_prune_legacy", False)),
                    )
                fresh = db.upsert_items(uid, source, kind, records)
                fresh_total += len(fresh)
                if fresh:
                    _notify_new(uid, source, kind, fresh)

        db.finish_run(run_id, result.code, result.detail, fresh_total)
        report.append({"source": source, "code": result.code, "detail": result.detail,
                       "new": fresh_total, "total": result.total})

    return report


def start_sync(uid: str, sources: list[str] | None = None, *, force: bool = False,
               bypass_cooldown: bool = False) -> bool:
    """Start a background sync for this user; False when one is already running.

    When `bypass_cooldown=True` (right after a fresh login/bind/relogin) arrives
    while an older sync thread is still finishing, queue those sources so they
    run immediately after the current pass instead of being silently dropped.
    """
    with _RUNNING_GUARD:
        running = _RUNNING.get(uid)
        if running and running.is_alive():
            if bypass_cooldown:
                _PENDING_BYPASS.setdefault(uid, set()).update(sources or ORDER)
            return False

        def work() -> None:
            cur_sources = list(sources) if sources else None
            cur_force = force
            cur_bypass = bypass_cooldown
            try:
                while True:
                    sync_user(uid, cur_sources, force=cur_force, bypass_cooldown=cur_bypass)
                    with _RUNNING_GUARD:
                        pending = _PENDING_BYPASS.pop(uid, None)
                        if not pending:
                            if _RUNNING.get(uid) is threading.current_thread():
                                _RUNNING.pop(uid, None)
                            return
                    cur_sources = list(pending)
                    cur_force = True
                    cur_bypass = True
            except Exception:
                with _RUNNING_GUARD:
                    _PENDING_BYPASS.pop(uid, None)
                    if _RUNNING.get(uid) is threading.current_thread():
                        _RUNNING.pop(uid, None)
                raise

        thread = threading.Thread(target=work, name=f"sync-{uid[:8]}", daemon=True)
        _RUNNING[uid] = thread
        thread.start()
        return True


def is_syncing(uid: str) -> bool:
    with _RUNNING_GUARD:
        running = _RUNNING.get(uid)
        return bool(running and running.is_alive())


def _flatten_timetable(records: list[dict]) -> list[dict]:
    """Keep stu-mcp's whole timetable document (one row per semester), including
    the fields the App shows as warnings: pending notes, unarranged courses and
    whether the read was complete."""
    out: list[dict] = []
    for doc in records:
        semester = doc.get("semester") or ""
        out.append({
            "external_id": f"doc:{semester}",
            "title": f"{semester} 课表",
            "semester": semester,
            "status": doc.get("status", "ok"),
            "checked_at": doc.get("checked_at"),
            "courses": doc.get("courses", []),
            "unarranged": doc.get("unarranged", []),
            "unplaced_details": doc.get("unplaced_details", []),
            "pending": doc.get("pending", []),
            "coverage": doc.get("coverage", {}),
        })
    return out


def _notify_new(uid: str, source: str, kind: str, fresh: list[dict]) -> None:
    if kind not in {"notice", "grade", "exam", "task"}:
        return
    from .push import push_many

    titles = [r.get("title") or r.get("course_name") or "新条目" for r in fresh[:3]]
    push_many(uid, kind=kind, source=source, count=len(fresh), titles=titles,
              silence_maintenance=True)


def healthy_code(code: int) -> bool:
    return code == CODE_OK or code == CODE_MAINTENANCE or code == -1
