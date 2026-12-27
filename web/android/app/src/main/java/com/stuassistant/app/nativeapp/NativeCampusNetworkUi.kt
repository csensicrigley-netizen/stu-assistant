package com.stuassistant.app.nativeapp

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kyant.shapes.RoundedRectangle
import com.stuassistant.app.glass.LocalLiquidGlassReducedMotion
import com.stuassistant.app.nativeapp.local.CampusEnvironment
import com.stuassistant.app.nativeapp.local.CampusFailureKind
import com.stuassistant.app.nativeapp.local.CampusProbeReport
import com.stuassistant.app.nativeapp.local.CampusTransport
import com.stuassistant.app.nativeapp.local.SourceProbeOutcome
import com.stuassistant.app.nativeapp.local.SourceReachability
import java.util.Locale
import kotlinx.coroutines.delay

// =============================================================================
// Pure JVM-testable formatting & visibility helpers
// =============================================================================

/** Short, calm Chinese badge label for the detected campus/off-campus network environment. */
fun campusEnvironmentLabel(snapshot: CampusNetworkSnapshot): String = when {
    snapshot.environment == CampusEnvironment.CAMPUS_DIRECT -> "校内直连"
    snapshot.environment == CampusEnvironment.OFF_CAMPUS_DIRECT -> "校外国内直连"
    snapshot.isOffline -> "离线缓存"
    snapshot.isCaptivePortal -> "校园网待认证"
    snapshot.isProxyInterfered -> "代理/VPN 干扰"
    snapshot.environment == CampusEnvironment.LIMITED_OR_UNREACHABLE -> "学校暂不可达"
    else -> "待检测"
}

/**
 * Maps a [CampusFailureKind] name (or empty/unknown string) plus the current [snapshot] into
 * concise, calm Chinese user guidance. Never leaks raw exceptions or internal code strings,
 * and never asks users to disable Clash, VPN, or Private DNS.
 */
fun campusFailureHint(
    failureKind: String,
    snapshot: CampusNetworkSnapshot = CampusNetworkSnapshot(),
): String {
    val normalized = failureKind.trim().uppercase(Locale.ROOT)
    val proxyAware = snapshot.isProxyInterfered || snapshot.route.transport == CampusTransport.VPN
    return when (normalized) {
        CampusFailureKind.NONE.name -> ""
        CampusFailureKind.OFFLINE.name ->
            "当前设备未联网，已保留本地缓存，联网后会自动补拉"
        CampusFailureKind.CAPTIVE_PORTAL.name ->
            "当前校园 Wi-Fi 尚未完成入网认证，请先完成上网认证后再试"
        CampusFailureKind.FAKE_IP_PROXY.name ->
            "检测到代理分流接管了学校域名，建议将 stu.edu.cn 加入直连规则后重试"
        CampusFailureKind.DNS.name -> when {
            proxyAware ->
                "学校域名解析异常，建议将 stu.edu.cn 加入代理直连规则后再试"
            snapshot.route.privateDnsActive ->
                "学校域名解析暂未响应，可能与当前加密 DNS 路由有关，可稍后重试或切换校园网 / 蜂窝网络"
            else ->
                "暂时无法解析学校域名，请检查网络连接或切换 Wi-Fi / 蜂窝网络后再试"
        }
        CampusFailureKind.TLS.name ->
            "学校站点安全连接校验未通过，请确认当前 Wi-Fi 已完成认证且未经过异常中间代理"
        CampusFailureKind.TIMEOUT.name -> if (proxyAware) {
            "连接学校系统超时，建议将 stu.edu.cn 加入代理直连规则后再试"
        } else {
            "学校系统响应较慢，已保留本地缓存，稍后会自动重试"
        }
        CampusFailureKind.CONNECTION.name -> when {
            proxyAware ->
                "暂无法直连学校服务，建议将 stu.edu.cn 加入代理直连规则，或经学校 WebVPN 访问"
            snapshot.isOffCampusDirect ->
                "当前处于校外网络，该学校入口暂不可达，可稍后再试或经学校 WebVPN 访问"
            else ->
                "暂时无法连接到学校服务，已保留本地缓存，网络恢复后会自动补拉"
        }
        CampusFailureKind.UNAVAILABLE.name ->
            "学校系统可能正在维护或夜间关闭，已保留本地缓存，恢复后会自动补拉"
        CampusFailureKind.RATE_LIMITED.name ->
            "请求过于频繁，学校系统暂时限流，请稍等片刻后再试"
        CampusFailureKind.LOGIN_EXPIRED.name ->
            "本机登录会话已过期，重新连接一次即可恢复同步"
        CampusFailureKind.INTERACTION_REQUIRED.name ->
            "学校认证要求输入验证码或动态口令，请手动重新连接一次"
        CampusFailureKind.LOGIN_REJECTED.name ->
            "学校未通过本次登录验证（可能密码已修改），请手动重新连接确认"
        CampusFailureKind.AUTH_OUTCOME_UNKNOWN.name ->
            "上次登录确认中断，为保护账号已暂停自动重连，请手动重新连接一次"
        CampusFailureKind.SCHEMA_CHANGED.name ->
            "学校页面结构疑似变化，可检查应用更新或先使用手动导入课表"
        CampusFailureKind.UNSAFE_ROUTE.name ->
            "检测到异常网络跳转，已自动中止本次连接，请确认当前网络后再试"
        else -> when {
            snapshot.isOffline ->
                "当前设备未联网，已保留本地缓存，联网后会自动补拉"
            snapshot.isCaptivePortal ->
                "当前校园 Wi-Fi 尚未完成入网认证，请先完成上网认证后再试"
            snapshot.isProxyInterfered ->
                "检测到代理分流影响学校连接，建议将 stu.edu.cn 加入直连规则后重试"
            snapshot.environment == CampusEnvironment.LIMITED_OR_UNREACHABLE ->
                "当前网络暂无法直连学校服务，已保留本地缓存，网络恢复后会自动补拉"
            else ->
                "暂未完成本次同步，已保留本地缓存，可稍后重试"
        }
    }
}

