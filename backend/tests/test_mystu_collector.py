"""Regression tests for stu-mcp v0.8.1 primary collect_mystu, fallback, and legacy DB migration."""
from __future__ import annotations

from dataclasses import replace
import sys
from pathlib import Path

import pytest
from stu_mcp.collection import Collection
from stu_mcp.features.mystu import parser as mystu_parser
from stu_mcp.features.mystu import service as mystu_service
from stu_mcp.parsing import clean as stu_clean
from stu_mcp.parsing import item_id as stu_item_id
from stu_mcp.runtime import AppError

from app import collectors, mystu_api, sync, tenancy
from app import config as configmod
from app.collectors import (
    CODE_FAILED,
    CODE_KEYSTORE,
    CODE_MAINTENANCE,
    CODE_NEED_INPUT,
    CODE_OK,
    CollectResult,
)
from app.config import settings
from app.db import DB


class _FakeVault:
    def __init__(self, cookies: list[dict] | None = None) -> None:
        self._cookies = cookies if cookies is not None else [
            {"name": "_UT_", "value": "tok", "domain": "my.stu.edu.cn", "path": "/", "secure": True}
        ]

    def load(self, service: str) -> dict:
        if service == "mystu":
            return {"cookies": list(self._cookies)}
        return {}


def _patch_tcp_ok(monkeypatch) -> None:
    monkeypatch.setattr(collectors, "tcp_probe", lambda _url, **_kw: (True, "open"))


# --------------------------------------------------------------------------
# 1. Canonical ID & shape parity between mystu_api fallback and stu-mcp v0.8.1
# --------------------------------------------------------------------------

def test_mystu_api_canonical_ids_and_task_filter_match_stu_mcp(monkeypatch) -> None:
    assert mystu_api._clean("  实验三\n\t 二叉树  ") == stu_clean("  实验三\n\t 二叉树  ")
    assert mystu_api._item_id("mystu", "course", "5001") == stu_item_id("mystu", "course", "5001")
    assert mystu_api._item_id("mystu", "task", "5001", "https://my.stu.edu.cn/x") == stu_item_id(
        "mystu", "task", "5001", "https://my.stu.edu.cn/x"
    )
    assert mystu_api._course_url("http://my.stu.edu.cn/courses/elc/course/view.php?id=123") == (
        mystu_parser.course_url("http://my.stu.edu.cn/courses/elc/course/view.php?id=123")
    )

    course_payload = {
        "fields": "id,name,teacher,url,courseCode,attendanceYear,attendanceSemester",
        "items": [
            # Older semester with reused course id AND a distinct older-term course: both must be excluded when newer term exists.
            [5001, "数据结构（旧）", "旧老师", "https://my.stu.edu.cn/courses/campus/course/view.php?id=111", "CS101", 2025, 2],
            [5002, "旧学期独立课", "旧老师2", "https://my.stu.edu.cn/courses/campus/course/view.php?id=222", "CS102", 2025, 2],
            [5001, "数据结构与算法", "周景行", "https://my.stu.edu.cn/courses/campus/course/view.php?id=888", "CS201", 2026, 1],
        ],
    }
    act_payload = {
        "courseActivities": [
            {
                "activityId": 9001,
                "activityTitle": "  实验三\n  二叉树遍历 ",
                "activityCategory": "assignment",
                "activityUrl": "https://my.stu.edu.cn/courses/campus/mod/assign/view.php?id=9001",
                "additionalDueDate": 1793548740000,
                "description": "完成二叉树遍历",
            },
            {
                "activityId": 9002,
                "activityTitle": "  随堂测验  二 ",
                "activityCategory": "quiz",
                "activityUrl": "",
                "additionalDueDate": 0,
            },
            {
                "activityId": 9003,
                "activityTitle": "作业页补截止时间",
                "activityCategory": "assign",
                "activityUrl": "https://my.stu.edu.cn/courses/campus/mod/assign/view.php?id=9003",
                "additionalDueDate": 0,
            },
            # Non-task resources & missing category must match stu-mcp and be excluded from tasks.
            {
                "activityId": 9004,
                "activityTitle": "课程课件 PDF",
                "activityCategory": "resource",
                "activityUrl": "https://my.stu.edu.cn/courses/campus/mod/resource/view.php?id=9004",
            },
            {
                "activityId": 9005,
                "activityTitle": "未标分类活动",
                "activityCategory": "",
                "activityUrl": "https://my.stu.edu.cn/courses/campus/mod/url/view.php?id=9005",
            },
        ]
    }
    detail_html = (
        '<div id="page-mod-assign-view"><div id="region-main">'
        '<table class="submissionstatustable">'
        '<tr><th>截止日期</th><td>2026-11-05 23:59</td></tr>'
        '<tr><th>提交状态</th><td>未提交</td></tr>'
        '</table></div></div>'
    )

    class _FakeResp:
        def __init__(self, *, status_code: int = 200, json_data=None, text: str = "") -> None:
            self.status_code = status_code
            self._json = json_data
            self.text = text

        def json(self):
            return self._json

    class _FakeHttpxClient:
        def __init__(self, **_kw) -> None:
            pass

        def __enter__(self):
            return self

        def __exit__(self, *_exc) -> bool:
            return False

        def get(self, url: str, params=None):
            if url.endswith("/user/validate"):
                return _FakeResp(json_data={"id": "u1", "username": "2023001"})
            if url.endswith("/course/query"):
                return _FakeResp(json_data=course_payload)
            if url.endswith("/courseactivity/query"):
                assert params["moodleCourseId"] == "888"
                return _FakeResp(json_data=act_payload)
            if url.endswith("view.php?id=9003"):
                return _FakeResp(text=detail_html)
            raise AssertionError(f"Unexpected URL: {url}")

    class _FakeCampusHTTP:
        def __init__(self, _source: str, _state=None) -> None:
            pass

        def __enter__(self):
            return self

        def __exit__(self, *_exc) -> bool:
            return False

        def json(self, url: str) -> dict:
            if "/user/validate" in url:
                return {"id": "u1", "username": "2023001"}
            if "/course/query" in url:
                return course_payload
            if "/courseactivity/query" in url:
                return act_payload
            if "/userschedule/query" in url:
                return {"items": []}
            raise AssertionError(f"Unexpected JSON URL: {url}")

        def text(self, url: str) -> str:
            if "id=9001" in url or "id=9003" in url:
                return detail_html
            raise AssertionError(f"Unexpected text URL: {url}")

    import httpx

    monkeypatch.setattr(httpx, "Client", _FakeHttpxClient)
    vault = _FakeVault()
    fallback = mystu_api.collect(vault, limit=40)
    native = mystu_service.mystu(vault, 30, http_factory=_FakeCampusHTTP)

    assert fallback["ok"] is True
    native_courses = [i for i in native.items if i["kind"] == "course"]
    native_tasks = [i for i in native.items if i["kind"] == "task"]

    assert [c["id"] for c in fallback["courses"]] == [c["id"] for c in native_courses]
    assert [t["id"] for t in fallback["tasks"]] == [t["id"] for t in native_tasks]
    assert len(fallback["tasks"]) == 3  # resource + empty category filtered out

    t1, t2, t3 = fallback["tasks"]
    assert t1["due_at"].endswith("+08:00") and t1["dueMs"] == 1793548740000
    assert t2["due_at"] is None and t2["dueMs"] is None
    assert t3["due_at"] == "2026-11-05T23:59:00+08:00" and t3["dueMs"] is not None
    assert all("school_status" in t and t["school_status"] is None for t in fallback["tasks"])


