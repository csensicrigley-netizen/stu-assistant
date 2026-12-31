package com.stuassistant.app

import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.kyant.backdrop.backdrops.*
import com.stuassistant.app.glass.*
import com.stuassistant.app.nativeapp.*
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import org.json.JSONObject

/** Native entry. The previous BridgeActivity remains in the rollback commit only. */
class NativeActivity:ComponentActivity() {
    private lateinit var store:NativeStore
    internal val storeForTests:NativeStore get() = store
    private lateinit var feedback:NativeFeedback
    private val work=MainScope()
    private var ready by mutableStateOf(false)
    private var playLaunchReveal by mutableStateOf(false)
    private var resumeEpoch by mutableIntStateOf(0)
    private var trimInactiveTabs by mutableStateOf(false)
    private var warmRecovery: Job? = null
    override fun onCreate(savedInstanceState:Bundle?) {
        val splash=installSplashScreen()
        playLaunchReveal=savedInstanceState==null
        splash.setOnExitAnimationListener {provider->provider.remove()}
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val previewRequested = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
            intent.getBooleanExtra("preview", false)
        if(applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE !=0) {
            AcademicClock.setPreviewTime(intent.getStringExtra("now"))
        }
        store=NativeStore(
            applicationContext,
            clockMs = if (BuildConfig.LOCAL_PREVIEW) AcademicClock::nowMillis else System::currentTimeMillis,
            autoStartInitRefresh=false,
        )
        feedback=NativeFeedback(this)
        // Apply the saved appearance before the decor's first draw, including recreation.
        val appearance = store.state.value
        val night = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        val launchDark = appearance.theme == "dark" ||
            (appearance.theme == "system" && night == android.content.res.Configuration.UI_MODE_NIGHT_YES)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(
            nativeColors(launchDark, appearance.palette).bg.toArgb(),
        ))
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !launchDark
            isAppearanceLightNavigationBars = !launchDark
        }
        setContent {
            val reduced = remember(resumeEpoch) {
                Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
            }
            NativeRefreshHost(this, reduced || trimInactiveTabs) {
                NativeApplication(store,feedback,ready,playLaunchReveal,{playLaunchReveal=false},
                    {mode->LauncherThemeSync.syncSplashThemeImmediate(this,mode)},resumeEpoch,trimInactiveTabs,reduced)
            }
        }
        if (BuildConfig.LOCAL_PREVIEW) {
            ready = true
        } else migrateLegacyStorage(this,store) {
            if(previewRequested) store.enterPreview()
            ready=true
            refresh("read")
        }
    }
    private fun refresh(how:String) {
        if(BuildConfig.LOCAL_PREVIEW || store.state.value.preview)return
        work.launch {try{store.refresh(how)}catch(e:CancellationException){throw e}catch(_:Exception){}}
    }
    override fun onStart() {
        super.onStart()
        if (!BuildConfig.LOCAL_PREVIEW && ::store.isInitialized) {
            store.startRouteMonitoring()
        }
    }
    override fun onTrimMemory(level:Int) {
        super.onTrimMemory(level)
        // Older releases also report running-low while the UI is still visible.
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            warmRecovery?.cancel()
            trimInactiveTabs = true
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                scheduleMemoryRecovery()
            }
        }
    }
    private fun scheduleMemoryRecovery() {
        warmRecovery?.cancel()
        warmRecovery = work.launch {
            // Coalesce repeated warnings. Check once even if the user never leaves this screen.
            delay(1800L)
            val manager = getSystemService(android.app.ActivityManager::class.java) ?: return@launch
            val info = android.app.ActivityManager.MemoryInfo()
            manager.getMemoryInfo(info)
            if (!info.lowMemory) trimInactiveTabs = false
        }
    }
    override fun onResume() {
        super.onResume()
        resumeEpoch++
        if (ready) refresh("auto")
        if (trimInactiveTabs) scheduleMemoryRecovery()
    }
    override fun onPause() {warmRecovery?.cancel();feedback.cancel();super.onPause()}
    override fun onStop() {
        if(::store.isInitialized) {
            store.stopRouteMonitoring()
            if(!isChangingConfigurations) {
                store.onAppBackgrounded()
                LauncherThemeSync.syncLauncherAliasOnStop(applicationContext,store.state.value.theme)
            }
        }
        super.onStop()
    }
    override fun onDestroy() {work.cancel();feedback.close();store.close();super.onDestroy()}
}

