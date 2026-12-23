package com.follow.clash

import android.net.VpnService
import com.follow.clash.common.GlobalState
import com.follow.clash.models.StoredState
import com.follow.clash.plugins.AppPlugin
import com.follow.clash.plugins.ServicePlugin
import com.follow.clash.plugins.ServiceChannel
import com.follow.clash.service.ServiceConfig
import com.follow.clash.service.models.NotificationParams
import io.flutter.embedding.engine.FlutterEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * The machine owns the arbitration and the transitions; this is only the part that cannot run on a
 * plain JVM, so unit tests can drive the state machine with an in-memory implementation.
 */
internal interface ServiceStateHost {
    val scope: CoroutineScope
    val runner: ServiceRunner
    val homeDirPath: String
    val sdkInt: Int
    val spool: UsageSpool

    fun log(message: String)

    fun showToast(message: String)

    fun updateNotificationParams(params: NotificationParams)

    fun updateMitm(enabled: Boolean)

    fun updateStandby(active: Boolean, ssid: String?) {}

    // Must never re-enter ServiceStateMachine synchronously.
    fun updateOnDemandWatch(active: Boolean, excludeSSIDs: List<String>) {}

    fun recheckOnDemand() {}

    fun loadStoredState(): StoredState

    fun isVpnPermissionGranted(): Boolean

    fun channel(): ServiceChannel?

    fun app(): AppGateway?

    fun notifyStopped(stillCurrent: () -> Boolean)

    fun platformSecrets(): PlatformSecrets

    suspend fun quickSetup(initParams: String, replay: String): Result<Unit>
}

internal interface AppGateway {
    fun requestNotificationPermission(callback: (Boolean) -> Unit)

    fun requestLocalNetworkPermission(callback: (Boolean) -> Unit)

    fun prepareVpn(request: VpnConsentRequest)
}

internal suspend fun AppGateway.requestStartPermissions(stillCurrent: () -> Boolean): Boolean {
    val allowed = CompletableDeferred<Boolean>()
    requestNotificationPermission { permitted ->
        if (permitted && stillCurrent()) requestLocalNetworkPermission { allowed.complete(true) }
        else allowed.complete(false)
    }
    return allowed.await()
}

internal suspend fun AppGateway.awaitVpnConsent(register: (VpnConsentRequest) -> Boolean): Boolean =
    suspendCancellableCoroutine { continuation ->
        val consent = VpnConsentRequest { granted ->
            if (continuation.isActive) continuation.resume(granted)
        }
        if (!register(consent)) {
            consent.settle(false)
            return@suspendCancellableCoroutine
        }
        continuation.invokeOnCancellation { consent.settle(false) }
        prepareVpn(consent)
    }

/** One start's wait for VPN consent. It settles once; the main thread shows no dialog for it after. */
internal class VpnConsentRequest(private val answer: (Boolean) -> Unit) {
    private val settled = AtomicBoolean()

    @Volatile
    private var onOver: () -> Unit = {}

    val isLive: Boolean
        get() = !settled.get()

    /** [action] runs when the request ends, on the ending thread, and may run twice. */
    fun whenOver(action: () -> Unit) {
        onOver = action
        if (!isLive) action()
    }

    fun settle(granted: Boolean) {
        if (withdraw()) conclude(granted)
    }

    fun withdraw(): Boolean = settled.compareAndSet(false, true)

    fun refuse() = conclude(false)

    private fun conclude(granted: Boolean) {
        onOver()
        answer(granted)
    }
}

internal object AndroidServiceStateHost : ServiceStateHost {
    private class FlutterAttachment(
        val engine: FlutterEngine,
        val servicePlugin: ServicePlugin?,
    )

    @Volatile
    private var attachment: FlutterAttachment? = null

    override val scope: CoroutineScope
        get() = GlobalState

    override val spool: UsageSpool
        get() = UsageCollector.spool

    override val runner: ServiceRunner
        get() = ServiceController.runner

    override val homeDirPath: String
        get() = GlobalState.application.filesDir.path

    override val sdkInt: Int
        get() = android.os.Build.VERSION.SDK_INT

    fun attachFlutterEngine(engine: FlutterEngine) {
        if (attachment?.engine === engine) return
        switchTo(FlutterAttachment(engine, engine.plugin<ServicePlugin>()))
    }

    fun detachFlutterEngine(engine: FlutterEngine) {
        if (attachment?.engine === engine) switchTo(null)
    }

    private fun switchTo(next: FlutterAttachment?) {
        ServiceState.machine.changeAttachment { attachment = next }?.detach()
    }

    override fun log(message: String) = GlobalState.log(message)

    override fun showToast(message: String) = GlobalState.application.showToast(message)

    override fun updateNotificationParams(params: NotificationParams) =
        ServiceConfig.updateNotificationParams(params)

    override fun updateMitm(enabled: Boolean) = ServiceConfig.updateMitm(enabled)

    override fun updateStandby(active: Boolean, ssid: String?) =
        ServiceConfig.updateStandby(active, ssid)

    override fun updateOnDemandWatch(active: Boolean, excludeSSIDs: List<String>) =
        NativeOnDemandWatcher.update(active, excludeSSIDs)

    override fun recheckOnDemand() = NativeOnDemandWatcher.recheck()

    override fun loadStoredState(): StoredState = GlobalState.application.storedState

    override fun isVpnPermissionGranted(): Boolean =
        VpnService.prepare(GlobalState.application) == null

    override fun channel() = attachment?.servicePlugin?.serviceChannel

    override fun app(): AppGateway? = attachment?.engine?.plugin<AppPlugin>()?.let { plugin ->
        object : AppGateway {
            override fun requestNotificationPermission(callback: (Boolean) -> Unit) =
                plugin.requestNotificationPermission(callback)

            override fun requestLocalNetworkPermission(callback: (Boolean) -> Unit) =
                plugin.requestLocalNetworkPermission(callback)

            override fun prepareVpn(request: VpnConsentRequest) = plugin.prepareVpn(request)
        }
    }

    override fun notifyStopped(stillCurrent: () -> Boolean) {
        channel()?.notifyStopped(stillCurrent)
    }

    override fun platformSecrets(): PlatformSecrets = GlobalState.application.platformSecrets

    override suspend fun quickSetup(initParams: String, replay: String): Result<Unit> =
        ServiceController.quickSetup(initParams, replay)
}