# --------------------------------------------------------------------------
# 2. Primary stu-mcp path, error classification & fallback policy
# --------------------------------------------------------------------------

def test_collect_mystu_uses_stu_mcp_primary_and_maps_kinds(monkeypatch) -> None:
    _patch_tcp_ok(monkeypatch)
    fallback_called = False

    def _boom_fallback(*_a, **_kw):
        nonlocal fallback_called
        fallback_called = True
        raise AssertionError("fallback must not run on primary success")

    monkeypatch.setattr(mystu_api, "collect", _boom_fallback)

    coll = Collection(
        items=[
            {"id": stu_item_id("mystu", "course", "101"), "kind": "course", "title": "高数", "course_id": "101"},
            {
                "id": stu_item_id("mystu", "task", "101", "https://my.stu.edu.cn/courses/elc/mod/assign/view.php?id=1"),
                "kind": "task",
                "title": "作业一",
                "course": "高数",
                "due_at": "2026-11-02T23:59:00+08:00",
                "school_status": "未提交",
                "body": "完成习题 1-5",
            },
            {"id": stu_item_id("mystu", "resource", "101", "slide1"), "kind": "resource", "title": "PPT"},
            {"id": stu_item_id("mystu", "event", "ev1", "答疑"), "kind": "event", "title": "答疑"},
        ],
        coverage={"selected_courses": 1},
    )
    monkeypatch.setattr(mystu_service, "mystu", lambda _v, _limit: coll)

    res = collectors.collect_mystu(object(), limit=30)
    assert res.code == CODE_OK
    assert not fallback_called
    assert len(res.kind_records["course"]) == 1
    assert len(res.kind_records["task"]) == 1
    assert len(res.kind_records["schedule"]) == 1
    assert res.kind_records["task"][0]["school_status"] == "未提交"
    assert res.can_prune_legacy is True
    assert "1 门课程，1 项作业" in res.detail


def test_collect_mystu_disables_pruning_when_courses_exceed_limit(monkeypatch) -> None:
    _patch_tcp_ok(monkeypatch)
    coll = Collection(
        items=[{"id": stu_item_id("mystu", "course", "1"), "kind": "course", "title": "课1", "course_id": "1"}],
        limited=True,
        coverage={"selected_courses": 35},
    )
    monkeypatch.setattr(mystu_service, "mystu", lambda _v, _limit: coll)

    res = collectors.collect_mystu(object(), limit=30)
    assert res.code == CODE_OK
    assert res.can_prune_legacy is False
    assert "部分活动超出读取上限" in res.detail


