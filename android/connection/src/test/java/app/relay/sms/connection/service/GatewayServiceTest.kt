package app.relay.sms.connection.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.relay.sms.connection.FakeSyncServices
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ServiceController

/**
 * M4 Task 3: GatewayService posts the persistent SECRET notification as a
 * foreground service, registers a default-network callback, starts sticky
 * with a credential and stops itself without one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GatewayServiceTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun serviceWith(fake: FakeSyncServices): Pair<GatewayService, ServiceController<GatewayService>> {
        val controller = Robolectric.buildService(GatewayService::class.java)
        val service = controller.get()
        service.servicesProvider = { fake }
        controller.create()
        return service to controller
    }

    @Test
    fun onCreate_postsForegroundNotificationAndRegistersNetworkCallback() {
        val fake = FakeSyncServices()
        val (service, controller) = serviceWith(fake)
        try {
            val shadow = shadowOf(service)
            val notification = shadow.lastForegroundNotification
            assertNotNull(notification)
            assertEquals(GatewayService.NOTIFICATION_ID, shadow.lastForegroundNotificationId)
            assertEquals(
                "Relay connected",
                notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            )
            assertEquals(
                "SMS gateway active",
                notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            )
            assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)

            val cm = context.getSystemService(ConnectivityManager::class.java)
            assertTrue(shadowOf(cm).networkCallbacks.isNotEmpty())
        } finally {
            controller.destroy()
            fake.stopWs()
        }
    }

    @Test
    fun onStartCommand_withoutCredential_stickyButStopsSelf() {
        val fake = FakeSyncServices()
        val (service, controller) = serviceWith(fake)
        try {
            val result = service.onStartCommand(Intent(), 0, 1)
            assertEquals(Service.START_STICKY, result)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
            fake.stopWs()
        }
    }

    @Test
    fun onStartCommand_withCredential_stickyAndStaysRunning() {
        val fake = FakeSyncServices()
        runBlocking { fake.prefsStore.setCredentialEnc("sealed-blob") }
        val (service, controller) = serviceWith(fake)
        try {
            val result = service.onStartCommand(Intent(), 0, 1)
            assertEquals(Service.START_STICKY, result)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
            fake.stopWs()
        }
    }
}
