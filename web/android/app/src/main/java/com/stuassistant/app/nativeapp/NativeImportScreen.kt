package com.stuassistant.app.nativeapp

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.kyant.shapes.RoundedRectangle
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private val importSchools=listOf(
    Triple("main","主校区","教务系统支持本机自动同步，也可手动覆写"),
    Triple("med","医学院","支持医学院本机同步或离线手动录入"),
    Triple("other","其他","完全离线自行录入"),
)
private val importMethods=listOf("paste" to "粘贴文字","csv" to "CSV 表格","manual" to "一条一条加")
private data class ImportDraft(val id:String=UUID.randomUUID().toString(),val title:String,val days:List<Int>,val periods:List<Int>,val from:Int,val to:Int,val teacher:String,val location:String)
private class ImportManualState {
    var drafts by mutableStateOf<List<ImportDraft>>(emptyList())
    var title by mutableStateOf("")
    var days by mutableStateOf<List<Int>>(emptyList())
    var periods by mutableStateOf<List<Int>>(emptyList())
    var from by mutableStateOf("1")
    var to by mutableStateOf("16")
    var teacher by mutableStateOf("")
    var location by mutableStateOf("")
    var warn by mutableStateOf<String?>(null)
}
private fun sanitizeImportField(value:String):String =
    value.replace('\r',' ').replace('\n',' ').replace('|','／').trim()
private fun importRuns(values:List<Int>):String {
    val runs=mutableListOf<MutableList<Int>>()
    values.distinct().sorted().forEach {v->if(runs.lastOrNull()?.lastOrNull()==v-1)runs.last().add(v)else runs.add(mutableListOf(v))}
    return runs.joinToString(","){if(it.size==1)it.first().toString()else"${it.first()}-${it.last()}"}
}
private fun importLine(d:ImportDraft)=listOf(sanitizeImportField(d.title),d.days.joinToString(","){"${AcademicClock.weekdayText(it)} ${importRuns(d.periods)}节"},if(d.from==d.to)"${d.from}周"else"${d.from}-${d.to}周",sanitizeImportField(d.teacher),sanitizeImportField(d.location)).joinToString(" | ")

/** Explicit snake_case serialization shared with the local importer and AcademicTimetable. */
internal fun nativeImportDocument(doc:AcademicTimetableDoc):JSONObject = JSONObject().put("semester",doc.semester).put("checked_at",JSONObject.NULL).put("status",if(doc.unarranged.isEmpty())"ok"else"partial").put("pending",JSONArray()).put("coverage",JSONObject().put("kind","theory").put("weeks","all").put("complete",true).put("source","manual"))
    .put("unarranged",JSONArray(doc.unarranged.map {JSONObject().put("id",it.id).put("title",it.title).put("class_name",it.className).put("teachers",JSONArray(it.teachers))}))
    .put("courses",JSONArray(doc.courses.map {course-> JSONObject().put("id",course.id).put("title",course.title).put("course_code",course.code).put("class_name",course.className).put("teacher",course.teacher).put("teachers",JSONArray(if(course.teacher.isBlank())emptyList<String>()else listOf(course.teacher))).put("meetings",JSONArray(course.meetings.map {m->JSONObject().put("id",m.id).put("course_id",course.id).put("title",m.title.ifEmpty { course.title }).put("class_name",m.className.ifEmpty { course.className }).put("weekday",m.weekday).put("weeks",JSONArray(m.weeks)).put("periods",JSONArray(m.periods)).put("teacher",m.teacher).put("location",m.location).put("raw_time",m.rawTime).put("notes",m.notes).put("online_info",m.onlineInfo)}))}))

