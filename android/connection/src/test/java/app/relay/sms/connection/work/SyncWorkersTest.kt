package app.relay.sms.connection.work

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import androidx.work.testing.TestWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import app.relay.sms.connection.FakeSyncRunner
import app.relay.sms.connection.FakeSyncServices
import app.relay.sms.connection.sync.SyncResult
import app.relay.sms.connection.sync.SyncTrigger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.work.ListenableWorker

/**
 * M4 Task 3: one [SyncWorker] class serves periodic pull, expedited sync and
 * uplink retry (the engine drains uplink on every run). Result mapping:
 * Ok -> success, Revoked -> failure (no retry loop), Failed/throw -> retry.
 * Workers never throw out of doWork.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncWorkersTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    private fun buildWorker(fake: SyncServices?, trigger: SyncTrigger? = null): SyncWorker {
        val builder = TestWorkerBuilder.from(context, SyncWorker::class.java)
        if (trigger != null) builder.setInputData(SyncWorker.triggerData(trigger))
        val worker = builder.build()
        worker.servicesProvider = { fake }
        return worker
    }

    private fun uniqueInfos(name: String): List<WorkInfo> =
        WorkManager.getInstance(context)
            .getWorkInfos(WorkQuery.fromUniqueWorkNames(name))
            .get()

    @Test
    fun expeditedWorker_okMapsToSuccessAndRecordsTrigger() {
        val fake = FakeSyncServices(FakeSyncRunner(SyncResult.Ok(claimed = 2, sent = 1, uploaded = 0, reported = 0)))
        val worker = buildWorker(fake, SyncTrigger.WORK_EXPEDITED)

        val result = runBlocking { worker.doWork() }

        assertTrue(result is ListenableWorker.Result.Success)
        assertEquals(listOf(SyncTrigger.WORK_EXPEDITED), fake.runner.triggers.toList())
    }

    @Test
    fun periodicWorker_okMapsToSuccessAndRecordsTrigger() {
        val fake = FakeSyncServices(FakeSyncRunner(SyncResult.Ok(0, 0, 0, 0)))
        val worker = buildWorker(fake, SyncTrigger.WORK_PERIODIC)

        val result = runBlocking { worker.doWork() }

        assertTrue(result is ListenableWorker.Result.Success)
        assertEquals(listOf(SyncTrigger.WORK_PERIODIC), fake.runner.triggers.toList())
    }

    @Test
    fun worker_revokedMapsToFailureAndMarksRevoked() {
        val fake = FakeSyncServices(FakeSyncRunner(SyncResult.Revoked))
        val worker = buildWorker(fake, SyncTrigger.WORK_EXPEDITED)

        val result = runBlocking { worker.doWork() }

        assertTrue(result is ListenableWorker.Result.Failure)
        assertTrue(fake.revokedState.value)
        assertTrue(fake.markRevokedCalls >= 1)
        assertEquals(
            "worker Revoked must go through the central revoke handler",
            1, fake.onCredentialRevokedCalls,
        )
    }

    @Test
    fun worker_failedMapsToRetry() {
        val fake = FakeSyncServices(FakeSyncRunner(SyncResult.Failed("http_500")))
        val worker = buildWorker(fake, SyncTrigger.BOOT)

        val result = runBlocking { worker.doWork() }

        assertTrue(result is ListenableWorker.Result.Retry)
    }

    @Test
    fun worker_runnerThrows_retriesAndNeverThrows() {
        val fake = FakeSyncServices(FakeSyncRunner(error = RuntimeException("boom")))
        val worker = buildWorker(fake, SyncTrigger.WORK_EXPEDITED)

        val result = runBlocking { worker.doWork() } // must not throw

        assertTrue(result is ListenableWorker.Result.Retry)
    }

    @Test
    fun worker_missingServices_failure() {
        val worker = buildWorker(null, SyncTrigger.WORK_EXPEDITED)

        val result = runBlocking { worker.doWork() }

        assertTrue(result is ListenableWorker.Result.Failure)
    }

    @Test
    fun worker_missingTrigger_defaultsToExpedited() {
        val fake = FakeSyncServices()
        val worker = buildWorker(fake, trigger = null)

        val result = runBlocking { worker.doWork() }

        assertTrue(result is ListenableWorker.Result.Success)
        assertEquals(listOf(SyncTrigger.WORK_EXPEDITED), fake.runner.triggers.toList())
    }

    @Test
    fun periodicPull_uniqueKeepSecondEnqueueNoDuplicate() {
        WorkScheduler.enqueuePeriodicPull(context)
        WorkScheduler.enqueuePeriodicPull(context)

        val infos = uniqueInfos(WorkScheduler.PERIODIC_NAME)

        assertEquals(1, infos.size)
        assertEquals("relay-periodic-pull", WorkScheduler.PERIODIC_NAME)
    }

    @Test
    fun expedited_uniqueKeepPerTrigger() {
        WorkScheduler.enqueueExpedited(context, SyncTrigger.BOOT)
        WorkScheduler.enqueueExpedited(context, SyncTrigger.BOOT)
        WorkScheduler.enqueueExpedited(context, SyncTrigger.WORK_EXPEDITED)

        assertEquals(1, uniqueInfos(WorkScheduler.expeditedName(SyncTrigger.BOOT)).size)
        assertEquals(1, uniqueInfos(WorkScheduler.expeditedName(SyncTrigger.WORK_EXPEDITED)).size)
    }

    @Test
    fun cancelAll_cancelsPeriodicAndExpedited() {
        WorkScheduler.enqueuePeriodicPull(context)
        WorkScheduler.enqueueExpedited(context, SyncTrigger.BOOT)

        WorkScheduler.cancelAll(context)

        // Cancellation is applied asynchronously by WorkManager; poll briefly.
        val deadline = System.currentTimeMillis() + 5_000
        var allCancelled = false
        while (System.currentTimeMillis() < deadline && !allCancelled) {
            val infos = uniqueInfos(WorkScheduler.PERIODIC_NAME) +
                uniqueInfos(WorkScheduler.expeditedName(SyncTrigger.BOOT))
            allCancelled = infos.isNotEmpty() && infos.all { it.state == WorkInfo.State.CANCELLED }
            if (!allCancelled) Thread.sleep(50)
        }
        assertTrue("expected all relay work cancelled", allCancelled)
    }
}
