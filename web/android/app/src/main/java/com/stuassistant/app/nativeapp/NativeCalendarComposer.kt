package com.stuassistant.app.nativeapp

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.*
import com.kyant.backdrop.Backdrop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.hypot
import kotlin.math.max

private val CalendarRevealEase = CubicBezierEasing(.25f, .28f, .22f, 1f)
private const val CALENDAR_INPUT_LIMIT = 200

/** Feathered circular reveal in this layer's coordinate system, seeded at Submit. */
private fun Modifier.calendarReveal(progress: State<Float>, origin: Offset, presence: State<Float>) = graphicsLayer {
    val cover = presence.value.coerceIn(0f, 1f)
    alpha = cover
    translationY = (1f - cover) * 12.dp.toPx()
    // Only the feathered edge needs isolation. At rest do not reserve a full-screen layer.
    compositingStrategy = if (progress.value < .9999f) CompositingStrategy.Offscreen else CompositingStrategy.Auto
}.drawWithCache {
    val centre = if (origin == Offset.Zero) Offset(size.width * .8f, size.height * .26f) else origin
    val extent = hypot(max(centre.x, size.width-centre.x), max(centre.y, size.height-centre.y)) / .88f
    val feather = Brush.radialGradient(0f to Color.Black, .88f to Color.Black, 1f to Color.Transparent,
        center = centre, radius = max(1f, extent))
    onDrawWithContent {
        val p = progress.value
        if (p > .001f) {
            drawContent()
            if (p < .9999f) {
                // Reuse a single shader. Enlarge the local rect before scaling around the
                // submit button, so every pixel outside the circle is cleared by DstIn.
                scale(p, pivot = centre) {
                    drawRect(feather, topLeft = centre - centre / p,
                        size = Size(size.width / p, size.height / p), blendMode = BlendMode.DstIn)
                }
            }
        }
    }
}

/** Both stages may be drawn during a reversal. Only one may receive actions. */
private fun Modifier.composerStage(enabled: Boolean): Modifier =
    if (enabled) this else clearAndSetSemantics {}.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }

