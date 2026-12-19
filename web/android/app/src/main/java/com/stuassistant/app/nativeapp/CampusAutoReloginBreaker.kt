package com.stuassistant.app.nativeapp

import com.stuassistant.app.nativeapp.local.CampusFailureKind
import com.stuassistant.app.nativeapp.local.CampusRouteSnapshot
import com.stuassistant.app.nativeapp.local.CampusTransport
import java.util.UUID
import org.json.JSONObject

/** Persistence abstraction so [CampusAutoReloginBreaker] is testable on pure JVM without Keystore. */
internal interface CampusJsonPersistence {
    fun read(): JSONObject?
    fun write(value: JSONObject)
    fun remove()
}

/** [NativeSecureStorage]-backed persistence storing circuit metadata only (zero credentials). */
internal class SecureStorageJsonPersistence(
    private val secure: NativeSecureStorage,
    private val key: String,
) : CampusJsonPersistence {
    override fun read(): JSONObject? = runCatching { secure.read(key) }.getOrNull()
    override fun write(value: JSONObject) {
        runCatching { secure.write(key, value) }
    }
    override fun remove() {
        runCatching { secure.remove(key) }
    }
}

/**
 * Per-source auto-relogin circuit breaker protecting campus CAS accounts against lockouts.
 *
 * Guarantees:
 * - Persists ONLY circuit metadata (open flag, reason, revision/failure counters) via [persistence];
 *   never stores passwords, tokens, or cookies.
 * - Immediately trips **OPEN** on [CampusFailureKind.tripsAutoReloginBreaker] (`LOGIN_REJECTED`,
 *   `INTERACTION_REQUIRED`, `AUTH_OUTCOME_UNKNOWN`, `SCHEMA_CHANGED`, `UNSAFE_ROUTE`) or
 *   `identity_mismatch` / `authentication_identity_mismatch`, blocking all auto-relogin until
 *   explicit manual login or credential update.
 * - Enforces at most [MAX_ATTEMPTS_PER_REVISION] (1) auto-relogin attempt per `routeRevision`,
 *   and pauses after [MAX_CONSECUTIVE_FAILURES] (2) consecutive transport/other relogin failures
 *   until cooldown expires on a new route or manual login succeeds.
 * - Always blocks auto-relogin when the route is `OFFLINE`, `blocked`, `captivePortal`, or
 *   `fakeIpSuspected`.
 */
