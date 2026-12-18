"""进程启动时安装的 stu-mcp 解析器兼容补丁。

目前仅保留一处补丁（`jw` 课表）：
- `jw` 课表：保留单行课程明细 / 单条授课块的容错能力，并在 `coverage` / `pending`
  中如实上报跳过计数，同时沿用上游跨大节冲突校验，避免个别畸形行导致整份课表作废。
  见 `app/jw_timetable.py`。

注：`stu-mcp v0.8.1` 已原生支持 MySTU 课程清单跨学年/学期复用课程 id，
不再需要对 `stu_mcp.features.mystu.parser.parse_inventory` 打运行期补丁。

升级 stu-mcp 时请对照上游源码核对该补丁；补丁失败只会退回上游行为，
不会让服务起不来。
"""
from __future__ import annotations

import logging

log = logging.getLogger("stu_app.compat")

_installed = False


def install() -> None:
    global _installed
    if _installed:
        return
    _installed = True

    # ---- jw 课表 ----
    try:
        from stu_mcp.features.jw import adapter as jw_adapter

        from . import jw_timetable

        jw_adapter.parse_timetable = jw_timetable.parse_timetable
        from stu_mcp.features.jw import service as jw_service

        if hasattr(jw_service, "parse_timetable"):
            jw_service.parse_timetable = jw_timetable.parse_timetable
    except Exception as exc:  # noqa: BLE001 - 上游改动时安静退回
        log.warning("jw 课表补丁未生效：%s", exc)
