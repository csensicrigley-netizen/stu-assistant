"""MySTU 作业 / 课程兜底采集器：直连学校自己的 JSON 接口。

当主路径 `stu_mcp.features.mystu.service.mystu`（v0.8.1 原生解析器）因页面/列式结构
变动或导入异常无法完成采集时，作为容错兜底启用：

  GET https://my.stu.edu.cn/v3/services/api/user/validate?ver=1.1     会话是否活着
  GET https://my.stu.edu.cn/v3/services/api/course/query              课程清单
  GET https://my.stu.edu.cn/v3/services/api/courseactivity/query      每门课的动态
      ?moodleCourseId=<课程 url 里的 ?id=数字>&category=undefined&lang=zh-CN

记录标识与字段口径与 stu-mcp v0.8.1 对齐（`mystu:course:<24hex>` /
`mystu:task:<24hex>`、`due_at` + 兼容 `dueMs`、`school_status`、仅任务分类），
避免主路径与兜底路径切换时产生重复条目或重复推送。
"""
from __future__ import annotations

import hashlib
import re
from datetime import datetime, timedelta, timezone
from urllib.parse import parse_qs, urlparse, urlunparse

API = "https://my.stu.edu.cn/v3/services/api"
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/131.0.0.0"
TIMEOUT = 30.0
TASK_CATEGORIES = frozenset({"assignment", "assign", "quiz"})


def _clean(value: object) -> str:
    """与 stu_mcp.parsing.clean 保持完全一致的空白折叠。"""
    return " ".join(str(value or "").split())


def _item_id(source: str, kind: str, *parts: object) -> str:
    """与 stu_mcp.parsing.item_id 保持逐字节一致的稳定标识。"""
    digest = hashlib.sha256("\x1f".join(str(p) for p in parts).encode()).hexdigest()[:24]
    return f"{source}:{kind}:{digest}"


def _course_url(value: object) -> str:
    """与 stu_mcp.features.mystu.parser.course_url 一致：升级已知旧 ELC HTTP 链接。"""
    url = _clean(value)
    try:
        parsed = urlparse(url)
        query = parse_qs(parsed.query, keep_blank_values=True)
        if (
            parsed.scheme == "http"
            and parsed.hostname == "my.stu.edu.cn"
            and parsed.port in {None, 80}
            and not parsed.username
            and not parsed.password
            and not parsed.fragment
            and parsed.path == "/courses/elc/course/view.php"
            and set(query) == {"id"}
            and len(query["id"]) == 1
            and re.fullmatch(r"[0-9]{1,20}", query["id"][0])
        ):
            return urlunparse(parsed._replace(scheme="https", netloc="my.stu.edu.cn"))
    except ValueError:
        pass
    return url


def _cookies(vault) -> dict[str, str]:
    state = vault.load("mystu") or {}
    return {str(c["name"]): str(c["value"]) for c in state.get("cookies", []) if c.get("name")}


def _ms(value) -> int | None:
    """把学校给的截止时间统一成 epoch 毫秒；认不出来就返回 None。"""
    if isinstance(value, bool) or value in (None, "", 0):
        return None
    if isinstance(value, (int, float)):
        num = float(value)
        if num <= 0:
            return None
        return int(num * 1000) if num < 10_000_000_000 else int(num)
    text = str(value).strip()
    if text.isdigit():
        num = int(text)
        if num <= 0:
            return None
        return num * 1000 if num < 10_000_000_000 else num
    for pattern in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M", "%Y/%m/%d %H:%M:%S", "%Y-%m-%dT%H:%M:%S"):
        try:
            return int(datetime.strptime(text[:19], pattern).replace(tzinfo=SCHOOL_TZ).timestamp() * 1000)
        except ValueError:
            continue
    return None


def _iso(ms: int | None) -> str | None:
    """epoch 毫秒转 Asia/Shanghai (+08:00) ISO-8601 字符串，与 stu-mcp 口径对齐。"""
    if ms is None or ms <= 0:
        return None
    try:
        return datetime.fromtimestamp(ms / 1000.0, tz=SCHOOL_TZ).isoformat()
    except (ValueError, OverflowError, OSError):
        return None


