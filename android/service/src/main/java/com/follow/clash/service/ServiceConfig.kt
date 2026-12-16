package com.follow.clash.service

import com.follow.clash.service.models.NotificationParams
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

object ServiceConfig {
    private val mutableNotificationParams = MutableStateFlow(NotificationParams())
    private val mutableMitm = MutableStateFlow(false)
    private val mutableStandbySsid = MutableStateFlow<String?>(null)

    val notificationParams = mutableNotificationParams.asStateFlow()

    val mitm = mutableMitm.asStateFlow()

    val standbySsid = mutableStandbySsid.asStateFlow()

    fun updateNotificationParams(params: NotificationParams) {
        mutableNotificationParams.value = params
    }

    fun updateMitm(enabled: Boolean) {
        mutableMitm.value = enabled
    }

    fun updateStandbySsid(ssid: String?) {
        mutableStandbySsid.value = ssid
    }
}