@Composable fun NativeImportScreen(store:NativeStore,s:NativeState,onNavigate:(String)->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val semester=remember {(AcademicCalendar.position()?.term?:AcademicCalendar.currentOrNext(AcademicClock.moment().date)).id}
    var step by remember {mutableStateOf(0)}
    var school by remember {mutableStateOf<String?>(null)}
    var method by remember {mutableStateOf("paste")}
    var text by remember {mutableStateOf("")}
    var note by remember {mutableStateOf("")}
    var raw by remember {mutableStateOf<JSONObject?>(null)}
    var doc by remember {mutableStateOf<AcademicTimetableDoc?>(null)}
    var busy by remember {mutableStateOf<String?>(null)}
    var problem by remember {mutableStateOf<String?>(null)}
    var notice by remember {mutableStateOf<String?>(null)}
    var confirmClear by remember {mutableStateOf(false)}
    var template by remember {mutableStateOf("")}
    var savedAt by remember {mutableStateOf(semester)}
    val manualState = remember { ImportManualState() }
    val existing = if (s.manualSemester == semester) s.manualSchool else null

    fun go(next:Int){problem=null;notice=null;confirmClear=false;step=next}

    suspend fun runParse(format:String,body:String) {
        val result = withContext(Dispatchers.Default) {
            if (format == "csv") store.importManualCsvLocal(body, semester)
            else store.importManualTextLocal(body, format = format, semester = semester)
        }
        raw=result
        doc=AcademicTimetable.normalize(
            JSONObject()
                .put("semester",result.optString("semester").ifBlank{semester})
                .put("status","ok")
                .put("courses",result.optJSONArray("courses")?:JSONArray())
                .put("unarranged",result.optJSONArray("unarranged")?:JSONArray())
                .put("pending",JSONArray())
                .put("coverage",JSONObject().put("complete",true)),
        )
        go(2)
    }

    fun launchParse(format:String,body:String) {
        if(busy!=null)return
        busy="parse";problem=null;notice=null
        scope.launch {
            try { runParse(format,body) }
            catch(e:CancellationException){throw e}
            catch(_:Exception){problem="本地解析失败，请检查课表格式后再试一次。"}
            finally{busy=null}
        }
    }

    val file=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {uri->
        if(uri==null||busy!=null)return@rememberLauncherForActivityResult
        busy="parse";problem=null;notice=null
        scope.launch {
            try {
                val body = try {
                    withContext(Dispatchers.IO){context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use{it.readText()}?:error("file")}
                } catch(e:CancellationException){throw e}
                catch(_:Exception){
                    problem="文件没有读出来，请选择 CSV UTF-8 文本再试一次。"
                    return@launch
                }
                text=body;method="csv"
                try { runParse("csv",body) }
                catch(e:CancellationException){throw e}
                catch(_:Exception){problem="本地解析失败，请检查课表格式后再试一次。"}
            } finally {
                busy=null
            }
        }
    }

    val saveTemplate=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) {uri->if(uri!=null)scope.launch {
        try {
            withContext(Dispatchers.IO){context.contentResolver.openOutputStream(uri)?.use{it.write(template.toByteArray(Charsets.UTF_8))}?:error("file")}
            problem=null
            notice="模板已保存到本机，填好后点击「选择文件」导入。"
        } catch(e:CancellationException){throw e}
        catch(_:Exception){
            notice=null
            problem="模板未能保存到本机，请重新选择保存位置。"
        }
    }}

    val pageActive = LocalNativePageActive.current
    BackHandler(enabled = pageActive) {
        if(busy!=null)return@BackHandler
        when(step) {
            2->go(1)
            1->go(0)
            else->onNavigate("me")
        }
    }
    NPage("导入课表","纯本地离线 · $semester",actions={NButton("‹ 我的",{onNavigate("me")},enabled=busy!="save"&&busy!="clear",haptic=NativeButtonHaptic.Navigation)}) {
        ImportStepHeader(step)
        if (step == 0) NText("选择校区后，粘贴课表、选择 CSV 文件或逐门录入。全程离线，课表仅在本机加密保存。",14,muted=true)
        NativeDirectionalContent(
            targetState = step,
            orderOf = { it },
            modifier = Modifier.fillMaxWidth(),
            label = "import-wizard-step",
        ) { activeStep ->
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                when(activeStep) {
            0->{
                val colors = LocalNativeColors.current
                importSchools.forEach {(id,name,hint)->
                    val cardShape = RoundedRectangle(22.dp)
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .nativeCardAction(
                                onClick = { school = id; go(1) },
                                enabled = busy == null,
                                haptic = NativeButtonHaptic.Navigation,
                                shape = cardShape,
                            )
                            .nativeGlassCard(22)
                            .padding(horizontal = 18.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            NIconBadge(when (id) { "main" -> "campus"; "med" -> "book"; else -> "calendar" })
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                NText(name, 15, bold = true)
                                NText(hint, 13, muted = true)
                                if (existing == id) NText("本学期已导入", 13, bold = true, color = colors.brand)
                            }
                            NativeIcon("chevron-right", colors.muted, size = 17.dp)
                        }
                    }
                }
                if(existing!=null) {
                    NCard {
                        NText("这个学期本机已经有一份手动课表（${importSchools.firstOrNull{it.first==existing}?.second?:existing}）。再导入会整份覆盖。",14,muted=true)
                        if (confirmClear) {
                            NText("确认清除本学期本机手动课表？清除后无法恢复。", 14, bold = true)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                NButton(
                                    label = if (busy == "clear") "正在清除…" else "确认清除",
                                    onClick = {
                                        if (busy != null) return@NButton
                                        busy = "clear"; problem = null
                                        scope.launch {
                                            try {
                                                store.clearManualTimetableLocal()
                                                confirmClear = false
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (_: Exception) {
                                                problem = "未能清除手动课表，请重试。"
                                            } finally {
                                                busy = null
                                            }
                                        }
                                    },
                                    enabled = busy == null,
                                    primary = true,
                                    haptic = NativeButtonHaptic.Destructive,
                                )
                                NButton(
                                    label = "取消",
                                    onClick = { confirmClear = false; problem = null },
                                    enabled = busy == null,
                                    haptic = NativeButtonHaptic.Utility,
                                )
                            }
                        } else {
                            NButton(
                                label = "清除手动课表",
                                onClick = { confirmClear = true; problem = null },
                                enabled = busy == null,
                                haptic = NativeButtonHaptic.Utility,
                            )
                        }
                    }
                }
                NError(problem)
            }
            1->{
                NButton("‹ 换校区",{go(0)},enabled=busy==null,haptic=NativeButtonHaptic.Navigation)
                val shortMethods = listOf("paste" to "粘贴", "csv" to "CSV", "manual" to "逐门")
                NChips(if (LocalDensity.current.fontScale > 1.15f) shortMethods else importMethods,
                    method,{if(busy==null){method=it;problem=null;notice=null}},haptic="selection")
                when(method) {
                    "paste"->{
                        NField("把课表粘在这里",text,{text=it},multiline=true,enabled=busy==null,placeholder="前端工程实践 | 周四 6-9节 | 1-16周 | 沈清扬 | 实验楼-数字媒体室508\n高等数学 | 周一 1-2节,周三 3-4节 | 1-16周 | 林致远 | 明理楼-A201",minHeight=190)
                        NText("一行一门课，竖线或制表符分隔。从 Excel 直接复制也行。",14,muted=true)
                        ImportHowTo()
                    }
                    "csv"->NCard {
                        NText("Excel 里按「课程名称 / 星期 / 节次 / 周次 / 教师 / 地点」六列填，存成 CSV UTF-8 再选进来。先在本机生成模板最省事。",14,muted=true)
                        FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            NButton("生成模板",{
                                template = store.csvTemplateLocal()
                                saveTemplate.launch("课表模板-$semester.csv")
                            },busy==null,haptic=NativeButtonHaptic.Utility)
                            NButton("选择文件",{file.launch(arrayOf("text/csv","text/comma-separated-values","text/x-csv","text/plain","application/csv","application/vnd.ms-excel"))},busy==null,haptic=NativeButtonHaptic.Utility)
                        }
                        notice?.let { NText("✓ $it",13,muted=true) }
                        if(text.isNotEmpty())NText("已读到 ${text.lines().count{it.isNotBlank()}} 行，点下面「本地解析」看看对不对。",14,muted=true)
                    }
                    "manual"->ImportManual(manualState,busy!=null) {drafts->launchParse("paste",drafts.joinToString("\n",transform=::importLine))}
                }
                NError(problem)
                if(method!="manual")NButton(if(busy=="parse")"正在解析…"else"本地解析",{launchParse(if(method=="csv")"csv"else"paste",text)},busy==null&&text.isNotBlank(),true,Modifier.fillMaxWidth(),haptic=NativeButtonHaptic.Submit)
            }
            2->{
                NButton("‹ 返回修改",{go(1)},busy==null,haptic=NativeButtonHaptic.Navigation)
                val courses=doc?.courses.orEmpty()
                val meetings=courses.sumOf {it.meetings.size}
                val weeks=courses.flatMap {it.meetings}.flatMap {it.weeks}
                val stats=raw?.optJSONObject("stats")
                val pair=stats?.optJSONArray("weeks")
                val from=pair?.optInt(0)?.takeIf{it>0}?:weeks.minOrNull()?:0
                val to=pair?.optInt(1)?.takeIf{it>0}?:weeks.maxOrNull()?:0
                NCard {
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        val range = when { to == 0 -> "未标注"; from == to -> "第 $from 周"; else -> "$from–$to 周" }
                        listOf("课程" to "${courses.size} 门", "上课" to "$meetings 段", "周次" to range).forEach { (name, value) ->
                            Column {
                                NText(name, 13, muted = true)
                                NText(value, 19, bold = true, tabularNums = true)
                            }
                        }
                    }
                }
                val errors=academicStrings(raw?.optJSONArray("errors"))
                if(errors.isNotEmpty())NCard {NText("有 ${errors.size} 处没读懂",16,true);errors.forEach{NError(it)};NText("这几行先跳过了，改好再解析一次；其余课可以照常导入。",14,muted=true)}
                val warnings=academicStrings(raw?.optJSONArray("warnings"))
                if(warnings.isNotEmpty())NCard {NText("顺手提一下",16,true);warnings.forEach{NText(it,14,muted=true)}}
                if(courses.isNotEmpty())ImportPreviewGrid(courses)
                val unarranged=doc?.unarranged.orEmpty()
                if(unarranged.isNotEmpty())NCard {NText("没排时间的课（${unarranged.size} 门）",16,true);unarranged.forEach{NText(it.title,14)};NText("这些会挂在课表页「需要留意」里，不会画进格子。",14,muted=true)}
                NField("备注（仅本机保存，可留空）",note,{note=it.take(200)},enabled=busy==null)
                NError(problem)
                NButton(if(busy=="save")"正在保存到本机…"else if(errors.isNotEmpty())"先导入读懂的 ${courses.size} 门"else"确认保存到本机",{
                    if(busy!=null||courses.isEmpty())return@NButton
                    val currentDoc = doc ?: return@NButton
                    busy="save";problem=null
                    scope.launch {
                        try {
                            val res=store.saveManualTimetableLocal(nativeImportDocument(currentDoc),school,note)
                            if(res.optBoolean("ok")){
                                savedAt=res.optString("semester",semester)
                                go(3)
                            } else {
                                val errs=res.optJSONArray("errors")?:JSONArray().put("导入没有成功，再试一次")
                                raw=JSONObject(raw?.toString()?:"{}").put("errors",errs)
                                val detail=academicStrings(errs).joinToString("；")
                                problem=if(detail.isNotBlank())"这份课表没通过本地校验（也可回看上方红字）：$detail" else "这份课表没通过本地校验，先改一下上面标红的条目。"
                            }
                        } catch(e:CancellationException){throw e}
                        catch(_:Exception){problem="保存到本机加密存储失败，请重试。"}
                        finally{busy=null}
                    }
                },courses.isNotEmpty()&&busy==null,true,Modifier.fillMaxWidth(),haptic=NativeButtonHaptic.Submit)
                if(courses.isEmpty())NText("一门课都没解析出来，先回去改一下。每一行至少要有课程名和「周几 第几节」。",14,muted=true)
                else if(errors.isNotEmpty())NText("也可以先导进去，回头把那几行改好再导入一次 —— 同一学期是整份覆盖，不会留两份。",14,muted=true)
            }
            3 -> {
                NCard {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        NText("课表已加密保存", 18, true, modifier = Modifier.weight(1f))
                        EntryFusion()
                    }
                    NText("$savedAt · ${importSchools.firstOrNull { it.first == school }?.second.orEmpty()} · ${doc?.courses?.size ?: 0} 门课", 14, muted = true)
                }
                EntryAction("去看课表", primary = true) { onNavigate("week") }
                NText("课表只保存在本机。再次导入同一学期的课表会覆盖原有记录。", 14, muted = true)
            }
                }
            }
        }
        NText("节次时刻按教务处作息表算：13 节、5 个大节，第二、四、五大节各 155 分钟，晚课 19:20 开始。录进去的课仅加密存在这台手机里。",14,muted=true)
    }
}