def _term_key(raw: dict) -> tuple[int, int]:
    year = raw.get("attendanceYear")
    term = raw.get("attendanceSemester")
    y = year if type(year) is int else 0
    t = term if type(term) is int else 0
    return (y, t)


def _course_identity(raw: dict) -> str:
    """与 stu-mcp parse_inventory 对齐：优先 id -> url，两者都缺时再退回 groupId。"""
    for key in ("id", "url", "groupId"):
        val = raw.get(key)
        if isinstance(val, bool) or val in (None, "", 0):
            continue
        if isinstance(val, (str, int)):
            text = str(val)
            if text.strip():
                return text
    return ""


# 学校在汕头。接口和页面上给的日期都是**不带时区的本地时间**，
# 按 UTC 解析会整整差 8 小时（2026-10-29 23:59 会被当成第二天 07:59），
# 于是首页把「今晚截止」显示成「明天」。审查报告第 18 项。
SCHOOL_TZ = timezone(timedelta(hours=8))


_DUE_RE = re.compile(
    r"(?:截止日期|截止时间|到期时间|Due date|Due)[^0-9]{0,40}"
    r"(\d{4})[-/年](\d{1,2})[-/月](\d{1,2})日?[^0-9]{0,20}(\d{1,2}):(\d{2})",
    re.IGNORECASE,
)


def _due_from_page(client, url: str) -> int | None:
    """作业详情页（Moodle）里找"截止日期 2026-01-05 23:59"这类文字。

    课程动态接口的 additionalDueDate 只有老师额外设过才有值，绝大多数是 0，
    真实截止时间只在作业页上。取不到就返回 None，不猜。
    """
    if not url:
        return None
    target = _course_url(url)
    parsed = urlparse(target)
    if parsed.scheme != "https" or parsed.hostname != "my.stu.edu.cn":
        return None
    import httpx

    try:
        res = client.get(target)
        if res.status_code != 200:
            return None
        match = _DUE_RE.search(res.text)
        if not match:
            return None
        year, month, day, hour, minute = (int(part) for part in match.groups())
        return int(datetime(year, month, day, hour, minute, tzinfo=SCHOOL_TZ).timestamp() * 1000)
    except (httpx.HTTPError, ValueError, OSError):
        return None


def _moodle_id(url: str) -> str:
    m = re.search(r"[?&]id=(\d+)", url or "")
    return m.group(1) if m else ""