@pytest.mark.parametrize(
    "err_code",
    ["needs_login", "login_expired", "session_invalid", "session_changed", "needs_elc_login"],
)
def test_collect_mystu_auth_errors_return_need_input_without_fallback(monkeypatch, err_code: str) -> None:
    _patch_tcp_ok(monkeypatch)
    monkeypatch.setattr(
        mystu_api,
        "collect",
        lambda *_a, **_kw: pytest.fail("mystu_api fallback must not run on auth failure"),
    )

    def _raise_auth(_v, _limit):
        raise AppError(err_code, "auth required", "mystu")

    monkeypatch.setattr(mystu_service, "mystu", _raise_auth)
    res = collectors.collect_mystu(object())
    assert res.code == CODE_NEED_INPUT
    assert err_code in res.detail


def test_collect_mystu_keystore_error_never_falls_back(monkeypatch) -> None:
    _patch_tcp_ok(monkeypatch)
    monkeypatch.setattr(
        mystu_api,
        "collect",
        lambda *_a, **_kw: pytest.fail("mystu_api fallback must not run on keystore failure"),
    )

    def _raise_ks(_v, _limit):
        raise AppError("secure_storage_unavailable", "keystore broken", "mystu")

    monkeypatch.setattr(mystu_service, "mystu", _raise_ks)
    res = collectors.collect_mystu(object())
    assert res.code == CODE_KEYSTORE


@pytest.mark.parametrize(
    "err_code",
    [
        "network_error",
        "authentication_network_error",
        "request_timeout",
        "request_deadline",
        "source_unavailable",
        "rate_limited",
    ],
)
def test_collect_mystu_maintenance_errors_never_fall_back(monkeypatch, err_code: str) -> None:
    _patch_tcp_ok(monkeypatch)
    monkeypatch.setattr(
        mystu_api,
        "collect",
        lambda *_a, **_kw: pytest.fail("mystu_api fallback must not run on maintenance/network error"),
    )

    def _raise_maint(_v, _limit):
        raise AppError(err_code, "upstream busy", "mystu")

    monkeypatch.setattr(mystu_service, "mystu", _raise_maint)
    res = collectors.collect_mystu(object())
    assert res.code == CODE_MAINTENANCE
    assert err_code in res.detail


def test_collect_mystu_tcp_probe_failure_returns_maintenance(monkeypatch) -> None:
    monkeypatch.setattr(collectors, "tcp_probe", lambda _url, **_kw: (False, "timeout"))
    monkeypatch.setattr(mystu_service, "mystu", lambda *_a, **_kw: pytest.fail("must not call stu-mcp"))
    res = collectors.collect_mystu(object())
    assert res.code == CODE_MAINTENANCE


@pytest.mark.parametrize(
    "exc",
    [
        AppError("schema_changed", "column mismatch", "mystu"),
        AppError("access_denied", "403", "mystu", http_status=403),
        RuntimeError("unexpected parser crash"),
    ],
)
def test_collect_mystu_falls_back_on_structural_or_unexpected_errors(monkeypatch, exc: Exception) -> None:
    _patch_tcp_ok(monkeypatch)

    def _raise(_v, _limit):
        raise exc

    seen_limits: list[int] = []

    def _fake_fallback(_v, *, limit: int = 40):
        seen_limits.append(limit)
        return {
            "ok": True,
            "reason": "",
            "courses": [{"id": stu_item_id("mystu", "course", "1"), "kind": "course", "title": "课1"}],
            "tasks": [{"id": stu_item_id("mystu", "task", "1", "u"), "kind": "task", "title": "作业1", "due_at": "2026-11-05T23:59:00+08:00"}],
        }

    monkeypatch.setattr(mystu_service, "mystu", _raise)
    monkeypatch.setattr(mystu_api, "collect", _fake_fallback)

    res = collectors.collect_mystu(object(), limit=15)
    assert res.code == CODE_OK
    assert seen_limits == [40]  # max(limit, 40)
    assert "直连兜底" in res.detail
    assert res.can_prune_legacy is False
    assert len(res.kind_records["task"]) == 1


def test_collect_mystu_fallback_on_import_error_and_error_reporting(monkeypatch) -> None:
    _patch_tcp_ok(monkeypatch)
    monkeypatch.setitem(sys.modules, "stu_mcp.features.mystu.service", None)

    monkeypatch.setattr(mystu_api, "collect", lambda _v, limit=40: {"ok": False, "reason": "login_expired"})
    res_auth = collectors.collect_mystu(object())
    assert res_auth.code == CODE_NEED_INPUT

    monkeypatch.setattr(mystu_api, "collect", lambda _v, limit=40: {"ok": False, "reason": "course_502"})
    res_fail = collectors.collect_mystu(object())
    assert res_fail.code == CODE_FAILED
    assert "course_502" in res_fail.detail
    assert "Traceback" not in res_fail.detail


