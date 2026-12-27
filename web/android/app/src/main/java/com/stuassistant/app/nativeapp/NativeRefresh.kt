package com.stuassistant.app.nativeapp

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.preferredFrameRate
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

// Only rates the display reports as seamless alternatives to the current mode qualify.
// Do not request a resolution change or pin a fixed rate on an adaptive panel.
internal fun seamlessRefreshHint(current: Float, alternatives: FloatArray): Float {
    if (!current.isFinite() || current <= 0f || alternatives.isEmpty()) return 0f
    var fastest = current
    var hasAlternative = false
    for (rate in alternatives) {
        if (!rate.isFinite() || rate <= 0f || kotlin.math.abs(rate - current) < 1f) continue
        hasAlternative = true
        fastest = maxOf(fastest, rate)
    }
    return if (hasAlternative && fastest > 61f) fastest else 0f
}

internal fun canRequestHighRate(foreground: Boolean, reduced: Boolean, saving: Boolean, heatLimited: Boolean) =
    foreground && !reduced && !saving && !heatLimited

/** One timer per burst, including inertial scroll after the finger leaves the screen. */
internal class InteractionWindow {
    private var until = 0L
    fun pulse(now: Long) { until = now + 460L }
    fun remaining(now: Long): Long = (until - now).coerceAtLeast(0L)
    fun clear() { until = 0L }
}

internal val LocalNativeInteraction = staticCompositionLocalOf<State<Boolean>?> { null }
private val LocalRateAllowed = compositionLocalOf { true }

@Composable
internal fun Modifier.motionFrameRate(moving: Boolean): Modifier =
    preferredFrameRate(if (moving && LocalRateAllowed.current) FrameRateCategory.High else FrameRateCategory.Default)

private class RefreshSession(activity: Activity) : NestedScrollConnection, Runnable {
    private val window = activity.window
    private val decor = window.decorView
    private val deadline = InteractionWindow()
    val active = mutableStateOf(false)
    private var ownedRate = 0f
    private var foreground = false
    private var allowed = false

    fun configure(visible: Boolean, value: Boolean) {
        foreground = visible
        if (!visible) stop()
        if (allowed == value) return
        allowed = value
        updateWindowHint(value && active.value)
    }

    fun pulse() {
        if (!foreground) return
        deadline.pulse(SystemClock.uptimeMillis())
        if (active.value) return
        active.value = true
        if (allowed) updateWindowHint(true)
        decor.postDelayed(this, deadline.remaining(SystemClock.uptimeMillis()))
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (consumed != Offset.Zero) pulse()
        return Offset.Zero
    }

    override fun run() {
        val remaining = deadline.remaining(SystemClock.uptimeMillis())
        if (remaining > 0) decor.postDelayed(this, remaining) else stop()
    }

    fun stop() {
        decor.removeCallbacks(this)
        deadline.clear()
        active.value = false
        updateWindowHint(false)
    }

    private fun updateWindowHint(enable: Boolean) {
        // Android 15+ uses Compose's high category vote. Before Android 12 there is no
        // public list of seamless alternatives, so let the platform handle touch boost.
        if (Build.VERSION.SDK_INT < 31 || Build.VERSION.SDK_INT >= 35) return
        if (!enable && ownedRate == 0f) return
        val attrs = window.attributes
        if (enable) {
            if (attrs.preferredDisplayModeId != 0 || attrs.preferredRefreshRate != 0f) return
            val mode = decor.display?.mode ?: return
            val hint = seamlessRefreshHint(mode.refreshRate, mode.alternativeRefreshRates)
            if (hint == 0f) return
            ownedRate = hint
            attrs.preferredRefreshRate = hint
        } else {
            val previous = ownedRate
            ownedRate = 0f
            if (attrs.preferredRefreshRate != previous) return
            attrs.preferredRefreshRate = 0f
        }
        window.attributes = attrs
    }
}

/** Host the changing vote separately so a swipe never recomposes the page tree. */
@Composable
internal fun NativeRefreshHost(activity: Activity, reduced: Boolean, content: @Composable () -> Unit) {
    val session = remember(activity) { RefreshSession(activity) }
    val power = remember(activity) { activity.getSystemService(PowerManager::class.java) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val focused = LocalWindowInfo.current.isWindowFocused
    var resumed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(power?.isPowerSaveMode == true) }
    var heatLimited by remember { mutableStateOf(false) }
    DisposableEffect(lifecycle, session) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    saving = power?.isPowerSaveMode == true
                    resumed = true
                }
                Lifecycle.Event.ON_PAUSE -> {
                    resumed = false
                    session.configure(false, false)
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); session.stop() }
    }
    if (resumed && power != null) {
        DisposableEffect(power) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    saving = power.isPowerSaveMode
                }
            }
            ContextCompat.registerReceiver(activity, receiver,
                IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
            onDispose { activity.unregisterReceiver(receiver) }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            DisposableEffect(power) {
                val listener = PowerManager.OnThermalStatusChangedListener {
                    heatLimited = it >= PowerManager.THERMAL_STATUS_MODERATE
                }
                // Some OEM builds have no usable thermal service.
                val registered = runCatching {
                    heatLimited = power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
                    power.addThermalStatusListener(listener)
                }.isSuccess
                onDispose { if (registered) runCatching { power.removeThermalStatusListener(listener) } }
            }
        }
    }
    val allowed = canRequestHighRate(resumed && focused, reduced, saving, heatLimited)
    SideEffect {
        session.configure(resumed && focused, allowed)
    }
    CompositionLocalProvider(LocalNativeInteraction provides session.active, LocalRateAllowed provides allowed) {
        Box(Modifier.fillMaxSize()
            .motionFrameRate(session.active.value)
            .nestedScroll(session)
            .pointerInput(session) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.type == PointerEventType.Press || event.type == PointerEventType.Release ||
                            (event.type == PointerEventType.Move && event.changes.any { it.pressed })
                        ) session.pulse()
                    }
                }
            }
        ) { content() }
    }
}
