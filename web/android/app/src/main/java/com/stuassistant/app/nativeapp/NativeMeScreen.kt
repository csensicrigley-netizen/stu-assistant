package com.stuassistant.app.nativeapp

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.lang.ref.SoftReference
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.stuassistant.app.BuildConfig
import com.kyant.shapes.RoundedRectangle
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private object FeedbackQrCache {
    @Volatile
    private var ref: SoftReference<ImageBitmap>? = null

    @Volatile
    var failed: Boolean = false

    fun get(): ImageBitmap? = ref?.get()

    fun put(bitmap: ImageBitmap?) {
        if (bitmap != null) {
            ref = SoftReference(bitmap)
            failed = false
        } else {
            ref = null
            failed = true
        }
    }
}

/** Pure-local Me screen: local source management, appearance, privacy disclosure and local reset. */
@Composable
@OptIn(ExperimentalLayoutApi::class)
fun NativeMeScreen(
    store: NativeStore,
    s: NativeState,
    onConnect: () -> Unit,
    onSignOut: () -> Unit,
    onNavigate: (String) -> Unit = {},
    initialPanel: String = "main",
    rootResetTick: Int = 0,
) {
    if (BuildConfig.LOCAL_PREVIEW) {
        PreviewPersonalScreen(store, s, onNavigate)
        return
    }
    val c = LocalNativeColors.current
    val tones = currentNativeSemanticTones()
    val reduced = LocalLiquidGlassReducedMotion.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val validPanels = setOf("main", "sources", "appearance", "about")
    var busyAction by remember { mutableStateOf<String?>(null) }
    val busy = busyAction != null
    var message by remember { mutableStateOf<String?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var confirmReset by remember { mutableStateOf(false) }
    var exportingToday by remember { mutableStateOf(false) }
    var exportTodayError by remember { mutableStateOf<String?>(null) }
    var todayFallbackTicket by remember { mutableStateOf<NativeTodayExportTicket?>(null) }
    var privacyExpanded by rememberSaveable { mutableStateOf(false) }
    val normalizedInitialPanel = initialPanel.takeIf { it in validPanels } ?: "main"
    var panel by rememberSaveable { mutableStateOf(normalizedInitialPanel) }
    var lastInitialPanel by rememberSaveable { mutableStateOf(normalizedInitialPanel) }
    var lastRootResetTick by rememberSaveable { mutableIntStateOf(rootResetTick) }
    // Resolve pending root resets or external sub-panel changes synchronously before NPage
    // composes so remounting via SaveableStateProvider (e.g. me:sources -> medical -> tap "我的")
    // never renders a stale Frame 1 or triggers a double slide transition.
    val pendingRootReset = rootResetTick != lastRootResetTick
    val pendingInitialSwitch = !pendingRootReset && normalizedInitialPanel != lastInitialPanel
    val effectivePanel = when {
        pendingRootReset -> "main"
        pendingInitialSwitch -> normalizedInitialPanel
        else -> panel
    }
    fun clearTransientState() {
        message = null
        actionError = null
        exportTodayError = null
        confirmReset = false
    }
    fun returnToMainPanel() {
        clearTransientState()
        panel = "main"
        lastInitialPanel = "main"
        lastRootResetTick = rootResetTick
        if (normalizedInitialPanel != "main") {
            onNavigate("me")
        }
    }
    LaunchedEffect(rootResetTick, normalizedInitialPanel) {
        if (rootResetTick != lastRootResetTick) {
            lastRootResetTick = rootResetTick
            if (panel != "main" || normalizedInitialPanel != "main") {
                returnToMainPanel()
            } else {
                lastInitialPanel = "main"
            }
        } else if (normalizedInitialPanel != lastInitialPanel) {
            lastInitialPanel = normalizedInitialPanel
            clearTransientState()
            panel = normalizedInitialPanel
        }
    }
    val foregroundActive = campusForeground()
    var sourcesNowMs by remember { mutableLongStateOf(AcademicClock.nowMillis()) }
    LaunchedEffect(effectivePanel, foregroundActive) {
        if (effectivePanel !in setOf("main", "sources") || !foregroundActive) return@LaunchedEffect
        while (true) {
            sourcesNowMs = AcademicClock.nowMillis()
            delay(60_000)
        }
    }
    val updateState by store.updater.state.collectAsState()
    val appVersion = remember(store.updater) { store.updater.currentVersion().first }
    val hasUpdate = updateState.release != null &&
        updateState.phase != AppUpdatePhase.IDLE &&
        updateState.phase != AppUpdatePhase.UP_TO_DATE

    val bound = remember(s.boundSources, s.user) {
        s.boundSources.ifEmpty { academicStrings(s.user?.optJSONArray("bound")).toSet() }
    }
    val statusSources = remember(s.sources) { s.statusSources }
    val sourceNames = mapOf(
        "public" to "官网通知",
        "jw" to "本部教务",
        "mystu" to "MySTU",
        "med" to "医学院教务",
        "manual" to "手动课表",
    )
    val sourceOriginLabels = mapOf(
        "public" to "公开",
        "jw" to "本机直连",
        "mystu" to "本机直连",
        "med" to "本机直连",
        "manual" to "本机",
    )
    val shortSourceNames = mapOf(
        "jw" to "教务",
        "mystu" to "MySTU",
        "med" to "医学院",
        "manual" to "手动课表",
    )
    val hasTimetable = !s.preview && !s.sample && (s.timetable?.optJSONArray("courses")?.length() ?: 0) > 0
    val hasCampusBound = !s.preview && bound.any { it == "jw" || it == "mystu" }
    val hasMedBound = !s.preview && ("med" in bound || s.medLinked)
    val hasManualTimetable = !s.preview && ("manual" in bound || (hasTimetable && !hasCampusBound && !hasMedBound))
    val connected = hasCampusBound || hasMedBound || hasManualTimetable
    val expired = remember(s.sources, bound) {
        s.sources.filter {
            it.optString("state") == "need_login" && it.optString("source") in bound
        }
    }

    fun action(kind: String, block: suspend () -> Unit) {
        if (busyAction != null) return
        busyAction = kind
        message = null
        actionError = null
        scope.launch {
            try {
                block()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                actionError = formatLocalError(error)
            } finally {
                busyAction = null
            }
        }
    }

    CampusAutoProbeEffect(store, s, enabled = effectivePanel == "sources")

    val pageActive = LocalNativePageActive.current
    BackHandler(enabled = pageActive && effectivePanel != "main") {
        returnToMainPanel()
    }

    NPage(
        contentKey = effectivePanel,
        titleFor = { activePanel ->
            when (activePanel) {
                "sources" -> "课表与账号"
                "appearance" -> "外观与触感"
                "about" -> "关于 STU 助手"
                else -> "我的"
            }
        },
        actionsFor = { activePanel ->
            if (activePanel != "main") {
                {
                    NButton(
                        label = "返回",
                        onClick = { returnToMainPanel() },
                        haptic = NativeButtonHaptic.Navigation,
                    )
                }
            } else {
                null
            }
        },
        contentForward = effectivePanel != "main",
        preserveScrollKeys = setOf("main"),
    ) { activePanel ->
        when (activePanel) {
            "main" -> NativeMeOverview(
                s = s,
                nowMs = sourcesNowMs,
                connected = connected,
                hasCampusBound = hasCampusBound,
                hasMedBound = hasMedBound,
                hasManualTimetable = hasManualTimetable,
                hasTimetable = hasTimetable,
                appVersion = appVersion,
                hasUpdate = hasUpdate,
                exportingToday = exportingToday,
                exportTodayError = exportTodayError,
                expiredCount = expired.size,
                shortSourceNames = shortSourceNames,
                bound = bound,
                busyAction = busyAction,
                statusMessage = message,
                statusError = actionError,
                confirmReset = confirmReset,
                onConfirmReset = { confirmReset = it },
                onConnect = onConnect,
                onNavigate = onNavigate,
                onOpenPanel = { target ->
                    if (target in validPanels && target != effectivePanel) {
                        clearTransientState()
                        lastRootResetTick = rootResetTick
                        lastInitialPanel = target
                        panel = target
                        onNavigate(if (target == "main") "me" else "me:$target")
                    }
                },
                onExportToday = {
                    if (exportingToday) return@NativeMeOverview
                    exportingToday = true
                    exportTodayError = null
                    scope.launch {
                        try {
                            val semester = s.timetable?.optString("semester")?.trim()?.takeIf { it.isNotBlank() }
                            val ticket = store.exportTodayTimetable(semester)
                            if (!openTodayImportDeepLink(context, ticket.deepLink)) {
                                todayFallbackTicket = ticket
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            exportTodayError = formatLocalError(e)
                        } finally {
                            exportingToday = false
                        }
                    }
                },
                onExitPreview = {
                    action("exitPreview") {
                        withContext(Dispatchers.IO) { store.exitPreview() }
                        onSignOut()
                    }
                },
                onClearCredentials = {
                    action("clearCredentials") {
                        store.clearCampusCredentials()
                        message = "已清除登录凭据，本地课表与事项已保留。"
                    }
                },
                onResetAll = {
                    action("resetAll") {
                        store.resetAllLocalData()
                        confirmReset = false
                        onSignOut()
                    }
                },
            )

            "sources" -> {
                if (s.preview) {
                    NCard {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            NIconBadge("shield", sizeDp = 44, iconDp = 22, filled = true)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                NText("示例模式", 19, bold = true)
                                NText("演示数据，连接后仅存本机", 13, muted = true, maxLines = 1, softWrap = false)
                            }
                        }
                        NButton("连接本部账号", onConnect, primary = true, modifier = Modifier.fillMaxWidth(), haptic = NativeButtonHaptic.Navigation)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        MeSectionHeader("其他课表来源", "refresh")
                        NativeMeTimetableSourceActions(onNavigate)
                    }
                } else {
                    NCard {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(52.dp)
                                    .shadow(4.dp, CircleShape, ambientColor = c.brand.copy(alpha = 0.25f), spotColor = c.brand.copy(alpha = 0.25f))
                                    .clip(CircleShape)
                                    .background(
                                        Brush.linearGradient(
                                            listOf(lerp(c.brand, Color.White, 0.16f), c.brand),
                                        ),
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                NativeIcon("shield", c.onBrand, size = 24.dp, strokeWidth = 2.0f)
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(Modifier.weight(1f)) {
                                        val identity = when {
                                            s.schoolId.isNotBlank() -> "学号 ${s.schoolId}"
                                            s.medName.isNotBlank() -> s.medName
                                            s.medUsername.isNotBlank() -> "医学院 ${s.medUsername}"
                                            hasMedBound -> "医学院教务"
                                            hasManualTimetable -> "手动课表"
                                            else -> "未连接账号"
                                        }
                                        NText(identity, 17, bold = true, maxLines = 1, softWrap = false)
                                    }
                                    val statusBadgeText = when {
                                        hasCampusBound || hasMedBound -> "本机直连"
                                        hasManualTimetable -> "本机课表"
                                        else -> "待连接"
                                    }
                                    NTag(statusBadgeText, if (connected) tones.leaf else c.brand)
                                }
                                val boundLabels = listOf("jw", "mystu", "med", "manual")
                                    .filter { it in bound }
                                    .mapNotNull { shortSourceNames[it] }
                                NText(
                                    when {
                                        boundLabels.isNotEmpty() -> "已连 ${boundLabels.joinToString(" · ")}"
                                        hasManualTimetable -> "已导入本机课表"
                                        else -> "未连接课表源"
                                    },
                                    13,
                                    muted = true,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }

                    if (s.availableTimetableSources.size > 1) {
                        NCard {
                            NText("显示课表", 15, bold = true)
                            val options = s.availableTimetableSources.map { key ->
                                key to (shortSourceNames[key] ?: key)
                            }
                            NChips(
                                options = options,
                                value = s.activeTimetableSource ?: s.availableTimetableSources.first(),
                                onSelect = { store.selectTimetableSource(it) },
                                haptic = "toggle",
                            )
                        }
                    }

                    if (!connected) {
                        NativeMeConnectCard("连接本部校园账号", "课表、作业、考试与成绩", onConnect)
                    }
                    if (expired.isNotEmpty()) {
                        val expiredSources = expired.map { it.optString("source") }
                        val needCampus = expiredSources.any { it == "jw" || it == "mystu" }
                        val needMed = "med" in expiredSources
                        NCard {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                NIconBadge("info", tint = c.danger)
                                Box(Modifier.weight(1f)) {
                                    NText(
                                        "${expiredSources.joinToString("、") { shortSourceNames[it] ?: it }}登录已过期，请重新连接",
                                        14,
                                        bold = true,
                                    )
                                }
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (needCampus) {
                                    NButton("重新连接本部账号", onConnect, primary = true, haptic = NativeButtonHaptic.Navigation)
                                }
                                if (needMed) {
                                    NButton(
                                        "重新连接医学院教务",
                                        { onNavigate("medical") },
                                        primary = !needCampus,
                                        haptic = NativeButtonHaptic.Navigation,
                                    )
                                }
                            }
                        }
                    }

                    CampusNetworkDiagCard(
                        snapshot = s.campusNetwork,
                        sources = statusSources,
                        onRecheck = { store.checkCampusConnection(force = true) },
                        onCopyDirectRule = { copyDirectProxyRuleToClipboard(context) },
                        onOpenWebVpn = { nativeOpenLink(context, NativeStore.WEBVPN_URL) },
                        nowMs = sourcesNowMs,
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                NativeIcon("refresh", c.brand, size = 18.dp, strokeWidth = 1.95f)
                                NText("数据来源", 19, bold = true, maxLines = 1, softWrap = false)
                            }
                            NButton(
                                label = when {
                                    s.syncing || busyAction == "sync" -> if (s.hasSchoolSync()) "同步中…" else "刷新中…"
                                    s.hasSchoolSync() -> "立即同步"
                                    else -> "刷新通知"
                                },
                                enabled = !s.syncing && !busy,
                                onClick = {
                                    if (s.syncing || busyAction != null) return@NButton
                                    action("sync") {
                                        store.refresh("force")
                                    }
                                },
                                haptic = NativeButtonHaptic.Submit,
                            )
                        }
                        if (!s.sample && (hasCampusBound || hasMedBound || s.statusSource("public") != null)) {
                            NText(academicCalmModeLabel(s, sourcesNowMs), 13, muted = true, tabularNums = true)
                        }
                        message?.let { NText(it, 13, muted = true) }
                        NError(actionError ?: s.error)
                        NCard {
                            val watched = buildList {
                                add("public")
                                listOf("jw", "mystu", "med", "manual").forEach { if (it in bound) add(it) }
                            }
                            val bySource = remember(statusSources) { statusSources.associateBy { it.source } }
                            val rows = watched.map { key ->
                                bySource[key] ?: StatusSource(
                                    source = key,
                                    state = if (key == "manual") "ok" else "never",
                                )
                            }
                            rows.forEachIndexed { index, statusSource ->
                                if (index > 0) NDivider()
                                val stateCode = statusSource.state
                                val shortStatus = campusSourceShortStatus(statusSource, s.campusNetwork)
                                val detailLine = campusSourceStatusDetail(statusSource, s.campusNetwork, sourcesNowMs)
                                var lastDetailLine by remember(statusSource.source) { mutableStateOf<String?>(null) }
                                if (!detailLine.isNullOrBlank()) lastDetailLine = detailLine
                                val lastSuccessMs = statusSource.lastSuccessAt
                                    ?.takeIf { it.isFinite() && it > 0.0 }
                                    ?.let { (it * 1000.0).toLong() }
                                val trailingText = if (stateCode == "ok" && lastSuccessMs != null) {
                                    "$shortStatus · ${AcademicClock.ago(lastSuccessMs, sourcesNowMs)}"
                                } else {
                                    shortStatus
                                }
                                val targetDotColor = when (stateCode) {
                                    "ok" -> tones.leaf
                                    "running" -> c.brand
                                    "need_login" -> c.danger
                                    "maintenance", "failed" -> tones.amber
                                    else -> c.muted
                                }
                                val dotColor by animateColorAsState(
                                    targetValue = targetDotColor,
                                    animationSpec = if (reduced) snap() else NativeMotion.select(),
                                    label = "source-dot-${statusSource.source}",
                                )
                                val dotAlpha = rememberSubtlePulseAlpha(
                                    active = stateCode == "running" && pageActive,
                                    reduced = reduced,
                                    label = "source-running-${statusSource.source}",
                                )
                                val targetStatusColor = when (stateCode) {
                                    "running" -> c.brand
                                    "need_login" -> c.danger
                                    "maintenance", "failed" -> tones.amber
                                    else -> c.muted
                                }
                                val statusColor by animateColorAsState(
                                    targetValue = targetStatusColor,
                                    animationSpec = if (reduced) snap() else NativeMotion.select(),
                                    label = "source-status-${statusSource.source}",
                                )
                                val originLabel = sourceOriginLabels[statusSource.source]
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .animateContentSize(animationSpec = if (reduced) snap() else NativeMotion.expand())
                                        .padding(vertical = 4.dp),
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth().heightIn(min = 38.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Box(
                                            Modifier
                                                .size(8.dp)
                                                .graphicsLayer { alpha = dotAlpha }
                                                .background(dotColor, CircleShape),
                                        )
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                            NText(
                                                sourceNames[statusSource.source] ?: statusSource.source,
                                                15,
                                                bold = true,
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                            if (originLabel != null) {
                                                NText(originLabel, 11, muted = true, maxLines = 1, softWrap = false)
                                            }
                                        }
                                        NText(
                                            text = trailingText,
                                            size = 13,
                                            color = statusColor,
                                            maxLines = 1,
                                            softWrap = false,
                                            tabularNums = true,
                                        )
                                    }
                                    AnimatedVisibility(
                                        visible = !detailLine.isNullOrBlank(),
                                        enter = campusExpandEnter(reduced),
                                        exit = campusCollapseExit(reduced),
                                    ) {
                                        val shownDetail = detailLine ?: lastDetailLine.orEmpty()
                                        if (shownDetail.isNotEmpty()) {
                                            NText(
                                                text = shownDetail,
                                                size = 12,
                                                muted = true,
                                                modifier = Modifier.padding(start = 18.dp, top = 4.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (hasCampusBound) {
                            NativeMeConnectCard("重新连接本部账号", "教务或 MySTU 掉线时重新直连", onConnect)
                        } else if (connected) {
                            NativeMeConnectCard("连接本部校园账号", "课表、作业、考试与成绩", onConnect)
                        }
                        if (s.rememberSchool) {
                            NCard {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Box(Modifier.weight(1f)) {
                                        NText("已加密保存校园密码", 13, muted = true)
                                    }
                                    NButton(
                                        label = if (busyAction == "clear") "清除中…" else "清除",
                                        onClick = {
                                            action("clear") {
                                                withContext(Dispatchers.IO) { store.clearSchool() }
                                                if (store.state.value.rememberSchool) {
                                                    throw NativeApiError("secure_storage", 0, store.state.value.error ?: "本机学校密码未能清除")
                                                }
                                                message = "已清除保存的密码"
                                            }
                                        },
                                        enabled = !busy,
                                        haptic = NativeButtonHaptic.Destructive,
                                    )
                                }
                            }
                        }
                        NativeMeTimetableSourceActions(onNavigate)
                    }
                }
            }

            "appearance" -> {
                NativeAppearancePreferences(store, s)
                NativeFeedbackSettings(store, s)
            }

            "about" -> {
                NativeUpdateSection(store)
                MeSectionHeader("反馈群", "chat")
                NCard {
                    val cachedQr = FeedbackQrCache.get()
                    val qrState by produceState<Pair<Boolean, ImageBitmap?>>(
                        initialValue = (cachedQr != null || FeedbackQrCache.failed) to cachedQr,
                        context,
                    ) {
                        val existing = FeedbackQrCache.get()
                        if (existing != null) {
                            value = true to existing
                            return@produceState
                        }
                        if (FeedbackQrCache.failed) {
                            value = true to null
                            return@produceState
                        }
                        val decoded = withContext(Dispatchers.IO) {
                            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
                            runCatching { context.assets.open("feedback-group.png").use { BitmapFactory.decodeStream(it, null, opts)?.asImageBitmap() } }
                                .recoverCatching { context.assets.open("public/feedback-group.png").use { BitmapFactory.decodeStream(it, null, opts)?.asImageBitmap() } }
                                .getOrNull()
                        }
                        FeedbackQrCache.put(decoded)
                        value = true to decoded
                    }
                    val (qrLoaded, bitmap) = qrState
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val qrFrameShape = RoundedRectangle(16.dp)
                        if (!qrLoaded || bitmap != null) {
                            Box(
                                Modifier
                                    .size(124.dp)
                                    .shadow(3.dp, qrFrameShape, ambientColor = Color.Black.copy(alpha = 0.08f), spotColor = Color.Black.copy(alpha = 0.10f))
                                    .clip(qrFrameShape)
                                    .background(Color.White)
                                    .border(1.dp, c.border, qrFrameShape)
                                    .padding(6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (bitmap != null) {
                                    Image(
                                        bitmap = bitmap,
                                        contentDescription = "反馈群二维码",
                                        modifier = Modifier.fillMaxSize(),
                                        contentScale = ContentScale.Fit,
                                        filterQuality = FilterQuality.High,
                                    )
                                }
                            }
                        } else {
                            NError("反馈群二维码未能读取")
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            NText("微信扫码进群", 16, bold = true)
                            NText("问题反馈与交流", 12, muted = true)
                        }
                    }
                }
                MeSectionHeader("隐私", "shield")
                NCard(animateSize = true, verticalSpacing = 0.dp) {
                    NRow(
                        title = "数据仅存本机",
                        subtitle = "AES-256 加密 · 禁用云备份 · 只读访问",
                        leadingIcon = "shield",
                    )
                    Spacer(Modifier.height(12.dp))
                    NDivider()
                    Spacer(Modifier.height(12.dp))
                    NRow(
                        title = "隐私与网络详情",
                        trailing = if (privacyExpanded) "收起" else "展开",
                        trailingIcon = if (privacyExpanded) "chevron-up" else "chevron-down",
                        leadingIcon = "info",
                        onClick = { privacyExpanded = !privacyExpanded },
                    )
                    AnimatedVisibility(
                        visible = privacyExpanded,
                        enter = if (reduced) EnterTransition.None else expandVertically(NativeMotion.expand()) + NativeMotion.fadeIn(160),
                        exit = if (reduced) ExitTransition.None else shrinkVertically(NativeMotion.collapse()) + NativeMotion.fadeOut(120),
                    ) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            NDivider()
                            NRow(
                                title = "本机加密存储与备份边界",
                                subtitle = "学号、可选记住的校园密码、教务/MySTU/医学院业务会话、课表、成绩、作业与个人事项均经 Android Keystore AES-256-GCM 加密保存在本机私有目录；已禁用系统云备份（allowBackup=false）；中央统一认证（SSO）Cookie 仅登录瞬间驻留内存，用后即清不落盘。",
                                leadingIcon = "shield",
                            )
                            NDivider()
                            NRow(
                                title = "直连学校官方域名",
                                subtitle = "个人课表与学业数据均由本机直连学校域名：https://sso.stu.edu.cn、http://jw.stu.edu.cn、https://my.stu.edu.cn、https://sso.med.stu.edu.cn、https://jwgl.med.stu.edu.cn。因本部教务 CAS 回调固定使用 HTTP，仅对 jw.stu.edu.cn 单域放行明文（不含子域），Cookie 按域隔离，密码仅经 HTTPS 提交。",
                                leadingIcon = "campus",
                            )
                            NDivider()
                            NRow(
                                title = "匿名连通性检测与轻量补拉",
                                subtitle = "为区分校内直连、校外网络、校园网待认证或代理干扰，本机会向学校公开入口（含 https://repair.stu.edu.cn 与 https://dorm.stu.edu.cn）发起无凭据匿名 HTTPS 检测，不携带任何账号、密码或 Cookie。有源暂未同步时，仅注册系统轻量 JobScheduler 在网络恢复后静默补拉，无常驻前台服务。",
                                leadingIcon = "refresh",
                            )
                            NDivider()
                            NRow(
                                title = "发往 stu.oyishi.asia 的公开请求",
                                subtitle = "仅发送不带身份凭据的匿名公开请求：公开通知、校园公交、充电桩、应用公告、版本检查与同源 HTTPS 安装包下载（本机校验签名与完整性后交由系统安装器安装）。仅在主动点击「导入到 today」时临时中转脱敏课表快照（5 分钟失效、单次消费）。",
                                leadingIcon = "info",
                            )
                            NDivider()
                            NRow(
                                title = "只读边界与本地清理",
                                subtitle = "应用保持只读，不提交作业、不签到、不选课、不缴费。可随时清除校园凭据或重置本机全部数据；学校认证服务器侧仍按校方策略留存正常登录日志。",
                                leadingIcon = "trash",
                            )
                        }
                    }
                }
                MeSectionHeader("数据依据", "book")
                NCard {
                    NOpenLink("节次时刻", "https://jwc.stu.edu.cn/info/1080/1939.htm", trailing = "教务处作息表")
                    NDivider()
                    NOpenLink("周次与假期", "https://jwc.stu.edu.cn/info/1080/3307.htm", trailing = "2026–27 校历")
                    NDivider()
                    NOpenLink("学校数据读取", "https://github.com/0error0warning/stu-mcp", trailing = "stu-mcp · MIT")
                }
                NText("非官方个人项目 · 以学校通知为准", 12, muted = true)
            }
        }
    }
    todayFallbackTicket?.let { ticket ->
        NativeTodayExportFallbackDialog(ticket = ticket, onDismiss = { todayFallbackTicket = null })
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun NativeMeOverview(
    s: NativeState,
    nowMs: Long,
    connected: Boolean,
    hasCampusBound: Boolean,
    hasMedBound: Boolean,
    hasManualTimetable: Boolean,
    hasTimetable: Boolean,
    appVersion: String,
    hasUpdate: Boolean,
    exportingToday: Boolean,
    exportTodayError: String?,
    expiredCount: Int,
    shortSourceNames: Map<String, String>,
    bound: Set<String>,
    busyAction: String?,
    statusMessage: String?,
    statusError: String?,
    confirmReset: Boolean,
    onConfirmReset: (Boolean) -> Unit,
    onConnect: () -> Unit,
    onNavigate: (String) -> Unit,
    onOpenPanel: (String) -> Unit,
    onExportToday: () -> Unit,
    onExitPreview: () -> Unit,
    onClearCredentials: () -> Unit,
    onResetAll: () -> Unit,
) {
    val c = LocalNativeColors.current
    val tones = currentNativeSemanticTones()
    val navFeedback = nHapticFeedback("navigation")
    val busy = busyAction != null
    val boundLabels = listOf("jw", "mystu", "med", "manual").filter { it in bound }.mapNotNull { shortSourceNames[it] }
    val headline = when {
        s.preview -> "示例模式"
        s.schoolId.isNotBlank() -> "学号 ${s.schoolId}"
        s.medName.isNotBlank() -> s.medName
        s.medUsername.isNotBlank() -> "医学院 ${s.medUsername}"
        hasMedBound -> "医学院教务"
        hasManualTimetable -> "手动课表"
        else -> "未连接账号"
    }
    val statusText = when {
        s.preview -> "点击连接自己的课表"
        expiredCount > 0 -> "登录已过期，点击重连"
        boundLabels.isNotEmpty() -> "已连 ${boundLabels.joinToString(" · ")}"
        hasManualTimetable -> "已导入本机课表"
        else -> "点击连接课表"
    }

    val profileInteraction = remember { MutableInteractionSource() }
    val profilePressed by profileInteraction.collectIsPressedAsState()
    val profileScale = rememberPressScale(profilePressed, NativeMotion.PressRow)
    val compact = LocalDensity.current.fontScale >= 1.2f ||
        androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 360
    val avatarShape = RoundedCornerShape(if (compact) 16.dp else 20.dp)

    Row(
        Modifier
            .fillMaxWidth()
            .nativeScale(profileScale)
            .clip(RoundedCornerShape(22.dp))
            .clickable(
                interactionSource = profileInteraction,
                indication = null,
                role = Role.Button,
            ) {
                navFeedback()
                if (s.preview || (!connected && expiredCount == 0)) {
                    onConnect()
                } else {
                    onOpenPanel("sources")
                }
            }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 14.dp),
    ) {
        Box(
            Modifier
                .size(if (compact) 46.dp else 58.dp)
                .shadow(
                    elevation = 8.dp,
                    shape = avatarShape,
                    ambientColor = c.brand.copy(alpha = 0.22f),
                    spotColor = c.brand.copy(alpha = 0.28f),
                )
                .clip(avatarShape)
                .background(
                    Brush.linearGradient(
                        listOf(lerp(c.brand, Color.White, 0.14f), c.brand),
                    ),
                ),
            contentAlignment = Alignment.Center,
        ) {
            NativeIcon(if (s.preview) "person" else "shield", c.onBrand, size = if (compact) 23.dp else 28.dp, strokeWidth = 2.0f)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            NText(
                text = headline,
                size = if (compact) 17 else 20,
                bold = true,
                maxLines = 2,
            )
            NText(statusText, 13, muted = true, maxLines = 2)
        }
        when {
            s.preview -> NTag("连接", c.brand, filled = true)
            expiredCount > 0 -> NTag("需重连", c.danger)
            connected -> NTag("纯本地", tones.leaf)
            else -> NativeIcon("chevron-right", c.muted, size = 18.dp)
        }
    }

    val themeName = when (s.theme) {
        "light" -> "浅色"
        "dark" -> "深色"
        else -> "跟随系统"
    }
    val paletteName = NATIVE_PALETTES.firstOrNull { it.key == s.palette }?.label ?: "海蓝"
    val styleName = if (s.style == "modern") "简约" else "液态玻璃"
    val sourceStatus = when {
        hasCampusBound || hasMedBound -> academicCalmModeLabel(s, nowMs)
        hasManualTimetable -> "已导入"
        else -> "未连接"
    }
    val versionStatus = if (hasUpdate) "有新版本" else if (appVersion.isNotBlank()) "v$appVersion" else ""

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        NText("我的课表", 14, bold = true, muted = true)
        NCard {
            NRow(
                title = "课表与账号",
                subtitle = if (compact) sourceStatus else "",
                trailing = if (compact) "" else sourceStatus,
                leadingIcon = "refresh",
                onClick = { onOpenPanel("sources") },
            )
            NDivider()
            NRow(
                title = "手动导入课表",
                leadingIcon = "spark",
                onClick = { onNavigate("import") },
            )
            NDivider()
            NRow(
                title = "医学院教务",
                subtitle = if (compact && hasMedBound) "已连接" else "",
                trailing = if (!compact && hasMedBound) "已连接" else "",
                leadingIcon = "shield",
                onClick = { onNavigate("medical") },
            )
            if (hasTimetable) {
                NDivider()
                NRow(
                    title = if (exportingToday) "正在导出…" else "导入到 today",
                    trailing = if (exportingToday) "请稍候" else "",
                    leadingIcon = "external",
                    onClick = onExportToday,
                )
            }
        }
        NError(exportTodayError)
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        NText("偏好与支持", 14, bold = true, muted = true)
        NCard {
            NRow(
                title = "外观与触感",
                subtitle = "$themeName · $paletteName · $styleName",
                leadingIcon = "palette",
                onClick = { onOpenPanel("appearance") },
            )
            NDivider()
            NRow(
                title = "关于 STU 助手",
                subtitle = if (compact) versionStatus else "",
                trailing = if (compact) "" else versionStatus,
                leadingIcon = "info",
                onClick = { onOpenPanel("about") },
            )
        }
    }

    statusMessage?.let { NText(it, 13, muted = true) }
    NError(statusError)

    if (s.preview) {
        NButton(
            label = if (busyAction == "exitPreview") "正在退出…" else "退出示例模式",
            onClick = onExitPreview,
            enabled = !busy,
            primary = true,
            modifier = Modifier.fillMaxWidth(),
            haptic = NativeButtonHaptic.Navigation,
        )
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            NButton(
                label = if (busyAction == "clearCredentials") "正在清除…" else "清除校园登录凭据",
                onClick = onClearCredentials,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
                haptic = NativeButtonHaptic.Destructive,
            )
            if (confirmReset) {
                NCard {
                    NText("将清空全部本地数据与登录凭据，无法恢复。", 14, bold = true)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CompositionLocalProvider(LocalNativeColors provides c.copy(brand = c.danger)) {
                            NButton(
                                label = if (busyAction == "resetAll") "正在重置…" else "确认重置",
                                onClick = onResetAll,
                                enabled = !busy,
                                primary = true,
                                haptic = NativeButtonHaptic.Destructive,
                            )
                        }
                        NButton(
                            label = "取消",
                            onClick = { onConfirmReset(false) },
                            enabled = !busy,
                            haptic = NativeButtonHaptic.Utility,
                        )
                    }
                }
            } else {
                CompositionLocalProvider(LocalNativeColors provides c.copy(ink = c.danger)) {
                    NButton(
                        label = "重置本机全部数据",
                        onClick = { onConfirmReset(true) },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        haptic = NativeButtonHaptic.Utility,
                    )
                }
            }
        }
    }
}

