package com.follow.clash.service

import android.app.Notification.FOREGROUND_SERVICE_IMMEDIATE
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.follow.clash.common.Components
import com.follow.clash.common.GlobalState
import com.follow.clash.common.QuickAction
import com.follow.clash.common.ensureStandbyNotificationChannel
import com.follow.clash.common.quickIntent
import com.follow.clash.common.startForeground
import com.follow.clash.common.toPendingIntent
import com.follow.clash.service.models.NotificationParams
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

class StandbyService : Service() {
    private val binder = LocalBinder()
    private val lock = Any()
    private var active = false
    private var scope: CoroutineScope? = null
    private var observeJob: Job? = null

    inner class LocalBinder : Binder() {
        val service: StandbyService
            get() = this@StandbyService
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        try {
            leave()
        } finally {
            super.onDestroy()
        }
    }

    fun enter() {
        synchronized(lock) {
            active = true
            ensureStandbyNotificationChannel()
            postLocked(
                ServiceConfig.notificationParams.value,
                ServiceConfig.standbySsid.value,
            )
            if (observeJob != null) return
            val nextScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            scope = nextScope
            observeJob = nextScope.launch {
                combine(
                    ServiceConfig.notificationParams,
                    ServiceConfig.standbySsid,
                ) { params, ssid ->
                    params to ssid
                }.distinctUntilChanged().collect { (params, ssid) ->
                    post(params, ssid)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    fun leave() {
        synchronized(lock) {
            active = false
            observeJob?.cancel()
            observeJob = null
            scope?.cancel()
            scope = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                stopForeground(true)
            }
            stopSelf()
        }
    }

    private val notificationBuilder: NotificationCompat.Builder by lazy {
        val intent = Intent().setComponent(Components.mainActivity)
        NotificationCompat.Builder(
            this,
            GlobalState.STANDBY_NOTIFICATION_CHANNEL,
        ).apply {
            setSmallIcon(R.drawable.ic_service)
            setContentTitle("Concord")
            setContentIntent(intent.toPendingIntent)
            setPriority(NotificationCompat.PRIORITY_MIN)
            setCategory(NotificationCompat.CATEGORY_SERVICE)
            setOngoing(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                foregroundServiceBehavior = FOREGROUND_SERVICE_IMMEDIATE
            }
            setShowWhen(false)
            setOnlyAlertOnce(true)
            setSilent(true)
        }
    }

    private val stopIntent by lazy { QuickAction.STOP.quickIntent.toPendingIntent }

    private fun post(params: NotificationParams, ssid: String?) {
        synchronized(lock) {
            if (!active) return
            postLocked(params, ssid)
        }
    }

    private fun postLocked(params: NotificationParams, ssid: String?) {
        val content = formatStandbyContent(params.suspendedText, ssid)
        startForeground(
            notification = with(notificationBuilder) {
                setContentTitle(params.title)
                setContentText(content)
                clearActions()
                if (params.showStopAction) {
                    addAction(0, params.stopText, stopIntent)
                }
                build()
            },
            id = GlobalState.STANDBY_NOTIFICATION_ID,
        )
    }
}

internal fun formatStandbyContent(suspendedText: String, ssid: String?): String {
    val label = suspendedText.trimEnd('…', '.')
    return if (ssid.isNullOrBlank()) label else "$label · $ssid"
}