/**
 * Returns `true` only when the bind screen should calmly warn the user before submitting credentials.
 * Healthy `CAMPUS_DIRECT` / `OFF_CAMPUS_DIRECT` environments (and initial `UNKNOWN` state before
 * probing completes) return `false` so normal users see zero extra clutter.
 */
fun shouldShowBindPreflightCard(
    snapshot: CampusNetworkSnapshot,
    source: String = "campus",
): Boolean {
    if (snapshot.isOffline ||
        snapshot.isCaptivePortal ||
        snapshot.isProxyInterfered ||
        snapshot.environment == CampusEnvironment.LIMITED_OR_UNREACHABLE
    ) {
        return true
    }
    val outcome = primaryOutcomeForSource(snapshot, source)
    return outcome != null &&
        (outcome.reachability == SourceReachability.UNREACHABLE ||
            outcome.reachability == SourceReachability.MAINTENANCE)
}

/** Pure calm helper text backing [CampusIntranetHintLabel] for campus-only intranet entrances. */
fun campusIntranetHintText(snapshot: CampusNetworkSnapshot): String = when {
    snapshot.probing && snapshot.environment == CampusEnvironment.UNKNOWN -> "正在检测校园网连接…"
    snapshot.isCampusDirect -> "校内直连可用"
    snapshot.isOffCampusDirect -> "校外模式 · 建议经学校 WebVPN 访问"
    snapshot.isCaptivePortal -> "校园网未认证"
    snapshot.isOffline -> "当前离线 · 仅校园网内可访问"
    snapshot.isProxyInterfered -> "代理可能影响校内访问 · 建议分流 stu.edu.cn 直连或使用 WebVPN"
    snapshot.environment == CampusEnvironment.LIMITED_OR_UNREACHABLE -> "暂未连通校内网 · 建议经学校 WebVPN 访问"
    else -> "仅校园网内开放 · 校外建议经学校 WebVPN 访问"
}

/** Whether the UI should offer 1-tap copying of `DOMAIN-SUFFIX,stu.edu.cn,DIRECT`. */
fun shouldOfferDirectProxyRule(
    snapshot: CampusNetworkSnapshot,
    source: String = "campus",
    sources: List<StatusSource> = emptyList(),
): Boolean {
    if (snapshot.isProxyInterfered ||
        snapshot.fakeIpSuspected ||
        snapshot.route.transport == CampusTransport.VPN
    ) {
        return true
    }
    val outcome = primaryOutcomeForSource(snapshot, source)
    if (outcome?.fakeIpSuspected == true || outcome?.failureKind == CampusFailureKind.FAKE_IP_PROXY) {
        return true
    }
    return sources.any {
        it.failureKind.equals(CampusFailureKind.FAKE_IP_PROXY.name, ignoreCase = true)
    }
}

/** Whether the UI should offer opening STU WebVPN in the system browser. */
fun shouldOfferWebVpn(
    snapshot: CampusNetworkSnapshot,
    source: String = "campus",
): Boolean {
    if (snapshot.isOffline || snapshot.isCaptivePortal) return false
    if (snapshot.isOffCampusDirect ||
        snapshot.environment == CampusEnvironment.LIMITED_OR_UNREACHABLE
    ) {
        return true
    }
    val outcome = primaryOutcomeForSource(snapshot, source)
    return outcome?.reachability == SourceReachability.UNREACHABLE
}

internal fun campusSourceDisplayName(source: String): String = when (source.trim().lowercase(Locale.ROOT)) {
    "jw" -> "本部教务"
    "mystu" -> "MySTU"
    "med", "med_jw" -> "医学院教务"
    "sso" -> "统一认证"
    "public" -> "公开通知"
    "manual" -> "手动课表"
    "campus" -> "学校系统"
    else -> "学校服务"
}

internal fun campusDeferredCatchUpSummary(deferredSources: Set<String>): String? {
    val count = deferredSources.size
    if (count <= 0) return null
    return "有 $count 个源将在网络恢复后静默补拉"
}

internal fun campusTransportLabel(transport: CampusTransport): String = when (transport) {
    CampusTransport.WIFI -> "Wi-Fi"
    CampusTransport.CELLULAR -> "蜂窝网络"
    CampusTransport.VPN -> "VPN 通道"
    CampusTransport.ETHERNET -> "有线网络"
    CampusTransport.OFFLINE -> "无网络连接"
    CampusTransport.OTHER -> "系统默认网络"
}

/** Short settle debounce for screen-triggered anonymous probes to absorb Wi-Fi join bursts. */
internal const val CAMPUS_UI_AUTO_PROBE_SETTLE_MS: Long = 350L

/**
 * Returns `true` when a campus-network-aware screen (bind, medical, sources, or campus intranet
 * guidance) should initiate a silent anonymous probe for the current route.
 *
 * Requires `route.revision > 0L` so the initial uncaptured `rev=0` placeholder never starts and
 * cancels a spurious probe before `startRouteMonitoring()` captures the live route.
 */
internal fun shouldAutoProbeOnScreen(snapshot: CampusNetworkSnapshot): Boolean =
    snapshot.route.revision > 0L &&
        snapshot.checkedAtMs == 0L &&
        snapshot.environment == CampusEnvironment.UNKNOWN &&
        snapshot.route.isUsableForProbe &&
        !snapshot.probing

