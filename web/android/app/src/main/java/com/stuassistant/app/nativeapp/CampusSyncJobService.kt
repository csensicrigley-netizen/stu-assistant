package com.stuassistant.app.nativeapp

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Built-in Android [JobScheduler] coordinator for lightweight, one-shot opportunistic catch-up.
 *
 * Uses zero external libraries, zero `WAKE_LOCK`, zero `RECEIVE_BOOT_COMPLETED` (`setPersisted(false)`),
 * and zero foreground services. Cancels immediately when [deferredSources] is empty so no background
 * job remains scheduled while local data is up-to-date.
 */
object CampusSyncScheduler {
    const val JOB_ID: Int = 0x53545501
    const val MIN_LATENCY_MS: Long = 2 * 60_000L
    const val OVERRIDE_DEADLINE_MS: Long = 4 * 3600_000L
    const val INITIAL_BACKOFF_MS: Long = 15 * 60_000L
    const val WALL_CLOCK_CAP_MS: Long = 30_000L

    /** Returns true during the STU main-campus JW overnight maintenance window (`00:00..05:59` CST). */
    fun isJwNightWindow(nowMs: Long = AcademicClock.nowMillis()): Boolean {
        val hour = Instant.ofEpochMilli(nowMs).atZone(AcademicClock.zone).hour
        return hour in 0..5
    }

    /** Filters deferred sources eligible for silent background catch-up at [nowMs]. */
    fun filterSourcesForBackgroundCatchUp(
        deferredSources: Set<String>,
        nowMs: Long = AcademicClock.nowMillis(),
    ): Set<String> {
        val night = isJwNightWindow(nowMs)
        return deferredSources
            .mapNotNull { CampusDeferredSyncStore.normalize(it) }
            .filter { src -> !(night && src == "jw") }
            .toCollection(linkedSetOf())
    }

    /**
     * Schedules a single non-persisted catch-up job when [deferredSources] is non-empty, or cancels
     * any pending job when everything is already up-to-date.
     */
    fun scheduleIfDeferred(context: Context, deferredSources: Set<String>): Boolean {
        val normalized = deferredSources.mapNotNull { CampusDeferredSyncStore.normalize(it) }.toSet()
        if (normalized.isEmpty()) {
            cancel(context)
            return false
        }
        val app = context.applicationContext
        val scheduler = try {
            app.getSystemService(JobScheduler::class.java)
        } catch (_: RuntimeException) {
            null
        } ?: return false

        return try {
            if (scheduler.getPendingJob(JOB_ID) != null) {
                return true
            }
            val builder = JobInfo.Builder(
                JOB_ID,
                ComponentName(app, CampusSyncJobService::class.java),
            )
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency(MIN_LATENCY_MS)
                .setOverrideDeadline(OVERRIDE_DEADLINE_MS)
                .setBackoffCriteria(INITIAL_BACKOFF_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .setPersisted(false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setRequiresBatteryNotLow(true)
            }
            scheduler.schedule(builder.build()) == JobScheduler.RESULT_SUCCESS
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    /** Cancels any pending opportunistic catch-up job. */
    fun cancel(context: Context) {
        val app = context.applicationContext
        try {
            app.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        } catch (_: SecurityException) {
            // Probe builds strip CampusSyncJobService; ignore safely.
        } catch (_: RuntimeException) {
            // Best-effort cancel.
        }
    }
}

/**
 * Non-exported, zero-notification `JobService` running bounded silent catch-up when deferred campus
 * sources are waiting for a usable network.
 */
class CampusSyncJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobLock = Any()

    @Volatile
    private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val previous = synchronized(jobLock) {
            activeJob.also { activeJob = null }
        }
        previous?.cancel()

        var currentJob: Job? = null
        currentJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                withTimeoutOrNull(CampusSyncScheduler.WALL_CLOCK_CAP_MS) {
                    NativeStore.runBackgroundCatchUp(applicationContext)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Silent opportunistic catch-up never crashes or emits notifications.
            } finally {
                val stillCurrent = synchronized(jobLock) {
                    if (activeJob === currentJob) {
                        activeJob = null
                        true
                    } else {
                        false
                    }
                }
                if (stillCurrent) {
                    jobFinished(params, false)
                }
            }
        }
        synchronized(jobLock) {
            activeJob = currentJob
        }
        currentJob.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val toCancel = synchronized(jobLock) {
            activeJob.also { activeJob = null }
        }
        toCancel?.cancel()
        // Never aggressively reschedule; next foreground visit or app backgrounding schedules if needed.
        return false
    }

    override fun onDestroy() {
        val toCancel = synchronized(jobLock) {
            activeJob.also { activeJob = null }
        }
        toCancel?.cancel()
        scope.cancel()
        super.onDestroy()
    }
}
