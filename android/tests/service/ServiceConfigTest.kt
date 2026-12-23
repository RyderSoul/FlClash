package com.follow.clash.service

import com.follow.clash.service.models.NotificationParams
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class ServiceConfigTest {
    @Test
    fun `notification params default to the app name and stop label`() {
        val defaults = NotificationParams()

        assertEquals("Concord", defaults.title)
        assertEquals("STOP", defaults.stopText)
        assertEquals(false, defaults.onlyStatisticsProxy)
        assertEquals(true, defaults.showStopAction)
        assertEquals("Suspended…", defaults.suspendedText)
    }

    @Test
    fun `standby state and content label follow updates`() = runTest {
        ServiceConfig.updateStandby(true, "HomeWiFi")
        assertEquals(StandbyState(active = true, ssid = "HomeWiFi"), ServiceConfig.standby.value)
        assertEquals("Suspended · HomeWiFi", formatStandbyContent("Suspended…", "HomeWiFi"))
        assertEquals("挂起中", formatStandbyContent("挂起中…", null))

        ServiceConfig.updateStandby(false)
        assertEquals(StandbyState(active = false, ssid = null), ServiceConfig.standby.value)
    }

    @Test
    fun `updateNotificationParams emits through the state flow`() = runTest {
        val params = NotificationParams(
            title = "Profile",
            stopText = "Halt",
            onlyStatisticsProxy = true,
        )

        ServiceConfig.updateNotificationParams(params)

        assertSame(params, ServiceConfig.notificationParams.value)
    }

    @Test
    fun `notification params state flow keeps the newest value`() = runTest {
        val first = NotificationParams(title = "first")
        val second = NotificationParams(title = "second")

        ServiceConfig.updateNotificationParams(first)
        ServiceConfig.updateNotificationParams(second)

        assertSame(second, ServiceConfig.notificationParams.value)
        assertNotSame(first, ServiceConfig.notificationParams.value)
    }
}
