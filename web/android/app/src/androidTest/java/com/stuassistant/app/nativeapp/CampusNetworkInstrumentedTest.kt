package com.stuassistant.app.nativeapp

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.stuassistant.app.NativeActivity
import com.stuassistant.app.nativeapp.local.AndroidCampusRouteObserver
import com.stuassistant.app.nativeapp.local.CampusRouteChangedException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android runtime tests for route observation, lightweight JobScheduler catch-up, and clipboard copy. */
@RunWith(AndroidJUnit4::class)
class CampusNetworkInstrumentedTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        CampusSyncScheduler.cancel(context)
    }

    @After
    fun tearDown() {
        CampusSyncScheduler.cancel(context)
    }

    @Test
    fun routeObserverRevisionsIncreaseMonotonicallyAcrossLifecycleRecreation() {
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val firstObserver = AndroidCampusRouteObserver(context, scope1)
        val firstSnap = firstObserver.capture()
        assertTrue("Initial route revision must be positive", firstSnap.revision > 0L)
        val staleGuard = firstObserver.guardFor(firstSnap.revision)
        firstObserver.close()
        scope1.cancel()

        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val secondObserver = AndroidCampusRouteObserver(context, scope2)
        try {
            val secondSnap = secondObserver.capture()
            assertTrue(
                "Recreated observer revision (${secondSnap.revision}) must exceed prior (${firstSnap.revision})",
                secondSnap.revision > firstSnap.revision,
            )
            // Fresh guard succeeds on matching revision; mismatched revision aborts cleanly.
            secondObserver.guardFor(secondSnap.revision).invoke()
            try {
                secondObserver.guardFor(firstSnap.revision).invoke()
                fail("Expected CampusRouteChangedException for older revision")
            } catch (_: CampusRouteChangedException) {
                // Expected
            }
            // Prior guard also safely remains callable without crashing after close.
            runCatching { staleGuard.invoke() }
        } finally {
            secondObserver.close()
            scope2.cancel()
        }
    }

    @Test
    fun jobSchedulerSchedulesSingleNonPersistedJobOnlyWhenDeferredAndCancelsWhenEmpty() {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        assertNotNull("JobScheduler system service must exist", scheduler)

        // Empty deferred set schedules zero jobs.
        assertFalse(CampusSyncScheduler.scheduleIfDeferred(context, emptySet()))
        assertNull(scheduler!!.getPendingJob(CampusSyncScheduler.JOB_ID))

        // Unknown / non-syncable sources schedule zero jobs.
        assertFalse(CampusSyncScheduler.scheduleIfDeferred(context, setOf("public", "manual")))
        assertNull(scheduler.getPendingJob(CampusSyncScheduler.JOB_ID))

        // Deferred school sources schedule a single lightweight non-persisted job.
        assertTrue(CampusSyncScheduler.scheduleIfDeferred(context, setOf("jw", "mystu")))
        val pending = scheduler.getPendingJob(CampusSyncScheduler.JOB_ID)
        assertNotNull("Expected pending CampusSyncJobService job", pending)
        assertEquals(CampusSyncScheduler.JOB_ID, pending!!.id)
        assertEquals(CampusSyncJobService::class.java.name, pending.service.className)
        assertFalse("Catch-up job must never be persisted across reboot", pending.isPersisted)
        @Suppress("DEPRECATION")
        assertEquals(JobInfo.NETWORK_TYPE_ANY, pending.networkType)
        assertEquals(CampusSyncScheduler.MIN_LATENCY_MS, pending.minLatencyMillis)
        assertEquals(CampusSyncScheduler.OVERRIDE_DEADLINE_MS, pending.maxExecutionDelayMillis)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            assertTrue("Catch-up job should require battery-not-low on API 26+", pending.isRequireBatteryNotLow)
        }

        // Scheduling again while pending is idempotent and keeps a single job.
        assertTrue(CampusSyncScheduler.scheduleIfDeferred(context, setOf("med")))
        val stillPending = scheduler.getPendingJob(CampusSyncScheduler.JOB_ID)
        assertNotNull(stillPending)
        assertEquals(CampusSyncScheduler.JOB_ID, stillPending!!.id)

        // Clearing deferred sources cancels the job immediately so zero background jobs linger.
        assertFalse(CampusSyncScheduler.scheduleIfDeferred(context, emptySet()))
        assertNull(scheduler.getPendingJob(CampusSyncScheduler.JOB_ID))
    }

    @Test
    fun copyDirectProxyRuleWritesExactSplitTunnelRuleToSystemClipboard() {
        val intent = Intent(context, NativeActivity::class.java).putExtra("preview", true)
        ActivityScenario.launch<NativeActivity>(intent).use { scenario ->
            val copiedText = AtomicReference<String?>(null)
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline && copiedText.get() == null) {
                val latch = CountDownLatch(1)
                scenario.onActivity { activity ->
                    if (activity.hasWindowFocus()) {
                        assertTrue("Expected clipboard copy to succeed", copyDirectProxyRuleToClipboard(activity))
                        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = clipboard.primaryClip
                        if (clip != null && clip.itemCount > 0) {
                            copiedText.set(clip.getItemAt(0).text?.toString())
                        }
                    }
                    latch.countDown()
                }
                latch.await(2, TimeUnit.SECONDS)
                if (copiedText.get() == null) Thread.sleep(100)
            }
            assertEquals(NativeStore.DIRECT_PROXY_RULE, copiedText.get())
        }
    }
}
