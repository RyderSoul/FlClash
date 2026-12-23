package com.follow.clash

import com.follow.clash.common.RunId
import com.follow.clash.common.RunIntentArbiter
import com.follow.clash.models.RunObservation
import com.follow.clash.models.SharedState
import com.follow.clash.service.models.NotificationParams
import com.follow.clash.service.models.VpnOptions
import com.google.gson.Gson

enum class RunState {
    STARTED,
    STARTING,
    STOPPING,
    STOPPED,
}

/** An unavailable tile takes no taps, so a start stays tappable while it waits on a permission dialog. */
enum class TileState {
    ACTIVE,
    INACTIVE,
    UNAVAILABLE,
}

internal typealias RunRequest = RunIntentArbiter.Token

internal data class ServiceRuntime(
    val run: RunId,
    val options: VpnOptions,
    val startedAtMillis: Long,
    val satisfiedBy: RunRequest?,
) {
    val observation: RunObservation
        get() = RunObservation(options, startedAtMillis)
}

internal const val MISSING_CONFIG_MESSAGE = "No configuration found."
internal const val INVALID_CONFIG_MESSAGE = "Invalid configuration."
internal const val VPN_PERMISSION_MESSAGE = "VPN permission required."
internal const val START_FAILED_MESSAGE = "Failed to start service."

internal enum class StartKind {
    START,
    RESTART,
}

internal sealed class ServiceFailure(val code: String) {
    data object VpnPermission : ServiceFailure("vpn_permission")
    data object Start : ServiceFailure("service")
    class Tun(val message: String) : ServiceFailure("tun")
}

internal fun tileStateOf(transition: RunState?, runtime: ServiceRuntime?, running: Boolean): TileState = when {
    transition != null -> TileState.UNAVAILABLE
    runtime == null -> TileState.INACTIVE
    running -> TileState.ACTIVE
    else -> TileState.UNAVAILABLE
}

internal fun initParamsJson(homeDirPath: String, sdkInt: Int): String = Gson().toJson(
    mapOf("home" to homeDirPath, "sdkInt" to sdkInt),
)

internal fun notificationParamsOf(state: SharedState): NotificationParams = NotificationParams(
    title = state.currentProfileName,
    stopText = state.stopText,
    onlyStatisticsProxy = state.onlyStatisticsProxy,
    showStopAction = state.showStopAction,
    suspendedText = state.suspendedText,
)