@Composable
private fun ImportStepHeader(step: Int) {
    val c = LocalNativeColors.current
    val reduced = LocalLiquidGlassReducedMotion.current
    val phases = listOf("校区", "录入", "核对", "完成")
    val position by animateFloatAsState((step + 1f) / phases.size,
        animationSpec = if (reduced) snap() else tween(270), label = "import progress")
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            phases.forEachIndexed { i, label ->
                NText(label, 13, bold = i == step, color = if (i <= step) c.brand else c.muted)
            }
        }
        Box(Modifier.fillMaxWidth().height(4.dp).background(c.brand.copy(.13f), RoundedRectangle(2.dp))
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(step + 1f, 1f..4f, 2) }) {
            Box(Modifier.fillMaxWidth(position).fillMaxHeight().background(c.brand, RoundedRectangle(2.dp)))
        }
    }
}

@Composable private fun ImportHowTo() {
    var open by remember {mutableStateOf(false)}
    NRow(
        title = "怎么填（三种格式，抄一种就行）",
        trailing = if (open) "收起" else "展开",
        trailingIcon = if (open) "chevron-up" else "chevron-down",
        onClick = { open = !open },
    )
    if(open)NCard {
        NText("① 一行一课（推荐）",14,true)
        NText("课程名 | 时间 | 周次 | 教师 | 地点\n前端工程实践 | 周四 6-9节 | 1-16周 | 沈清扬 | 实验楼-508\n高等数学 | 周一 1-2节,周三 3-4节 | 1-16周 | 林致远 | 明理楼-A201",14)
        NText("竖线换成制表符（Tab）也行。时间和周次能省，但课程名必须有。",14,muted=true)
        NText("② 从 Excel 直接复制",14,true)
        NText("课程名称\t星期\t节次\t周次\t教师\t地点\n前端工程实践\t四\t6-9\t1-16\t沈清扬\t实验楼-508",14)
        NText("表头认这些写法：课程名称/课程名/课程、星期/周几、节次/节/时间、周次/周、教师/老师、地点/教室。",14,muted=true)
        NText("③ 简写也认",14,true)
        NText("周四 6-9节   星期四 第6-9节   四 6-9   Thu 6-9\n1-16周  第1-16周  1,3,5周  1-8,10-16周  1-16单周\n节次：6-9   第6节-第9节   6,7,8,9",14)
        NText("节次 1–13（对应学校的 1–9、0、A、B、C），周次 1–30，星期 一…日 或 1–7。",14,muted=true)
    }
}

