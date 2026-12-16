package com.follow.clash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NativeOnDemandWatcherTest {
    @Test
    fun `normalizeWifiSsid strips quotes and rejects unknown placeholders`() {
        assertEquals("HomeWiFi", normalizeWifiSsid("\"HomeWiFi\""))
        assertEquals("Office-5G", normalizeWifiSsid("Office-5G"))
        assertNull(normalizeWifiSsid(null))
        assertNull(normalizeWifiSsid(""))
        assertNull(normalizeWifiSsid("\"\""))
        assertNull(normalizeWifiSsid("<unknown ssid>"))
        assertNull(normalizeWifiSsid("\"<unknown ssid>\""))
        assertNull(normalizeWifiSsid("0x"))
    }

    @Test
    fun `matchedExcludedSsid matches normalized excluded networks only`() {
        val excludes = setOf("HomeWiFi", "Office")

        assertEquals("HomeWiFi", matchedExcludedSsid("\"HomeWiFi\"", excludes))
        assertEquals("Office", matchedExcludedSsid("Office", excludes))
        assertNull(matchedExcludedSsid("\"CafeWiFi\"", excludes))
        assertNull(matchedExcludedSsid("<unknown ssid>", excludes))
        assertNull(matchedExcludedSsid(null, excludes))
    }
}