internal class CampusAutoReloginBreaker(
    private val persistence: CampusJsonPersistence,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val consecutivePauseMs: Long = DEFAULT_CONSECUTIVE_PAUSE_MS,
    private val processEpoch: String = CURRENT_PROCESS_EPOCH,
) {
    enum class BlockReason {
        NONE,
        CIRCUIT_OPEN,
        OFFLINE,
        ROUTE_BLOCKED,
        CAPTIVE_PORTAL,
        FAKE_IP_SUSPECTED,
        REVISION_BUDGET_EXHAUSTED,
        CONSECUTIVE_FAILURE_BUDGET_EXHAUSTED,
    }

    data class Decision(
        val allowed: Boolean,
        val blockReason: BlockReason = BlockReason.NONE,
        val detail: String = "",
    )

    data class SourceCircuitState(
        val open: Boolean = false,
        val openReason: String = "",
        val lastAttemptRevision: Long = -1L,
        val attemptsOnRevision: Int = 0,
        val consecutiveFailures: Int = 0,
        val lastFailureKind: String = "",
        val pausedAtMs: Long = 0L,
        val updatedAtMs: Long = 0L,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("open", open)
            .put("openReason", openReason)
            .put("lastAttemptRevision", lastAttemptRevision)
            .put("attemptsOnRevision", attemptsOnRevision)
            .put("consecutiveFailures", consecutiveFailures)
            .put("lastFailureKind", lastFailureKind)
            .put("pausedAtMs", pausedAtMs)
            .put("updatedAtMs", updatedAtMs)

        companion object {
            fun fromJson(obj: JSONObject?): SourceCircuitState {
                if (obj == null) return SourceCircuitState()
                return SourceCircuitState(
                    open = obj.optBoolean("open", false),
                    openReason = obj.optString("openReason", ""),
                    lastAttemptRevision = obj.optLong("lastAttemptRevision", -1L),
                    attemptsOnRevision = obj.optInt("attemptsOnRevision", 0).coerceAtLeast(0),
                    consecutiveFailures = obj.optInt("consecutiveFailures", 0).coerceAtLeast(0),
                    lastFailureKind = obj.optString("lastFailureKind", ""),
                    pausedAtMs = obj.optLong("pausedAtMs", 0L).coerceAtLeast(0L),
                    updatedAtMs = obj.optLong("updatedAtMs", 0L).coerceAtLeast(0L),
                )
            }
        }
    }

    private val lock = Any()
    private val circuits = linkedMapOf<String, SourceCircuitState>()

    init {
        loadFromPersistenceLocked()
    }

    fun stateOf(source: String): SourceCircuitState = synchronized(lock) {
        circuits[normalizeSource(source)] ?: SourceCircuitState()
    }

    /** Returns map of `source -> calm reason` for all sources currently tripped OPEN. */
    fun openReasons(): Map<String, String> = synchronized(lock) {
        circuits.entries
            .filter { it.value.open }
            .associate { (src, st) ->
                src to st.openReason.ifBlank { DEFAULT_OPEN_REASON }
            }
    }

    fun isOpen(source: String): Boolean = synchronized(lock) {
        circuits[normalizeSource(source)]?.open == true
    }

    /** Checks whether automatic password-based relogin may run for [source] on [route]. */
    fun canAttempt(
        source: String,
        route: CampusRouteSnapshot,
        fakeIpSuspected: Boolean = false,
        coreReachableOnRoute: Boolean = false,
    ): Decision = synchronized(lock) {
        val key = normalizeSource(source)
        val current = circuits[key] ?: SourceCircuitState()

        if (current.open) {
            return@synchronized Decision(
                allowed = false,
                blockReason = BlockReason.CIRCUIT_OPEN,
                detail = current.openReason.ifBlank { DEFAULT_OPEN_REASON },
            )
        }
        if (route.transport == CampusTransport.OFFLINE) {
            return@synchronized Decision(
                allowed = false,
                blockReason = BlockReason.OFFLINE,
                detail = "当前未联网，已暂停自动重连。",
            )
        }
        if (route.blocked) {
            return@synchronized Decision(
                allowed = false,
                blockReason = BlockReason.ROUTE_BLOCKED,
                detail = "当前系统网络受限，已暂停自动重连。",
            )
        }
        if (route.captivePortal) {
            return@synchronized Decision(
                allowed = false,
                blockReason = BlockReason.CAPTIVE_PORTAL,
                detail = "当前网络需先完成校园网认证，已暂停自动重连。",
            )
        }
        if (fakeIpSuspected && !coreReachableOnRoute) {
            return@synchronized Decision(
                allowed = false,
                blockReason = BlockReason.FAKE_IP_SUSPECTED,
                detail = "检测到代理虚拟地址干扰，已暂停自动重连。",
            )
        }
        if (current.lastAttemptRevision == route.revision &&
            current.attemptsOnRevision >= MAX_ATTEMPTS_PER_REVISION
        ) {
            return@synchronized Decision(
                allowed = false,
                blockReason = BlockReason.REVISION_BUDGET_EXHAUSTED,
                detail = "当前网络下已尝试过一次自动重连，切换网络后会自动重试。",
            )
        }
        if (current.consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            val now = clockMs()
            val pausedExpired = current.pausedAtMs > 0L && (now - current.pausedAtMs) >= consecutivePauseMs
            val onNewRoute = route.revision != current.lastAttemptRevision
            if (!pausedExpired || !onNewRoute) {
                return@synchronized Decision(
                    allowed = false,
                    blockReason = BlockReason.CONSECUTIVE_FAILURE_BUDGET_EXHAUSTED,
                    detail = "连续自动重连未成功，为保护校园账号已暂停自动尝试，可稍后切换网络或手动重连。",
                )
            }
        }
        Decision(allowed = true)
    }

    /** Records that an automatic relogin attempt is starting on [routeRevision]. */
    fun recordAttempt(source: String, routeRevision: Long) = synchronized(lock) {
        val key = normalizeSource(source)
        val prev = circuits[key] ?: SourceCircuitState()
        val sameRevision = prev.lastAttemptRevision == routeRevision
        val next = prev.copy(
            lastAttemptRevision = routeRevision,
            attemptsOnRevision = if (sameRevision) prev.attemptsOnRevision + 1 else 1,
            updatedAtMs = clockMs(),
        )
        circuits[key] = next
        saveToPersistenceLocked()
    }

    /**
     * Records a failed automatic relogin attempt.
     *
     * Never call this for [com.stuassistant.app.nativeapp.local.CampusRouteChangedException]
     * or coroutine cancellation.
     */
    fun recordFailure(
        source: String,
        routeRevision: Long,
        failureKind: CampusFailureKind,
        errorCode: String = "",
    ): SourceCircuitState = synchronized(lock) {
        val key = normalizeSource(source)
        val prev = circuits[key] ?: SourceCircuitState()
        val now = clockMs()
        val tripOpen = shouldTripOpen(failureKind, errorCode)
        val sameRevision = prev.lastAttemptRevision == routeRevision
        val nextAttempts = if (sameRevision) {
            maxOf(prev.attemptsOnRevision, 1)
        } else {
            1
        }
        val nextConsecutive = prev.consecutiveFailures + 1
        val pausedAt = if (!tripOpen && nextConsecutive >= MAX_CONSECUTIVE_FAILURES) {
            now
        } else {
            prev.pausedAtMs
        }
        val next = prev.copy(
            open = prev.open || tripOpen,
            openReason = if (tripOpen) {
                reasonForTrip(failureKind, errorCode)
            } else {
                prev.openReason
            },
            lastAttemptRevision = routeRevision,
            attemptsOnRevision = nextAttempts,
            consecutiveFailures = nextConsecutive,
            lastFailureKind = failureKind.name,
            pausedAtMs = pausedAt,
            updatedAtMs = now,
        )
        circuits[key] = next
        saveToPersistenceLocked()
        next
    }

    /** Clears circuit state after a successful login or authenticated sync for [source]. */
    fun recordSuccess(source: String) = synchronized(lock) {
        val key = normalizeSource(source)
        if (circuits.remove(key) != null) {
            saveToPersistenceLocked()
        }
    }

    /** Explicitly resets circuit state when the user completes manual login or updates credentials. */
    fun resetOnManualLogin(source: String) = recordSuccess(source)

    /** Clears all persisted circuit records (e.g. credential wipe, password update, or full reset). */
    fun resetAll() = synchronized(lock) {
        circuits.clear()
        persistence.remove()
    }

    /** Reloads in-memory circuit state from persistence (e.g. after background catch-up wrote disk). */
    fun reloadFromPersistence() = synchronized(lock) {
        circuits.clear()
        loadFromPersistenceLocked()
    }

    private fun loadFromPersistenceLocked() {
        val stored = persistence.read() ?: return
        val savedEpoch = stored.optString("processEpoch", "")
        val sameProcess = savedEpoch.isNotEmpty() && savedEpoch == processEpoch
        val entries = stored.optJSONObject("sources") ?: return
        val keys = entries.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val normalized = normalizeSource(key)
            if (normalized.isEmpty()) continue
            val parsed = SourceCircuitState.fromJson(entries.optJSONObject(key))
            // Route revisions are process-local monotonic counters; drop per-revision attempt
            // counters across process restarts while preserving open/failure/pause protection.
            circuits[normalized] = if (sameProcess) {
                parsed
            } else {
                parsed.copy(
                    lastAttemptRevision = -1L,
                    attemptsOnRevision = 0,
                )
            }
        }
    }

    private fun saveToPersistenceLocked() {
        if (circuits.isEmpty()) {
            persistence.remove()
            return
        }
        val sourcesObj = JSONObject()
        for ((key, value) in circuits) {
            sourcesObj.put(key, value.toJson())
        }
        persistence.write(
            JSONObject()
                .put("version", SCHEMA_VERSION)
                .put("processEpoch", processEpoch)
                .put("sources", sourcesObj),
        )
    }

    companion object {
        const val STORAGE_KEY = "local:relogin_breaker"
        const val MAX_ATTEMPTS_PER_REVISION = 1
        const val MAX_CONSECUTIVE_FAILURES = 2
        const val DEFAULT_CONSECUTIVE_PAUSE_MS = 30 * 60_000L
        private const val SCHEMA_VERSION = 1
        private const val DEFAULT_OPEN_REASON = "自动重连已暂停，请手动重新连接。"
        internal val CURRENT_PROCESS_EPOCH: String = UUID.randomUUID().toString()

        internal fun normalizeSource(source: String): String = when (source.trim().lowercase()) {
            "med_jw" -> "med"
            else -> source.trim().lowercase()
        }

        internal fun shouldTripOpen(failureKind: CampusFailureKind, errorCode: String = ""): Boolean {
            if (failureKind.tripsAutoReloginBreaker) return true
            val normalizedCode = errorCode.trim().lowercase()
            return normalizedCode == "identity_mismatch" ||
                normalizedCode == "authentication_identity_mismatch"
        }

        internal fun reasonForTrip(failureKind: CampusFailureKind, errorCode: String = ""): String {
            val normalizedCode = errorCode.trim().lowercase()
            if (normalizedCode == "identity_mismatch" ||
                normalizedCode == "authentication_identity_mismatch"
            ) {
                return "学校返回的账号身份与已绑定学号不一致，已暂停自动重连，请手动重新连接。"
            }
            return when (failureKind) {
                CampusFailureKind.LOGIN_REJECTED ->
                    "学校拒绝了自动登录（可能密码已修改或触发限制），已暂停自动重连，请手动重新连接。"
                CampusFailureKind.INTERACTION_REQUIRED ->
                    "学校统一认证要求验证码或动态口令，无法后台自动重连，请手动重新连接。"
                CampusFailureKind.AUTH_OUTCOME_UNKNOWN ->
                    "上次自动登录结果未能确认，为避免重复提交密码已暂停自动重连，请手动重新连接。"
                CampusFailureKind.SCHEMA_CHANGED ->
                    "学校登录页面结构发生变化，已暂停自动重连，请手动重新连接。"
                CampusFailureKind.UNSAFE_ROUTE ->
                    "检测到异常跳转或连接校验未通过，已暂停自动重连，请确认网络后手动重新连接。"
                else -> DEFAULT_OPEN_REASON
            }
        }
    }
}

