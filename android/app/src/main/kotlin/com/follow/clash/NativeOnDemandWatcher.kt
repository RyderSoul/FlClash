package com.follow.clash

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.RequiresApi
import com.follow.clash.common.GlobalState
import java.util.concurrent.ConcurrentHashMap

internal fun normalizeWifiSsid(ssid: String?): String? {
    val normalized = ssid?.removeSurrounding("\"")
    return normalized?.takeIf {
        it.isNotEmpty() && it != UNKNOWN_SSID && it != "0x"
    }
}

internal fun matchedExcludedSsid(ssid: String?, excludeSSIDs: Set<String>): String? {
    val normalized = normalizeWifiSsid(ssid) ?: return null
    return normalized.takeIf { it in excludeSSIDs }
}

private data class OnDemandDecision(val suspended: Boolean, val ssid: String?)

internal object NativeOnDemandWatcher {
    private val handler by lazy {
        Handler(HandlerThread("OnDemandWatch").apply { start() }.looper)
    }
    private val connectivity by lazy {
        GlobalState.application.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }
    private val wifiManager by lazy {
        GlobalState.application.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    }

    private var registered = false
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var excludes: Set<String> = emptySet()
    private var bestNetwork: Pair<Network, NetworkCapabilities>? = null
    private val legacyNetworks = ConcurrentHashMap<Network, NetworkCapabilities>()
    private var lastDecision: OnDemandDecision? = null
    private val evaluateTask = Runnable(::evaluate)

    fun update(active: Boolean, excludeSSIDs: List<String>) {
        val nextExcludes = excludeSSIDs.toSet()
        handler.post {
            applyConfig(active && nextExcludes.isNotEmpty(), nextExcludes)
        }
    }

    private fun applyConfig(shouldWatch: Boolean, nextExcludes: Set<String>) {
        excludes = nextExcludes
        if (!shouldWatch) {
            stopWatching()
            return
        }
        if (!registered) {
            lastDecision = null
            startWatching()
            scheduleEvaluate(INITIAL_SETTLE_MILLIS)
        } else {
            scheduleEvaluate(0L)
        }
    }

    private fun startWatching() {
        val cm = connectivity ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val next = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            createModernCallback()
        } else {
            createLegacyCallback()
        }
        val result = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                cm.registerBestMatchingNetworkCallback(request, next, handler)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                cm.registerNetworkCallback(request, next, handler)
            } else {
                cm.registerNetworkCallback(request, next)
            }
        }
        result.onSuccess {
            callback = next
            registered = true
        }.onFailure { error ->
            GlobalState.log("Unable to watch on-demand Wi-Fi state: $error")
        }
    }

    private fun stopWatching() {
        handler.removeCallbacks(evaluateTask)
        val current = callback
        callback = null
        registered = false
        bestNetwork = null
        legacyNetworks.clear()
        lastDecision = null
        if (current != null) {
            connectivity?.let { cm ->
                runCatching { cm.unregisterNetworkCallback(current) }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun createModernCallback() =
        object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onAvailable(network: Network) {
                scheduleEvaluate(SETTLE_MILLIS)
            }

            override fun onCapabilitiesChanged(
                network: Network,
                capabilities: NetworkCapabilities,
            ) {
                bestNetwork = network to capabilities
                scheduleEvaluate(SETTLE_MILLIS)
            }

            override fun onLost(network: Network) {
                if (bestNetwork?.first == network) {
                    bestNetwork = null
                }
                scheduleEvaluate(SETTLE_MILLIS)
            }
        }

    private fun createLegacyCallback() = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = connectivity?.getNetworkCapabilities(network)
            if (caps != null) {
                legacyNetworks[network] = caps
            }
            scheduleEvaluate(SETTLE_MILLIS)
        }

        override fun onCapabilitiesChanged(
            network: Network,
            capabilities: NetworkCapabilities,
        ) {
            legacyNetworks[network] = capabilities
            scheduleEvaluate(SETTLE_MILLIS)
        }

        override fun onLost(network: Network) {
            legacyNetworks.remove(network)
            scheduleEvaluate(SETTLE_MILLIS)
        }
    }

    private fun scheduleEvaluate(delayMillis: Long) {
        handler.removeCallbacks(evaluateTask)
        if (delayMillis <= 0L) {
            handler.post(evaluateTask)
        } else {
            handler.postDelayed(evaluateTask, delayMillis)
        }
    }

    private fun evaluate() {
        if (!registered || excludes.isEmpty()) return
        val matched = matchedExcludedSsid(resolveCurrentWifiSsid(), excludes)
        val decision = OnDemandDecision(suspended = matched != null, ssid = matched)
        val changed = decision != lastDecision
        lastDecision = decision
        if (decision.suspended) {
            if (changed || ServiceState.isRunRequested) {
                ServiceState.handleOnDemandSuspend(requireNotNull(decision.ssid))
            }
        } else if (ServiceState.isPaused) {
            ServiceState.handleOnDemandResume()
        }
    }

    private fun resolveCurrentWifiSsid(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val capabilities = bestNetwork?.second ?: return null
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return null
            }
            return (capabilities.transportInfo as? WifiInfo)?.ssid
        }
        val preferred = legacyNetworks.values.minByOrNull(::transportPriority) ?: return null
        if (!preferred.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            return null
        }
        @Suppress("DEPRECATION")
        return wifiManager?.connectionInfo?.ssid
    }

    private fun transportPriority(capabilities: NetworkCapabilities): Int = when {
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> 90
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 4
        else -> 20
    }
}

private const val UNKNOWN_SSID = "<unknown ssid>"
private const val SETTLE_MILLIS = 500L
private const val INITIAL_SETTLE_MILLIS = 1_500L
