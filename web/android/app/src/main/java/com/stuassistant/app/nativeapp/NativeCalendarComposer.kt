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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.*
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawPlainBackdrop
import com.kyant.backdrop.effects.blur
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

private val CalendarRevealEase = CubicBezierEasing(.18f, .48f, .22f, 1f)
private const val CALENDAR_INPUT_LIMIT = 200

/** Feathered circular reveal in this layer's coordinate system, seeded at Submit. */
private fun Modifier.calendarReveal(progress: Float, origin: Offset) = graphicsLayer {
    // A mask needs an offscreen buffer only while revealing. Keeping that buffer
    // at rest clips button shadows to the body's rectangular layout bounds.
    compositingStrategy = if (progress < .9999f) CompositingStrategy.Offscreen else CompositingStrategy.Auto
}.drawWithContent {
    if (progress > 0f) {
        drawContent()
        if (progress < .9999f) {
            val extent = hypot(max(origin.x, size.width-origin.x), max(origin.y, size.height-origin.y)) / .82f
            drawRect(Brush.radialGradient(0f to Color.Black, .82f to Color.Black, 1f to Color.Transparent,
                center = origin, radius = max(1f, extent * progress)), blendMode = BlendMode.DstIn)
        }
    }
}

/** Pure-local calendar composer: parses dates/times on-device with zero network uploads. */
@Composable
internal fun NativeCalendarComposer(
    store: NativeStore,
    s: NativeState,
    inputBackdrop: Backdrop = LocalNativeBackdrop.current,
    initialDraft: CalendarComposerDraft? = null,
    active: Boolean = true,
    close: () -> Unit,
) {
    val c = LocalNativeColors.current
    val reduced = com.stuassistant.app.glass.LocalLiquidGlassReducedMotion.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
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
    var reviewNeeded by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var records by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var job by remember { mutableStateOf<Job?>(null) }
    var saving by remember { mutableStateOf(false) }
    var manualMenu by remember { mutableStateOf(false) }
    var options by rememberSaveable { mutableStateOf(false) }
    var precise by remember { mutableStateOf<CalendarMark?>(null) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    var bodyPosition by remember { mutableStateOf(Offset.Zero) }
    val account = remember { runCatching { store.calendarAccount() }.getOrNull() }
    if (account == null) { LaunchedEffect(Unit) { close() }; return }
    val batch = rememberSaveable { UUID.randomUUID().toString() }
    val drafts = remember(packed) { academicObjects(JSONArray(packed)) }
    val reveal by animateFloatAsState(if (phase == "input") 0f else 1f,
        tween(if (phase == "input") 420 else 1250, easing = CalendarRevealEase), label = "calendar-radial-reveal")
    LaunchedEffect(phase) {
        if (phase == "input") { withFrameNanos { }; focus.requestFocus(); keyboard?.show() }
    }
    LaunchedEffect(Unit) {
        try { records = store.calendarItems() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "本地事项读取失败，请重新打开" }
        if (phase == "loading" && job == null) { phase = "input"; error = "上次记录已中断，可重新提交" }
    }
    LaunchedEffect(s.preview) { if (runCatching { store.calendarAccount() }.getOrNull() != account) close() }
    DisposableEffect(Unit) { onDispose { job?.cancel() } }
    fun back() {
        if (saving) return
        when { precise != null -> { precise = null; keyboard?.hide() }
            options -> { options = false; keyboard?.hide() }
            phase != "input" -> { job?.cancel(); phase = "input"; error = null }
            else -> { keyboard?.hide(); close() } }
    }
    BackHandler(enabled = active) { back() }
    fun change(index: Int, value: JSONObject) {
        packed = JSONArray(drafts.mapIndexed { i, old -> if (i == index) value else old }).toString()
    }
    fun buildLocalDraft(rawText: String, rawManual: Boolean): JSONObject {
        val base = JSONObject().put("title", rawText).put("timezone", "Asia/Shanghai").put("reminders", JSONArray())
        if (rawManual) return base
        val parsed = ItemsQuickParser.parse(rawText, AcademicClock.moment().date, day)
        var draft = base.put("title", parsed.cleanTitle.ifBlank { rawText })
        val parsedDate = parsed.hitDate
        if (parsedDate != null) {
            draft = if (!parsed.isAllDay && parsed.startMin != null) {
                ItemsDrafts.setTimed(draft, parsedDate, parsed.startMin, parsed.endMin ?: (parsed.startMin + 60))
            } else {
                ItemsDrafts.setAllDay(draft, parsedDate)
            }
        }
        return draft
    }
    fun submit(manual: Boolean) {
        if (text.isBlank() || saving || phase == "loading") return
        keyboard?.hide(); manualMenu = false; options = false; error = null; reviewNeeded = false; packed = "[]"
        val baseDraft = buildLocalDraft(text.trim(), manual)
        val merged = if (initialDraft != null) initialDraft.applyTo(baseDraft) else baseDraft
        packed = JSONArray(listOf(merged)).toString()
        selected = 0
        day = CalendarDrafts.date(merged) ?: day
        phase = "review"
    }
    Box(Modifier.fillMaxSize().pointerInput(phase) { detectTapGestures { if (phase == "input") back() } }) {
        Box(Modifier.fillMaxSize().background(c.bg.copy(alpha = .12f)))
        Box(Modifier.fillMaxSize().calendarReveal(reveal, origin).background(c.bg))
        // Broad blur with vertical feathering; there is no filled input card or hard outline.
        Box(Modifier.statusBarsPadding().fillMaxWidth().height(132.dp)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen; alpha = 1f - reveal }
            .drawWithContent {
                drawContent()
                drawRect(Brush.verticalGradient(0f to Color.Transparent, .18f to Color.Black,
                    .72f to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
            }
            .drawPlainBackdrop(inputBackdrop, { RectangleShape }, { blur(28.dp.toPx()) },
                onDrawSurface = { drawRect(c.bg.copy(alpha = .18f)) }))
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
            Row(Modifier.padding(horizontal = 24.dp, vertical = 12.dp).fillMaxWidth().height(72.dp)
                .semantics { contentDescription = "日历输入栏" }.padding(start = 8.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicTextField(input, { if (phase == "input") input = it.copy(text = it.text.take(CALENDAR_INPUT_LIMIT)) },
                    Modifier.weight(1f).height(56.dp).wrapContentHeight(Alignment.CenterVertically).focusRequester(focus)
                        .semantics { contentDescription = "记一件事输入框" },
                    enabled = phase == "input", maxLines = 2,
                    textStyle = nativeTextStyle(color = c.ink, sizeSp = 17f, lineHeightSp = 24f),
                    cursorBrush = SolidColor(c.brand), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submit(false) }),
                    decorationBox = { inner -> Box(contentAlignment = Alignment.CenterStart) { if (text.isEmpty()) NText("想做什么，写下来…", 17, muted = true, maxLines = 1, softWrap = false); inner() } })
                if (phase == "input") Box(Modifier.size(36.dp).semantics { contentDescription = "记录方式" }
                    .clickable { manualMenu = !manualMenu }, contentAlignment = Alignment.Center) { NativeIcon("more", c.muted, size = 20.dp) }
                else Spacer(Modifier.width(36.dp))
                // Explicit square constraints make the existing Kyant capsule a circle.
                // NButton retains the project's paired press/release haptics, including disposal.
                NButton(if (phase == "input") "↑" else "×", { if (phase == "input") submit(false) else back() },
                    enabled = !saving && (phase != "input" || text.isNotBlank()), primary = phase == "input",
                    modifier = Modifier.size(48.dp).semantics { contentDescription = if (phase == "input") "提交事项" else "关闭建议" }
                        .onGloballyPositioned { origin = it.boundsInRoot().center })
            }
            AnimatedVisibility(phase == "input", enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                Column(Modifier.padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    NError(error)
                    NText("当前为纯本地零上传模式，日期时间在本机离线解析，不会上传外部 AI 服务。", 13, muted = true)
                    if (manualMenu || error != null || text.isNotBlank()) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            NButton("本地手动记录", { submit(true) }, enabled = text.isNotBlank())
                        }
                    }
                }
            }
            AnimatedVisibility(phase != "input", modifier = Modifier.weight(1f), enter = fadeIn(tween(80)), exit = fadeOut(tween(360))) {
                Column(Modifier.fillMaxSize().onGloballyPositioned { bodyPosition = it.boundsInRoot().topLeft }
                    .calendarReveal(reveal, origin - bodyPosition)) {
                    Column(Modifier.weight(1f).fillMaxWidth()) {
                        AnimatedVisibility(!options && precise == null, enter = fadeIn(tween(240)) + expandVertically(), exit = fadeOut(tween(160)) + shrinkVertically()) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f)) { NTitle("建议", 30) }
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
                            AnimatedVisibility(currentDraft != null, enter = fadeIn(tween(240)), exit = fadeOut(tween(160))) {
                                currentDraft?.let { draft ->
                                    val time = CalendarDrafts.start(draft) ?: CalendarDrafts.deadline(draft)
                                        ?: CalendarDrafts.date(draft)?.let(AcademicClock::dayStart) ?: 0L
                                    Box(Modifier.fillMaxWidth().height(36.dp), contentAlignment = Alignment.CenterStart) {
                                        CalendarCounter(CalendarDrafts.label(draft), time + (CalendarDrafts.end(draft) ?: time),
                                            TextStyle(color = c.ink, fontSize = 23.sp, fontFamily = NativeFontFamily, fontWeight = FontWeight.SemiBold))
                                    }
                                }
                            }
                            if (currentDraft == null) Box(Modifier.height(28.dp))
                        }
                        }
                        AnimatedContent(when { precise != null -> "time"; options -> "options"; phase == "loading" -> "loading"; else -> "timeline" },
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            transitionSpec = {
                                if (reduced) EnterTransition.None togetherWith ExitTransition.None
                                else (fadeIn(tween(180)) + slideInHorizontally(spring(dampingRatio = 1.0f, stiffness = 480f)) { it / 14 }) togetherWith
                                    (fadeOut(tween(150)) + slideOutHorizontally(tween(180)) { -it / 14 })
                            }, label = "calendar-content-mode") { mode ->
                            when (mode) {
                                "loading" -> CalendarPendingTimeline()
                                "time" -> precise?.let { mark -> CalendarPrecise(mark, { start, end ->
                                    change(mark.item, CalendarDrafts.edit(drafts[mark.item], mark.field, start, end))
                                    keyboard?.hide(); precise = null
                                }) }
                                "options" -> drafts.getOrNull(selected)?.let { draft ->
                                    CalendarItemOptions(draft, reviewNeeded, active, { change(selected, it) }, { options = false; keyboard?.hide() })
                                }
                                else -> if (drafts.isNotEmpty()) {
                                    val existing = calendarMarks(records.filter { !it.optBoolean("done") }.map { it.getJSONObject("draft") }, "local") +
                                        s.plans.filter { !s.sample && !it.optBoolean("done") }.mapNotNull { plan ->
                                            val a = AcademicClock.parseTime("${plan.optString("date")}T${plan.optString("start")}:00")
                                            val b = AcademicClock.parseTime("${plan.optString("date")}T${plan.optString("end")}:00")
                                            a?.let { CalendarMark("legacy-${plan.optString("id")}", plan.optString("title"), it, b) }
                                        }
                                    Column(Modifier.fillMaxSize()) {
                                        Box(Modifier.weight(1f)) {
                                            CalendarTimeline(day, { day = it }, drafts, selected, existing,
                                                AcademicTimetable.normalize(if (s.sample) null else s.timetable),
                                                { i, field, start, end -> change(i, CalendarDrafts.edit(drafts[i], field, start, end)) },
                                                { selected = it }, { precise = it })
                                        }
                                        Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 24.dp).clickable { options = true }, verticalAlignment = Alignment.CenterVertically) {
                                            Box(Modifier.weight(1f)) { NText("事件选项", 16, true) }
                                            NText("›", 20, muted = true)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    AnimatedVisibility(phase == "review" && !options && precise == null, enter = fadeIn(tween(280)) + expandVertically(clip = false), exit = fadeOut(tween(180)) + shrinkVertically(clip = false)) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            NError(error)
                            NButton(if (saving) "保存中…" else "确认", {
                                if (!saving) { saving = true; scope.launch {
                                    try { store.saveCalendar(batch, drafts, account); close() }
                                    catch (e: Exception) { error = e.message }
                                    finally { saving = false }
                                } }
                            }, enabled = !saving && drafts.all { it.optString("title").isNotBlank() }, primary = true, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }
}

/** A travelling light on the eventual time axis, never a fabricated event block. */
@Composable private fun CalendarPendingTimeline() {
    val c = LocalNativeColors.current
    val loop = rememberInfiniteTransition(label = "calendar-thinking")
    val phase by loop.animateFloat(0f, 1f, infiniteRepeatable(tween(1900, easing = LinearEasing)), label = "light-orbit")
    Column(Modifier.fillMaxWidth().semantics { contentDescription = "正在本地解析" }) {
        Box(Modifier.fillMaxWidth().height(48.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(42.dp, 16.dp)) {
                repeat(3) { i -> drawCircle(c.brand.copy(alpha = .25f + .45f * ((sin((phase*6.28f-i).toDouble())+1)/2).toFloat()),
                    2.dp.toPx(), Offset(size.width * (.2f + i*.3f), size.height/2)) }
            }
        }
        Canvas(Modifier.fillMaxWidth().height(220.dp)) {
            val middle = size.height * .48f
            repeat(7) { i -> val x = size.width * i / 6
                drawLine(c.ink.copy(alpha = .07f), Offset(x, 35.dp.toPx()), Offset(x, size.height-45.dp.toPx()), 1.dp.toPx()) }
            drawLine(c.brand.copy(alpha = .13f), Offset(0f, middle), Offset(size.width, middle), 1.dp.toPx())
            val x = size.width * (.5f + .22f * sin(phase * 6.283f))
            drawCircle(Brush.radialGradient(listOf(c.brand.copy(alpha = .15f), Color.Transparent), Offset(x, middle), 32.dp.toPx()), 32.dp.toPx(), Offset(x,middle))
            drawCircle(c.brand.copy(alpha = .65f), 5.dp.toPx(), Offset(x, middle))
            drawCircle(c.brand.copy(alpha = .22f), 12.dp.toPx(), Offset(x, middle), style = Stroke(1.dp.toPx()))
        }
    }
}

/** Each editor replaces the middle region; no form grows underneath a fixed footer. */
@Composable private fun CalendarItemOptions(draft: JSONObject, review: Boolean, active: Boolean, change: (JSONObject) -> Unit, close: () -> Unit) {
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
            NTitle(if (field.isEmpty()) "事件选项" else field, 22)
        }
        AnimatedContent(field, modifier = Modifier.weight(1f).fillMaxWidth(), transitionSpec = {
            if (reduced) EnterTransition.None togetherWith ExitTransition.None
            else (fadeIn(tween(180)) + slideInHorizontally(spring(dampingRatio = 1.0f, stiffness = 480f)) { it / 14 }) togetherWith fadeOut(tween(140))
        }, label = "calendar-field") { target ->
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (target) {
                    "" -> {
                        CalendarOptionRow("事项", draft.optString("title")) { value = draft.optString("title"); field = "事项" }
                        CalendarOptionRow("备注", details.optString("note").ifEmpty { "未填写" }) { value = details.optString("note"); field = "备注" }
                        CalendarOptionRow("优先级", listOf("普通", "重要", "很重要")[details.optInt("priority", 0).coerceIn(0,2)]) { field = "优先级" }
                        CalendarOptionRow("提醒", if (reminders.isEmpty()) "未设置" else "已记录") { field = "提醒" }
                        if (review) NText("有待确认字段", 14, muted = true)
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
    Row(Modifier.fillMaxWidth().height(48.dp).clickable(onClick = click), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        NText(label, 16, true)
        BasicText(value, Modifier.weight(1f), style = TextStyle(color = LocalNativeColors.current.muted, fontSize = 15.sp, fontFamily = NativeFontFamily),
            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        NText("›", 20, muted = true)
    }
}