/**
 * Issue #35: interpolate the theme colour table instead of swapping it in one frame.
 * Every field crosses over the same 220 ms tween, so background, cards, text and the glass
 * controls move together. When the system asks for reduced motion (ANIMATOR_DURATION_SCALE
 * is 0) the tween duration collapses to 0 and the table changes immediately, which keeps
 * the existing accessibility behaviour and avoids double-looking transitions.
 */
@Composable private fun animatedNativeColors(target:NativeColors,reduced:Boolean):NativeColors {
    val spec=tween<Color>(durationMillis=if(reduced) 0 else AppThemeTransitionDurationMillis)
    return NativeColors(
        bg=animateColorAsState(target.bg,spec,label="nativeColorsBg").value,
        surface=animateColorAsState(target.surface,spec,label="nativeColorsSurface").value,
        ink=animateColorAsState(target.ink,spec,label="nativeColorsInk").value,
        muted=animateColorAsState(target.muted,spec,label="nativeColorsMuted").value,
        brand=animateColorAsState(target.brand,spec,label="nativeColorsBrand").value,
        danger=animateColorAsState(target.danger,spec,label="nativeColorsDanger").value,
        border=animateColorAsState(target.border,spec,label="nativeColorsBorder").value,
        onBrand=animateColorAsState(target.onBrand,spec,label="nativeColorsOnBrand").value,
    )
}