/** Debounced, preview-safe auto-probe effect shared by campus-network-aware screens. */
@Composable
internal fun CampusAutoProbeEffect(
    store: NativeStore,
    state: NativeState,
    enabled: Boolean = true,
) {
    val active = enabled && LocalNativePageActive.current
    LaunchedEffect(active, state.preview, state.campusNetwork.route.revision) {
        if (!active || state.preview || !shouldAutoProbeOnScreen(state.campusNetwork)) return@LaunchedEffect
        val settleMs = store.routeSettleRemainingMs()
        if (settleMs > 0L) {
            delay(settleMs)
        }
        val latest = store.state.value
        if (!latest.preview && shouldAutoProbeOnScreen(latest.campusNetwork)) {
            store.checkCampusConnection(force = false)
        }
    }
}

/** Subtitle line for [CampusNetworkDiagCard], keeping route transport and probe freshness honest. */
internal fun campusDiagSubtitle(
    snapshot: CampusNetworkSnapshot,
    nowMs: Long = AcademicClock.nowMillis(),
): String = when {
    snapshot.probing -> "正在匿名检测学校入口…"
    snapshot.isOffline -> "无网络连接 · 使用本地缓存"
    snapshot.isCaptivePortal -> "${campusTransportLabel(snapshot.route.transport)} · 校园网待认证"
    snapshot.checkedAtMs > 0L && snapshot.environment != CampusEnvironment.UNKNOWN ->
        "${AcademicClock.ago(snapshot.checkedAtMs, nowMs)}检测 · ${campusTransportLabel(snapshot.route.transport)}"
    snapshot.route.revision > 0L ->
        "${campusTransportLabel(snapshot.route.transport)} · 随时检测学校连通性"
    else -> "随时检测当前网络与学校系统连通性"
}

internal fun campusBreakerHint(rawReason: String): String {
    val clean = rawReason.trim()
    val looksReadable = clean.isNotEmpty() &&
        clean.any { ch -> ch in '\u4E00'..'\u9FFF' } &&
        !clean.contains("Exception", ignoreCase = true) &&
        !clean.contains("java.") &&
        !clean.contains("javax.") &&
        !clean.contains("okhttp", ignoreCase = true)
    return if (looksReadable) clean else "为保护校园账号，已暂停后台自动重连，请手动重新验证一次。"
}

internal fun campusPreflightHeadline(
    snapshot: CampusNetworkSnapshot,
    source: String = "campus",
): String {
    val targetOutcome = primaryOutcomeForSource(snapshot, source)
    val targetName = campusSourceDisplayName(targetOutcome?.source ?: source)
    return when {
        snapshot.isOffline -> "当前设备未联网"
        snapshot.isCaptivePortal -> "校园 Wi-Fi 尚未完成入网认证"
        snapshot.isProxyInterfered -> "代理或 VPN 可能影响直连学校"
        targetOutcome?.reachability == SourceReachability.MAINTENANCE -> "${targetName}当前可能在维护"
        snapshot.environment == CampusEnvironment.LIMITED_OR_UNREACHABLE ||
            targetOutcome?.reachability == SourceReachability.UNREACHABLE -> "当前网络暂未连通$targetName"
        else -> "连接状态提示"
    }
}

internal fun campusPreflightBody(
    snapshot: CampusNetworkSnapshot,
    source: String = "campus",
): String {
    val targetOutcome = primaryOutcomeForSource(snapshot, source)
    val targetName = campusSourceDisplayName(targetOutcome?.source ?: source)
    return when {
        snapshot.isOffline ->
            "当前处于离线状态，联网后再登录即可；若想先录入课表，可随时使用离线手动导入。"
        snapshot.isCaptivePortal ->
            "请先完成校园网入网认证，认证通过后点击「重新检测」即可继续直连。"
        snapshot.isProxyInterfered ->
            "检测到代理虚拟地址或 VPN 接管了学校域名，保持当前工具开启并将下方直连规则加入分流配置，完成后重新检测即可。"
        targetOutcome?.reachability == SourceReachability.MAINTENANCE ->
            "${targetName}可能处于夜间关闭或临时维护窗口，建议稍后点击「重新检测」。"
        targetOutcome?.reachability == SourceReachability.UNREACHABLE &&
            targetOutcome.failureKind != CampusFailureKind.NONE &&
            targetOutcome.failureKind != CampusFailureKind.UNKNOWN ->
            campusFailureHint(targetOutcome.failureKind.name, snapshot)
        source.equals("med_jw", ignoreCase = true) || source.equals("med", ignoreCase = true) ->
            "当前网络暂未能连通医学院教务，可尝试切换校园网 / 蜂窝网络后「重新检测」，或先经浏览器 WebVPN 确认访问状态。"
        else ->
            "当前网络暂未能直连$targetName，可点击「重新检测」重试，或先在浏览器打开学校 WebVPN 确认访问状态。"
    }
}

internal fun campusDiagEnvironmentSummary(snapshot: CampusNetworkSnapshot): String = when {
    snapshot.probing ->
        "正在以无凭据匿名 HTTPS 检测学校入口可达性…"
    snapshot.isCampusDirect ->
        "当前可直连校内与校外学校服务，所有个人数据仅保存在本机。"
    snapshot.isOffCampusDirect ->
        "当前为校外国内直连，教务与 MySTU 通常可直接同步；宿舍水电等校内系统请经学校 WebVPN 访问。"
    snapshot.isOffline ->
        "当前处于离线状态，已缓存的课表、作业与个人事项仍可正常查看。"
    snapshot.isCaptivePortal ->
        "当前 Wi-Fi 尚未完成校园网上网认证，认证完成后会自动补拉最新数据。"
    snapshot.isProxyInterfered ->
        "检测到代理或 VPN 影响了学校域名连接，可将 stu.edu.cn 加入直连分流规则后重新检测。"
    snapshot.environment == CampusEnvironment.LIMITED_OR_UNREACHABLE ->
        "当前网络暂未连通学校服务，已保留本地缓存；可稍后重试或经学校 WebVPN 查看。"
    else ->
        "仅发起匿名 HTTPS 连通性检测，不发送学号、密码或任何 Cookie。"
}