def test_collect_mystu_partial_errors_vs_total_course_activities_failure(monkeypatch) -> None:
    _patch_tcp_ok(monkeypatch)
    monkeypatch.setattr(
        mystu_api,
        "collect",
        lambda *_a, **_kw: pytest.fail("fallback must not run on partial success or total auth/maint failure"),
    )

    # 1) Partial success: 1 course failed ELC while 1 course succeeded with a task -> CODE_OK, no legacy prune.
    partial = Collection(
        items=[
            {"id": stu_item_id("mystu", "course", "1"), "kind": "course", "title": "课1"},
            {"id": stu_item_id("mystu", "course", "2"), "kind": "course", "title": "课2"},
            {"id": stu_item_id("mystu", "task", "1", "u1"), "kind": "task", "title": "作业1"},
        ],
        errors=[{"part": "课程活动", "stage": "course_activities", "status": "needs_elc_login"}],
        coverage={"selected_courses": 2},
    )
    monkeypatch.setattr(mystu_service, "mystu", lambda _v, _limit: partial)
    res_partial = collectors.collect_mystu(object())
    assert res_partial.code == CODE_OK
    assert res_partial.can_prune_legacy is False
    assert "1 处未读到" in res_partial.detail

    # 2) Task detail / schedule errors only (0 course_activities errors) -> CODE_OK, can_prune_legacy True.
    detail_err = Collection(
        items=[
            {"id": stu_item_id("mystu", "course", "1"), "kind": "course", "title": "课1"},
            {"id": stu_item_id("mystu", "task", "1", "u1"), "kind": "task", "title": "作业1"},
        ],
        errors=[
            {"part": "作业详情", "stage": "task_detail", "status": "resource_login_required"},
            {"part": "个人日程", "stage": "schedule", "status": "source_unavailable"},
        ],
        coverage={"selected_courses": 1},
    )
    monkeypatch.setattr(mystu_service, "mystu", lambda _v, _limit: detail_err)
    res_detail = collectors.collect_mystu(object())
    assert res_detail.code == CODE_OK
    assert res_detail.can_prune_legacy is True
    assert "2 处未读到" in res_detail.detail

    # 3) All courses failed course_activities with needs_elc_login & 0 tasks -> CODE_NEED_INPUT!
    all_elc_expired = Collection(
        items=[
            {"id": stu_item_id("mystu", "course", "1"), "kind": "course", "title": "课1"},
            {"id": stu_item_id("mystu", "course", "2"), "kind": "course", "title": "课2"},
        ],
        errors=[
            {"part": "课程活动", "stage": "course_activities", "status": "needs_elc_login"},
            {"part": "课程活动", "stage": "course_activities", "status": "login_expired"},
        ],
        coverage={"selected_courses": 2},
    )
    monkeypatch.setattr(mystu_service, "mystu", lambda _v, _limit: all_elc_expired)
    res_elc = collectors.collect_mystu(object())
    assert res_elc.code == CODE_NEED_INPUT

    # 4) All courses failed course_activities with maintenance errors & 0 tasks -> CODE_MAINTENANCE!
    all_maint = Collection(
        items=[{"id": stu_item_id("mystu", "course", "1"), "kind": "course", "title": "课1"}],
        errors=[{"part": "课程活动", "stage": "course_activities", "status": "request_timeout"}],
        coverage={"selected_courses": 1},
    )
    monkeypatch.setattr(mystu_service, "mystu", lambda _v, _limit: all_maint)
    res_maint = collectors.collect_mystu(object())
    assert res_maint.code == CODE_MAINTENANCE

    # 5) Empty current semester (0 courses, 0 errors) -> valid CODE_OK, no fallback.
    empty_term = Collection(items=[], errors=[], coverage={"selected_courses": 0})
    monkeypatch.setattr(mystu_service, "mystu", lambda _v, _limit: empty_term)
    res_empty = collectors.collect_mystu(object())
    assert res_empty.code == CODE_OK
    assert res_empty.can_prune_legacy is True

    # 6) All courses failed course_activities with schema_changed -> falls back to mystu_api!
    all_schema = Collection(
        items=[{"id": stu_item_id("mystu", "course", "1"), "kind": "course", "title": "课1"}],
        errors=[{"part": "课程活动", "stage": "course_activities", "status": "schema_changed"}],
        coverage={"selected_courses": 1},
    )
    monkeypatch.setattr(mystu_service, "mystu", lambda _v, _limit: all_schema)
    monkeypatch.setattr(
        mystu_api,
        "collect",
        lambda _v, limit=40: {
            "ok": True,
            "reason": "",
            "courses": [],
            "tasks": [{"id": stu_item_id("mystu", "task", "1", "u1"), "kind": "task", "title": "兜底作业"}],
        },
    )
    res_fb = collectors.collect_mystu(object())
    assert res_fb.code == CODE_OK
    assert "直连兜底" in res_fb.detail


# --------------------------------------------------------------------------
# 3. Legacy DB migration: preserve SQLite items.id, avoid dupes & push storms
# --------------------------------------------------------------------------

