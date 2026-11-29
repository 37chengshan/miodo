package dev.pocketagent.agent

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * LANE A · A2: the foreground service must prove that it entered the foreground, or return the
 * platform's refusal before a task starts planning.
 *
 * Red-before: the old [AgentRunService.start] caught every Throwable and returned Unit. A background
 * start was logged and then silently ignored, so the first model call ran without the process being
 * protected.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentRunServiceTest {

    private val application: Application get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        AgentRunService.resetForTest()
    }

    @Test
    fun platformRejectionIsReturnedAndCanBeReportedBeforePlanning() {
        val rejecting = object : ContextWrapper(application) {
            override fun startForegroundService(service: Intent): ComponentName {
                throw SecurityException("background start not allowed")
            }
        }

        val result = AgentRunService.start(rejecting)

        assertTrue("a rejected start must not look accepted", result is AgentRunService.StartResult.Rejected)
        result as AgentRunService.StartResult.Rejected
        assertTrue("the reason must name the exception", result.reason.contains("SecurityException"))
        assertEquals(AgentRunService.State.Failed, AgentRunService.state)
        assertTrue(AgentRunService.failureReason.orEmpty().contains("background start not allowed"))
    }

    @Test
    fun startAndAwaitReturnsARejectionWithoutWaiting() = runBlocking {
        val rejecting = object : ContextWrapper(application) {
            override fun startForegroundService(service: Intent): ComponentName {
                throw SecurityException("background start not allowed")
            }
        }

        val result = AgentRunService.startAndAwait(rejecting, timeoutMs = 5_000L)

        assertTrue(result is AgentRunService.ForegroundAwait.Failed)
        assertTrue((result as AgentRunService.ForegroundAwait.Failed).reason.contains("SecurityException"))
    }

    @Test
    fun coldRuntimeIsCreatedOnlyAfterTheServiceIsActuallyForeground() {
        AgentRunService.notificationFactory = { context ->
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(AgentRunService.CHANNEL, "run", NotificationManager.IMPORTANCE_LOW))
            AgentRunService.DEFAULT_NOTIFICATION_ID to Notification.Builder(context, AgentRunService.CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync).build()
        }
        var bootstraps = 0
        AgentRunService.ensureRuntime = {
            assertEquals(AgentRunService.State.Foreground, AgentRunService.state)
            bootstraps++
        }
        val service = Robolectric.buildService(AgentRunService::class.java).create().get()
        service.onStartCommand(Intent(application, AgentRunService::class.java), 0, 1)
        assertEquals(1, bootstraps)
        assertEquals(AgentRunService.State.Foreground, AgentRunService.state)
    }

    @Test
    fun anAcceptedStartConfirmsForegroundOnlyAfterStartForegroundRuns() = runBlocking {
        AgentRunService.resetForTest()
        AgentRunService.notificationFactory = { context ->
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(AgentRunService.CHANNEL, "run", NotificationManager.IMPORTANCE_LOW),
            )
            AgentRunService.DEFAULT_NOTIFICATION_ID to Notification.Builder(context, AgentRunService.CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .build()
        }
        val service = Robolectric.buildService(AgentRunService::class.java).create().get()

        val accepted = AgentRunService.start(application)
        assertTrue("the platform call is accepted", accepted is AgentRunService.StartResult.Accepted)
        assertEquals("accepted alone is not foreground yet", AgentRunService.State.Starting, AgentRunService.state)

        service.onStartCommand(Intent(), 0, 1)
        assertEquals(AgentRunService.State.Foreground, AgentRunService.state)
        assertEquals(AgentRunService.ForegroundAwait.Ready, AgentRunService.awaitForeground(1_000L))

        AgentRunService.stop(application)
        assertEquals("release is observable immediately", AgentRunService.State.Stopped, AgentRunService.state)
        service.onDestroy()
        assertEquals(AgentRunService.State.Stopped, AgentRunService.state)
    }

    @Test
    fun aStartForegroundFailureIsReturnedAndTheServiceStops() = runBlocking {
        AgentRunService.resetForTest()
        AgentRunService.notificationFactory = {
            throw IllegalStateException("notification type missing")
        }
        val service = Robolectric.buildService(AgentRunService::class.java).create().get()

        service.onStartCommand(Intent(), 0, 1)

        assertEquals(AgentRunService.State.Failed, AgentRunService.state)
        assertTrue(AgentRunService.failureReason.orEmpty().contains("IllegalStateException"))
        val awaited = AgentRunService.awaitForeground(1_000L)
        assertTrue("the caller must see the real failure, not a timeout", awaited is AgentRunService.ForegroundAwait.Failed)
        assertTrue((awaited as AgentRunService.ForegroundAwait.Failed).reason.contains("notification type missing"))
    }

    @Test
    fun aStartWithNoServiceTransitionIsBounded() = runBlocking {
        AgentRunService.resetForTest()
        val awaited = AgentRunService.awaitForeground(60L)
        assertEquals(AgentRunService.ForegroundAwait.TimedOut, awaited)
    }
}