@Composable
internal fun MeSectionHeader(title: String, icon: String? = null) {
    val c = LocalNativeColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (icon != null) {
            NativeIcon(icon, c.brand, size = 18.dp, strokeWidth = 1.95f)
        }
        NText(title, 19, bold = true, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun NativeMeTimetableSourceActions(onNavigate: (String) -> Unit) {
    NCard {
        NRow(
            title = "医学院教务",
            leadingIcon = "shield",
            onClick = { onNavigate("medical") },
        )
        NDivider()
        NRow(
            title = "手动导入课表",
            leadingIcon = "spark",
            onClick = { onNavigate("import") },
        )
    }
}

@Composable
private fun NativeMeConnectCard(
    title: String,
    subtitle: String = "",
    onClick: () -> Unit,
    icon: String = "shield",
) {
    val c = LocalNativeColors.current
    val shape = RoundedRectangle(20.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .nativeCardAction(
                onClick = onClick,
                haptic = NativeButtonHaptic.Navigation,
                shape = shape,
            )
            .nativeGlassCard(20)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NIconBadge(icon, tint = c.brand)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            NText(title, 15, bold = true, maxLines = 1, softWrap = false)
            if (subtitle.isNotBlank()) NText(subtitle, 13, muted = true)
        }
        NativeIcon("chevron-right", c.muted, size = 18.dp)
    }
}

@Composable
internal fun NativeFeedbackSettings(store: NativeStore, s: NativeState) {
    val engine = LocalNativeFeedback.current
    var draft by remember { mutableFloatStateOf(s.hapticStrength.toFloat()) }
    var editing by remember { mutableStateOf(false) }
    LaunchedEffect(s.hapticStrength) { if (!editing) draft = s.hapticStrength.toFloat() }
    val strength = draft.roundToInt().coerceIn(0, 100)
    MeSectionHeader("触感反馈", "wave")
    NCard {
        NRow("触感强度", trailing = if (strength == 0) "已关闭" else strength.toString())
        NativeStyledSlider(
            value = { draft },
            onValueChange = { value ->
                editing = true
                draft = value.coerceIn(0f, 100f)
                if (draft.roundToInt() == 0) engine?.cancel()
            },
            onValueChangeFinished = {
                val committed = draft.roundToInt().coerceIn(0, 100)
                draft = committed.toFloat()
                store.setAppearance(strength = committed)
                editing = false
                if (committed == 0) engine?.cancel() else engine?.play("preview", committed)
            },
            onValueChangeCancelled = {
                draft = store.state.value.hapticStrength.toFloat()
                editing = false
            },
            valueRange = 0f..100f,
            visibilityThreshold = .01f,
            backdrop = LocalNativeBackdrop.current,
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .semantics {
                    contentDescription = "触感强度"
                    stateDescription = if (strength == 0) "已关闭" else "$strength%"
                },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            NText("0", 13, muted = true, tabularNums = true)
            NText("100", 13, muted = true, tabularNums = true)
        }
    }
}

/** Shared appearance controls only. Account, sync and updater routes stay in the product shell. */
@Composable
internal fun NativeAppearancePreferences(store: NativeStore, s: NativeState) {
    val c = LocalNativeColors.current
    val feedback = nHapticFeedback("toggle")
    val selected = remember(s.palette) { NATIVE_PALETTES.first { it.key == normalizeNativePalette(s.palette) } }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            NText("校园色", 17, bold = true)
            Spacer(Modifier.width(8.dp))
            StatusIsland(s, Modifier.weight(1f)) {
                NText("${selected.label} · ${selected.subtitle}", 13, color = c.brand, bold = true,
                    align = TextAlign.End)
            }
        }
        NativePaletteGrid(selected.key) { key ->
            if (key != selected.key) {
                store.setAppearance(palette = key)
                feedback()
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compactLabel = (maxWidth - 8.dp) / 3 / LocalDensity.current.fontScale < 76.dp
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            NText("深浅模式", 16, bold = true)
            NChips(
                listOf("system" to if (compactLabel) "系统" else "跟随系统", "light" to "浅色", "dark" to "深色"),
                s.theme, { store.setAppearance(theme = it) }, "toggle",
            )
            Spacer(Modifier.height(2.dp))
            NText("界面材质", 16, bold = true)
            NChips(
                listOf("glass" to "液态玻璃", "modern" to "简约"),
                s.style, { store.setAppearance(style = it) }, "toggle",
            )
        }
    }
}