def test_sync_reconciles_legacy_mystu_rows_preserving_pk_and_suppressing_push(tmp_path: Path, monkeypatch) -> None:
    orig_settings = configmod.settings
    custom = replace(
        orig_settings,
        root=tmp_path,
        db_path=tmp_path / "app.db",
        jwt_secret="test-only-mystu-collector-secret-0123456789abcdef",
        sync_min_interval=600,
    )
    monkeypatch.setattr(configmod, "settings", custom)
    monkeypatch.setattr(sync, "settings", custom)
    monkeypatch.setattr(tenancy, "settings", custom)
    monkeypatch.setattr(tenancy.Tenant, "vault", lambda self: object())
    from app import main

    if main.settings is custom:
        main.settings = orig_settings
    monkeypatch.setattr(main, "settings", custom)

    db = DB(custom.db_path)
    uid = db.create_user("migrate@example.invalid", "hash")["id"]
    db.mark_bound(uid, "mystu", "h1")

    long_title = "超长标题测试" + ("甲" * 130)
    # Seed legacy mystu_api.py rows in SQLite.
    db.upsert_items(
        uid,
        "mystu",
        "course",
        [
            {"id": "course-101", "external_id": "course-101", "kind": "course", "title": "数据结构", "url": "https://my.stu.edu.cn/courses/elc/course/view.php?id=101"},
            {"id": "course-old", "external_id": "course-old", "kind": "course", "title": "旧学期课", "url": "https://my.stu.edu.cn/courses/elc/course/view.php?id=999"},
        ],
    )
    db.upsert_items(
        uid,
        "mystu",
        "task",
        [
            {
                "id": "task-9001",
                "external_id": "task-9001",
                "kind": "task",
                "title": "作业一",
                "course": "数据结构",
                "url": "http://my.stu.edu.cn/courses/elc/mod/assign/view.php?id=9001",
                "dueMs": 1793548740000,
                "source": "mystu",
            },
            {
                "id": "task-9002",
                "external_id": "task-9002",
                "kind": "task",
                "title": long_title[:120],
                "course": "数据结构",
                "url": "",
                "dueMs": None,
                "source": "mystu",
            },
            {
                "id": "task-9003",
                "external_id": "task-9003",
                "kind": "task",
                "title": "同名不同链接作业",
                "course": "数据结构",
                "url": "https://my.stu.edu.cn/courses/elc/mod/assign/view.php?id=9003",
                "dueMs": None,
                "source": "mystu",
            },
            {
                "id": "task-stale",
                "external_id": "task-stale",
                "kind": "task",
                "title": "旧学期或非作业条目",
                "course": "旧学期课",
                "url": "https://my.stu.edu.cn/courses/elc/mod/resource/view.php?id=777",
                "dueMs": None,
                "source": "mystu",
            },
        ],
    )
    before = {r["external_id"]: (r["id"], r["first_seen"]) for r in db.items_of(uid, "task", source="mystu")}
    id_9001, seen_9001 = before["task-9001"]
    id_9002, seen_9002 = before["task-9002"]

    canon_course = {
        "id": stu_item_id("mystu", "course", "101"),
        "kind": "course",
        "title": "数据结构",
        "course_id": "101",
        "url": "https://my.stu.edu.cn/courses/elc/course/view.php?id=101",
    }
    canon_t1 = {
        "id": stu_item_id("mystu", "task", "101", "https://my.stu.edu.cn/courses/elc/mod/assign/view.php?id=9001"),
        "kind": "task",
        "title": "作业一（已更新）",
        "course": "数据结构",
        "url": "https://my.stu.edu.cn/courses/elc/mod/assign/view.php?id=9001",
        "due_at": "2026-11-02T23:59:00+08:00",
        "school_status": "未提交",
    }
    canon_t2 = {
        "id": stu_item_id("mystu", "task", "101", long_title),
        "kind": "task",
        "title": long_title,
        "course": "数据结构",
        "url": None,
        "due_at": None,
        "school_status": None,
    }
    canon_t_new = {
        "id": stu_item_id("mystu", "task", "101", "https://my.stu.edu.cn/courses/elc/mod/assign/view.php?id=9999"),
        "kind": "task",
        "title": "同名不同链接作业",
        "course": "数据结构",
        "url": "https://my.stu.edu.cn/courses/elc/mod/assign/view.php?id=9999",
        "due_at": "2026-11-08T23:59:00+08:00",
        "school_status": "未提交",
    }

    notified: list[tuple[str, list[str]]] = []
    monkeypatch.setattr(
        sync,
        "_notify_new",
        lambda _uid, _src, kind, fresh: notified.append((kind, [r["id"] for r in fresh])),
    )

    # Pass 1: Partial sync (can_prune_legacy=False) migrates matched rows in-place without pruning unmatched legacy rows.
    monkeypatch.setattr(
        sync,
        "collect",
        lambda _v, _s: CollectResult(
            "mystu",
            CODE_OK,
            "1 门课程，3 项作业；1 处未读到",
            {"course": [canon_course], "task": [canon_t1, canon_t2, canon_t_new], "schedule": []},
            can_prune_legacy=False,
        ),
    )
    rep1 = sync.sync_user(uid, ["mystu"], force=True, bypass_cooldown=True)
    assert rep1[0]["code"] == CODE_OK
    assert rep1[0]["new"] == 1  # ONLY canon_t_new is genuinely new!
    assert notified == [("task", [canon_t_new["id"]])]

    after1 = {r["external_id"]: r for r in db.items_of(uid, "task", source="mystu")}
    assert after1[canon_t1["id"]]["id"] == id_9001
    assert after1[canon_t1["id"]]["first_seen"] == seen_9001
    assert after1[canon_t1["id"]]["payload"]["school_status"] == "未提交"
    assert after1[canon_t2["id"]]["id"] == id_9002
    assert after1[canon_t2["id"]]["first_seen"] == seen_9002
    # Different-URL task was NOT falsely merged into task-9003.
    assert "task-9003" in after1 and canon_t_new["id"] in after1
    assert after1[canon_t_new["id"]]["id"] != before["task-9003"][0]
    # Unmatched legacy rows stay intact during partial sync.
    assert {"task-9003", "task-stale"} <= set(after1)
    assert "course-old" in {r["external_id"] for r in db.items_of(uid, "course", source="mystu")}

    # Web PWA _shape_item still returns the exact same SQLite PK so stu.done.v2 stays intact.
    shaped_ids = {main._shape_item(r)["id"] for r in db.items_of(uid, "task", source="mystu")}
    assert {id_9001, id_9002} <= shaped_ids

    # Pass 2: Clean primary sync (can_prune_legacy=True) prunes unmatched legacy rows & emits zero notifications.
    notified.clear()
    monkeypatch.setattr(
        sync,
        "collect",
        lambda _v, _s: CollectResult(
            "mystu",
            CODE_OK,
            "1 门课程，3 项作业",
            {"course": [canon_course], "task": [canon_t1, canon_t2, canon_t_new], "schedule": []},
            can_prune_legacy=True,
        ),
    )
    rep2 = sync.sync_user(uid, ["mystu"], force=True, bypass_cooldown=True)
    assert rep2[0]["code"] == CODE_OK
    assert rep2[0]["new"] == 0
    assert notified == []

    tasks_final = db.items_of(uid, "task", source="mystu")
    courses_final = db.items_of(uid, "course", source="mystu")
    assert {r["external_id"] for r in tasks_final} == {canon_t1["id"], canon_t2["id"], canon_t_new["id"]}
    assert {r["external_id"] for r in courses_final} == {canon_course["id"]}
    assert {r["external_id"]: r["id"] for r in tasks_final}[canon_t1["id"]] == id_9001

    # Pass 3: Subsequent fallback sync with canonical IDs produces zero duplicates & zero notifications.
    monkeypatch.setattr(
        sync,
        "collect",
        lambda _v, _s: CollectResult(
            "mystu",
            CODE_OK,
            "1 门课程，3 项作业（直连兜底）",
            {"course": [canon_course], "task": [canon_t1, canon_t2, canon_t_new], "schedule": []},
            can_prune_legacy=False,
        ),
    )
    rep3 = sync.sync_user(uid, ["mystu"], force=True, bypass_cooldown=True)
    assert rep3[0]["new"] == 0
    assert notified == []
    assert len(db.items_of(uid, "task", source="mystu")) == 3


