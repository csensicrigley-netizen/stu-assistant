package com.stuassistant.app.nativeapp

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import com.kyant.shapes.RoundedRectangle
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import com.stuassistant.app.glass.liquidGlassThemeProgress
import androidx.compose.ui.graphics.Color
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import org.json.JSONObject
import kotlin.math.roundToInt

internal val LocalCalendarComposer = staticCompositionLocalOf<(CalendarComposerDraft) -> Unit> { {} }

/** Read-only context and editable drafts share one three-day viewport.
 * Drawing and gesture hit testing use the same [calendarBoxes] geometry.
 */
@Composable
internal fun CalendarTimeline(day: String, onDay: (String) -> Unit, drafts: List<JSONObject>, selected: Int,
    existing: List<CalendarMark>, doc: AcademicTimetableDoc?, onEdit: (Int, String, Long, Long?) -> Unit,
    onSelect: (Int) -> Unit, onPrecise: (CalendarMark) -> Unit,
    onGesture: (Boolean) -> Unit = {}, focusRevision: Int = 0,
) {
    val colors = LocalNativeColors.current
    val themeProgress = liquidGlassThemeProgress()
    val density = LocalDensity.current
    val reduced = com.stuassistant.app.glass.LocalLiquidGlassReducedMotion.current
    val blockShape = remember { RoundedRectangle(12.dp) }
    val scrollTick = nSelectionFeedback()
    val compact = LocalConfiguration.current.screenWidthDp / density.fontScale < 348f
    val lanes = remember(compact) { CalendarLanes(compact) }
    val currentMarks = remember(drafts) { calendarMarks(drafts) }
    // Begin on the relevant hour. Never pan from 08:00 while opening an afternoon draft.
    val initial = remember { calendarWindow(currentMarks.firstOrNull { it.item == selected }) }
    var windowStart by remember { mutableFloatStateOf(initial.first) }
    var windowMinutes by remember { mutableFloatStateOf(initial.second) }
    var gesturing by remember { mutableStateOf(false) }
    val displayedStart by animateFloatAsState(windowStart, if (gesturing || reduced) snap() else tween(220, easing = FastOutSlowInEasing), label = "calendar-hour-window")
    var keepWindowForSelection by remember { mutableStateOf<Int?>(null) }
    val currentSelected by rememberUpdatedState(selected)
    LaunchedEffect(selected, focusRevision) {
        if (keepWindowForSelection == selected) { keepWindowForSelection = null; return@LaunchedEffect }
        currentMarks.firstOrNull { it.item == selected }?.let { mark ->
            val window = calendarWindow(mark)
            windowStart = window.first
            windowMinutes = window.second
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .ergonomicHorizontalSwipe(
                    onSwipePrevious = { onDay(AcademicClock.addDays(day, -1)) },
                    onSwipeNext = { onDay(AcademicClock.addDays(day, 1)) },
                )
                .padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NButton("‹", { onDay(AcademicClock.addDays(day,-1)) }, modifier = Modifier.size(48.dp).semantics { contentDescription = "前一天" })
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                CalendarCounter(day.take(7).replace("-", "年")+"月", AcademicClock.dayStart(day),
                    TextStyle(color = colors.ink, fontSize = 17.sp, fontFamily = NativeFontFamily, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold))
            }
            NButton("›", { onDay(AcademicClock.addDays(day,1)) }, modifier = Modifier.size(48.dp).semantics { contentDescription = "后一天" })
        }
        AnimatedContent(day, Modifier.weight(1f).fillMaxWidth().clipToBounds(), transitionSpec = {
            val sign = if (targetState > initialState) 1 else -1
            if (reduced) EnterTransition.None togetherWith ExitTransition.None
            else (slideInHorizontally(tween(260, easing = FastOutSlowInEasing)) { sign*it/3 }+fadeIn(tween(185))) togetherWith
                (slideOutHorizontally(tween(260, easing = FastOutSlowInEasing)) { -sign*it/3 }+fadeOut(tween(160)))
        }, label = "calendar-three-days") { date ->
            val centerDay = AcademicClock.dayStart(date)
            val dates = (-1..1).map { AcademicClock.addDays(date,it) }
            val visibleDates = if (compact) listOf(date) else dates
            val all = existing + currentMarks + visibleDates.flatMap { d ->
                val midnight = AcademicClock.dayStart(d)
                AcademicTimetable.planFor(doc,d).blocks.map { CalendarMark("course-$d-${it.key}",it.course.title,
                    midnight+it.startMin*60000L,midnight+it.endMin*60000L,source="course") }
            }
            val naturalSlots = visibleDates.flatMap { calendarDaySlots(all, AcademicClock.dayStart(it)) }
            var heldColumns by remember(date) { mutableStateOf<Map<String,Pair<Int,Int>>>(emptyMap()) }
            val slots = naturalSlots.map { slot -> heldColumns[slot.mark.key]?.let { slot.copy(column=it.first,columns=it.second) } ?: slot }
                .sortedBy { if(it.mark.item == selected) 2 else if(it.mark.item >= 0) 1 else 0 }
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .ergonomicHorizontalSwipe(
                            onSwipePrevious = { onDay(AcademicClock.addDays(date, -1)) },
                            onSwipeNext = { onDay(AcademicClock.addDays(date, 1)) },
                        )
                        .padding(start=if(compact) 12.dp else 52.dp,end=12.dp),
                    verticalAlignment=Alignment.CenterVertically,
                ) {
                    dates.forEach { d ->
                        val chosen = d == date
                        Row(Modifier.weight(1f).heightIn(min = 48.dp).clickable { if(!chosen) { scrollTick(); onDay(d) } },
                            horizontalArrangement=Arrangement.Center, verticalAlignment=Alignment.CenterVertically) {
                            NText(AcademicClock.weekdayText(AcademicClock.weekday(d)),11,muted=true)
                            Spacer(Modifier.width(5.dp))
                            Box(Modifier.size(with(density) { 23.sp.toDp().coerceAtLeast(28.dp) }).clip(CircleShape)
                                .background(if(chosen)colors.brand else Color.Transparent), contentAlignment=Alignment.Center) {
                                CalendarCounter(d.takeLast(2).toInt().toString(),AcademicClock.dayStart(d),
                                    TextStyle(color=if(chosen)colors.onBrand else colors.ink,fontSize=14.sp,fontFamily=NativeFontFamily,fontWeight=androidx.compose.ui.text.font.FontWeight.SemiBold))
                            }
                        }
                    }
                }
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().clipToBounds().calendarViewportFeather().semantics {
                    contentDescription="日历时间线"; stateDescription="可见分钟:${windowMinutes.roundToInt()}"
                }) {
                    val track = rememberLayerBackdrop()
                    val width = constraints.maxWidth.toFloat()
                    val height = constraints.maxHeight.toFloat()
                    val gutter = with(density) { lanes.gutterDp.dp.toPx() }
                    val dayWidth = lanes.width(width, density.density)
                    val boxes = calendarBoxes(slots,centerDay,displayedStart,windowMinutes,width,height,density.density,lanes)
                    val hourPixels = height*60/windowMinutes
                    val major = when { hourPixels >= with(density){40.dp.toPx()} -> 60; hourPixels >= with(density){20.dp.toPx()} -> 120; else -> 240 }
                    Box(Modifier.fillMaxSize().calendarGestures(date,slots,lanes,
                        viewport={displayedStart to windowMinutes}, updateViewport={start,minutes->windowStart=start;windowMinutes=minutes},
                        active={isActive->
                            if(isActive)heldColumns=naturalSlots.associate{it.mark.key to (it.column to it.columns)}
                            else heldColumns=emptyMap()
                            gesturing=isActive
                            onGesture(isActive)
                        },onEdit=onEdit,
                        selectByDrag={index->keepWindowForSelection=index.takeIf{it!=currentSelected};onSelect(index)},
                        onTap={onSelect(it.item);onPrecise(it)},onCreate={onEdit(selected,"schedule",it,null)},onScrollTick=scrollTick)
                        .layerBackdrop(track)) {
                        Canvas(Modifier.fillMaxSize()) {
                            // A restrained tint keeps the central editing day legible through scroll and zoom.
                            val centerX = gutter + (lanes.count / 2) * dayWidth
                            drawRect(
                                colors.brand.copy(alpha = if (compact) .018f else .042f),
                                topLeft = androidx.compose.ui.geometry.Offset(centerX, 0f),
                                size = androidx.compose.ui.geometry.Size(dayWidth, height),
                            )
                            for(column in 0..lanes.count) {
                                val x=gutter+column*dayWidth
                                drawLine(colors.ink.copy(alpha=.07f),androidx.compose.ui.geometry.Offset(x,0f),androidx.compose.ui.geometry.Offset(x,height),1.dp.toPx())
                            }
                            for(minute in 0..1440 step (major/2)) {
                                val y=(minute-displayedStart)/windowMinutes*height
                                if(y !in 0f..height)continue
                                drawLine(colors.ink.copy(alpha=if(minute%major==0).13f else .055f),
                                    androidx.compose.ui.geometry.Offset(gutter,y),androidx.compose.ui.geometry.Offset(width-12.dp.toPx(),y),1.dp.toPx())
                            }
                        }
                        for(minute in 0..1440 step major) {
                            val y=(minute-displayedStart)/windowMinutes*height
                            if(y in -20f..(height+20)) Box(Modifier.offset{IntOffset(0,(y-6.5.sp.toPx()).roundToInt())}.width((lanes.gutterDp - 5f).dp),contentAlignment=Alignment.CenterEnd) {
                                BasicText(AcademicClock.clock(minute),maxLines=1,softWrap=false,style=nativeTextStyle(color=colors.muted,sizeSp=10f,lineHeightSp=13f,tabularNums=true))
                            }
                        }
                        boxes.forEach { rect ->
                            val mark=rect.slot.mark
                            val segment=((rect.slot.midnight-AcademicClock.dayStart(AcademicClock.moment(mark.start).date))/86400000L).toInt()
                            key(mark.key,segment) {
                                val left by animateFloatAsState(rect.left,if(reduced||gesturing)snap()else tween(180),label="calendar-event-column")
                                val eventWidth by animateFloatAsState(rect.width,if(reduced||gesturing)snap()else tween(180),label="calendar-event-width")
                                if(rect.bottom>=-48 && rect.top<=height+48) {
                                    val editable=mark.item>=0
                                    val focused=editable&&mark.item==selected
                                    val point=mark.end==null
                                    val tint=when {mark.field=="deadline"->lerp(Color(0xFFD63760),Color(0xFFFF809D),themeProgress)
                                        editable->colors.brand;mark.source=="course"->colors.muted;else->Color(0xFF398A79)}
                                    val position=Modifier.offset{IntOffset(left.roundToInt(),rect.top.roundToInt())}
                                        .width(with(density){eventWidth.toDp()}).requiredHeight(with(density){rect.height.toDp()})
                                        .semantics(mergeDescendants=true) {
                                            contentDescription="${mark.title} ${if(mark.field=="deadline")"截止" else "安排"} ${CalendarDrafts.iso(mark.start)}${if(editable)" 可拖动" else " 只读"}"
                                            if(editable)onClick(label="修改时间"){onSelect(mark.item);onPrecise(mark);true}
                                        }
                                    if(point) Box(position) {
                                        Box(Modifier.align(Alignment.Center).fillMaxWidth().height(2.dp).background(tint))
                                        Box(Modifier.align(Alignment.CenterStart).size(22.dp).clip(CircleShape).background(tint.copy(alpha=.18f)),contentAlignment=Alignment.Center) {
                                            Box(Modifier.size(12.dp).clip(CircleShape).background(tint).border(1.5.dp,colors.bg,CircleShape))
                                        }
                                        BasicText(mark.title,Modifier.align(Alignment.TopStart).padding(start=3.dp,end=3.dp),
                                            style=nativeTextStyle(color=tint,sizeSp=10f,lineHeightSp=14f),maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
                                        if(editable&&mark.field=="schedule")Box(Modifier.align(Alignment.BottomEnd).size(20.dp).semantics{contentDescription="拖出时长"},contentAlignment=Alignment.Center){
                                            Box(Modifier.size(8.dp).border(1.5.dp,tint,CircleShape))
                                        }
                                    } else Box(position.shadow(if(focused)6.dp else 0.dp,blockShape,ambientColor=tint.copy(alpha=.2f),spotColor=tint.copy(alpha=.25f))
                                        .clip(blockShape).background(Brush.verticalGradient(if(editable)listOf(tint.copy(alpha=if(focused).89f else .65f),tint.copy(alpha=if(focused)1f else .80f))
                                            else listOf(tint.copy(alpha=.15f),tint.copy(alpha=.23f))))
                                        .border(1.dp,if(editable)colors.onBrand.copy(alpha=.2f)else tint.copy(alpha=.18f),blockShape)) {
                                        val titleLine = with(density) { 15.sp.toPx() }
                                        val room = rect.height - with(density) { 16.dp.toPx() }
                                        val showClock = room >= titleLine * 2.9f && rect.width >= with(density) { 43.sp.toPx() + 14.dp.toPx() }
                                        val lines = if (room >= titleLine * (if (showClock) 3.15f else 2f)) 2 else 1
                                        Column(Modifier.fillMaxSize().padding(horizontal=7.dp,vertical=if (room >= titleLine) 8.dp else 4.dp),verticalArrangement=Arrangement.Center) {
                                            BasicText(mark.title,style=nativeTextStyle(color=if(editable)colors.onBrand else colors.ink,sizeSp=11f,lineHeightSp=15f,
                                                weight=if(focused)androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal),
                                                maxLines=lines,overflow=TextOverflow.Ellipsis)
                                            if(showClock) {
                                                Spacer(Modifier.height(3.dp))
                                                CalendarCounter(AcademicClock.clockAt(mark.start),mark.start,TextStyle(color=if(editable)colors.onBrand.copy(alpha=.8f)else colors.muted,fontSize=10.sp,fontFamily=NativeFontFamily))
                                            }
                                        }
                                        if(editable) {
                                            Box(Modifier.align(Alignment.TopCenter).padding(top=4.dp).width(20.dp).height(2.dp).clip(CircleShape).background(colors.onBrand.copy(alpha=.65f)))
                                            Box(Modifier.align(Alignment.BottomCenter).padding(bottom=4.dp).width(20.dp).height(2.dp).clip(CircleShape).background(colors.onBrand.copy(alpha=.65f)))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    CalendarEdgeMaterial(track, (maxHeight*.28f).coerceIn(56.dp,96.dp))

                }
            }
        }
        if(currentMarks.none{it.item==selected})Box(Modifier.padding(horizontal=24.dp)) {
            NRow("时间",trailing="未安排  ＋",onClick={onPrecise(CalendarMark("new-$selected",drafts[selected].optString("title"),AcademicClock.dayStart(day)+14*3600000L,null,item=selected))})
        }
    }
}

/** Compact exact-time editor; an empty end keeps a scheduled event as a point. */
@Composable internal fun CalendarPrecise(mark: CalendarMark, save: (Long, Long?) -> Unit) {
    var date by remember(mark.key) { mutableStateOf(AcademicClock.moment(mark.start).date) }
    var start by remember(mark.key) { mutableStateOf(AcademicClock.clockAt(mark.start)) }
    var end by remember(mark.key) { mutableStateOf(mark.end?.let(AcademicClock::clockAt).orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.semantics(mergeDescendants = true) { contentDescription = "精确日期" }) {
            NField("日期", date, { date = it; error = null }, placeholder = "2026-11-02")
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.weight(1f).semantics(mergeDescendants = true) { contentDescription = "精确开始时间" }) {
                NField(if (mark.field == "deadline") "截止" else "开始", start, { start = it; error = null }, placeholder = "14:00")
            }
            if (mark.field == "schedule") Box(Modifier.weight(1f).semantics(mergeDescendants = true) { contentDescription = "精确结束时间" }) {
                NField("结束", end, { end = it; error = null }, placeholder = "可空")
            }
        }
        NError(error)
        Spacer(Modifier.weight(1f))
            NButton("完成", {
                val a = AcademicClock.parseTime("${date}T$start:00")
                val b = if (end.isBlank()) null else AcademicClock.parseTime("${date}T$end:00")
                if (a == null || (end.isNotBlank() && (b == null || b <= a))) error = "日期或时间无效，结束需晚于开始"
                else save(a, b)
            }, primary = true, modifier = Modifier.fillMaxWidth())
    }
}