/** The touch targets stay stationary as the selected swatch animates inside them. */
@Composable
internal fun NativePaletteGrid(selectedKey: String, onSelect: (String) -> Unit) {
    val c = LocalNativeColors.current
    val reduced = LocalLiquidGlassReducedMotion.current
    BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup()) {
        val scale = LocalDensity.current.fontScale
        val columns = if (maxWidth >= maxOf(48.dp, 26.dp * scale) * NATIVE_PALETTES.size) 6 else 3
        val inline = columns == 3 && maxWidth / columns >= 46.dp + 26.dp * scale
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            NATIVE_PALETTES.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth()) {
                    row.forEach { option ->
                        val active = option.key == selectedKey
                        val source = remember(option.key) { MutableInteractionSource() }
                        val pressed by source.collectIsPressedAsState()
                        val beadScale by animateFloatAsState(
                            targetValue = when {
                                pressed && !reduced -> .85f
                                active -> 1f
                                else -> .93f
                            },
                            animationSpec = if (reduced) snap() else NativeMotion.pop(.001f),
                            label = "campus-color",
                        )
                        val beadHeight by animateFloatAsState(
                            if (pressed && !reduced) 1.043f else if (active) 1f else .93f,
                            if (reduced) snap() else spring(.68f, 535f),
                            label = "campus-bead-height",
                        )
                        val bead: @Composable () -> Unit = {
                            val surface = remember(option.key) {
                                Brush.linearGradient(
                                    listOf(
                                        lerp(option.swatchAccent, Color.White, .21f),
                                        option.swatchBrand,
                                        lerp(option.swatchBrand, Color.Black, .16f),
                                    ),
                                )
                            }
                            Box(
                                Modifier
                                    .size(38.dp)
                                    .graphicsLayer {
                                        scaleX = beadScale
                                        scaleY = beadHeight
                                    }
                                    .then(if (active) Modifier.border(2.dp, c.brand, CircleShape) else Modifier)
                                    .padding(4.dp)
                                    .background(surface, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (active) NativeIcon("check", Color.White, size = 19.dp, strokeWidth = 2.5f)
                            }
                        }
                        val label: @Composable () -> Unit = {
                            NText(option.label, 12, bold = active, color = if (active) c.brand else c.ink)
                        }
                        Box(
                            Modifier.weight(1f)
                                .heightIn(min = 48.dp)
                                .selectable(
                                    selected = active,
                                    interactionSource = source,
                                    indication = null,
                                    role = Role.RadioButton,
                                ) { if (!active) onSelect(option.key) }
                                .semantics { contentDescription = "${option.label}，${option.subtitle}" },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (inline) {
                                Row(
                                    Modifier.clearAndSetSemantics {},
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) { bead(); label() }
                            } else {
                                Column(
                                    Modifier.clearAndSetSemantics {},
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) { bead(); label() }
                            }
                        }
                    }
                }
            }
        }
    }
}