/** Pure-local calendar composer: parses dates/times on-device with zero network uploads. */
@Composable
internal fun NativeCalendarComposer(
    store: NativeStore,
    s: NativeState,
    presence: State<Float> = rememberUpdatedState(1f),
    inputBackdrop: Backdrop = LocalNativeBackdrop.current,
    initialDraft: CalendarComposerDraft? = null,
    active: Boolean = true,
    close: () -> Unit,
) {
    val c = LocalNativeColors.current
    val reduced = com.stuassistant.app.glass.LocalLiquidGlassReducedMotion.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val focus = remember { FocusRequester() }
    var input by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        val text = initialDraft?.let { it.text.ifBlank { it.note } }?.take(CALENDAR_INPUT_LIMIT).orEmpty()
        mutableStateOf(TextFieldValue(text, selection = TextRange(text.length)))
    }
    val text = input.text
    var phase by rememberSaveable { mutableStateOf("input") }
    var packed by rememberSaveable { mutableStateOf("[]") }
    var selected by rememberSaveable { mutableIntStateOf(0) }
    var day by rememberSaveable { mutableStateOf(initialDraft?.date ?: AcademicClock.moment().date) }
    var error by remember { mutableStateOf<String?>(null) }
    var records by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var dragSnapshot by remember { mutableStateOf<JSONObject?>(null) }
    var refocus by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var options by rememberSaveable { mutableStateOf(false) }
    var precise by remember { mutableStateOf<CalendarMark?>(null) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    val account = remember { runCatching { store.calendarAccount() }.getOrNull() }
    if (account == null) { LaunchedEffect(Unit) { close() }; return }
    val batch = rememberSaveable { UUID.randomUUID().toString() }
    val drafts = remember(packed) { academicObjects(JSONArray(packed)) }
    val editing = phase == "input"
    val reveal = animateFloatAsState(if (editing) 0f else 1f,
        if (reduced) snap() else tween(if (editing) 245 else 325, easing = CalendarRevealEase),
        label = "calendar-radial-reveal")
    // Keep the source underneath the expanding circle. On back, restore it *before*
    // contraction starts. Only the two endpoint crossings invalidate composition.
    val covered by remember(reveal) { derivedStateOf { reveal.value >= .9999f } }
    val uncovered by remember(reveal) { derivedStateOf { reveal.value <= .001f } }
    val inputActive = active && editing && (reduced || uncovered)
    val reviewActive = active && !editing && (reduced || covered)
    LaunchedEffect(s.calendarRevision) {
        try { records = store.calendarItems(); loaded = true }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "本地事项读取失败，请重新打开" }
    }
    LaunchedEffect(s.preview) { if (runCatching { store.calendarAccount() }.getOrNull() != account) close() }
    fun back() {
        if (saving) return
        when { precise != null -> { precise = null; keyboard?.hide() }
            options -> { options = false; keyboard?.hide() }
            phase != "input" -> { phase = "input"; error = null }
            else -> { keyboard?.hide(); close() } }
    }
    BackHandler(enabled = active) { back() }
    fun change(index: Int, value: JSONObject) {
        packed = JSONArray(drafts.mapIndexed { i, old -> if (i == index) value else old }).toString()
    }
    val now = AcademicClock.moment()
    val today = now.date
    val preview = remember(text, initialDraft, today) {
        calendarEntryDraft(text, today, initialDraft, recognize = true)
    }
    fun submit(manual: Boolean) {
        if (!inputActive || text.isBlank() || saving) return
        focusManager.clearFocus(force = true)
        keyboard?.hide()
        options = false
        error = null
        val merged = if (manual) calendarEntryDraft(text, today, initialDraft, recognize = false) else preview
        packed = JSONArray(listOf(merged)).toString()
        selected = 0
        day = CalendarDrafts.date(merged) ?: today
        phase = "review"
    }
    val hasText = text.isNotBlank()
    Box(Modifier.fillMaxSize().semantics { paneTitle = if (phase == "input") "新建事项" else "确认安排" }) {
        // Only the scrim handles outside taps. Leave a non-empty draft intact when hiding the IME.
        Box(Modifier.fillMaxSize().drawBehind {
            drawRect(Color.Black, alpha = .34f * presence.value.coerceIn(0f, 1f))
        }.pointerInput(inputActive, hasText) {
                detectTapGestures {
                    if (inputActive) {
                        if (hasText) keyboard?.hide() else back()
                    }
                }
            })
        if (editing || (!reduced && !covered)) {
            val surface = c.surface.copy(alpha = 1f)
            val shape = com.kyant.shapes.RoundedRectangle(26.dp)
            val date = CalendarDrafts.date(preview)
            val start = CalendarDrafts.start(preview)
            val end = CalendarDrafts.end(preview)
            val schedule = when {
                date == null -> "待安排"
                start == null -> "${AcademicClock.monthDay(date)} · 全天"
                else -> "${AcademicClock.monthDay(date)}   ${AcademicClock.clockAt(start)}" +
                    (end?.let { "–${AcademicClock.clockAt(it)}" } ?: "")
            }
            Column(
                Modifier.align(Alignment.BottomCenter).statusBarsPadding().navigationBarsPadding().imePadding()
                    .widthIn(max = 560.dp).fillMaxWidth().padding(14.dp)
                    .composerStage(inputActive)
                    .graphicsLayer {
                        val p = presence.value.coerceIn(0f, 1f)
                        alpha = (p * 1.35f).coerceIn(0f, 1f)
                        translationY = (1f - p) * 26.dp.toPx()
                        val zoom = 1f - (1f - p) * .026f
                        scaleX = zoom
                        scaleY = zoom
                        transformOrigin = TransformOrigin(.5f, .88f)
                    }
                    .shadow(18.dp, shape).clip(shape).background(surface).border(1.dp, c.border, shape)
                    .pointerInput(Unit) { detectTapGestures { } }
                    .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    NText("记一件事", 21, bold = true, modifier = Modifier.weight(1f))
                    NIconButton("关闭新建事项", { back() }, icon = "close")
                }
                Column(
                    Modifier.fillMaxWidth().clip(com.kyant.shapes.RoundedRectangle(18.dp))
                        .background(lerp(surface, c.brand, .065f))
                        .padding(horizontal = 14.dp, vertical = 13.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        NativeIcon("clock", c.brand, size = 17.dp)
                        NText(schedule, 14, bold = true, color = c.brand, tabularNums = true,
                            modifier = Modifier.weight(1f))
                    }
                    BasicTextField(
                        value = input,
                        onValueChange = { input = it.copy(text = it.text.take(CALENDAR_INPUT_LIMIT)) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 62.dp).focusRequester(focus)
                            .semantics { contentDescription = "记一件事输入框" },
                        enabled = inputActive, maxLines = 4,
                        textStyle = nativeTextStyle(color = c.ink, sizeSp = 17f, lineHeightSp = 25f),
                        cursorBrush = SolidColor(c.brand), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { submit(false) }),
                        decorationBox = { inner ->
                            Box {
                                if (text.isEmpty()) {
                                    NText(if (start == null) "明天下午 3 点开组会" else "这段时间想做什么？",
                                        16, muted = true)
                                }
                                inner()
                            }
                        },
                    )
                    LaunchedEffect(inputActive) {
                        if (inputActive) {
                            withFrameNanos { }
                            if (focus.requestFocus()) keyboard?.show()
                        }
                    }
                }
                NError(error)
                if (text.length > CALENDAR_INPUT_LIMIT - 40) {
                    NText("${text.length} / $CALENDAR_INPUT_LIMIT", 12, muted = true, tabularNums = true)
                }
                NText("本机识别时间，下一步可调整。", 13, muted = true)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.weight(1f)) {
                        NButton("手动填写", { submit(true) }, enabled = hasText,
                            modifier = Modifier.semantics { contentDescription = "保留原文，不识别时间" })
                    }
                    CompositionLocalProvider(LocalNativeBackdrop provides inputBackdrop) {
                        NButton("↑", { submit(false) }, enabled = hasText, primary = true,
                            modifier = Modifier.size(48.dp).semantics { contentDescription = "提交事项" }
                                .onGloballyPositioned { if (inputActive) origin = it.boundsInRoot().center })
                    }
                }
            }
        }
        if (!editing || (!reduced && !uncovered)) {
            val doc = rememberNormalizedTimetable(if (s.sample) null else s.timetable)
            val candidate = dragSnapshot ?: drafts.getOrNull(selected)
            val date = candidate?.let(CalendarDrafts::date) ?: day
            val entries = remember(date, doc, records, s.plans, s.exams, s.sample) {
                TodayOutline.entries(date, AcademicTimetable.planFor(doc, date).blocks, records,
                    if (s.sample) emptyList() else s.plans, s.exams)
            }
            val conflict = remember(candidate, entries, date, now.date, now.minutes, loaded) {
                val start = candidate?.let(CalendarDrafts::start)
                val end = candidate?.let(CalendarDrafts::end)
                if (start == null || end == null || !loaded) null else {
                    val midnight = AcademicClock.dayStart(date)
                    TodayOutline.conflict(date, TodayWindow(((start - midnight) / 60000).toInt(),
                        ((end - midnight) / 60000).toInt()), entries, now)
                }
            }
            Column(Modifier.fillMaxSize().composerStage(reviewActive).calendarReveal(reveal, origin, presence).background(c.bg)
                .statusBarsPadding().navigationBarsPadding().imePadding()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 10.dp, end = 22.dp, top = 6.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NIconButton("返回上一步", { back() }, enabled = !saving, icon = "chevron-left")
                    NText(drafts.getOrNull(selected)?.optString("title").orEmpty(), 18,
                        bold = true, maxLines = 2, modifier = Modifier.weight(1f))
                }
                Column(Modifier.weight(1f).fillMaxWidth()) {
                    AnimatedVisibility(!options && precise == null, enter = if (reduced) EnterTransition.None else fadeIn(tween(220)) + expandVertically(), exit = if (reduced) ExitTransition.None else fadeOut(tween(150)) + shrinkVertically()) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f)) {
                                    val label = if (candidate?.let(CalendarDrafts::start) != null)
                                        "${AcademicClock.monthDay(date)}  ${AcademicClock.weekdayText(AcademicClock.weekday(date))}" else "确认安排"
                                    NText(label, 14, bold = true, muted = true)
                                }
                                if (drafts.size > 1) Row(Modifier.widthIn(max = 176.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    drafts.forEachIndexed { index, draft ->
                                        Box(Modifier.size(32.dp).clip(CircleShape).background(if (index == selected) c.brand else c.brand.copy(alpha = .09f))
                                            .semantics { contentDescription = "第${index+1}条事项" }.clickable {
                                                selected = index; day = CalendarDrafts.date(draft) ?: day; options = false
                                            }, contentAlignment = Alignment.Center) {
                                            BasicText("${index+1}", maxLines = 1, softWrap = false, style = nativeTextStyle(color = if (selected == index) c.onBrand else c.brand, sizeSp = 14f, lineHeightSp = 16f, weight = FontWeight.SemiBold, tabularNums = true))
                                        }
                                    }
                                }
                            }
                            val currentDraft = drafts.getOrNull(selected)
                            AnimatedVisibility(currentDraft != null, enter = if (reduced) EnterTransition.None else fadeIn(tween(220)), exit = if (reduced) ExitTransition.None else fadeOut(tween(150))) {
                                currentDraft?.let { draft ->
                                    val time = CalendarDrafts.start(draft) ?: CalendarDrafts.deadline(draft)
                                        ?: CalendarDrafts.date(draft)?.let(AcademicClock::dayStart) ?: 0L
                                    Box(Modifier.fillMaxWidth().heightIn(min = 36.dp), contentAlignment = Alignment.CenterStart) {
                                        CalendarCounter(CalendarDrafts.label(draft), time + (CalendarDrafts.end(draft) ?: time),
                                            TextStyle(color = c.ink, fontSize = 23.sp, fontFamily = NativeFontFamily, fontWeight = FontWeight.SemiBold))
                                    }
                                }
                            }
                            var previousOverlap by remember(selected) { mutableStateOf(conflict) }
                            SideEffect { if (conflict != null) previousOverlap = conflict }
                            val overlap = conflict ?: previousOverlap
                            AnimatedVisibility(
                                visible = conflict != null && currentDraft != null,
                                enter = if (reduced) EnterTransition.None else fadeIn(tween(145)) +
                                    expandVertically(tween(205), expandFrom = Alignment.Top),
                                exit = if (reduced) ExitTransition.None else fadeOut(tween(105)) +
                                    shrinkVertically(tween(205), shrinkTowards = Alignment.Top),
                            ) {
                                if (overlap == null || currentDraft == null) return@AnimatedVisibility
                                val free = overlap.alternative
                                val label = free?.let { "${AcademicClock.clock(it.start)}–${AcademicClock.clock(it.end)}" }
                                AgendaConflictNotice(overlap.title, overlap.minutes, label) {
                                    if (reviewActive && conflict != null && !saving && free != null && dragSnapshot == null) {
                                        change(selected, ItemsDrafts.setTimed(currentDraft, date, free.start, free.end))
                                        day = date
                                        refocus++
                                    }
                                }
                            }
                        }
                    }
                    AnimatedContent(when { precise != null -> "time"; options -> "options"; else -> "timeline" },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        transitionSpec = {
                            val dir = if (targetState == "timeline") -1 else 1
                            if (reduced) (EnterTransition.None togetherWith ExitTransition.None).using(null)
                            else (fadeIn(tween(160)) + slideInHorizontally(tween(210)) { dir * it / 18 }) togetherWith
                                (fadeOut(tween(126)) + slideOutHorizontally(tween(165)) { -dir * it / 21 })
                        }, label = "calendar-content-mode") { mode ->
                        when (mode) {
                            "time" -> precise?.let { mark -> CalendarPrecise(mark, { start, end ->
                                change(mark.item, CalendarDrafts.edit(drafts[mark.item], mark.field, start, end))
                                keyboard?.hide(); precise = null
                            }) }
                            "options" -> drafts.getOrNull(selected)?.let { draft ->
                                CalendarItemOptions(draft, reviewActive, { change(selected, it) }, { options = false; keyboard?.hide() })
                            }
                            else -> if (drafts.isNotEmpty()) {
                                val existing = remember(records, s.plans, s.sample) {
                                    calendarMarks(records.filterNot { it.optBoolean("done") }
                                        .mapNotNull { it.optJSONObject("draft") }, "local") +
                                    s.plans.filter { !s.sample && !it.optBoolean("done") }.mapNotNull { plan ->
                                        val a = AcademicClock.parseTime("${plan.optString("date")}T${plan.optString("start")}:00")
                                        val b = AcademicClock.parseTime("${plan.optString("date")}T${plan.optString("end")}:00")
                                        a?.let { CalendarMark("legacy-${plan.optString("id")}", plan.optString("title"), it, b) }
                                    }
                                }
                                Column(Modifier.fillMaxSize()) {
                                    Box(Modifier.weight(1f)) {
                                        CalendarTimeline(day, { day = it }, drafts, selected, existing,
                                            doc,
                                            { i, field, start, end -> change(i, CalendarDrafts.edit(drafts[i], field, start, end)) },
                                            { selected = it }, { precise = it },
                                            onGesture = { dragging -> dragSnapshot = if (dragging) drafts.getOrNull(selected) else null },
                                            focusRevision = refocus,
                                        )
                                    }
                                    Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 24.dp).clickable { options = true }, verticalAlignment = Alignment.CenterVertically) {
                                        Box(Modifier.weight(1f)) { NText("事项详情", 16, true) }
                                        NativeIcon("chevron-right", LocalNativeColors.current.muted, size = 18.dp)
                                    }
                                }
                            }
                        }
                    }
                }
                AnimatedVisibility(!options && precise == null, enter = if (reduced) EnterTransition.None else fadeIn(tween(240)) + expandVertically(clip = false), exit = if (reduced) ExitTransition.None else fadeOut(tween(150)) + shrinkVertically(clip = false)) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        NError(error)
                        NButton(if (saving) "保存中…" else if (error != null) "重试保存" else "确认", {
                            if (reviewActive && !saving) { saving = true; scope.launch {
                                try { store.saveCalendar(batch, drafts, account); close() }
                                catch (e: CancellationException) { throw e }
                                catch (_: Exception) { error = "保存失败，草稿还在。请稍后重试。" }
                                finally { saving = false }
                            } }
                        }, enabled = !saving && drafts.all { it.optString("title").isNotBlank() }, primary = true, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

/** Each editor replaces the middle region; no form grows underneath a fixed footer. */
@Composable private fun CalendarItemOptions(draft: JSONObject, active: Boolean, change: (JSONObject) -> Unit, close: () -> Unit) {
    val keyboard = LocalSoftwareKeyboardController.current
    val reduced = com.stuassistant.app.glass.LocalLiquidGlassReducedMotion.current
    var field by rememberSaveable { mutableStateOf("") }
    var value by rememberSaveable { mutableStateOf("") }
    val details = draft.optJSONObject("details") ?: JSONObject()
    val reminders = academicObjects(draft.optJSONArray("reminders"))
    fun update(key: String, value: Any) { change(JSONObject(draft.toString()).put(key, value)) }
    BackHandler(active && field.isNotEmpty()) { field = ""; keyboard?.hide() }
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.fillMaxWidth().height(40.dp).clickable { if (field.isEmpty()) close() else { field = ""; keyboard?.hide() } }, contentAlignment = Alignment.CenterStart) {
            NTitle(if (field.isEmpty()) "事项详情" else field, 22)
        }
        AnimatedContent(field, modifier = Modifier.weight(1f).fillMaxWidth(), transitionSpec = {
            val dir = if (targetState.isEmpty()) -1 else 1
            if (reduced) (EnterTransition.None togetherWith ExitTransition.None).using(null)
            else (fadeIn(tween(165)) + slideInHorizontally(tween(210)) { dir * it / 18 }) togetherWith fadeOut(tween(135))
        }, label = "calendar-field") { target ->
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (target) {
                    "" -> {
                        CalendarOptionRow("事项", draft.optString("title")) { value = draft.optString("title"); field = "事项" }
                        CalendarOptionRow("备注", details.optString("note").ifEmpty { "未填写" }) { value = details.optString("note"); field = "备注" }
                        CalendarOptionRow("优先级", listOf("普通", "重要", "很重要")[details.optInt("priority", 0).coerceIn(0,2)]) { field = "优先级" }
                        CalendarOptionRow("提醒", if (reminders.isEmpty()) "未设置" else "已记录") { field = "提醒" }
                    }
                    "事项", "备注" -> BasicTextField(value, { value = it.take(if (target == "事项") 200 else 10000) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp, max = 112.dp).semantics { contentDescription = target },
                        textStyle = TextStyle(color = LocalNativeColors.current.ink, fontSize = 18.sp, lineHeight = 27.sp, fontFamily = NativeFontFamily),
                        cursorBrush = SolidColor(LocalNativeColors.current.brand), maxLines = if (target == "事项") 2 else 4)
                    "优先级" -> NChips(listOf("0" to "普通", "1" to "重要", "2" to "很重要"), details.optInt("priority", 0).toString(), {
                        update("details", JSONObject(details.toString()).put("priority", it.toInt()))
                    })
                    "提醒" -> {
                        NText("仅记录配置 · 系统通知未启用", 14, muted = true)
                        if (CalendarDrafts.start(draft) != null || CalendarDrafts.deadline(draft) != null) {
                            val choice = when {
                                reminders.isEmpty() -> "none"
                                reminders.size == 1 && reminders[0].optString("kind") == "relative" && reminders[0].optInt("offset_minutes") == -15 -> "15"
                                reminders.size == 1 && reminders[0].optString("kind") == "relative" && reminders[0].optInt("offset_minutes") == 0 -> "0"
                                else -> "custom"
                            }
                            NChips((if (choice == "custom") listOf("custom" to "已识别") else emptyList()) + listOf("none" to "无", "0" to "准时", "15" to "提前15分"), choice, {
                                if (it != "custom") update("reminders", if (it == "none") JSONArray() else JSONArray().put(JSONObject().put("kind", "relative")
                                    .put("anchor", if (CalendarDrafts.start(draft) != null) "start" else "deadline").put("offset_minutes", -it.toInt())))
                            })
                        }
                    }
                }
            }
        }
        NButton("完成", {
            when (field) {
                "事项" -> if (value.isNotBlank()) update("title", value.trim())
                "备注" -> update("details", JSONObject(details.toString()).put("note", value))
            }
            keyboard?.hide()
            if (field.isEmpty()) close() else field = ""
        }, primary = true, enabled = field != "事项" || value.isNotBlank(), modifier = Modifier.fillMaxWidth())
    }
}

@Composable private fun CalendarOptionRow(label: String, value: String, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(onClick = click).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        NText(label, 16, true)
        BasicText(value, Modifier.weight(1f), style = TextStyle(color = LocalNativeColors.current.muted, fontSize = 15.sp, fontFamily = NativeFontFamily),
            maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        NativeIcon("chevron-right", LocalNativeColors.current.muted, size = 18.dp)
    }
}