@Composable private fun NativeApplication(store:NativeStore,feedback:NativeFeedback,ready:Boolean,playLaunchReveal:Boolean,onLaunchRevealFinished:()->Unit,onThemeModeObserved:(String)->Unit,resumeEpoch:Int,trimInactiveTabs:Boolean,reduced:Boolean) {
    val s by store.state.collectAsState()
    val systemDark=isSystemInDarkTheme()
    val dark=s.theme=="dark" || (s.theme=="system"&&systemDark)
    // Issue #35: keep the target table separate from the animated one so the window,
    // status bar and system insets keep using the final colour instead of every frame.
    val targetColors=remember(dark,s.palette) {nativeColors(dark,s.palette)}
    val launchState=remember {SundialLaunchState(playLaunchReveal && !(ready && reduced))}
    val context=androidx.compose.ui.platform.LocalContext.current
    val activity=context as ComponentActivity
    LaunchedEffect(dark) {
        WindowCompat.getInsetsController(activity.window,activity.window.decorView).apply {
            isAppearanceLightStatusBars=!dark
            isAppearanceLightNavigationBars=!dark
        }
    }
    LaunchedEffect(s.theme) { onThemeModeObserved(s.theme) }
    LaunchedEffect(targetColors.bg) {
        activity.window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(targetColors.bg.toArgb()))
    }
    // Issue #35: the native shell used to swap the colour table in a single frame, while the
    // web build animated the same change through CSS transitions. Interpolate the table so the
    // two layers behave alike; reduced motion still switches immediately.
    val colors=animatedNativeColors(targetColors,reduced)
    val themeProgress by animateFloatAsState(
        targetValue=if(dark) 1f else 0f,
        animationSpec=tween(durationMillis=if(reduced) 0 else AppThemeTransitionDurationMillis),
        label="nativeGlassTheme",
    )
    var route by rememberSaveable {mutableStateOf("today")}
    var lastMeRoute by rememberSaveable {mutableStateOf("me")}
    var meRootResetTick by rememberSaveable {mutableIntStateOf(0)}
    var shellResetEpoch by rememberSaveable {mutableIntStateOf(0)}
    var calendarOpen by rememberSaveable {mutableStateOf(false)}
    var calendarDraft by key(s.preview) {
        rememberSaveable { mutableStateOf<CalendarComposerDraft?>(null) }
    }
    var campusView by rememberSaveable {mutableStateOf("home")}
    var connect by rememberSaveable {mutableStateOf(false)}
    var gateStart by rememberSaveable {mutableStateOf("hello")}
    var gateCancelable by rememberSaveable {mutableStateOf(false)}
    val needsWelcome=!BuildConfig.LOCAL_PREVIEW&&!s.onboarded&&!s.preview
    val tourPrefs = remember(context) {
        if (BuildConfig.LOCAL_PREVIEW) context.getSharedPreferences("stu.preview.tour", 0) else null
    }
    var tour by rememberSaveable { mutableStateOf(tourPrefs?.getBoolean("viewed", false) == false) }
    val showingTour = BuildConfig.LOCAL_PREVIEW && tour
    var prevNeedsWelcome by rememberSaveable {mutableStateOf(needsWelcome)}
    LaunchedEffect(ready,needsWelcome) {
        if(ready&&needsWelcome) {
            if(!prevNeedsWelcome) {
                route="today"
                lastMeRoute="me"
            }
            if(!connect){gateStart="hello";gateCancelable=false;connect=true}
        }
        if(ready) prevNeedsWelcome=needsWelcome
    }
    val onConnect:()->Unit=remember {{
        if (BuildConfig.LOCAL_PREVIEW) {
            lastMeRoute = "me"
            route = "me"
        } else {
            gateStart="bind";gateCancelable=true;connect=true
        }
    }}
    val navigate:(String)->Unit=remember {{ target ->
        when {
            BuildConfig.LOCAL_PREVIEW && target == "preview-entry" -> tour = true
            BuildConfig.LOCAL_PREVIEW && (target == "medical" || target == "import") -> route = "me"
            target.startsWith("campus:") -> {
                campusView = normalizeCampusSection(target.substringAfter(':'))
                route = target
            }
            target == "me" && (route == "medical" || route == "import") -> {
                route = lastMeRoute
            }
            target == "me" || target.startsWith("me:") -> {
                lastMeRoute = target
                route = target
            }
            else -> {
                route = target
            }
        }
    }}
    val openCalendarComposer: (CalendarComposerDraft) -> Unit = remember {{ draft ->
        calendarDraft = draft
        calendarOpen = true
    }}
    val cachedTimetable = remember(s.timetable) {
        CachedTimetableDoc(s.timetable, AcademicTimetable.normalize(s.timetable))
    }
    val cachedCalendarRecords = key(s.preview, shellResetEpoch) {
        remember { mutableStateOf<List<JSONObject>?>(null) }
    }
    LaunchedEffect(ready, s.preview, s.calendarRevision, shellResetEpoch) {
        if (ready && !s.preview) {
            runCatching { store.calendarItems() }.getOrNull()?.let { loaded ->
                cachedCalendarRecords.value = loaded
            }
        }
    }
    val base=rememberLayerBackdrop()
    val page=rememberLayerBackdrop()
    val combined=rememberCombinedBackdrop(base,page)
    val sheets=remember {NativeSheetController()}
    val barSuppressor = remember { NativeBottomBarSuppressor() }
    val tabStateHolder = key(s.preview, shellResetEpoch) {
        rememberSaveableStateHolder()
    }
    val density=LocalDensity.current
    val bottom=with(density){WindowInsets.navigationBars.getBottom(this).toDp().value}
    val imeInsets = WindowInsets.ime
    val ime by remember(imeInsets, density) { derivedStateOf { imeInsets.getBottom(density) > 0 } }
    val lowRam = remember(activity) {
        activity.getSystemService(android.app.ActivityManager::class.java)?.isLowRamDevice == true
    }
    val showBottomNavigation = ready && !needsWelcome && !showingTour
    val richMotion = !reduced && !lowRam && !trimInactiveTabs
    val retractBottomNavigation = barSuppressor.suppressed || connect || ime || calendarOpen
    LaunchedEffect(s.hapticStrength) {if(s.hapticStrength==0)feedback.cancel()}
    BackHandler {activity.moveTaskToBack(true)}
    BackHandler(enabled=!needsWelcome&&!showingTour&&!connect&&!calendarOpen&&route!="today"&&sheets.entries.isEmpty()) {route=if(route=="import"||route=="medical")lastMeRoute else"today"}
    CompositionLocalProvider(
        LocalCalendarComposer provides openCalendarComposer,
        LocalNativeColors provides colors,
        LocalNativeTimetableDoc provides cachedTimetable,
        LocalNativePalette provides s.palette,
        LocalNativeStyle provides s.style,
        LocalNativeForegroundEpoch provides resumeEpoch,
        LocalNativeBackdrop provides base,
        LocalNativeFeedback provides feedback,
        LocalNativeStrength provides s.hapticStrength,
        LocalNativeConnect provides onConnect,
        LocalNativeSheets provides sheets,
        LocalNativeBottomBarSuppressor provides barSuppressor,
        LocalLiquidGlassDarkTheme provides dark,
        LocalLiquidGlassAccentColor provides colors.brand,
        LocalLiquidGlassReducedMotion provides reduced,
        LocalLiquidGlassThemeProgress provides themeProgress,
        LocalNativeRichMotion provides richMotion,
    ) {
        Box(Modifier.fillMaxSize().background(colors.bg)
            .themeMirror(dark, richMotion && !ime && !launchState.active, targetColors.brand)) {
            Box(Modifier.fillMaxSize()) {
                val orbPrimary = colors.brand.copy(alpha = 0.095f + 0.045f * themeProgress)
                val orbWarm = lerp(colors.brand, Color(0xFFFFB672), 0.78f).copy(alpha = 0.065f)
                val orbBreeze = lerp(colors.brand, Color(0xFF38A89D), 0.48f).copy(alpha = 0.055f)
                Box(
                    Modifier
                        .fillMaxSize()
                        .layerBackdrop(base)
                        .background(colors.bg)
                        .drawWithCache {
                            val w = size.width
                            val h = size.height
                            val valid = w > 1f && h > 1f
                            val c1 = Offset(w * 0.86f, h * 0.10f)
                            val r1 = (w * 0.80f).coerceAtLeast(1f)
                            val c2 = Offset(w * 0.12f, h * 0.34f)
                            val r2 = (w * 0.70f).coerceAtLeast(1f)
                            val c3 = Offset(w * 0.84f, h * 0.72f)
                            val r3 = (w * 0.74f).coerceAtLeast(1f)
                            val b1 = if (valid) Brush.radialGradient(listOf(orbPrimary, Color.Transparent), c1, r1) else null
                            val b2 = if (valid) Brush.radialGradient(listOf(orbWarm, Color.Transparent), c2, r2) else null
                            val b3 = if (valid) Brush.radialGradient(listOf(orbBreeze, Color.Transparent), c3, r3) else null
                            onDrawBehind {
                                if (b1 != null) drawCircle(b1, r1, c1)
                                if (b2 != null) drawCircle(b2, r2, c2)
                                if (b3 != null) drawCircle(b3, r3, c3)
                            }
                        },
                )
                val mainShellActive = !showingTour && !connect && !calendarOpen && sheets.entries.isEmpty()
                Box(Modifier.fillMaxSize().layerBackdrop(page).nativeSheetBackground(sheets)
                    .then(if(calendarOpen) Modifier.clearAndSetSemantics {} else Modifier)) {
                    if(!ready) Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){NativeLogo(80)}
                    else if (showingTour) { /* The isolated walkthrough is drawn above the shell. */ }
                    else if(needsWelcome) NativeWelcomeScreen(
                        store = store,
                        s = s,
                        start = gateStart,
                        active = sheets.entries.isEmpty() && !calendarOpen,
                        onDone = { connect = false; store.completeOnboarding(); store.reloadAfterMutation() },
                        onCancel = if (gateCancelable) ({ connect = false }) else ({ store.completeOnboarding(); connect = false }),
                        onNavigate = { target ->
                            store.completeOnboarding()
                            connect = false
                            navigate(target)
                        },
                    )
                    else {
                        val prewarmPrimaryTabs = !lowRam && !trimInactiveTabs && !ime && mainShellActive && !launchState.active
                        Box(
                            Modifier
                                .fillMaxSize()
                                .blockInactiveLayer(inactive = connect),
                        ) {
                            CompositionLocalProvider(LocalNativePageActive provides mainShellActive) {
                                NativePageTransition(
                                    target = NativePageRoute(route, campusView),
                                    reducedMotion = reduced,
                                    resetKey = s.preview to shellResetEpoch,
                                    prewarmEnabled = prewarmPrimaryTabs,
                                    trimInactive = lowRam || trimInactiveTabs,
                                ) { snapshot ->
                                    when {
                                        snapshot.route=="today"->tabStateHolder.SaveableStateProvider("today") {
                                            NativeTodayScreen(store,s,navigate,onConnect,cachedCalendarRecords)
                                        }
                                        snapshot.route=="week"->tabStateHolder.SaveableStateProvider("week") {
                                            NativeWeekScreen(store,s,navigate,onConnect)
                                        }
                                        snapshot.route.startsWith("items")->tabStateHolder.SaveableStateProvider("items") {
                                            NativeCalendarItemsScreen(
                                                store = store,
                                                s = s,
                                                onConnect = onConnect,
                                                route = snapshot.route,
                                                cachedRecords = cachedCalendarRecords,
                                                onRouteChange = { nextItemsRoute ->
                                                    if (route.startsWith("items")) route = nextItemsRoute
                                                },
                                            )
                                        }
                                        snapshot.route.startsWith("campus")->tabStateHolder.SaveableStateProvider("campus") {
                                            NativeCampusScreen(
                                                store = store,
                                                s = s,
                                                initialSection = snapshot.campusView,
                                                onConnect = onConnect,
                                                onSectionChange = { nextView ->
                                                    campusView = nextView
                                                    if (route.startsWith("campus:")) route = "campus:$nextView"
                                                },
                                            )
                                        }
                                        snapshot.route=="me" || snapshot.route.startsWith("me:") -> tabStateHolder.SaveableStateProvider("me") {
                                            NativeMeScreen(
                                                store = store,
                                                s = s,
                                                onConnect = onConnect,
                                                onSignOut = {
                                                    gateStart = "hello"
                                                    gateCancelable = false
                                                    connect = false
                                                    lastMeRoute = "me"
                                                    route = "today"
                                                    shellResetEpoch++
                                                },
                                                onNavigate = navigate,
                                                initialPanel = snapshot.route.substringAfter(':', "main").ifBlank { "main" },
                                                rootResetTick = meRootResetTick,
                                            )
                                        }
                                        snapshot.route=="medical"->NativeMedicalScreen(store,s,navigate)
                                        snapshot.route=="import"->NativeImportScreen(store,s,navigate)
                                        else->tabStateHolder.SaveableStateProvider("today") {
                                            NativeTodayScreen(store,s,navigate,onConnect,cachedCalendarRecords)
                                        }
                                    }
                                }
                            }
                        }
                        AnimatedVisibility(
                            visible = connect,
                            enter = if (reduced) EnterTransition.None else slideInHorizontally(
                                animationSpec = spring(dampingRatio = 1.0f, stiffness = 480f),
                            ) { (it * 0.14f).roundToInt() } + fadeIn(tween(150, easing = FastOutSlowInEasing)),
                            exit = if (reduced) ExitTransition.None else slideOutHorizontally(
                                animationSpec = tween(190, easing = FastOutSlowInEasing),
                            ) { (it * 0.14f).roundToInt() } + fadeOut(tween(160, easing = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1f))),
                            label = "native-connect-overlay",
                        ) {
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .background(colors.bg)
                                    .drawWithCache {
                                        val w = size.width
                                        val h = size.height
                                        val valid = w > 1f && h > 1f
                                        val c1 = Offset(w * 0.86f, h * 0.10f)
                                        val r1 = (w * 0.80f).coerceAtLeast(1f)
                                        val c2 = Offset(w * 0.12f, h * 0.34f)
                                        val r2 = (w * 0.70f).coerceAtLeast(1f)
                                        val b1 = if (valid) Brush.radialGradient(listOf(orbPrimary, Color.Transparent), c1, r1) else null
                                        val b2 = if (valid) Brush.radialGradient(listOf(orbWarm, Color.Transparent), c2, r2) else null
                                        onDrawBehind {
                                            if (b1 != null) drawCircle(b1, r1, c1)
                                            if (b2 != null) drawCircle(b2, r2, c2)
                                        }
                                    }
                                    .blockInactiveLayer(inactive = !connect),
                            ) {
                                NativeWelcomeScreen(
                                    store = store,
                                    s = s,
                                    start = gateStart,
                                    active = connect && sheets.entries.isEmpty() && !calendarOpen,
                                    onDone = { connect = false; store.completeOnboarding(); store.reloadAfterMutation() },
                                    onCancel = if (gateCancelable) ({ connect = false }) else ({ store.completeOnboarding(); connect = false }),
                                    onNavigate = { target ->
                                        store.completeOnboarding()
                                        connect = false
                                        navigate(target)
                                    },
                                )
                            }
                        }
                    }
                }
                // Keep one dock through sheet, connect, and IME transitions so it always returns
                // from its previous animated position without bounce overshoot.
                val navRetract = animateFloatAsState(
                    targetValue = if (retractBottomNavigation) 1f else 0f,
                    animationSpec = when {
                        reduced -> snap()
                        retractBottomNavigation -> tween(200, easing = CubicBezierEasing(.32f, 0f, .67f, 1f))
                        else -> spring(dampingRatio = 1.0f, stiffness = 460f)
                    },
                    label = "itemsNavRetract",
                )
                if(showBottomNavigation) {
                    val current=if(route=="import"||route=="medical")"me"else route.substringBefore(':')
                    val urgent=remember(s.tasks,s.done,resumeEpoch) {
                        s.tasks.map(AcademicRecords::task).count {it.id !in s.done&&AcademicRecords.bucket(it) in listOf("today","overdue")}
                    }
                    val reconnect=remember(s.sources,s.boundSources,s.user) {
                        val boundSet=s.boundSources.ifEmpty { academicStrings(s.user?.optJSONArray("bound")).toSet() }
                        s.sources.count {it.optString("state")=="need_login"&&it.optString("source") in boundSet}
                    }
                    val tabs=remember(urgent, reconnect) {
                        listOf(GlassNavigationTab("today","今天"),GlassNavigationTab("week","课表"),GlassNavigationTab("items","事项",urgent),GlassNavigationTab("campus","校园"),GlassNavigationTab("me","我的",reconnect))
                    }
                    val dockHidden by remember(navRetract) { derivedStateOf { navRetract.value >= 0.999f } }
                    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height((104+bottom).dp)
                        .skipPlacementWhenHidden(dockHidden)
                        .graphicsLayer {
                            val progress = navRetract.value.coerceIn(0f, 1f)
                            if (progress <= 0.0001f) {
                                translationY = 0f
                                alpha = 1f
                            } else {
                                translationY = progress * size.height
                                alpha = 1f - progress
                            }
                            compositingStrategy = CompositingStrategy.Auto
                        }
                        // The dock samples only the stable tint layer. Scrolling content never
                        // feeds the dock blur, while modal overlays still see the full backdrop.
                        .drawWithCache {
                            val paper = colors.bg
                            val floor = Brush.verticalGradient(
                                0f to paper.copy(alpha = 0f),
                                .31f to paper.copy(alpha = .16f),
                                .74f to paper.copy(alpha = .64f),
                                1f to paper,
                                endY = (104.dp.toPx()).coerceAtLeast(1f),
                            )
                            onDrawBehind { drawRect(floor) }
                        }
                        .nativeSheetBackground(sheets)
                        .then(if(calendarOpen||retractBottomNavigation) Modifier.clearAndSetSemantics {} else Modifier)) {
                        LiquidGlassBottomBar(GlassNavigationState(current,tabs,dark,s.palette,s.style,s.hapticStrength,bottom,reduced),base) {next->
                            // Also reject a selection queued before the sheet opened.
                            if(sheets.entries.isEmpty()&&!calendarOpen&&!retractBottomNavigation) {
                                if(next!=current) {
                                    feedback.play("navigation",s.hapticStrength)
                                    route = if (next == "me") lastMeRoute else next
                                } else if(next=="me") {
                                    if(route=="import"||route=="medical") {
                                        feedback.play("navigation",s.hapticStrength)
                                        lastMeRoute="me"
                                        route="me"
                                        meRootResetTick++
                                    } else if(route=="me"||route.startsWith("me:")) {
                                        lastMeRoute="me"
                                        if(route.startsWith("me:")) route="me"
                                        meRootResetTick++
                                    }
                                }
                            }
                        }
                    }
                }
                if(ready && !BuildConfig.LOCAL_PREVIEW) {
                    val onMeTab = route=="me" || route.startsWith("me:") || route=="import" || route=="medical"
                    NativeUpdatePrompt(
                        store = store,
                        backdrop = combined,
                        allowDisplay = !launchState.active && !needsWelcome && !connect && !ime && !calendarOpen &&
                            !barSuppressor.suppressed && !onMeTab,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .offset { IntOffset(0, (88.dp.toPx() * navRetract.value.coerceIn(0f, 1f)).roundToInt()) }
                            .padding(start = 12.dp, end = 12.dp, bottom = (104 + bottom).dp)
                            .nativeSheetBackground(sheets),
                    )
                }
                if (!BuildConfig.LOCAL_PREVIEW) {
                    NativeHomeAnnouncement(store,ready&&!launchState.active&&!needsWelcome&&!connect&&route=="today"&&!ime&&!calendarOpen,sheets.entries.isEmpty())
                }
                // Keep calendar composer BEFORE NativeSheetHost so system sheets/dialogs always
                // stay above it in z-order and BackHandler priority.
                AnimatedVisibility(
                    calendarOpen&&!s.preview,
                    enter=EnterTransition.None,
                    exit=ExitTransition.None,
                    label="calendar-composer",
                ) {
                    // The scrim covers the window throughout. Only the form moves.
                    val presence = transition.animateFloat(transitionSpec = {
                        when {
                            reduced -> snap()
                            targetState == EnterExitState.Visible ->
                                tween(236, easing = CubicBezierEasing(.18f,.80f,.26f,1f))
                            else -> tween(170, easing = CubicBezierEasing(.35f,0f,.6f,1f))
                        }
                    }, label = "calendar-presence") { if (it == EnterExitState.Visible) 1f else 0f }
                    Box(Modifier.fillMaxSize().blockInactiveLayer(inactive = !calendarOpen)) {
                        CompositionLocalProvider(LocalNativeBackdrop provides base) {
                            key(calendarDraft) {
                                NativeCalendarComposer(
                                    store = store,
                                    s = s,
                                    inputBackdrop = base,
                                    presence = presence,
                                    initialDraft = calendarDraft,
                                    active = calendarOpen && sheets.entries.isEmpty(),
                                ) {
                                    calendarOpen = false
                                }
                            }
                        }
                    }
                }
                NativeSheetHost(sheets,combined)
                if (BuildConfig.LOCAL_PREVIEW && ready) {
                    AnimatedVisibility(
                        visible = showingTour,
                        enter = if (!richMotion) EnterTransition.None else fadeIn(tween(150)),
                        exit = ExitTransition.None,
                        label = "preview-onboarding",
                    ) {
                        val aperture = transition.animateFloat(
                            transitionSpec = { if (richMotion) tween(345, easing = FastOutSlowInEasing) else snap() },
                            label = "tour-reveal",
                        ) { phase -> if (phase == EnterExitState.PostExit) 1f else 0f }
                        Box(Modifier.fillMaxSize()
                            .then(if (richMotion) Modifier.entryAperture { aperture.value } else Modifier)
                            .background(colors.bg).blockInactiveLayer(!showingTour)) {
                            PreviewEntryDemo {
                                tourPrefs?.edit { putBoolean("viewed", true) }
                                tour = false
                            }
                        }
                    }
                }
            }
            SundialLaunchOverlay(
                state=launchState,
                ready=ready,
                reducedMotion=reduced,
                dark=dark,
                onFinished=onLaunchRevealFinished,
            )
        }
    }
}

private fun Modifier.skipPlacementWhenHidden(hidden: Boolean): Modifier =
    layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) {
            if (!hidden) placeable.place(0, 0)
        }
    }

private fun Modifier.blockInactiveLayer(inactive: Boolean): Modifier =
    if (!inactive) {
        this
    } else {
        this
            .focusProperties {
                canFocus = false
                onEnter = { cancelFocusChange() }
            }
            .clearAndSetSemantics {}
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                }
            }
    }
