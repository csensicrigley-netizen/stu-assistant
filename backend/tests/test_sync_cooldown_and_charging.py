from __future__ import annotations

from dataclasses import replace
import threading
import time
from pathlib import Path

from app import charging, sync, tenancy
from app.collectors import CODE_NEED_INPUT, CODE_OK, CollectResult
from app.config import settings
from app.db import DB


def _setup_user(tmp_path: Path, monkeypatch) -> tuple[DB, str]:
    custom = replace(settings, root=tmp_path, db_path=tmp_path / "app.db", sync_min_interval=600)
    monkeypatch.setattr(sync, "settings", custom)
    monkeypatch.setattr(tenancy, "settings", custom)
    monkeypatch.setattr(tenancy.Tenant, "vault", lambda self: object())
    db = DB(custom.db_path)
    user = db.create_user("sync-test@example.com", "hash")
    db.mark_bound(user["id"], "jw", "h1")
    return db, user["id"]


def test_bypass_cooldown_runs_immediately_after_expired_session(tmp_path: Path, monkeypatch) -> None:
    db, uid = _setup_user(tmp_path, monkeypatch)
    run_id = db.start_run(uid, "jw")
    db.finish_run(run_id, CODE_NEED_INPUT, "课表：login_expired")

    calls: list[str] = []

    def fake_collect(_vault, source: str) -> CollectResult:
        calls.append(source)
        return CollectResult(source, CODE_OK, "学期 2026-2027-1", {"timetable": []})

    monkeypatch.setattr(sync, "collect", fake_collect)

    # Without bypass_cooldown right at T+0s, force=True respects the short 5s retry guard
    rep_wait = sync.sync_user(uid, ["jw"], force=True)
    assert rep_wait[0]["skipped"] is True

    # Right after /v1/relogin or /v1/bind, bypass_cooldown=True MUST run immediately
    rep_now = sync.sync_user(uid, ["jw"], force=True, bypass_cooldown=True)
    assert rep_now[0]["code"] == CODE_OK
    assert calls == ["jw"]
    assert db.last_run(uid, "jw")["code"] == CODE_OK


def test_force_retries_failed_run_before_60s_but_keeps_60s_after_ok(tmp_path: Path, monkeypatch) -> None:
    db, uid = _setup_user(tmp_path, monkeypatch)

    # Previous run failed 10 seconds ago -> force=True should retry (not wait 60s)
    with db.conn() as c:
        c.execute(
            "INSERT INTO sync_runs(user_id,source,code,detail,started_at,ended_at) VALUES(?,?,?,?,?,?)",
            (uid, "jw", CODE_NEED_INPUT, "课表：login_expired", time.time() - 10, time.time() - 9),
        )

    monkeypatch.setattr(
        sync,
        "collect",
        lambda _v, s: CollectResult(s, CODE_OK, "ok", {}),
    )
    rep = sync.sync_user(uid, ["jw"], force=True)
    assert rep[0]["code"] == CODE_OK

    # Immediately after an OK run, force=True still enforces 60s cooldown
    rep2 = sync.sync_user(uid, ["jw"], force=True)
    assert rep2[0]["skipped"] is True


def test_start_sync_queues_bypass_while_sync_running(tmp_path: Path, monkeypatch) -> None:
    db, uid = _setup_user(tmp_path, monkeypatch)
    first_entered = threading.Event()
    release_first = threading.Event()
    second_done = threading.Event()
    calls: list[int] = []

    def fake_collect(_vault, source: str) -> CollectResult:
        idx = len(calls) + 1
        calls.append(idx)
        if idx == 1:
            first_entered.set()
            release_first.wait(timeout=3.0)
            return CollectResult(source, CODE_NEED_INPUT, "课表：login_expired")
        second_done.set()
        return CollectResult(source, CODE_OK, "ok", {})

    monkeypatch.setattr(sync, "collect", fake_collect)

    assert sync.start_sync(uid, ["jw"], force=False) is True
    assert first_entered.wait(timeout=2.0)

    # Relogin finishes while initial sync is still running -> queued as bypass
    assert sync.start_sync(uid, ["jw"], force=True, bypass_cooldown=True) is False
    release_first.set()

    assert second_done.wait(timeout=3.0)
    # Wait for thread exit
    for _ in range(40):
        if not sync.is_syncing(uid):
            break
        time.sleep(0.05)
    assert calls == [1, 2]
    assert db.last_run(uid, "jw")["code"] == CODE_OK


def test_charging_overview_swr_returns_immediately(monkeypatch) -> None:
    charging._CACHE.clear()
    now = time.time()
    # Seed stale-but-usable cache (between FRESH_SECONDS=120 and KEEP_SECONDS=900)
    for dev in charging.DEVICES:
        charging._CACHE[dev["code"]] = (now - 300, {"ports": [], "counts": {"free": 1}})

    refreshed = threading.Event()

    def slow_ports(code: str, capacity: int) -> dict:
        time.sleep(0.05)
        refreshed.set()
        return {"ports": [], "counts": {"free": 2}}

    monkeypatch.setattr(charging, "ports", slow_ports)

    t0 = time.monotonic()
    rows = charging.overview()
    elapsed = time.monotonic() - t0

    assert len(rows) == len(charging.DEVICES)
    assert all(r["state"] is not None for r in rows)
    assert elapsed < 0.25  # immediate SWR return without blocking on slow upstream
    assert refreshed.wait(timeout=2.0)
