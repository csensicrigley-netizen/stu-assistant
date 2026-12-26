package com.stuassistant.app.nativeapp

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import org.json.JSONArray
import org.json.JSONObject

/** Synthetic fixtures for the independently installed, editable offline build. */
internal object LocalPreviewData {
    private const val SEED_DATE = "localPreviewDate"
    private const val SAMPLE_TIMETABLE = "localPreviewTimetable"

    /**
     * Rebase only fixture-owned fields when the app is opened on another day. A user can
     * replace or delete the timetable, complete tasks and edit plans without losing changes.
     * The store owns both input documents and only writes to the vault on a normal edit.
     */
    fun document(saved: JSONObject?, date: String, readTemplate: () -> JSONObject): JSONObject {
        if (saved != null && (!saved.has(SEED_DATE) || saved.optString(SEED_DATE) == date)) return saved
        val data = saved ?: JSONObject().put("onboarded", true)
        val template = readTemplate()
        val today = LocalDate.parse(date)
        val term = AcademicCalendar.currentOrNext(date)
        val previous = data.optJSONObject("timetables")?.optJSONObject("manual")
        if (saved == null || previous?.optBoolean(SAMPLE_TIMETABLE) == true) {
            val timetable = sampleTimetable(template.getJSONObject("timetable"), term)
            data.put("timetables", JSONObject().put("manual", timetable))
                .put("preferredTimetableSource", "manual")
                .put("boundSources", JSONArray().put("manual"))
                .put("manualMeta", JSONObject().put("semester", term.id).put("school", "main"))
        }

        val generated = AcademicClock.moment(template.getLong("generatedAt")).date
        val days = ChronoUnit.DAYS.between(LocalDate.parse(generated), today)
        val tasks = academicObjects(template.optJSONArray("tasks"))
        val completed = JSONArray()
        for (task in tasks) {
            task.remove("url")
            task.remove("dueMs")
            val due = AcademicRecords.task(task).dueMs?.let(AcademicClock::moment) ?: continue
            val deadline = LocalDate.parse(due.date).plusDays(days)
            // Keep deadlines outside classroom hours, including the weekend practice sessions.
            val time = when (due.minutes) {
                12 * 60 -> "13:45:00"
                23 * 60 + 59 -> "23:59:59.999"
                else -> AcademicClock.clock(due.minutes) + ":00"
            }
            task.put("due_at", "${deadline}T${time}+08:00")
            if (deadline < today) completed.put(task.getString("id"))
        }
        if (saved == null) data.put("done", completed)
        val notices = academicObjects(template.optJSONArray("notices"))
        for (notice in notices) {
            notice.remove("url")
            notice.put("published_at", LocalDate.parse(notice.getString("published_at").take(10)).plusDays(days).toString())
            notice.put("title", notice.getString("title").replace("2026 年秋季学期", "").replace("2026 年度", "本年度"))
        }
        val exams = academicObjects(template.optJSONArray("exams"))
        val doc = AcademicTimetable.normalize(data.optJSONObject("timetables")?.optJSONObject("manual"))
        val examPhase = term.phases.firstOrNull { it.kind == "exam" }
        val examStart = examPhase?.let { LocalDate.parse(AcademicCalendar.monday(term, it.from)) }
        var earliest = maxOf(today, examStart ?: today.plusDays(5))
        for (exam in exams) {
            if (exam.optString("exam_time").isBlank()) continue
            val slot = examSlot(doc, earliest, term)
            exam.put("exam_time", slot?.let { (day, minute) ->
                "$day ${AcademicClock.clock(minute)}-${AcademicClock.clock(minute + 120)}"
            }.orEmpty())
            if (slot != null) earliest = slot.first.plusDays(3)
        }
        return data.put(SEED_DATE, date)
            .put("tasks", JSONArray(tasks))
            .put("exams", JSONArray(exams))
            .put("notices", JSONArray(notices))
            .put("grades", template.getJSONArray("grades"))
    }

