from html import escape
from pathlib import Path

import pytest

from app import jw_timetable as jw
from stu_mcp.runtime import AppError

SEMESTER = "2026-2027-1"


def block(title="Good", time="1-2(周)[1-2节]", omit=None, teacher="Teacher", room="Room"):
    fields = {"教师": teacher, "周次(节次)": time, "班级": title,
              "通知单编号": title, "教室": room}
    return f"<font>{title}</font>" + "".join(
        f'<font title="{key}">{escape(value)}</font>' for key, value in fields.items() if key != omit)


def inventory(titles):
    rows = []
    for entry in titles:
        title, teacher = entry if isinstance(entry, tuple) else (entry, "Teacher")
        rows.append("<tr>" + "".join(f"<td>{escape(v)}</td>" for v in (title, title, title, teacher)) + "</tr>")
    return "".join(rows)


def page(blocks, titles=("Good", "Bad"), extra_inventory="", unarranged=(), second_row=""):
    headings = "".join(f"<th>{escape(aliases[0])}</th>" for aliases in jw.JW_TIMETABLE_COLUMNS.values())
    return f'''<form method="post" action="{jw.JW_TIMETABLE_URL}">
<select name="xnxq01id"><option value="{SEMESTER}" selected>{SEMESTER}</option></select>
<select name="zc"><option value="" selected>全部</option></select>
<select name="kbjcmsid"><option value="default">默认</option></select>
<input type="hidden" name="cj0701id" value=""><input type="hidden" name="demo" value="">
<input type="checkbox" name="wkbkc" value="1" checked></form>
<table id="dataTables2"><tr>{headings}</tr>{inventory(titles)}{extra_inventory}</table>
<table id="dataTables"><tr>{headings}</tr>{inventory(unarranged)}</table>
<table id="timetable"><tr><th>节次</th>{''.join('<th>星期'+d+'</th>' for d in '一二三四五六日')}</tr>
<tr><td>第一大节（1,2小节）</td><td><div class="kbcontent">{blocks}</div></td>{'<td></td>'*6}</tr>{second_row}</table>'''


@pytest.mark.parametrize("bad_first", [True, False])
def test_bad_time_is_reported_regardless_of_order(bad_first):
    good, bad = block(), block("Bad", "unrecognized")
    doc = jw.parse_timetable(page(bad + good if bad_first else good + bad), SEMESTER)
    assert [c["title"] for c in doc["courses"]] == ["Good"]
    assert doc["coverage"]["complete"] is False
    assert doc["coverage"]["skipped_time_count"] == 1
    assert [r["title"] for r in doc["unplaced_details"]] == ["Bad"]
    assert doc["pending"]


@pytest.mark.parametrize("skipped", [block("Bad", omit="教室"), block("Unknown")])
def test_incomplete_and_unmatched_blocks_are_not_silent(skipped):
    doc = jw.parse_timetable(page(block() + skipped, titles=("Good",)), SEMESTER)
    assert doc["coverage"]["complete"] is False
    assert doc["coverage"]["skipped_block_count"] == 1
    assert doc["pending"]


@pytest.mark.parametrize("row", ['<tr><td colspan="2">bad</td></tr>', '<tr><td>Bad</td><td></td><td>Bad</td><td>Teacher</td></tr>'])
def test_skipped_inventory_marks_coverage_incomplete(row):
    doc = jw.parse_timetable(page(block(), titles=("Good",), extra_inventory=row), SEMESTER)
    assert doc["coverage"]["skipped_inventory_count"] == 1
    assert doc["coverage"]["complete"] is False
    assert doc["pending"]


def test_all_bad_blocks_fail_instead_of_replacing_cache_with_empty_timetable():
    with pytest.raises(AppError) as error:
        jw.parse_timetable(page(block("Bad", "unrecognized"), titles=("Bad",)), SEMESTER)
    assert error.value.code == "schema_changed"


def test_only_unarranged_courses_do_not_use_uninitialized_counters():
    doc = jw.parse_timetable(page("", titles=(), unarranged=("Later",)), SEMESTER)
    assert doc["courses"] == []
    assert doc["unarranged"][0]["title"] == "Later"
    assert doc["coverage"]["skipped_time_count"] == 0
    assert doc["pending"]


def test_spanning_periods_and_duplicate_grid_copy_still_work():
    course = block(time="1-2(周)[1-2-3-4节]")
    second = f'<tr><td>第二大节（3,4小节）</td><td><div class="kbcontent">{course}</div></td>{"<td></td>"*6}</tr>'
    doc = jw.parse_timetable(page(course, titles=("Good",), second_row=second), SEMESTER)
    assert doc["coverage"]["complete"] is True
    assert len(doc["courses"][0]["meetings"]) == 1
    assert doc["courses"][0]["meetings"][0]["periods"] == [1, 2, 3, 4]
    assert doc["pending"] == []


