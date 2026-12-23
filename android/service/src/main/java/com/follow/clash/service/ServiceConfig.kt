package com.follow.clash.service

import com.follow.clash.service.models.NotificationParams
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class StandbyState(
    val active: Boolean = false,
    val ssid: String? = null,
)

object ServiceConfig {
    private val mutableNotificationParams = MutableStateFlow(NotificationParams())
    private val mutableMitm = MutableStateFlow(false)
    private val mutableStandby = MutableStateFlow(StandbyState())

    val notificationParams = mutableNotificationParams.asStateFlow()

    val mitm = mutableMitm.asStateFlow()

    val standby = mutableStandby.asStateFlow()

    fun updateNotificationParams(params: NotificationParams) {
        mutableNotificationParams.value = params
    }

    fun updateMitm(enabled: Boolean) {
        mutableMitm.value = enabled
    }

    fun updateStandby(active: Boolean, ssid: String? = null) {
        mutableStandby.value = if (active) StandbyState(true, ssid) else StandbyState()
    }
}

internal fun formatStandbyContent(suspendedText: String, ssid: String?): String {
    val label = suspendedText.trimEnd('…', '.')
    return if (ssid.isNullOrBlank()) label else "$label · $ssid"
}
