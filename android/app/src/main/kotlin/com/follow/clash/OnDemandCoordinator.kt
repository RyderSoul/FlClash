package com.follow.clash

import com.follow.clash.core.CoreCallException
import com.follow.clash.models.SharedState
import com.follow.clash.models.StoredState
import com.follow.clash.service.models.VpnOptions
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal class OnDemandCoordinator(
    private val host: ServiceStateHost,
    private val resumeBackoffMillis: List<Long> = DEFAULT_RESUME_BACKOFF_MILLIS,
) {
    private val watchLock = Any()
    private var lastWatch: Pair<Boolean, List<String>> = false to emptyList()

    @Volatile
    private var coreConfigured = false

    @Volatile
    private var standbySsid: String? = null

    fun markCoreConfigured() {
        coreConfigured = true
    }

    fun syncWatch(wanted: Boolean, excludeSSIDs: List<String>) {
        val next = (wanted && excludeSSIDs.isNotEmpty()) to excludeSSIDs
        val changed = synchronized(watchLock) {
            (next != lastWatch).also { if (it) lastWatch = next }
        }
        if (changed) {
            host.updateOnDemandWatch(next.first, next.second)
        }
    }

    fun mergeStoredState(synced: SharedState?, stored: SharedState): SharedState = when {
        synced == null -> stored
        synced.vpnOptions == null && stored.vpnOptions != null ->
            synced.copy(vpnOptions = stored.vpnOptions)
        else -> synced
    }

    fun noteStandbySsid(ssid: String, active: Boolean) {
        standbySsid = ssid
        if (active) host.updateStandby(true, ssid)
    }

    fun showStandby() {
        host.updateStandby(true, standbySsid)
    }

    fun clearStandby() {
        standbySsid = null
        host.updateStandby(false, null)
    }

    fun standbyMode(paused: Boolean, runtime: ServiceRuntime?, state: SharedState): ServiceMode? =
        if (paused && state.excludeSSIDs.isNotEmpty()) {
            (runtime?.options ?: state.vpnOptions)?.let(ServiceMode::of) ?: ServiceMode.VPN
        } else {
            null
        }

    suspend fun setupCore(state: StoredState, stillCurrent: suspend () -> Boolean): Boolean {
        if (!stillCurrent()) return false
        host.showToast(state.shared.startTip)
        return host.quickSetup(
            ServiceStateMachine.initParams(host.homeDirPath, host.sdkInt),
            Gson().toJson(replayOf(state, host.platformSecrets())),
        ).fold(
            onSuccess = {
                coreConfigured = true
                true
            },
            onFailure = { error ->
                host.log("Unable to set up core: $error")
                if ((error as? CoreCallException)?.nothingSaved == true) {
                    host.showToast(MISSING_CONFIG_MESSAGE)
                } else {
                    showConfigError(error.message)
                }
                false
            },
        )
    }

    private fun showConfigError(message: String?) {
        host.showToast(message?.takeIf { it.isNotBlank() } ?: INVALID_CONFIG_MESSAGE)
    }

    suspend fun resumeFromStandby(
        stillCurrent: () -> Boolean,
        syncedWithOptions: () -> SharedState?,
        restoreStored: (SharedState) -> SharedState,
        setupCore: suspend (StoredState) -> Boolean,
        withPreparationLock: suspend (suspend () -> Unit) -> Unit,
        runAttempt: suspend (VpnOptions) -> Boolean,
        returnToStandby: suspend () -> Unit,
        abandon: suspend (ServiceFailure?) -> Unit,
    ) {
        try {
            if (!stillCurrent()) return abandon(null)
            val stored = syncedWithOptions()?.let(::StoredState) ?: try {
                host.loadStoredState().let { it.copy(shared = restoreStored(it.shared)) }
            } catch (error: Exception) {
                host.log("Unable to restore service state: $error")
                return abandon(null)
            }
            val options = stored.shared.vpnOptions
            if (options == null) {
                host.showToast(MISSING_CONFIG_MESSAGE)
                return abandon(null)
            }
            if (options.enable && !host.isVpnPermissionGranted()) {
                if (host.app() == null && stillCurrent()) host.showToast(VPN_PERMISSION_MESSAGE)
                return abandon(ServiceFailure.VpnPermission)
            }
            if (!coreConfigured && !setupCore(stored)) {
                return abandon(null)
            }
            withPreparationLock {
                if (!stillCurrent()) return@withPreparationLock abandon(null)
                for (attempt in 0..resumeBackoffMillis.size) {
                    if (!stillCurrent()) return@withPreparationLock abandon(null)
                    if (runAttempt(options)) return@withPreparationLock
                    if (!stillCurrent()) return@withPreparationLock abandon(null)
                    if (attempt < resumeBackoffMillis.size) {
                        delay(resumeBackoffMillis[attempt])
                    }
                }
                returnToStandby()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            host.log("Unable to resume service from standby: $error")
            if (stillCurrent()) returnToStandby() else abandon(null)
        }
    }

    companion object {
        val DEFAULT_RESUME_BACKOFF_MILLIS = listOf(1_500L, 4_000L)
    }
}