internal fun campusSourceShortStatus(
    source: StatusSource,
    snapshot: CampusNetworkSnapshot,
): String {
    val kind = source.failureKind.trim().uppercase(Locale.ROOT)
    return when (source.state) {
        "ok" -> "正常"
        "running" -> "正在同步"
        "never" -> "还没同步过"
        "unknown" -> "尚未同步"
        "need_login" -> when (kind) {
            CampusFailureKind.INTERACTION_REQUIRED.name -> "需手动验证"
            CampusFailureKind.LOGIN_REJECTED.name -> "需核对账号"
            CampusFailureKind.AUTH_OUTCOME_UNKNOWN.name -> "待手动确认"
            else -> "登录已过期"
        }
        "maintenance", "failed" -> when (kind) {
            CampusFailureKind.OFFLINE.name -> "离线缓存"
            CampusFailureKind.CAPTIVE_PORTAL.name -> "待认证"
            CampusFailureKind.FAKE_IP_PROXY.name -> "代理干扰"
            CampusFailureKind.TIMEOUT.name -> "响应较慢"
            CampusFailureKind.UNAVAILABLE.name -> "系统维护中"
            CampusFailureKind.RATE_LIMITED.name -> "暂时限流"
            CampusFailureKind.DNS.name, CampusFailureKind.TLS.name, CampusFailureKind.CONNECTION.name -> "暂未连通"
            else -> when {
                snapshot.isOffline -> "离线缓存"
                snapshot.isCaptivePortal -> "待认证"
                snapshot.isProxyInterfered -> "代理干扰"
                else -> "使用缓存"
            }
        }
        else -> "使用缓存"
    }
}

internal fun campusSourceStatusDetail(
    source: StatusSource,
    snapshot: CampusNetworkSnapshot,
    nowMs: Long = AcademicClock.nowMillis(),
): String? {
    if (source.state !in setOf("maintenance", "failed", "need_login")) return null
    val hint = campusFailureHint(source.failureKind, snapshot)
    val lastSuccessMs = source.lastSuccessAt
        ?.takeIf { it.isFinite() && it > 0.0 }
        ?.let { (it * 1000.0).toLong() }
    val cacheNote = lastSuccessMs?.let { "上次成功：${AcademicClock.ago(it, nowMs)}" }
    return listOfNotNull(cacheNote, hint.takeIf { it.isNotBlank() }).joinToString(" · ").takeIf { it.isNotBlank() }
}

private fun StatusSource.successMillis(): Long? =
    lastSuccessAt?.takeIf { it.isFinite() && it > 0.0 }?.let { (it * 1000.0).toLong() }

// Only these sources participate in a direct school sync. A successful notice
// fetch, a manual import or an old account's timestamp says nothing about them.
internal fun NativeState.hasSchoolSync() = boundSources.any { it in CampusDeferredSyncStore.SYNCABLE_SOURCES }

private fun NativeState.schoolStatuses() = boundSources
    .filter { it in CampusDeferredSyncStore.SYNCABLE_SOURCES }
    .map { statusSource(it) }

private fun List<StatusSource?>.latestSuccessMs(): Long? = maxOfOrNull { it?.successMillis() ?: 0L }?.takeIf { it > 0L }

internal fun campusLastSuccessMs(state: NativeState): Long? = state.schoolStatuses().latestSuccessMs()

internal fun academicCalmModeLabel(
    state: NativeState,
    nowMs: Long = AcademicClock.nowMillis(),
): String {
    if (state.syncing) return if (state.hasSchoolSync()) "同步中…" else "刷新通知中…"
    if (state.loading) return "读取中…"
    if (state.sample) return "示例数据 ›"
    val net = state.campusNetwork
    if (!state.hasSchoolSync()) {
        val noticeMs = state.statusSource("public")?.successMillis()
        return when {
            net.isCaptivePortal -> "待认证"
            net.isOffline -> "离线"
            noticeMs == null -> "刷新通知"
            else -> "通知 · ${AcademicClock.ago(noticeMs, nowMs)}"
        }
    }
    val states = state.schoolStatuses()
    if (states.any { it?.state == "need_login" }) return "需重新登录"
    if (!net.isOffline && !net.isCaptivePortal && !net.isProxyInterfered) {
        val synced = states.count { it?.state == "ok" && it.successMillis() != null }
        if (synced in 1 until states.size) return "部分未同步"
        states.firstOrNull { it?.state == "maintenance" }?.let {
            return if (it.failureKind.isBlank()) "待同步" else campusSourceShortStatus(it, net)
        }
        if (states.any { it?.state == "failed" }) return "同步失败"
        if (net.deferredSources.any { it in state.boundSources }) return "待同步"
    }
    val lastMs = states.latestSuccessMs()
    if (state.mode == "cached" || net.isOffline || net.isCaptivePortal || net.isProxyInterfered) {
        if (lastMs != null) {
            val ago = AcademicClock.ago(lastMs, nowMs)
            return when {
                net.isCaptivePortal -> "待认证 · $ago"
                net.isOffline -> "离线 · $ago"
                else -> "缓存 · $ago"
            }
        }
        return when {
            net.isCaptivePortal -> "待认证"
            net.isOffline -> "离线"
            else -> "待同步"
        }
    }
    return lastMs?.let { "${AcademicClock.ago(it, nowMs)}同步" } ?: "待同步"
}