def test_conflicting_room_for_same_meeting_id_raises_schema_changed():
    first = block(time="1-2(周)[1-2-3-4节]", room="RoomA")
    second_block = block(time="1-2(周)[1-2-3-4节]", room="RoomB")
    second = f'<tr><td>第二大节（3,4小节）</td><td><div class="kbcontent">{second_block}</div></td>{"<td></td>"*6}</tr>'
    with pytest.raises(AppError) as error:
        jw.parse_timetable(page(first, titles=("Good",), second_row=second), SEMESTER)
    assert error.value.code == "schema_changed"


def test_conflicting_teacher_for_same_meeting_id_raises_schema_changed():
    first = block(time="1-2(周)[1-2-3-4节]", teacher="TeacherA")
    second_block = block(time="1-2(周)[1-2-3-4节]", teacher="TeacherB")
    second = f'<tr><td>第二大节（3,4小节）</td><td><div class="kbcontent">{second_block}</div></td>{"<td></td>"*6}</tr>'
    with pytest.raises(AppError) as error:
        jw.parse_timetable(
            page(first, titles=(("Good", "TeacherA"), ("Good", "TeacherB")), second_row=second),
            SEMESTER,
        )
    assert error.value.code == "schema_changed"


def test_duplicate_meeting_id_in_same_row_raises_schema_changed():
    course = block(time="1-2(周)[1-2节]")
    with pytest.raises(AppError) as error:
        jw.parse_timetable(page(course + course, titles=("Good",)), SEMESTER)
    assert error.value.code == "schema_changed"


def test_block_periods_not_intersecting_row_raises_schema_changed():
    misplaced = block(time="1-2(周)[3-4节]")
    second = f'<tr><td>第二大节（3,4小节）</td>{"<td></td>"*7}</tr>'
    with pytest.raises(AppError) as error:
        jw.parse_timetable(page(misplaced, titles=("Good",), second_row=second), SEMESTER)
    assert error.value.code == "schema_changed"


def test_compat_installs_the_app_parser(monkeypatch):
    from app import stucompat
    from stu_mcp.auth_http import cas as mystu_cas
    from stu_mcp.features.jw import adapter, service
    from stu_mcp.features.mystu import adapter as mystu_adapter
    from stu_mcp.features.mystu import parser as mystu_parser

    orig_mystu_parser = mystu_parser.parse_inventory
    orig_mystu_adapter = mystu_adapter.parse_inventory
    orig_mystu_cas = getattr(mystu_cas, "parse_inventory", None)

    monkeypatch.setattr(stucompat, "_installed", False)
    monkeypatch.setattr(adapter, "parse_timetable", None)
    # Some upstream versions bind the parser in service as well as adapter.
    monkeypatch.setattr(service, "parse_timetable", None, raising=False)
    stucompat.install()
    assert adapter.parse_timetable is jw.parse_timetable
    assert service.parse_timetable is jw.parse_timetable
    assert mystu_parser.parse_inventory is orig_mystu_parser
    assert mystu_adapter.parse_inventory is orig_mystu_adapter
    assert getattr(mystu_cas, "parse_inventory", None) is orig_mystu_cas
    assert not (Path(stucompat.__file__).resolve().parent / "mystu_parser.py").exists()

    # Native stu-mcp v0.8.1 parse_inventory allows reused course IDs across (year, term)
    # while still rejecting duplicates inside the same term.
    inv = mystu_parser.parse_inventory({
        "items": [
            {"id": "101", "name": "高数", "url": "https://my.stu.edu.cn/courses/elc/course/view.php?id=101",
             "attendanceYear": 2025, "attendanceSemester": 2, "teacher": "林"},
            {"id": "101", "name": "高数", "url": "https://my.stu.edu.cn/courses/elc/course/view.php?id=101",
             "attendanceYear": 2026, "attendanceSemester": 1, "teacher": "林"},
        ],
    })
    assert [c.id for c in inv.courses] == ["101"]
    assert inv.semester == "2026-1"
    with pytest.raises(AppError) as error:
        mystu_parser.parse_inventory({
            "items": [
                {"id": "101", "name": "高数", "url": "https://my.stu.edu.cn/courses/elc/course/view.php?id=101",
                 "attendanceYear": 2026, "attendanceSemester": 1, "teacher": "林"},
                {"id": "101", "name": "高数", "url": "https://my.stu.edu.cn/courses/elc/course/view.php?id=101",
                 "attendanceYear": 2026, "attendanceSemester": 1, "teacher": "林"},
            ],
        })
    assert error.value.code == "schema_changed"
