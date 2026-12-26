package com.stuassistant.app.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class AgendaCollisionTest {
    private val today = "2026-12-26"
    private val next = "2026-12-27"
    private val now = AcademicClock.moment(AcademicClock.dayStart(today) + 900 * 60000L)
    private val seed = CalendarComposerDraft("", "带好实验记录", ItemsPriority.IMPORTANT, today, 1035, 1065)
    private fun busy(start: Int, end: Int, name: String = "数据库系统原理") =
        TodayEntry(TodayKind.COURSE, name, "C208", start, end)
    private fun checkWindow(window: TodayWindow, vararg events: TodayEntry) =
        TodayOutline.conflict(next, window, events.toList(), now)

    @Test fun overlappingClassLeavesTravelTimeAndKeepsTheWholeMeeting() {
        val result = checkWindow(TodayWindow(900, 960), busy(840, 940))
        assertEquals(AgendaOverlap("数据库系统原理", 40, TodayWindow(945, 1005)), result)
    }

    @Test fun touchingOrUnscheduledEventsDoNotTriggerWarnings() {
        val day = TodayEntry(TodayKind.PERSONAL, "还书", "", null, null)
        val deadline = TodayEntry(TodayKind.DEADLINE, "作业", "", 920, null)
        assertNull(checkWindow(TodayWindow(900, 960), busy(810, 900), busy(960, 1000), day, deadline))
        assertNull(checkWindow(TodayWindow(900, 900), busy(810, 990)))
    }

    @Test fun conflictsInPastAndUncertainExamHoursHaveNoAutomaticAlternative() {
        val slots = listOf(busy(800, 880))
        val proposal = TodayWindow(820, 850)
        val past = TodayOutline.conflict("2026-12-25", proposal, slots, now)
        assertEquals(30, past?.minutes)
        assertNull(past?.alternative)
        val exam = TodayEntry(TodayKind.EXAM, "期末考试", "", 1100, null)
        assertNull(checkWindow(proposal, slots.first(), exam)?.alternative)
        assertNull(checkWindow(TodayWindow(1260, 1330), busy(1200, 1300))?.alternative)
        assertEquals(TodayWindow(905, 935), TodayOutline.conflict(today, proposal, slots, now)?.alternative)
    }

    @Test fun overlappingEventsReportLongestOverlapAndSkipAllObstacles() {
        val proposal = TodayWindow(840, 910)
        val result = checkWindow(proposal, busy(890, 1040, "实验"), busy(820, 900, "答辩"),
            busy(930, 1088, "小组讨论"))
        assertEquals(AgendaOverlap("答辩", 60, TodayWindow(1095, 1165)), result)
    }

    @Test fun earliestSuggestionMatchesAnExhaustiveSearch() {
        val random = Random(20261226)
        repeat(1000) {
            val a = random.nextInt(480, 1260)
            val duration = random.nextInt(15, 181)
            val proposal = TodayWindow(a, a + duration)
            val events = List(8) {
                val start = random.nextInt(450, 1320)
                busy(start, start + random.nextInt(1, 190))
            } + busy(a, a + 10)
            val conflict = checkNotNull(TodayOutline.conflict(next, proposal, events, now))
            val expected = (a..1320 - duration).firstOrNull { start ->
                start % 5 == 0 && events.none { start + duration > it.start!! - 5 && start < it.end!! + 5 }
            }
            assertEquals(expected?.let { TodayWindow(it, it + duration) }, conflict.alternative)
        }
    }

    @Test fun userTimeWinsOverSeedAndManualEntryRetainsSourceWords() {
        val raw = "明天下午 3 点开组会"
        val parsed = calendarEntryDraft(raw, today, seed, true)
        assertEquals(next, CalendarDrafts.date(parsed))
        assertEquals("开组会", parsed.getString("title"))
        assertEquals("15:00 – 16:00", CalendarDrafts.label(parsed))
        assertEquals("带好实验记录", parsed.getJSONObject("details").getString("note"))
        assertEquals(ItemsPriority.IMPORTANT.code, parsed.getJSONObject("details").getInt("priority"))
        val manual = calendarEntryDraft(raw, today, seed, false)
        assertEquals(today, CalendarDrafts.date(manual))
        assertEquals(raw, manual.getString("title"))
        assertEquals("17:15 – 17:45", CalendarDrafts.label(manual))
    }

    @Test fun stableCalendarIdsConnectTodayToCorrespondingRecordAcrossRestarts() {
        val data = LocalPreviewData.calendar(today)
        assertEquals(data.toString(), LocalPreviewData.calendar(today).toString())
        val entries = TodayOutline.entries(today, emptyList(), academicObjects(data.getJSONArray("items")), emptyList(), emptyList())
        assertTrue(entries.any { it.recordId == "preview-cal-2" && it.title == "水库边慢跑" })
    }
}