@Composable
internal fun CampusSyncButton(state: NativeState, nowMs: Long, onClick: () -> Unit) {
    val reduced = LocalLiquidGlassReducedMotion.current
    val pulse = rememberSubtlePulseAlpha(
        state.syncing && LocalNativePageActive.current, reduced, "campus-sync-label",
        minAlpha = 0.84f,
    )
    // Neither a rectangular bounds clip nor an offscreen alpha buffer may
    // surround the glass shadow and interactive press deformation.
    NButton(
        label = academicCalmModeLabel(state, nowMs),
        onClick = onClick,
        enabled = !state.loading && !state.syncing,
        haptic = if (state.sample) NativeButtonHaptic.Navigation else NativeButtonHaptic.Submit,
        showsStatus = true,
        modifier = Modifier.lightTrace(state.syncing, com.kyant.shapes.Capsule()).graphicsLayer {
            compositingStrategy = CompositingStrategy.ModulateAlpha
            alpha = pulse
        },
    )
}

internal fun campusCalmCachedHint(
    snapshot: CampusNetworkSnapshot,
    lastSuccessMs: Long?,
    nowMs: Long = AcademicClock.nowMillis(),
): String? {
    val cacheSuffix = lastSuccessMs
        ?.takeIf { it > 0L }
        ?.let { "上次同步于 ${AcademicClock.ago(it, nowMs)}" }
    return when {
        snapshot.isOffline -> if (cacheSuffix != null) {
            "离线模式 · 当前展示本地缓存（$cacheSuffix），联网后将静默更新"
        } else {
            "离线模式 · 本机已保存的数据仍可正常查看"
        }
        snapshot.isCaptivePortal -> if (cacheSuffix != null) {
            "校园网待认证 · 当前展示本地缓存（$cacheSuffix），完成入网认证后自动更新"
        } else {
            "校园网待认证 · 完成入网认证后即可同步最新课表与作业"
        }
        snapshot.isProxyInterfered -> if (cacheSuffix != null) {
            "代理/VPN 干扰 · 当前展示本地缓存（$cacheSuffix），可在「我的 → 课表与账号」复制直连规则"
        } else {
            "代理/VPN 干扰 · 可在「我的 → 课表与账号」复制 stu.edu.cn 直连分流规则"
        }
        else -> null
    }
}

private fun primaryOutcomeForSource(
    snapshot: CampusNetworkSnapshot,
    source: String,
): SourceProbeOutcome? {
    val key = source.trim().lowercase(Locale.ROOT)
    if (key.isEmpty() || key == "campus") {
        val campusTargets = listOf(
            CampusProbeReport.SOURCE_SSO,
            CampusProbeReport.SOURCE_JW,
            CampusProbeReport.SOURCE_MYSTU,
        )
        return campusTargets
            .mapNotNull { snapshot.outcomeFor(it) }
            .firstOrNull {
                it.reachability == SourceReachability.UNREACHABLE ||
                    it.reachability == SourceReachability.MAINTENANCE
            }
            ?: snapshot.outcomeFor(CampusProbeReport.SOURCE_SSO)
    }
    return snapshot.outcomeFor(key)
}

// =============================================================================
// Clipboard helper
// =============================================================================

/** Copies `DOMAIN-SUFFIX,stu.edu.cn,DIRECT` to the Android system clipboard cleanly (API 24+). */
fun copyDirectProxyRuleToClipboard(context: Context): Boolean = runCatching {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: return false
    clipboard.setPrimaryClip(
        ClipData.newPlainText("stu.edu.cn 直连规则", NativeStore.DIRECT_PROXY_RULE),
    )
    true
}.getOrDefault(false)

// =============================================================================
// Reusable Compose components & motion helpers
// =============================================================================

internal fun campusExpandEnter(reduced: Boolean): EnterTransition =
    if (reduced) EnterTransition.None
    else expandVertically(animationSpec = NativeMotion.expand()) + NativeMotion.fadeIn(180)

internal fun campusCollapseExit(reduced: Boolean): ExitTransition =
    if (reduced) ExitTransition.None
    else shrinkVertically(animationSpec = NativeMotion.collapse()) + NativeMotion.fadeOut(130)

@Composable
internal fun rememberSubtlePulseAlpha(
    active: Boolean,
    reduced: Boolean,
    label: String,
    minAlpha: Float = 0.42f,
): Float {
    if (!active || reduced) return 1f
    val transition = rememberInfiniteTransition(label = label)
    val alpha by transition.animateFloat(
        initialValue = 1f,
        targetValue = minAlpha,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "$label-alpha",
    )
    return alpha
}

@Composable
internal fun environmentAccentColor(snapshot: CampusNetworkSnapshot): Color {
    val c = LocalNativeColors.current
    val tones = currentNativeSemanticTones()
    return when {
        snapshot.isCampusDirect -> tones.leaf
        snapshot.isOffCampusDirect -> c.brand
        snapshot.isOffline -> c.muted
        snapshot.isCaptivePortal ||
            snapshot.isProxyInterfered ||
            snapshot.environment == CampusEnvironment.LIMITED_OR_UNREACHABLE -> tones.amber
        else -> c.muted
    }
}

