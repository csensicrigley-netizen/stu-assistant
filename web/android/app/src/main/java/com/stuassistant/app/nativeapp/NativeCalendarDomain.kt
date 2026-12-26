package com.stuassistant.app.nativeapp

import org.json.JSONObject
import java.io.Serializable
import java.time.Instant
import kotlin.math.roundToInt

internal data class CalendarComposerDraft(
    val text: String,
    val note: String,
    val priority: ItemsPriority,
    val date: String?,
    val startMin: Int?,
    val endMin: Int?,
) : Serializable {
    fun applyTo(candidate: JSONObject): JSONObject {
        var draft = candidate
        if (note.isNotBlank()) {
            val existing = draft.optJSONObject("details")?.optString("note").orEmpty()
            val combined = listOf(note.trim(), existing).filter { it.isNotBlank() }.distinct().joinToString("\n")
            draft = ItemsDrafts.setNote(draft, combined)
        }
        if (priority != ItemsPriority.NORMAL) draft = ItemsDrafts.setPriority(draft, priority)
        if (date != null && CalendarDrafts.date(draft) == null) {
            draft = if (startMin != null) ItemsDrafts.setTimed(draft, date, startMin, endMin ?: startMin + 60)
            else ItemsDrafts.setAllDay(draft, date)
        }
        return draft
    }
}

/** Compute a preview and the saved draft with exactly the same interpretation.
 * Time written explicitly takes precedence over a suggested gap in the timetable. */
internal fun calendarEntryDraft(
    raw: String,
    today: String,
    seed: CalendarComposerDraft?,
    recognize: Boolean,
): JSONObject {
    val text = raw.trim()
    val parsed = if (recognize && text.isNotEmpty()) ItemsQuickParser.parse(text, today, seed?.date ?: today) else null
    var draft = JSONObject().put("title", parsed?.cleanTitle?.ifBlank { text } ?: text)
        .put("timezone", "Asia/Shanghai").put("reminders", org.json.JSONArray())
    if (parsed?.hitDate != null) {
        val start = parsed.startMin
        draft = if (start != null && !parsed.isAllDay) {
            ItemsDrafts.setTimed(draft, parsed.hitDate, start, parsed.endMin ?: (start + 60))
        } else ItemsDrafts.setAllDay(draft, parsed.hitDate)
    }
    return seed?.applyTo(draft) ?: draft
}

/** Canonical server fields are kept intact. Visual edits alter only their owned field. */
internal object CalendarDrafts {
    fun instant(text: String): Long? = text.takeIf { it.contains('T') }?.let(AcademicClock::parseTime)
    fun iso(ms: Long): String = Instant.ofEpochMilli(ms).atZone(AcademicClock.zone).toOffsetDateTime().toString()
    fun snap(ms: Long): Long = (ms / 300000.0).roundToInt().toLong() * 300000L
    fun start(d: JSONObject): Long? = instant(d.optJSONObject("schedule")?.optString("start").orEmpty())
    fun end(d: JSONObject): Long? = instant(d.optJSONObject("schedule")?.optString("end").orEmpty())
    fun deadline(d: JSONObject): Long? = d.optJSONObject("deadline")?.takeIf { it.optString("kind") == "instant" }
        ?.optString("value")?.let(::instant)
    fun date(d: JSONObject): String? = (start(d) ?: deadline(d))?.let { AcademicClock.moment(it).date }
        ?: d.optJSONObject("deadline")?.takeIf { it.optString("kind") == "date" }?.optString("value")
        ?: d.optJSONObject("plan")?.optString("start_date")
    fun label(d: JSONObject): String {
        val start = start(d)
        if (start != null) return AcademicClock.clockAt(start) + (end(d)?.let { " – ${AcademicClock.clockAt(it)}" } ?: "")
        deadline(d)?.let { return "${AcademicClock.clockAt(it)} 截止" }
        d.optJSONObject("deadline")?.let { return "${it.optString("value")} 截止" }
        d.optJSONObject("plan")?.let {
            val label = if (d.optJSONObject("details")?.optBoolean("all_day") == true) "全天" else "时间待定"
            return AcademicClock.monthDay(it.optString("start_date")) + " · " + label
        }
        return "待安排"
    }
    fun edit(draft: JSONObject, field: String, start: Long, end: Long? = null): JSONObject {
        val d = JSONObject(draft.toString())
        when (field) {
            "deadline" -> d.put("deadline", JSONObject(d.optJSONObject("deadline")?.toString() ?: "{}")
                .put("kind", "instant").put("value", iso(start)).apply { remove("part_of_day") })
            else -> d.put("schedule", JSONObject().put("start", iso(start)).apply {
                if (end != null && end > start) put("end", iso(end))
            })
        }
        return d
    }
}

internal data class CalendarMark(val key: String, val title: String, val start: Long, val end: Long?,
    val field: String = "schedule", val item: Int = -1, val source: String = "local")

internal fun calendarMarks(drafts: List<JSONObject>, source: String = "draft"): List<CalendarMark> = buildList {
    drafts.forEachIndexed { index, draft ->
        CalendarDrafts.start(draft)?.let { add(CalendarMark("$source-$index-s", draft.optString("title"), it,
            CalendarDrafts.end(draft), item = if (source == "draft") index else -1, source = source)) }
        CalendarDrafts.deadline(draft)?.let { add(CalendarMark("$source-$index-d", draft.optString("title"), it,
            null, "deadline", if (source == "draft") index else -1, source)) }
    }
}
