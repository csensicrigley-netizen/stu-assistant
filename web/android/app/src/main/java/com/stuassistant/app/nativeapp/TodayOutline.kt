package com.stuassistant.app.nativeapp

import org.json.JSONObject

/** An end-exclusive interval in the campus time zone, with no rounding to the calendar grid. */
internal data class TodayWindow(val start: Int, val end: Int)
internal data class AgendaOverlap(val title: String, val minutes: Int, val alternative: TodayWindow?)
internal data class TodayExam(val exam: AcademicExam, val start: Int, val end: Int?, val days: Int)

internal enum class TodayKind { COURSE, PERSONAL, DEADLINE, EXAM }

internal data class TodayEntry(
    val kind: TodayKind,
    val title: String,
    val detail: String,
    val start: Int?,
    val end: Int?,
    val course: AcademicBlock? = null,
    val recordId: String? = null,
) {
    fun remainingAt(minute: Int): Boolean = when {
        end != null -> minute < end
        start != null -> minute <= start
        else -> true
    }
}

internal object TodayOutline {
    private val examRange = Regex("""\d{1,2}[:：]\d{2}\s*[-–—~～至到]\s*(\d{1,2})[:：](\d{2})""")

    /** Only use a finish time that was actually supplied by the calendar. */
    private fun examEnd(exam: AcademicExam, start: Int): Int? {
        val match = examRange.find(exam.timeRaw) ?: return null
        val hour = match.groupValues[1].toInt().takeIf { it in 0..23 } ?: return null
        val minute = match.groupValues[2].toInt().takeIf { it in 0..59 } ?: return null
        return (hour * 60 + minute).takeIf { it > start }
    }

    fun upcomingExam(exams: List<JSONObject>, now: AcademicMoment): TodayExam? =
        exams.asSequence().map(AcademicRecords::exam).mapNotNull { exam ->
            val date = exam.date ?: return@mapNotNull null
            val days = AcademicClock.daysUntil(date, now.ms)
            if (days !in 0..7) return@mapNotNull null
            val start = exam.startMs?.let { AcademicClock.moment(it).minutes } ?: return@mapNotNull null
            if (start == 0) return@mapNotNull null
            val end = examEnd(exam, start)
            if (days == 0 && now.minutes >= (end ?: start + 1)) return@mapNotNull null
            TodayExam(exam, start, end, days)
        }.minByOrNull { it.days * 1440 + it.start }

    fun entries(
        date: String,
        blocks: List<AcademicBlock>,
        records: List<JSONObject>,
        plans: List<JSONObject>,
        exams: List<JSONObject>,
    ): List<TodayEntry> {
        val dayStart = AcademicClock.dayStart(date)
        val nextStart = AcademicClock.dayStart(AcademicClock.addDays(date, 1))
        fun minute(ms: Long) = ((ms - dayStart) / 60_000).toInt().coerceIn(0, 1440)
        val result = mutableListOf<TodayEntry>()
        blocks.forEach { block ->
            result += TodayEntry(TodayKind.COURSE, block.course.title, block.location,
                block.startMin, block.endMin, block)
        }
        for (record in records) {
            if (record.optBoolean("done")) continue
            val draft = record.optJSONObject("draft") ?: continue
            val title = draft.optString("title").trim().ifBlank { "未命名事项" }
            val note = draft.optJSONObject("details")?.optString("note").orEmpty()
            val id = record.optString("id").takeIf { it.isNotBlank() }
            val start = CalendarDrafts.start(draft)
            val deadline = CalendarDrafts.deadline(draft)
            if (start != null) {
                val end = CalendarDrafts.end(draft)?.takeIf { it > start } ?: (start + 3_600_000)
                if (start >= nextStart || end <= dayStart) continue
                val endMinute = minute(end + 59_999)
                result += TodayEntry(TodayKind.PERSONAL, title, note, minute(start), endMinute, recordId = id)
            } else if (deadline != null && deadline in dayStart until nextStart) {
                result += TodayEntry(TodayKind.DEADLINE, title, note, minute(deadline), null, recordId = id)
            } else if (deadline == null && CalendarDrafts.date(draft) == date) {
                result += TodayEntry(TodayKind.PERSONAL, title, note, null, null, recordId = id)
            }
        }
        for (plan in plans) {
            if (plan.optBoolean("done") || plan.optString("date") != date) continue
            fun at(key: String) = AcademicClock.parseTime("${date}T${plan.optString(key).take(5)}:00+08:00")?.let(::minute)
            val start = at("start")
            result += TodayEntry(TodayKind.PERSONAL, plan.optString("title"), "计划", start,
                at("end")?.takeIf { start != null && it > start })
        }
        exams.asSequence().map(AcademicRecords::exam).filter { it.date == date }.forEach { exam ->
            val start = exam.startMs?.takeIf { it > dayStart }?.let(::minute)
            result += TodayEntry(TodayKind.EXAM, exam.title, exam.location, start, start?.let { examEnd(exam, it) })
        }
        return result.sortedBy { it.start ?: Int.MAX_VALUE }
    }

    /**
     * Offer a half-hour draft only when the local calendar is known. Leave a five-minute
     * buffer before and after fixed events. Unknown exam durations are never guessed.
     */
    fun nextOpening(minute: Int, entries: List<TodayEntry>): TodayWindow? =
        freeWindow(minute + 5, 30, entries)

    /** Half-open intervals allow back-to-back events. Never move a draft automatically. */
    fun conflict(date: String, window: TodayWindow, entries: List<TodayEntry>, now: AcademicMoment): AgendaOverlap? {
        if (window.end <= window.start) return null
        val collisions = entries.mapNotNull { entry ->
            val start = entry.start ?: return@mapNotNull null
            val end = entry.end ?: return@mapNotNull null
            val overlap = minOf(window.end, end) - maxOf(window.start, start)
            if (overlap > 0) entry to overlap else null
        }
        val (busy, minutes) = collisions.maxByOrNull { it.second } ?: return null
        val earliest = if (date == now.date) maxOf(window.start, now.minutes + 5) else window.start
        val alternative = if (date < now.date || window.end > 1440) null
            else freeWindow(earliest, window.end - window.start, entries)
        return AgendaOverlap(busy.title, minutes, alternative)
    }

    private fun freeWindow(earliest: Int, duration: Int, entries: List<TodayEntry>): TodayWindow? {
        if (duration !in 1..ITEMS_GRID_TOTAL_MIN || earliest > ITEMS_GRID_END_MIN) return null
        if (entries.any { it.kind == TodayKind.EXAM }) return null
        fun roundUp(value: Int) = (value + 4) / 5 * 5
        var candidate = roundUp(maxOf(ITEMS_GRID_START_MIN, earliest))
        for (entry in entries.sortedBy { it.start }) {
            val from = entry.start ?: continue
            val to = entry.end ?: from
            if (to + 5 <= candidate) continue
            if (candidate + duration <= from - 5) break
            candidate = roundUp(to + 5)
        }
        return if (candidate + duration <= ITEMS_GRID_END_MIN) TodayWindow(candidate, candidate + duration) else null
    }
}