@Composable
private fun CampusNetworkActionButtons(
    recheckLabel: String,
    compactRecheckLabel: String = recheckLabel,
    recheckEnabled: Boolean,
    onRecheck: () -> Unit,
    offerRule: Boolean,
    copied: Boolean,
    onCopyRule: () -> Unit,
    offerWebVpn: Boolean,
    onOpenWebVpn: () -> Unit,
) {
    val fullCopyLabel = if (copied) "已复制直连规则" else "复制直连规则"
    val compactCopyLabel = if (copied) "已复制" else "复制规则"
    when {
        offerRule && offerWebVpn -> {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NButton(
                    label = fullCopyLabel,
                    onClick = onCopyRule,
                    primary = true,
                    modifier = Modifier.fillMaxWidth(),
                    haptic = NativeButtonHaptic.Submit,
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    NButton(
                        label = compactRecheckLabel,
                        onClick = onRecheck,
                        enabled = recheckEnabled,
                        modifier = Modifier.weight(1f),
                        haptic = NativeButtonHaptic.Utility,
                    )
                    NButton(
                        label = "WebVPN",
                        onClick = onOpenWebVpn,
                        modifier = Modifier.weight(1f),
                        haptic = NativeButtonHaptic.Navigation,
                    )
                }
            }
        }
        offerRule -> {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NButton(
                    label = compactRecheckLabel,
                    onClick = onRecheck,
                    enabled = recheckEnabled,
                    modifier = Modifier.weight(1f),
                    haptic = NativeButtonHaptic.Utility,
                )
                NButton(
                    label = compactCopyLabel,
                    onClick = onCopyRule,
                    primary = true,
                    modifier = Modifier.weight(1f),
                    haptic = NativeButtonHaptic.Submit,
                )
            }
        }
        offerWebVpn -> {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NButton(
                    label = compactRecheckLabel,
                    onClick = onRecheck,
                    enabled = recheckEnabled,
                    modifier = Modifier.weight(1f),
                    haptic = NativeButtonHaptic.Utility,
                )
                NButton(
                    label = "WebVPN",
                    onClick = onOpenWebVpn,
                    modifier = Modifier.weight(1f),
                    haptic = NativeButtonHaptic.Navigation,
                )
            }
        }
        else -> {
            NButton(
                label = recheckLabel,
                onClick = onRecheck,
                enabled = recheckEnabled,
                modifier = Modifier.fillMaxWidth(),
                haptic = NativeButtonHaptic.Utility,
            )
        }
    }
}

/**
 * Calm preflight diagnostic card shown on bind screens ONLY when [shouldShowBindPreflightCard]
 * reports an offline, captive portal, proxy-interfered, unreachable, or maintenance condition.
 */
@Composable
fun CampusNetworkPreflightBanner(
    snapshot: CampusNetworkSnapshot,
    source: String,
    onRecheck: () -> Unit,
    onCopyDirectRule: () -> Boolean,
    onOpenWebVpn: () -> Unit,
    modifier: Modifier = Modifier,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val c = LocalNativeColors.current
    val tones = currentNativeSemanticTones()
    val reduced = LocalLiquidGlassReducedMotion.current
    val accent by animateColorAsState(
        targetValue = if (snapshot.isOffline) c.muted else tones.amber,
        animationSpec = if (reduced) snap() else NativeMotion.select(),
        label = "preflight-accent",
    )
    val probeAlpha = rememberSubtlePulseAlpha(snapshot.probing, reduced, "preflight-probe")
    val offerRule = shouldOfferDirectProxyRule(snapshot, source)
    val offerWebVpn = shouldOfferWebVpn(snapshot, source)
    var copiedTick by remember { mutableIntStateOf(0) }
    var copyFailedTick by remember { mutableIntStateOf(0) }
    val copied = copiedTick > 0
    val copyFailed = copyFailedTick > 0
    val triggerCopy: () -> Unit = {
        if (onCopyDirectRule()) {
            copyFailedTick = 0
            copiedTick++
        } else {
            copiedTick = 0
            copyFailedTick++
        }
    }
    LaunchedEffect(copiedTick) {
        if (copiedTick > 0) {
            delay(2_600)
            copiedTick = 0
        }
    }
    LaunchedEffect(copyFailedTick) {
        if (copyFailedTick > 0) {
            delay(3_200)
            copyFailedTick = 0
        }
    }

    NCard(
        modifier = modifier.animateContentSize(
            animationSpec = if (reduced) snap() else NativeMotion.expand(),
        ),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.graphicsLayer { alpha = probeAlpha }) {
                NIconBadge(icon = "info", tint = accent, sizeDp = 34, iconDp = 17)
            }
            Box(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
                NText(campusPreflightHeadline(snapshot, source), 15, bold = true)
            }
            NTag(
                text = if (snapshot.probing && snapshot.environment == CampusEnvironment.UNKNOWN) {
                    "检测中"
                } else {
                    campusEnvironmentLabel(snapshot)
                },
                color = accent,
                modifier = Modifier.graphicsLayer { alpha = probeAlpha },
            )
        }

        Column(Modifier.fillMaxWidth()) {
            NText(campusPreflightBody(snapshot, source), 13, muted = true)
            AnimatedVisibility(
                visible = offerRule,
                enter = campusExpandEnter(reduced),
                exit = campusCollapseExit(reduced),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(top = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DirectRuleSnippetBox(copied = copied, onClick = triggerCopy)
                    if (copyFailed) {
                        NText("未能写入剪贴板，请手动输入上方规则", 12, color = c.danger)
                    }
                }
            }
        }

        CampusNetworkActionButtons(
            recheckLabel = if (snapshot.probing) "检测中…" else "重新检测",
            recheckEnabled = !snapshot.probing,
            onRecheck = onRecheck,
            offerRule = offerRule,
            copied = copied,
            onCopyRule = triggerCopy,
            offerWebVpn = offerWebVpn,
            onOpenWebVpn = onOpenWebVpn,
        )

        if (footer != null) {
            NDivider()
            footer()
        }
    }
}

/**
 * Compact connection diagnostics card for `NativeMeScreen`: displays detected campus/off-campus
 * environment, deferred silent catch-up count, open circuit-breaker hints, and 1-tap recheck.
 */
