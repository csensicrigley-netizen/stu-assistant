package com.stuassistant.app.nativeapp

import kotlin.random.Random
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TodayOutlineTest {
    @Test fun examFocusUsesPublishedTimesAndDoesNotGuessUnknownDatesOrDurations() {
        val day = "2027-01-12"
        fun at(minute: Int) = AcademicClock.moment(AcademicClock.dayStart(day) + minute * 60_000L)
        fun exam(text: String) = org.json.JSONObject().put("title", "数据结构").put("exam_time", text)
        val timed = exam("$day 14:00–16:00")
        val later = exam("2027-01-14 08:00-10:00")
        val unknown = exam(day)
        val list = listOf(unknown, later, timed)
        assertEquals(840, TodayOutline.upcomingExam(list, at(830))?.start)
        assertEquals(960, TodayOutline.upcomingExam(list, at(930))?.end)
        assertEquals(2, TodayOutline.upcomingExam(list, at(960))?.days)
        assertNull(TodayOutline.upcomingExam(listOf(unknown, exam("2027-01-20 08:00")), at(830)))
        assertNull(TodayOutline.upcomingExam(listOf(exam("$day 14:00")), at(850)))
        val entries = TodayOutline.entries(day, emptyList(), emptyList(), emptyList(), listOf(timed))
        assertEquals(960, entries.single().end)
        assertEquals(30, TodayOutline.conflict(day, TodayWindow(870, 900), entries, at(830))?.minutes)
    }
    private val date = "2026-12-26"
    private fun appointment(start: Int, end: Int) = TodayEntry(TodayKind.PERSONAL, "小组讨论", "", start, end)

    @Test
    fun campusSceneUsesLocalTimeAndWrapsAtNight() {
        assertEquals(listOf(3, 3, 0, 0, 1, 1, 2, 2, 3, 3),
            listOf(0, 329, 330, 539, 540, 989, 990, 1139, 1140, 1439).map(::campusLightPhase))
    }

    @Test
    fun firstSlotDoesNotOverlapClassesOrPersonalEvents() {
        val events = listOf(appointment(550, 600), appointment(470, 570), appointment(630, 645))
        assertEquals(TodayWindow(650, 680), TodayOutline.nextOpening(460, events))
        assertEquals(TodayWindow(480, 510), TodayOutline.nextOpening(6 * 60, emptyList()))
        assertEquals(TodayWindow(1290, 1320), TodayOutline.nextOpening(1285, emptyList()))
        assertNull(TodayOutline.nextOpening(1286, emptyList()))
        assertNull(TodayOutline.nextOpening(600, listOf(TodayEntry(TodayKind.EXAM, "考试", "", 770, null))))
    }

    @Test
    fun openingMatchesAnExhaustiveFiveMinuteSearch() {
        val rng = Random(1934)
        repeat(1500) {
            val now = rng.nextInt(1440)
            val events = List(rng.nextInt(20)) {
                val t = rng.nextInt(1440)
                appointment(t, minOf(t + rng.nextInt(1, 160), 1440))
            }
            val expected = (480..1290 step 5).firstOrNull { t ->
                t >= now + 5 && events.none { e -> t < e.end!! + 5 && t + 30 > e.start!! - 5 }
            }
            assertEquals(expected, TodayOutline.nextOpening(now, events)?.start)
        }
    }

    @Test
    fun calendarIncludesOvernightEventsButNotCompletedOrTomorrow() {
        fun record(start: String, end: String) = JSONObject().put("draft", JSONObject()
            .put("title","夜间学习").put("schedule",JSONObject().put("start",start).put("end",end)))
        val before = "2026-12-25T23:30:00+08:00"
        val midnight = "2026-12-26T00:00:00+08:00"
        val early = "2026-12-26T00:45:00+08:00"
        val tomorrow = "2026-12-27T00:00:00+08:00"
        val list = listOf(
            record(before, midnight),
            record(before, early),
            record(midnight, early).put("done",true),
            record(tomorrow, "2026-12-27T02:00:00+08:00"),
            ItemsDrafts.newRecord("全天", date=date, isAllDay=true),
            ItemsDrafts.newRecord("待安排",date=null),
        )
        val events = TodayOutline.entries(date, emptyList(),list,emptyList(),emptyList())
        assertEquals(listOf("夜间学习", "全天"), events.map { it.title })
        assertEquals(0, events.first().start)
        assertEquals(45, events.first().end)
        assertTrue(events.first().remainingAt(44))
        assertFalse(events.first().remainingAt(45))
        assertTrue(events.last().remainingAt(1439))
    }

    @Test
    fun draftInheritsSlotButKeepsExplicitlyEnteredTime() {
        val input = CalendarComposerDraft("复习", "", ItemsPriority.NORMAL, date, 780, 810)
        val base = JSONObject().put("title","复习")
        val scheduled = input.applyTo(base)
        assertEquals(780,AcademicClock.moment(CalendarDrafts.start(scheduled)!!).minutes)
        assertEquals(810,AcademicClock.moment(CalendarDrafts.end(scheduled)!!).minutes)
        val explicit = ItemsDrafts.setTimed(base, date, 890, 950)
        assertEquals(890,AcademicClock.moment(CalendarDrafts.start(input.applyTo(explicit))!!).minutes)
    }
}