def test_reconcile_legacy_mystu_handles_preexisting_canonical_duplicate(tmp_path: Path) -> None:
    db = DB(tmp_path / "app.db")
    uid = db.create_user("dup@example.invalid", "hash")["id"]

    url = "https://my.stu.edu.cn/courses/elc/mod/assign/view.php?id=555"
    canon_id = stu_item_id("mystu", "task", "101", url)
    db.upsert_items(
        uid,
        "mystu",
        "task",
        [
            {"id": "task-555", "external_id": "task-555", "kind": "task", "title": "旧重复项", "course": "高数", "url": url},
            {"id": canon_id, "kind": "task", "title": "已有规范项", "course": "高数", "url": url},
        ],
    )
    canon_pk = next(r["id"] for r in db.items_of(uid, "task", source="mystu") if r["external_id"] == canon_id)

    incoming = [
        {"id": canon_id, "kind": "task", "title": "最新标题", "course": "高数", "url": url, "due_at": "2026-11-10T23:59:00+08:00"},
        # Duplicate incoming record with identical canonical ID in same batch must also never raise IntegrityError.
        {"id": canon_id, "kind": "task", "title": "最新标题", "course": "高数", "url": url, "due_at": "2026-11-10T23:59:00+08:00"},
    ]
    reconciled = db.reconcile_legacy_mystu(uid, "task", incoming, prune_unmatched=False)
    fresh = db.upsert_items(uid, "mystu", "task", incoming)

    assert reconciled == 1
    assert fresh == []
    rows = db.items_of(uid, "task", source="mystu")
    assert len(rows) == 1
    assert rows[0]["id"] == canon_pk
    assert rows[0]["external_id"] == canon_id
    assert rows[0]["title"] == "最新标题"


def test_reconcile_legacy_mystu_survives_corrupt_legacy_payload(tmp_path: Path) -> None:
    db = DB(tmp_path / "app.db")
    uid = db.create_user("corrupt@example.invalid", "hash")["id"]
    with db.conn() as c:
        c.execute(
            "INSERT INTO items(user_id,source,kind,external_id,title,payload,first_seen,updated_at)"
            " VALUES(?,?,?,?,?,?,?,?)",
            (uid, "mystu", "task", "task-corrupt", "坏行", "{not-json", 100.0, 100.0),
        )
    incoming = [{"id": stu_item_id("mystu", "task", "101", "u1"), "kind": "task", "title": "正常作业", "url": "https://my.stu.edu.cn/courses/elc/mod/assign/view.php?id=1"}]
    # Partial run: does not crash and does not delete unmatched row.
    assert db.reconcile_legacy_mystu(uid, "task", incoming, prune_unmatched=False) == 0
    # Clean run: prunes corrupted unmatched legacy row cleanly.
    assert db.reconcile_legacy_mystu(uid, "task", incoming, prune_unmatched=True) == 1
    db.upsert_items(uid, "mystu", "task", incoming)
    rows = db.items_of(uid, "task", source="mystu")
    assert len(rows) == 1 and rows[0]["title"] == "正常作业"