@Composable
fun CampusNetworkDiagCard(
    snapshot: CampusNetworkSnapshot,
    sources: List<StatusSource>,
    onRecheck: () -> Unit,
    onCopyDirectRule: () -> Boolean,
    onOpenWebVpn: () -> Unit,
    modifier: Modifier = Modifier,
    nowMs: Long = AcademicClock.nowMillis(),
) {
    val c = LocalNativeColors.current
    val tones = currentNativeSemanticTones()
    val reduced = LocalLiquidGlassReducedMotion.current
    val accent by animateColorAsState(
        targetValue = environmentAccentColor(snapshot),
        animationSpec = if (reduced) snap() else NativeMotion.select(),
        label = "diag-accent",
    )
    val probeAlpha = rememberSubtlePulseAlpha(snapshot.probing, reduced, "diag-probe")
    val badgeLabel = if (snapshot.probing && snapshot.environment == CampusEnvironment.UNKNOWN) {
        "检测中"
    } else {
        campusEnvironmentLabel(snapshot)
    }
    val deferredSummary = campusDeferredCatchUpSummary(snapshot.deferredSources)
    var lastDeferredSummary by remember { mutableStateOf<String?>(null) }
    if (deferredSummary != null) lastDeferredSummary = deferredSummary

    var lastBreakerReasons by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    if (snapshot.breakerOpenReasons.isNotEmpty()) lastBreakerReasons = snapshot.breakerOpenReasons

    val offerRule = shouldOfferDirectProxyRule(snapshot, "campus", sources)
    val offerWebVpn = shouldOfferWebVpn(snapshot, "campus")
    var copiedTick by remember { mutableIntStateOf(0) }
    var copyFailedTick by remember { mutableIntStateOf(0) }
    val copied = copiedTick > 0
    val copyFailed = copyFailedTick > 0
    val triggerCopy: () -> Unit = {
        if (onCopyDirectRule()) {
            copyFailedTick = 0
            copiedTick++
        } else {
            copiedTick = 0
            copyFailedTick++
        }
    }
    LaunchedEffect(copiedTick) {
        if (copiedTick > 0) {
            delay(2_600)
            copiedTick = 0
        }
    }
    LaunchedEffect(copyFailedTick) {
        if (copyFailedTick > 0) {
            delay(3_200)
            copyFailedTick = 0
        }
    }

    NCard(
        modifier = modifier.animateContentSize(
            animationSpec = if (reduced) snap() else NativeMotion.expand(),
        ),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.graphicsLayer { alpha = probeAlpha }) {
                NIconBadge(icon = "campus", tint = accent, sizeDp = 36, iconDp = 18)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                NText("学校连接检测", 15, bold = true, maxLines = 1, softWrap = false)
                NText(
                    campusDiagSubtitle(snapshot, nowMs = nowMs),
                    12,
                    muted = true,
                    maxLines = 1,
                    softWrap = false,
                    tabularNums = true,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AnimatedVisibility(
                    visible = snapshot.probing,
                    enter = if (reduced) EnterTransition.None else NativeMotion.fadeIn(160),
                    exit = if (reduced) ExitTransition.None else NativeMotion.fadeOut(120),
                ) {
                    Box(
                        Modifier
                            .size(6.dp)
                            .graphicsLayer { alpha = probeAlpha }
                            .clip(CircleShape)
                            .background(c.brand),
                    )
                }
                NTag(
                    text = badgeLabel,
                    color = accent,
                    modifier = Modifier.graphicsLayer { alpha = probeAlpha },
                )
            }
        }

        Column(Modifier.fillMaxWidth()) {
            NText(campusDiagEnvironmentSummary(snapshot), 13, muted = true)

            AnimatedVisibility(
                visible = deferredSummary != null,
                enter = campusExpandEnter(reduced),
                exit = campusCollapseExit(reduced),
            ) {
                val shownSummary = deferredSummary ?: lastDeferredSummary.orEmpty()
                if (shownSummary.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(c.brand))
                        NText(shownSummary, 13, muted = true, modifier = Modifier.weight(1f))
                    }
                }
            }

            AnimatedVisibility(
                visible = snapshot.breakerOpenReasons.isNotEmpty(),
                enter = campusExpandEnter(reduced),
                exit = campusCollapseExit(reduced),
            ) {
                val shownReasons = snapshot.breakerOpenReasons.ifEmpty { lastBreakerReasons }
                if (shownReasons.isNotEmpty()) {
                    val boxShape = RoundedRectangle(14.dp)
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp)
                            .clip(boxShape)
                            .background(tones.amber.copy(alpha = 0.09f))
                            .border(0.75.dp, tones.amber.copy(alpha = 0.24f), boxShape)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        NText("后台自动重连已暂停", 13, bold = true, color = tones.amber)
                        shownReasons.forEach { (src, reason) ->
                            NText(
                                "${campusSourceDisplayName(src)}：${campusBreakerHint(reason)}",
                                12,
                                muted = true,
                            )
                        }
                        NText("请在本页账号入口手动重新验证一次，成功后将自动恢复同步。", 12, muted = true)
                    }
                }
            }

            AnimatedVisibility(
                visible = offerRule,
                enter = campusExpandEnter(reduced),
                exit = campusCollapseExit(reduced),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(top = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DirectRuleSnippetBox(copied = copied, onClick = triggerCopy)
                    if (copyFailed) {
                        NText("未能写入剪贴板，请手动输入上方规则", 12, color = c.danger)
                    }
                }
            }
        }

        CampusNetworkActionButtons(
            recheckLabel = if (snapshot.probing) "正在检测…" else "检测学校连接",
            compactRecheckLabel = if (snapshot.probing) "检测中…" else "重新检测",
            recheckEnabled = !snapshot.probing,
            onRecheck = onRecheck,
            offerRule = offerRule,
            copied = copied,
            onCopyRule = triggerCopy,
            offerWebVpn = offerWebVpn,
            onOpenWebVpn = onOpenWebVpn,
        )
    }
}