/** Persists the set of local school sources waiting for opportunistic catch-up sync. */
internal class CampusDeferredSyncStore(
    private val persistence: CampusJsonPersistence,
) {
    private val lock = Any()
    private var cached: LinkedHashSet<String>? = null

    fun read(): Set<String> = synchronized(lock) {
        ensureLoadedLocked().toSet()
    }

    fun add(source: String): Set<String> = synchronized(lock) {
        val canonical = normalize(source) ?: return@synchronized ensureLoadedLocked().toSet()
        val set = ensureLoadedLocked()
        if (set.add(canonical)) persistLocked(set)
        set.toSet()
    }

    fun addAll(sources: Collection<String>): Set<String> = synchronized(lock) {
        val set = ensureLoadedLocked()
        var changed = false
        for (src in sources) {
            val canonical = normalize(src) ?: continue
            if (set.add(canonical)) changed = true
        }
        if (changed) persistLocked(set)
        set.toSet()
    }

    fun remove(source: String): Set<String> = synchronized(lock) {
        val canonical = normalize(source) ?: return@synchronized ensureLoadedLocked().toSet()
        val set = ensureLoadedLocked()
        if (set.remove(canonical)) persistLocked(set)
        set.toSet()
    }

    fun clear(): Set<String> = synchronized(lock) {
        val set = ensureLoadedLocked()
        set.clear()
        persistence.remove()
        emptySet()
    }

    /** Discards cached set and reloads latest deferred sources from persistence. */
    fun reloadFromPersistence(): Set<String> = synchronized(lock) {
        cached = null
        ensureLoadedLocked().toSet()
    }

    private fun ensureLoadedLocked(): LinkedHashSet<String> {
        cached?.let { return it }
        val loaded = linkedSetOf<String>()
        val raw = persistence.read()
        val arr = raw?.optJSONArray("sources")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                normalize(arr.optString(i))?.let { loaded.add(it) }
            }
        }
        cached = loaded
        return loaded
    }

    private fun persistLocked(set: Set<String>) {
        if (set.isEmpty()) {
            persistence.remove()
            return
        }
        val arr = org.json.JSONArray()
        set.forEach { arr.put(it) }
        persistence.write(JSONObject().put("version", 1).put("sources", arr))
    }

    companion object {
        const val STORAGE_KEY = "local:deferred_sync"
        val SYNCABLE_SOURCES: Set<String> = setOf("jw", "mystu", "med")

        internal fun normalize(source: String): String? {
            val clean = when (source.trim().lowercase()) {
                "med_jw" -> "med"
                else -> source.trim().lowercase()
            }
            return clean.takeIf { it in SYNCABLE_SOURCES }
        }
    }
}
