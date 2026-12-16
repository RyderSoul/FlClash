package com.follow.clash

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.follow.clash.common.GlobalState
import com.follow.clash.common.intent
import com.follow.clash.service.StandbyService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal object StandbyController {
    private val lock = Mutex()
    private var binding: StandbyBinding? = null

    suspend fun enter() = lock.withLock {
        val existing = binding?.takeUnless { it.lost }
        if (existing != null) {
            runCatching { existing.service().enter() }
                .onFailure { GlobalState.log("Unable to refresh standby service: $it") }
            return@withLock
        }
        binding?.unbind()
        binding = null
        val next = StandbyBinding()
        runCatching {
            next.bind()
            next.service().enter()
            binding = next
        }.onFailure { error ->
            GlobalState.log("Unable to enter standby service: $error")
            next.connectedService()?.let { runCatching(it::leave) }
            next.unbind()
            runCatching { GlobalState.application.stopService(StandbyService::class.intent) }
        }
    }

    suspend fun leave() = lock.withLock {
        val current = binding ?: return@withLock
        binding = null
        runCatching { current.connectedService()?.leave() }
            .onFailure { GlobalState.log("Unable to leave standby service: $it") }
        current.unbind()
        runCatching { GlobalState.application.stopService(StandbyService::class.intent) }
            .onFailure { GlobalState.log("Unable to stop standby service: $it") }
    }
}

private class StandbyBinding : ServiceConnection {
    private val serviceState = MutableStateFlow<Result<StandbyService>?>(null)

    @Volatile
    var lost = false
        private set

    private var isBound = false

    suspend fun bind() {
        withContext(Dispatchers.Main.immediate) {
            serviceState.value = null
            isBound = GlobalState.application.bindService(
                StandbyService::class.intent,
                this@StandbyBinding,
                Context.BIND_AUTO_CREATE,
            )
            check(isBound) { "bindService(StandbyService) failed" }
        }
    }

    suspend fun service(): StandbyService = withTimeout(CONNECTION_TIMEOUT_MILLIS) {
        serviceState.filterNotNull().first().getOrThrow()
    }

    fun connectedService(): StandbyService? = serviceState.value?.getOrNull()

    fun unbind() {
        serviceState.value = null
        if (!isBound) return
        isBound = false
        mainHandler.post {
            runCatching { GlobalState.application.unbindService(this) }
                .onFailure { GlobalState.log("Unable to unbind standby service: $it") }
        }
    }

    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
        val local = binder as? StandbyService.LocalBinder
        if (local != null) {
            serviceState.value = Result.success(local.service)
        } else {
            disconnect("Unexpected standby binder")
        }
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        disconnect("Standby service disconnected")
    }

    override fun onBindingDied(name: ComponentName?) {
        disconnect("Standby service binding died")
    }

    override fun onNullBinding(name: ComponentName?) {
        disconnect("Standby service returned null binder")
    }

    private fun disconnect(message: String) {
        lost = true
        serviceState.value = Result.failure(IllegalStateException(message))
    }

    private companion object {
        const val CONNECTION_TIMEOUT_MILLIS = 5_000L
        val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    }
}