@Composable private fun ImportManual(state:ImportManualState,busy:Boolean,onSubmit:(List<ImportDraft>)->Unit) {
    NCard {
        NField("课程名",state.title,{state.title=it},enabled=!busy)
        NText("星期（可多选）",14,true)
        FlowRow(horizontalArrangement=Arrangement.spacedBy(4.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {(1..7).forEach {day->ImportChoice(AcademicClock.weekdayText(day),day in state.days,enabled=!busy){state.days=if(day in state.days)state.days-day else(state.days+day).sorted()}}}
        NText("节次（可多选，1–13）",14,true)
        FlowRow(horizontalArrangement=Arrangement.spacedBy(4.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {AcademicTimetable.periods.forEach {p->ImportChoice(p.code,p.index in state.periods,"第 ${p.code} 节 ${p.start}–${p.end}",enabled=!busy){state.periods=if(p.index in state.periods)state.periods-p.index else(state.periods+p.index).sorted()}}}
        NText("选中的节次：${if(state.periods.isEmpty())"还没选"else"第 ${state.periods.joinToString("、"){AcademicTimetable.periodByIndex[it]?.code?:it.toString()}} 节"}",14,muted=true)
        Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {Box(Modifier.weight(1f)){NField("从第几周",state.from,{state.from=it},enabled=!busy)};Box(Modifier.weight(1f)){NField("到第几周",state.to,{state.to=it},enabled=!busy)}}
        NField("教师",state.teacher,{state.teacher=it},enabled=!busy);NField("地点",state.location,{state.location=it},enabled=!busy)
        NError(state.warn)
        NButton("再加一门",{
            val a=state.from.toIntOrNull()?:0;val b=state.to.toIntOrNull()?:0
            state.warn=when {state.title.trim().isEmpty()->"先写课程名。";state.days.isEmpty()->"至少选一个星期。";state.periods.isEmpty()->"至少选一节。";a<1||b>30||a>b->"周次要在 1–30 之间，而且开始不能晚于结束。";else->null}
            if(state.warn==null){state.drafts=state.drafts+ImportDraft(title=state.title.trim(),days=state.days,periods=state.periods,from=a,to=b,teacher=state.teacher.trim(),location=state.location.trim());state.title="";state.teacher="";state.location="";state.days=emptyList();state.periods=emptyList()}
        },!busy,modifier=Modifier.fillMaxWidth(),haptic=NativeButtonHaptic.Utility)
    }
    if(state.drafts.isNotEmpty())NCard {
        NText("已经加了 ${state.drafts.size} 门",14,true)
        state.drafts.forEach {d->Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                NText(d.title,16,true)
                NText("${d.days.joinToString("、"){AcademicClock.weekdayText(it)}} · 第 ${d.periods.joinToString("、"){AcademicTimetable.periodByIndex[it]?.code?:it.toString()}} 节 · ${if(d.from==d.to)d.from.toString()else"${d.from}–${d.to}"} 周${if(d.teacher.isBlank())""else" · ${d.teacher}"}",14,muted=true)
            }
            NIconButton("删掉 ${d.title}",{state.drafts=state.drafts.filter{it.id!=d.id}},!busy)
        }}
    }
    NButton(if(busy)"正在解析…"else"用这 ${state.drafts.size} 门课生成预览",{onSubmit(state.drafts)},state.drafts.isNotEmpty()&&!busy,true,Modifier.fillMaxWidth(),haptic=NativeButtonHaptic.Submit)
}

@Composable private fun ImportChoice(label:String,selected:Boolean,description:String=label,enabled:Boolean=true,onClick:()->Unit) {
    val c=LocalNativeColors.current
    Box(Modifier.heightIn(min=48.dp).clip(RoundedRectangle(12.dp)).background(if(selected)c.brand.copy(alpha=if(enabled).15f else .08f)else c.surface).toggleable(value=selected,enabled=enabled,interactionSource=remember{MutableInteractionSource()},indication=null,role=Role.Checkbox){onClick()}.semantics{contentDescription=description}.padding(horizontal=12.dp,vertical=10.dp),contentAlignment=Alignment.Center){NText(label,14,bold=selected,muted=!enabled&&!selected)}
}

@Composable private fun ImportPreviewGrid(courses:List<AcademicCourse>) {
    NCard {
        NText("周视图预览",16,true)
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(4.dp)){Box(Modifier.width(24.dp));(1..7).forEach{Box(Modifier.weight(1f),contentAlignment=Alignment.Center){NText(listOf("一","二","三","四","五","六","日")[it-1],12,muted=true,maxLines=1,softWrap=false)}}}
        Column(verticalArrangement=Arrangement.spacedBy(3.dp)) {AcademicTimetable.periods.forEach {p->Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(4.dp),verticalAlignment=Alignment.CenterVertically) {
            Box(Modifier.width(24.dp),contentAlignment=Alignment.Center){NText(p.code,12,muted=true,maxLines=1,softWrap=false,tabularNums=true)}
            (1..7).forEach {day->
                val course=courses.firstOrNull{it.meetings.any{m->m.weekday==day&&p.index in m.periods}}
                val swatch=course?.let{currentNativeCourseSwatch(it.hue)}
                val mark=swatch?.mark?:LocalNativeColors.current.border.copy(alpha=.4f)
                val mid=swatch?.mid?:mark
                val shape=RoundedRectangle(4.dp)
                Box(Modifier.weight(1f).height(18.dp).clip(shape).background(mid).then(if(course!=null)Modifier.border(1.dp,mark,shape)else Modifier).semantics{contentDescription=if(course==null)"${AcademicClock.weekdayText(day)} 第${p.code}节 空"else"${course.title} · ${AcademicClock.weekdayText(day)} 第${p.code}节"})
            }
        }}}
        NText("颜色和导入之后的课表一致，看到空的那格就是没录上。",14,muted=true)
    }
}
