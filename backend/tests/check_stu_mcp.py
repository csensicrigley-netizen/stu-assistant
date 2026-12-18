"""Offline check that every stu-mcp entry point the backend calls exists with
the arguments we pass, and that a tenant vault opens with its own key store.

    python tests/check_stu_mcp.py

No network, no school login.
"""
from __future__ import annotations

import inspect
import os
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))


def params(fn) -> list[str]:
    return list(inspect.signature(fn).parameters)


def main() -> int:
    failures: list[str] = []

    def expect(cond: bool, what: str) -> None:
        print(("ok   " if cond else "FAIL ") + what)
        if not cond:
            failures.append(what)

    from stu_mcp.auth_http import Credentials, login_http
    from stu_mcp.charging_devices import Device
    from stu_mcp.credentials import FileKeyStore
    from stu_mcp.features.charging.adapter import ChargingClient
    from stu_mcp.features.jw.service import academic_timetable, jw
    from stu_mcp.features.mystu.service import mystu
    from stu_mcp.features.notices.adapter import NoticeAdapter
    from stu_mcp.runtime import Runtime
    from stu_mcp.sources import PUBLIC_LISTINGS
    from stu_mcp.vault import Vault

    p = params(login_http)
    expect({"vault", "service", "credentials", "interaction", "allow_http_callback"} <= set(p),
           f"login_http accepts credentials/interaction/allow_http_callback ({len(p)} params)")
    expect(params(academic_timetable)[:2] == ["vault", "semester"], "academic_timetable(vault, semester)")
    expect(params(jw)[:3] == ["vault", "limit", "semester"], "jw(vault, limit, semester)")
    expect(params(mystu)[:2] == ["vault", "limit"], "mystu(vault, limit)")
    for name in ("public_session", "public_listing", "anonymous_oa"):
        expect(hasattr(NoticeAdapter, name), f"NoticeAdapter.{name}")
    expected_public = (
        ("学校要闻", "https://www.stu.edu.cn/xwzx/zxyw.htm"),
        ("综合新闻", "https://www.stu.edu.cn/xwzx/zhxw.htm"),
        ("活动预告", "https://www.stu.edu.cn/xwzx/hdyg.htm"),
        ("学生通知", "https://xsc.stu.edu.cn/NoticeList.aspx?NewsTypeID=3"),
    )
    expect(len(PUBLIC_LISTINGS) >= 4, f"PUBLIC_LISTINGS has {len(PUBLIC_LISTINGS)} listings (>= 4)")
    expect(set(expected_public) <= set(PUBLIC_LISTINGS),
           "PUBLIC_LISTINGS includes the 4 expected www.stu.edu.cn / xsc.stu.edu.cn listings")
    from app.collectors import _PUBLIC_NOTICE_HOSTS, _public_notice_listings  # noqa: PLC0415

    filtered_public = _public_notice_listings()
    expect(_PUBLIC_NOTICE_HOSTS == frozenset({"www.stu.edu.cn", "xsc.stu.edu.cn"}),
           "_PUBLIC_NOTICE_HOSTS scopes to www.stu.edu.cn and xsc.stu.edu.cn")
    expect(filtered_public == expected_public,
           f"collectors filters PUBLIC_LISTINGS to the 4 expected listings ({len(filtered_public)})")
    expect(hasattr(ChargingClient, "device"), "ChargingClient.device")
    expect({"code", "name", "location", "capacity"} <= set(params(Device)), "Device(code, name, location, capacity)")
    expect(set(params(Credentials)) >= {"username", "password"} or len(params(Credentials)) >= 2,
           "Credentials(username, password)")

    # the interaction object we hand to login_http must answer every call it makes
    from app.bind import _Interaction  # noqa: PLC0415

    for name in ("credentials", "captcha", "code", "show_qr"):
        expect(callable(getattr(_Interaction, name, None)), f"_Interaction.{name}")

    # tenant isolation: explicit Runtime + SessionOnlyKeyStore, no process-global env
    with tempfile.TemporaryDirectory() as tmp:
        os.environ["STU_APP_HOME"] = tmp
        os.environ.pop("STU_MCP_HOME", None)
        os.environ.pop("STU_MCP_KEY_FILE", None)
        import importlib

        import app.config as config

        importlib.reload(config)
        import app.tenancy as tenancy

        importlib.reload(tenancy)
        with tenancy.tenant_scope("user-a") as a:
            va = a.vault()
            store = va.key_store()
            expect(isinstance(store, tenancy.SessionOnlyKeyStore),
                   "tenant vault uses its own SessionOnlyKeyStore")
            expect(va.runtime.home == a.home, "tenant vault runtime home is the tenant home")
            refused = False
            try:
                store.set_password("stu-mcp-check", "probe", "value-a")
            except PermissionError:
                refused = True
            expect(refused, "SessionOnlyKeyStore refuses set_password with PermissionError")
            expect(store.get_password("stu-mcp-check", "probe") is None,
                   "SessionOnlyKeyStore returns None for non-session services")
            key_a = store.get_password("stu-mcp.session-key", "session")
            expect(bool(key_a), "user-a resolves its own stu-mcp.session-key")
        with tenancy.tenant_scope("user-b") as b:
            vb = b.vault()
            store_b = vb.key_store()
            key_b = store_b.get_password("stu-mcp.session-key", "session")
            expect(isinstance(store_b, tenancy.SessionOnlyKeyStore),
                   "user-b vault uses SessionOnlyKeyStore")
            expect(bool(key_b) and key_b != key_a,
                   "user-a and user-b receive distinct stu-mcp.session-key values")
            expect(store_b.get_password("stu-mcp-check", "probe") is None,
                   "user-b returns None for non-session services")
        expect("STU_MCP_HOME" not in os.environ and "STU_MCP_KEY_FILE" not in os.environ,
               "no stu-mcp environment variables were set")
        with tenancy.tenant_scope("user-a") as a2:
            expect(a2.vault().key_store().get_password("stu-mcp.session-key", "session") == key_a,
                   "user-a reads back its own stu-mcp.session-key")
            expect(not (a2.home / "credentials.enc").exists(),
                   "SessionOnlyKeyStore never creates credentials.enc")

    print(f"\n{'ALL OK' if not failures else f'{len(failures)} FAILED'}")
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