/**
 * Calm inline status label for campus-only intranet entrances (`power.stu.edu.cn`,
 * `192.168.48.49:8080/hpao/main`).
 */
@Composable
fun CampusIntranetHintLabel(
    snapshot: CampusNetworkSnapshot,
    modifier: Modifier = Modifier,
) {
    val c = LocalNativeColors.current
    val tones = currentNativeSemanticTones()
    val reduced = LocalLiquidGlassReducedMotion.current
    val probingUnknown = snapshot.probing && snapshot.environment == CampusEnvironment.UNKNOWN
    val targetTint = when {
        probingUnknown -> c.muted
        snapshot.isCampusDirect -> tones.leaf
        snapshot.isOffCampusDirect ||
            snapshot.isCaptivePortal ||
            snapshot.isProxyInterfered ||
            snapshot.environment == CampusEnvironment.LIMITED_OR_UNREACHABLE -> tones.amber
        else -> c.muted
    }
    val tint by animateColorAsState(
        targetValue = targetTint,
        animationSpec = if (reduced) snap() else NativeMotion.select(),
        label = "intranet-hint-tint",
    )
    val dotAlpha = rememberSubtlePulseAlpha(probingUnknown, reduced, "intranet-hint-probe")
    Row(
        modifier = modifier.animateContentSize(
            animationSpec = if (reduced) snap() else NativeMotion.expand(),
        ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier
                .size(7.dp)
                .graphicsLayer { alpha = dotAlpha }
                .clip(CircleShape)
                .background(tint),
        )
        NText(
            text = campusIntranetHintText(snapshot),
            size = 12,
            bold = !probingUnknown && (snapshot.isCampusDirect || snapshot.isOffCampusDirect || snapshot.isCaptivePortal),
            color = tint,
            maxLines = 2,
        )
    }
}

/** Compact calm cached-mode strip shown on Today when offline / captive portal / proxy interfered. */
@Composable
internal fun CampusCalmCachedStrip(
    snapshot: CampusNetworkSnapshot,
    lastSuccessMs: Long?,
    modifier: Modifier = Modifier,
    visible: Boolean = true,
    bottomPaddingDp: Int = 0,
    onOpenSettings: (() -> Unit)? = null,
) {
    val hint = if (visible) campusCalmCachedHint(snapshot, lastSuccessMs) else null
    var lastHint by remember { mutableStateOf<String?>(null) }
    if (hint != null) lastHint = hint
    val c = LocalNativeColors.current
    val tones = currentNativeSemanticTones()
    val reduced = LocalLiquidGlassReducedMotion.current
    val tint by animateColorAsState(
        targetValue = if (snapshot.isOffline) c.muted else tones.amber,
        animationSpec = if (reduced) snap() else NativeMotion.select(),
        label = "calm-strip-tint",
    )
    val shape = RoundedRectangle(16.dp)

    AnimatedVisibility(
        visible = hint != null,
        enter = campusExpandEnter(reduced),
        exit = campusCollapseExit(reduced),
        modifier = modifier,
    ) {
        val shownHint = hint ?: lastHint.orEmpty()
        if (shownHint.isNotEmpty()) {
            Box(Modifier.fillMaxWidth().padding(bottom = bottomPaddingDp.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (onOpenSettings != null) {
                                Modifier.nativeCardAction(onOpenSettings, shape = shape)
                            } else {
                                Modifier
                            },
                        )
                        .nativeGlassCard(16, elevated = false)
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(tint))
                    NText(shownHint, 12, muted = true, modifier = Modifier.weight(1f))
                    if (onOpenSettings != null) {
                        NativeIcon("chevron-right", c.muted, size = 15.dp)
                    }
                }
            }
        }
    }
}

@Composable
private fun DirectRuleSnippetBox(
    copied: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalNativeColors.current
    val tones = currentNativeSemanticTones()
    val reduced = LocalLiquidGlassReducedMotion.current
    val shape = RoundedRectangle(12.dp)
    val borderColor by animateColorAsState(
        targetValue = if (copied) tones.leaf.copy(alpha = 0.55f) else c.border,
        animationSpec = if (reduced) snap() else NativeMotion.select(),
        label = "direct-rule-border",
    )
    val bgColor by animateColorAsState(
        targetValue = if (copied) lerp(c.bg, tones.leaf, 0.08f) else c.bg.copy(alpha = 0.72f),
        animationSpec = if (reduced) snap() else NativeMotion.select(),
        label = "direct-rule-bg",
    )
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .nativeCardAction(
                onClick = onClick,
                haptic = NativeButtonHaptic.Submit,
                shape = shape,
            )
            .clip(shape)
            .background(bgColor)
            .border(0.75.dp, borderColor, shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BasicText(
            text = NativeStore.DIRECT_PROXY_RULE,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            style = nativeTextStyle(
                color = c.ink,
                sizeSp = 12.5f,
                lineHeightSp = 18f,
                weight = FontWeight.Medium,
            ).copy(fontFamily = FontFamily.Monospace),
        )
        AnimatedContent(
            targetState = copied,
            transitionSpec = {
                if (reduced) {
                    (EnterTransition.None togetherWith ExitTransition.None).using(null)
                } else {
                    (NativeMotion.fadeIn(160) togetherWith NativeMotion.fadeOut(110)).using(null)
                }
            },
            label = "direct-rule-cue",
        ) { isCopied ->
            if (isCopied) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    NativeIcon("check", tones.leaf, size = 14.dp, strokeWidth = 2.2f)
                    NText("已复制", 12, bold = true, color = tones.leaf, maxLines = 1, softWrap = false)
                }
            } else {
                NText("轻点复制", 12, muted = true, maxLines = 1, softWrap = false)
            }
        }
    }
}