def collect(vault, limit: int = 40) -> dict:
    """返回 {ok, reason, courses, tasks}；会话失效时 reason=login_expired。"""
    import httpx

    cookies = _cookies(vault)
    if not cookies:
        return {"ok": False, "reason": "no_session"}

    headers = {"User-Agent": UA, "Accept": "application/json"}
    with httpx.Client(timeout=TIMEOUT, verify=True, follow_redirects=True, cookies=cookies, headers=headers) as client:
        check = client.get(f"{API}/user/validate", params={"ver": "1.1"})
        if check.status_code != 200:
            return {"ok": False, "reason": "login_expired" if check.status_code in (401, 403) else f"validate_{check.status_code}"}

        listing = client.get(f"{API}/course/query")
        if listing.status_code != 200:
            return {"ok": False, "reason": f"course_{listing.status_code}"}
        try:
            data = listing.json()
        except ValueError:
            return {"ok": False, "reason": "course_not_json"}
        if not isinstance(data, dict):
            return {"ok": False, "reason": "course_not_json"}

        # 学校返回的是"列式表格"（或对象数组）：fields 是逗号分隔的列名，items 里每行是值数组或字典。
        # 先按列名建索引，再逐行拼成字典；字段缺了就跳过，不整份失败。
        columns = [str(name).strip() for name in str(data.get("fields") or "").split(",") if str(name).strip()]
        rows = data.get("items")
        if not isinstance(rows, list):
            rows = []

        records: list[dict] = []
        for row in rows:
            if isinstance(row, dict):
                records.append(dict(row))
            elif isinstance(row, list):
                records.append({columns[i]: row[i] for i in range(min(len(columns), len(row)))})

        # 与 stu-mcp current_courses 口径一致：存在带整数学年/学期的课程时仅保留最新学期，
        # 避免兜底路径拉回往期课程和旧作业造成重复推送；全无学期字段时退回保留全部。
        dated = [r for r in records if type(r.get("attendanceYear")) is int and type(r.get("attendanceSemester")) is int]
        if dated:
            latest_term = max(_term_key(r) for r in dated)
            records = [r for r in dated if _term_key(r) == latest_term]
        else:
            records.sort(key=_term_key, reverse=True)

        courses: list[dict] = []
        seen: set[str] = set()
        for raw in records:
            cid = _course_identity(raw)
            if not cid or cid in seen:
                continue
            title = _clean(raw.get("name") or raw.get("groupName"))
            if not title:
                continue
            seen.add(cid)
            year = raw.get("attendanceYear")
            term = raw.get("attendanceSemester")
            semester = f"{year}-{term}" if type(year) is int and type(term) is int else None
            course_url = _course_url(raw.get("url"))
            course_item_id = _item_id("mystu", "course", cid)
            courses.append({
                "id": course_item_id,
                "external_id": course_item_id,
                "kind": "course",
                "title": title,
                "teacher": _clean(raw.get("teacher")),
                "url": course_url or None,
                "course_id": cid,
                "semester": semester,
                "courseCode": raw.get("courseCode"),
                "year": year,
                "term": term,
                "source": "mystu",
            })

        tasks: list[dict] = []
        seen_tasks: set[str] = set()
        for course in courses[:12]:  # 一门课一次请求；12 门足够覆盖当期
            moodle = _moodle_id(course.get("url") or "")
            if not moodle:
                continue
            try:
                acts = client.get(
                    f"{API}/courseactivity/query",
                    params={"moodleCourseId": moodle, "category": "undefined", "lang": "zh-CN"},
                )
                if acts.status_code != 200:
                    continue
                payload = acts.json()
            except (httpx.HTTPError, ValueError, OSError):
                continue
            if not isinstance(payload, dict):
                continue
            act_rows = payload.get("courseActivities") or []
            if not isinstance(act_rows, list):
                continue
            for row in act_rows:
                if not isinstance(row, dict):
                    continue
                title = _clean(row.get("activityTitle"))
                if not title:
                    continue
                category = _clean(row.get("activityCategory")) or "resource"
                if category not in TASK_CATEGORIES:
                    continue
                link = _clean(row.get("activityUrl"))
                task_item_id = _item_id("mystu", "task", course["course_id"], link or title)
                if task_item_id in seen_tasks:
                    continue
                seen_tasks.add(task_item_id)
                due = _ms(row.get("additionalDueDate") or row.get("dueDate") or row.get("due"))
                tasks.append({
                    "id": task_item_id,
                    "external_id": task_item_id,
                    "kind": "task",
                    "title": title,
                    "course": course["title"],
                    "course_id": course["course_id"],
                    "semester": course["semester"],
                    "year": course["year"],
                    "term": course["term"],
                    "category": category,
                    "url": link or None,
                    "status": "todo",
                    "body": _clean(row.get("description"))[:6000],
                    "due_at": _iso(due),
                    "dueMs": due,
                    "school_status": None,
                    "source": "mystu",
                })
                if len(tasks) >= limit:
                    break
            if len(tasks) >= limit:
                break

        # 没有截止时间的，去作业页补一次（最多 12 条，控制请求量）
        missing = [t for t in tasks if not t.get("dueMs") and t.get("url")][:12]
        for task in missing:
            page_due = _due_from_page(client, task["url"])
            if page_due:
                task["dueMs"] = page_due
                task["due_at"] = _iso(page_due)

    return {"ok": True, "reason": "", "courses": courses, "tasks": tasks}