def test_mystu_api_course_identity_precedence_and_fault_tolerance(monkeypatch) -> None:
    import httpx

    # Defect 1: id -> url -> groupId precedence; 0 / bool / whitespace-only id falls through to url like stu-mcp.
    url_a = "https://my.stu.edu.cn/courses/campus/course/view.php?id=888"
    url_b = "https://my.stu.edu.cn/courses/campus/course/view.php?id=889"
    url_c = "https://my.stu.edu.cn/courses/campus/course/view.php?id=890"
    assert mystu_api._course_identity({"id": None, "groupId": 777, "url": url_a}) == url_a
    assert mystu_api._course_identity({"id": 0, "groupId": 777, "url": url_b}) == url_b
    assert mystu_api._course_identity({"id": "   ", "groupId": 777, "url": url_c}) == url_c
    assert mystu_api._course_identity({"id": True, "url": url_a}) == url_a
    assert mystu_api._course_identity({"id": None, "url": "", "groupId": 777}) == "777"

    inv_payload = {
        "items": [
            {"id": None, "groupId": 777, "name": "课A", "url": url_a, "attendanceYear": 2026, "attendanceSemester": 1},
            {"id": 0, "groupId": 778, "name": "课B", "url": url_b, "attendanceYear": 2026, "attendanceSemester": 1},
        ]
    }
    native_inv = mystu_parser.parse_inventory(inv_payload)
    assert [stu_item_id("mystu", "course", c.id) for c in native_inv.courses] == [
        mystu_api._item_id("mystu", "course", url_a),
        mystu_api._item_id("mystu", "course", url_b),
    ]

    # Defect 4: single httpx.HTTPError or non-dict JSON on one course / detail page must not abort fallback.
    class _Resp:
        def __init__(self, json_data=None, text: str = "", status_code: int = 200) -> None:
            self._json = json_data
            self.text = text
            self.status_code = status_code

        def json(self):
            return self._json

    class _FlakyClient:
        def __init__(self, **_kw) -> None:
            pass

        def __enter__(self):
            return self

        def __exit__(self, *_exc) -> bool:
            return False

        def get(self, url: str, params=None):
            if url.endswith("/user/validate"):
                return _Resp({"id": "u1"})
            if url.endswith("/course/query"):
                return _Resp(
                    {
                        "items": [
                            {"id": None, "groupId": 777, "name": "课A", "url": url_a, "attendanceYear": 2026, "attendanceSemester": 1},
                            {"id": 0, "groupId": 778, "name": "课B", "url": url_b, "attendanceYear": 2026, "attendanceSemester": 1},
                            {"id": "  ", "groupId": 779, "name": "课C", "url": url_c, "attendanceYear": 2026, "attendanceSemester": 1},
                        ]
                    }
                )
            if url.endswith("/courseactivity/query"):
                mid = params["moodleCourseId"]
                if mid == "888":
                    raise httpx.ReadTimeout("course 888 timed out")
                if mid == "889":
                    return _Resp(["unexpected-list-json"])
                return _Resp(
                    {
                        "courseActivities": [
                            {
                                "activityTitle": "存活作业",
                                "activityCategory": "assignment",
                                "activityUrl": "https://my.stu.edu.cn/courses/campus/mod/assign/view.php?id=501",
                                "additionalDueDate": 0,
                            }
                        ]
                    }
                )
            if "view.php?id=501" in url:
                raise httpx.ConnectError("detail page failed")
            raise AssertionError(f"Unexpected URL: {url}")

    monkeypatch.setattr(httpx, "Client", _FlakyClient)
    out = mystu_api.collect(_FakeVault(), limit=40)
    assert out["ok"] is True
    assert [c["id"] for c in out["courses"]] == [
        stu_item_id("mystu", "course", url_a),
        stu_item_id("mystu", "course", url_b),
        stu_item_id("mystu", "course", url_c),
    ]
    assert len(out["tasks"]) == 1
    assert out["tasks"][0]["id"] == stu_item_id(
        "mystu", "task", url_c, "https://my.stu.edu.cn/courses/campus/mod/assign/view.php?id=501"
    )
    assert out["tasks"][0]["due_at"] is None and out["tasks"][0]["dueMs"] is None

    # Non-dict /course/query JSON returns structured failure instead of AttributeError.
    class _ListCourseClient(_FlakyClient):
        def get(self, url: str, params=None):
            if url.endswith("/course/query"):
                return _Resp([])
            return super().get(url, params=params)

    monkeypatch.setattr(httpx, "Client", _ListCourseClient)
    bad = mystu_api.collect(_FakeVault(), limit=40)
    assert bad == {"ok": False, "reason": "course_not_json"}