    private fun sampleTimetable(table: JSONObject, term: AcademicTerm): JSONObject {
        table.remove("checked_at")
        table.put(SAMPLE_TIMETABLE, true).put("source", "manual").put("semester", term.id)
        val courses = academicObjects(table.getJSONArray("courses")).associateBy { it.getString("id") }
        fun practice(course: Int, weekday: Int, firstPeriod: Int) {
            val meetings = courses.getValue("preview:course:$course").getJSONArray("meetings")
            val practice = JSONObject(meetings.getJSONObject(0).toString())
                .put("id", "preview:practice:$weekday")
                .put("weekday", weekday)
                .put("periods", JSONArray().put(firstPeriod).put(firstPeriod + 1))
            meetings.put(practice)
        }
        practice(course = 7, weekday = 5, firstPeriod = 6)
        practice(course = 8, weekday = 6, firstPeriod = 11)
        practice(course = 9, weekday = 7, firstPeriod = 6)
        val weeks = (1..term.totalWeeks).filter { AcademicCalendar.phase(term, it)?.kind != "exam" }
        for (course in courses.values) {
            for (meeting in academicObjects(course.getJSONArray("meetings"))) {
                meeting.put("weeks", JSONArray(weeks))
                // Do not label a synthetic schedule as an original school-system quotation.
                meeting.remove("raw_time")
            }
        }
        return table
    }

    /** Use the same two-hour exam duration as ItemsSmartScheduler, plus a 15-minute buffer. */
    private fun examSlot(doc: AcademicTimetableDoc?, earliest: LocalDate, term: AcademicTerm): Pair<LocalDate, Int>? {
        for (offset in 0L..13L) {
            val day = earliest.plusDays(offset)
            if (day.toString() >= term.after.from) break
            if (day.dayOfWeek.value > 5) continue
            val plan = AcademicTimetable.planFor(doc, day.toString())
            if (plan.status.kind == "closed") continue
            for (start in listOf(14 * 60, 16 * 60, 8 * 60)) {
                if (plan.blocks.none { it.startMin < start + 135 && it.endMin > start - 15 }) return day to start
            }
        }
        return null
    }

    /** Seed once in the calendar vault. From then on even an empty list belongs to the user. */
    fun calendar(today: String): JSONObject {
        val tomorrow = AcademicClock.addDays(today, 1)
        val records = listOf(
            ItemsDrafts.newRecord("和小组确认演示分工", "图书馆一楼", ItemsPriority.IMPORTANT,
                today, 13 * 60, 13 * 60 + 30, id = "preview-cal-1"),
            ItemsDrafts.newRecord("水库边慢跑", "从真理钟出发", date = today,
                startMin = 18 * 60 + 15, endMin = 18 * 60 + 55, id = "preview-cal-2"),
            ItemsDrafts.newRecord("归还图书", date = tomorrow, isAllDay = true, id = "preview-cal-3"),
            ItemsDrafts.newRecord("整理实验记录", "补上结果图", date = tomorrow,
                startMin = 18 * 60 + 15, endMin = 19 * 60, id = "preview-cal-4"),
            ItemsDrafts.newRecord("预约自习室", date = today, isAllDay = true, done = true, id = "preview-cal-5"),
            ItemsDrafts.newRecord("给社团海报选照片", id = "preview-inbox-1"),
            ItemsDrafts.newRecord("打印课程设计封面", "双面彩印", ItemsPriority.IMPORTANT, id = "preview-inbox-2"),
        )
        // Stable fixture metadata keeps the same unopened item identifiable after
        // process recreation. Real entries continue to receive random batch IDs.
        val midnight = AcademicClock.dayStart(today)
        records.forEachIndexed { index, record ->
            record.put("batch", "sample-${record.getString("id")}").put("created_at", midnight + index)
        }
        return JSONObject().put("items", JSONArray(records))
    }
}
