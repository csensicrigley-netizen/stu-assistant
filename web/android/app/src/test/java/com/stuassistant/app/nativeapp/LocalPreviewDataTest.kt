package com.stuassistant.app.nativeapp

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalPreviewDataTest {
    private fun fixture(date: String, saved: JSONObject? = null): JSONObject =
        LocalPreviewData.document(saved, date) {
            val file = listOf("src", "app/src", "web/android/app/src")
                .map { File(it, "main/assets/native-preview.json") }.first { it.isFile }
            JSONObject(file.readText())
        }

    @Test
    fun templateIsEditableManualDataWithoutServerIdentityOrExternalLinks() {
        val data = fixture("2026-12-26")
        assertTrue(data.getBoolean("onboarded"))
        assertFalse(data.has("user") || data.has("token") || data.has("timetable"))
        assertEquals(listOf("manual"), academicStrings(data.getJSONArray("boundSources")))
        val (source, raw, available) = selectActiveTimetable(data)
        assertEquals("manual", source)
        assertEquals(listOf("manual"), available)
        val doc = AcademicTimetable.normalize(raw)
        val next = AcademicTimetable.nextClass(doc, "2026-12-26", 18 * 60 + 5)
        assertEquals("2026-12-26", next?.date)
        assertEquals("19:20", next?.block?.start)
        assertTrue(academicObjects(data.getJSONArray("notices")).all { AcademicRecords.notice(it).url == null })
        assertTrue(academicObjects(data.getJSONArray("tasks")).all { AcademicRecords.task(it).url == null })
    }

    @Test
    fun courseWeeksFollowTheAcademicCalendarWithoutCollisionsOrClassesOnClosures() {
        for (term in AcademicCalendar.terms) {
            val doc = AcademicTimetable.normalize(selectActiveTimetable(fixture(term.week1Monday)).second)
            assertEquals(term.id, doc?.semester)
            for (week in 1..term.totalWeeks) for (weekday in 1..7) {
                val date = AcademicCalendar.dateOf(term, week, weekday)
                val plan = AcademicTimetable.planFor(doc, date)
                if (plan.status.kind == "closed" || AcademicCalendar.phase(term, week)?.kind == "exam") {
                    assertTrue(date, plan.blocks.isEmpty())
                }
                else assertTrue(date, plan.blocks.size >= 2)
                assertTrue(date, plan.blocks.none { it.conflict })
            }
        }
    }

    @Test
    fun holidaysStillHaveDatedTasksAndARecentOfflineFeed() {
        for (date in listOf("2026-10-02", "2026-12-26", "2027-02-03", "2027-03-16")) {
            val data = fixture(date)
            val now = AcademicClock.dayStart(date) + 18 * 3_600_000L
            val done = academicStrings(data.getJSONArray("done"))
            val tasks = academicObjects(data.getJSONArray("tasks")).map(AcademicRecords::task)
            assertTrue(tasks.any { it.id !in done && AcademicRecords.bucket(it, now) == "today" })
            assertTrue(tasks.any { it.id !in done && AcademicRecords.bucket(it, now) == "soon" })
            assertFalse(tasks.any { it.id !in done && AcademicRecords.bucket(it, now) == "overdue" })
            val notices = academicObjects(data.getJSONArray("notices")).map(AcademicRecords::notice)
            assertEquals(AcademicClock.dayStart(date), notices.maxOf { checkNotNull(it.publishedMs) })
        }
    }

    @Test
    fun syntheticExamWindowsAvoidClassesAndRespectTheirOwnDuration() {
        for (anchor in listOf("2026-09-22", "2026-12-26", "2027-03-16")) {
            val data = fixture(anchor)
            val doc = AcademicTimetable.normalize(selectActiveTimetable(data).second)
            val exams = academicObjects(data.getJSONArray("exams")).map(AcademicRecords::exam)
            val scheduled = exams.filter { it.date != null }
            assertEquals(3, scheduled.size)
            assertEquals(3, scheduled.map { it.date }.distinct().size)
            for (exam in scheduled) {
                val day = checkNotNull(exam.date)
                val start = AcademicClock.moment(checkNotNull(exam.startMs)).minutes
                assertTrue(day > anchor)
                assertEquals("exam", AcademicCalendar.position(day)?.phase?.kind)
                assertTrue(AcademicClock.weekday(day) <= 5)
                assertTrue(exam.timeRaw.endsWith(AcademicClock.clock(start + 120)))
                val plan = AcademicTimetable.planFor(doc, day)
                assertFalse(plan.status.kind == "closed")
                assertTrue(plan.blocks.none { it.startMin < start + 135 && it.endMin > start - 15 })
            }
        }
    }

    @Test
    fun newDayKeepsUserEditsAndNeverRestoresAClearedTimetable() {
        val data = fixture("2026-12-26")
        data.put("done", JSONArray().put("preview:task:2"))
        data.put("plans", JSONArray().put(JSONObject().put("title", "我的计划")))
        val replacement = JSONObject(selectActiveTimetable(data).second.toString())
            .put("semester", "my-semester").apply { remove("localPreviewTimetable") }
        data.getJSONObject("timetables").put("manual", replacement)
        assertSame(data, LocalPreviewData.document(data, "2026-12-26") { error("Unexpected template reload") })
        val tomorrow = fixture("2026-12-27", data)
        assertEquals(listOf("preview:task:2"), academicStrings(tomorrow.getJSONArray("done")))
        assertEquals("我的计划", tomorrow.getJSONArray("plans").getJSONObject(0).getString("title"))
        assertEquals("my-semester", selectActiveTimetable(tomorrow).second?.getString("semester"))
        tomorrow.getJSONObject("timetables").remove("manual")
        assertNull(selectActiveTimetable(fixture("2026-12-28", tomorrow)).second)
    }

    @Test
    fun calendarSeedSupportsInboxCompletionAndClearWithNoClassOverlap() {
        val monday = "2026-12-21"
        val doc = AcademicTimetable.normalize(selectActiveTimetable(fixture(monday)).second)
        for (day in 0..6) {
            val date = AcademicClock.addDays(monday, day)
            val calendar = LocalPreviewData.calendar(date)
            val items = academicObjects(calendar.getJSONArray("items")).map { checkNotNull(ItemsDrafts.parseRecord(it)) }
            assertTrue(items.any { it.done })
            assertTrue(items.any { !it.isScheduled })
            assertTrue(items.any { it.isAllDay })
            assertTrue(items.count { it.date == date && it.isTimed } >= 2)
            for (item in items.filter { it.isTimed }) {
                val plan = AcademicTimetable.planFor(doc, checkNotNull(item.date))
                assertTrue(plan.blocks.none { it.startMin < checkNotNull(item.endMin) && it.endMin > checkNotNull(item.startMin) })
            }
            for (item in items) assertTrue(removeCalendarRecordFromDocument(calendar, item.id))
            assertEquals(0, calendar.getJSONArray("items").length())
        }
    }
}