def test_reconcile_legacy_mystu_two_pass_prevents_stealing_and_handles_empty_records(tmp_path: Path) -> None:
    db = DB(tmp_path / "app.db")
    uid = db.create_user("twopass@example.invalid", "hash")["id"]

    # Task two-pass: earlier URL-less record must NOT steal a legacy row whose URL matches a later record.
    url10 = "https://my.stu.edu.cn/courses/elc/mod/assign/view.php?id=10"
    db.upsert_items(
        uid,
        "mystu",
        "task",
        [{"id": "task-10", "external_id": "task-10", "kind": "task", "title": "作业", "course": "高数", "url": url10}],
    )
    pk_10 = db.items_of(uid, "task", source="mystu")[0]["id"]

    rec_nolink = {
        "id": stu_item_id("mystu", "task", "101", "作业"),
        "kind": "task",
        "title": "作业",
        "course": "高数",
        "url": None,
    }
    rec_withlink = {
        "id": stu_item_id("mystu", "task", "101", url10),
        "kind": "task",
        "title": "作业",
        "course": "高数",
        "url": url10,
    }
    db.reconcile_legacy_mystu(uid, "task", [rec_nolink, rec_withlink], prune_unmatched=False)
    fresh = db.upsert_items(uid, "mystu", "task", [rec_nolink, rec_withlink])
    by_ext = {r["external_id"]: r["id"] for r in db.items_of(uid, "task", source="mystu")}
    assert by_ext[rec_withlink["id"]] == pk_10
    assert by_ext[rec_nolink["id"]] != pk_10
    assert [r["id"] for r in fresh] == [rec_nolink["id"]]

    # URL-less incoming task prefers empty-URL legacy row over a URL-bearing legacy row.
    db.upsert_items(
        uid,
        "mystu",
        "task",
        [
            {"id": "task-hasurl", "external_id": "task-hasurl", "kind": "task", "title": "提纲", "course": "物理", "url": "https://my.stu.edu.cn/courses/elc/mod/assign/view.php?id=20"},
            {"id": "task-nourl", "external_id": "task-nourl", "kind": "task", "title": "提纲", "course": "物理", "url": ""},
        ],
    )
    pks = {r["external_id"]: r["id"] for r in db.items_of(uid, "task", source="mystu")}
    rec_outline = {"id": stu_item_id("mystu", "task", "202", "提纲"), "kind": "task", "title": "提纲", "course": "物理", "url": None}
    db.reconcile_legacy_mystu(uid, "task", [rec_outline], prune_unmatched=False)
    db.upsert_items(uid, "mystu", "task", [rec_outline])
    by_ext2 = {r["external_id"]: r["id"] for r in db.items_of(uid, "task", source="mystu")}
    assert by_ext2[rec_outline["id"]] == pks["task-nourl"]
    assert "task-hasurl" in by_ext2

    # Course two-pass: earlier URL-matching course must NOT steal a legacy row whose course_id matches a later course.
    c_url = "https://my.stu.edu.cn/courses/elc/course/view.php?id=300"
    db.upsert_items(
        uid,
        "mystu",
        "course",
        [{"id": "course-300", "external_id": "course-300", "kind": "course", "title": "旧名", "url": c_url}],
    )
    pk_c300 = db.items_of(uid, "course", source="mystu")[0]["id"]
    c_other = {"id": stu_item_id("mystu", "course", "999"), "kind": "course", "title": "别课", "course_id": "999", "url": c_url}
    c_exact = {"id": stu_item_id("mystu", "course", "300"), "kind": "course", "title": "真课", "course_id": "300", "url": None}
    db.reconcile_legacy_mystu(uid, "course", [c_other, c_exact], prune_unmatched=False)
    db.upsert_items(uid, "mystu", "course", [c_other, c_exact])
    c_by_ext = {r["external_id"]: r["id"] for r in db.items_of(uid, "course", source="mystu")}
    assert c_by_ext[c_exact["id"]] == pk_c300
    assert c_by_ext[c_other["id"]] != pk_c300

    # Empty records=[] with prune_unmatched=False preserves legacy rows; prune_unmatched=True deletes only legacy rows.
    assert db.reconcile_legacy_mystu(uid, "task", [], prune_unmatched=False) == 0
    assert "task-hasurl" in {r["external_id"] for r in db.items_of(uid, "task", source="mystu")}
    assert db.reconcile_legacy_mystu(uid, "task", [], prune_unmatched=True) == 1
    remaining_exts = {r["external_id"] for r in db.items_of(uid, "task", source="mystu")}
    assert "task-hasurl" not in remaining_exts
    assert {rec_withlink["id"], rec_nolink["id"], rec_outline["id"]} == remaining_exts


@pytest.mark.parametrize("coverage", [{}, {"selected_courses": -1}, {"selected_courses": "2"}, {"selected_courses": True}])
def test_collect_mystu_fails_closed_on_missing_or_invalid_selected_courses(monkeypatch, coverage: dict) -> None:
    _patch_tcp_ok(monkeypatch)
    coll = Collection(
        items=[{"id": stu_item_id("mystu", "course", "1"), "kind": "course", "title": "课1"}],
        errors=[],
        coverage=coverage,
    )
    monkeypatch.setattr(mystu_service, "mystu", lambda _v, _limit: coll)
    res = collectors.collect_mystu(object(), limit=30)
    assert res.code == CODE_OK
    assert res.can_prune_legacy is False
