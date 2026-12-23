package com.follow.clash.plugins

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.follow.clash.VpnConsentRequest
import com.follow.clash.common.PendingCallback
import com.follow.clash.packages.PackageResolver

internal class AppPermissionBridge(
    private val application: Context,
    private val packageResolver: () -> PackageResolver,
    private val currentActivity: () -> Activity?,
    private val isActivityForeground: () -> Boolean = { true },
    private val onMainThread: (() -> Unit) -> Unit,
) {
    private val preferences by lazy {
        application.getSharedPreferences(PERMISSION_PREFERENCES, Context.MODE_PRIVATE)
    }
    private val vpnConsent = VpnConsent {
        val intent = VpnService.prepare(application)
        val activity = currentActivity()
        when {
            intent == null -> VpnPreparation.GRANTED
            activity == null -> VpnPreparation.UNAVAILABLE
            else -> {
                @Suppress("DEPRECATION")
                activity.startActivityForResult(intent, VPN_PERMISSION_REQUEST_CODE)
                VpnPreparation.SHOWN
            }
        }
    }

    private val requestNotificationCallback = PendingCallback<Boolean>()

    private val requestInstalledAppsCallback = PendingCallback<Boolean>()

    private val requestLocalNetworkCallback = PendingCallback<Boolean>()

    private var isRequestingNotificationPermission = false

    private var isRequestingLocalNetworkPermission = false

    private var skipNotificationPermissionRequest = false

    private var skipLocalNetworkPermissionRequest = false

    fun requestNotificationPermission(callback: (Boolean) -> Unit) = onMainThread {
        requestNotificationCallback.replace(callback, supersededValue = false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val permission = ContextCompat.checkSelfPermission(
                application,
                Manifest.permission.POST_NOTIFICATIONS,
            )
            if (shouldSkipNotificationPrompt(
                    permissionGranted = permission == PackageManager.PERMISSION_GRANTED,
                    sessionSkipped = skipNotificationPermissionRequest,
                    promptedBefore = hasPromptedNotification(),
                    activityForeground = isActivityForeground(),
                )
            ) {
                resolveNotification(true)
                return@onMainThread
            }
            if (isRequestingNotificationPermission) {
                return@onMainThread
            }
            val activity = currentActivity()
            if (activity == null) {
                resolveNotification(true)
                return@onMainThread
            }
            isRequestingNotificationPermission = true
            markNotificationPrompted()
            ActivityCompat.requestPermissions(
                activity,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                NOTIFICATION_PERMISSION_REQUEST_CODE,
            )
            return@onMainThread
        }
        resolveNotification(true)
    }

    fun requestLocalNetworkPermission(callback: (Boolean) -> Unit) = onMainThread {
        requestLocalNetworkCallback.replace(callback, supersededValue = false)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN || hasLocalNetworkPermission()) {
            resolveLocalNetwork(true)
            return@onMainThread
        }
        if (skipLocalNetworkPermissionRequest || !isActivityForeground()) {
            resolveLocalNetwork(false)
            return@onMainThread
        }
        if (isRequestingLocalNetworkPermission) {
            return@onMainThread
        }
        val activity = currentActivity()
        if (activity == null) {
            resolveLocalNetwork(false)
            return@onMainThread
        }
        isRequestingLocalNetworkPermission = true
        ActivityCompat.requestPermissions(
            activity,
            arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK),
            LOCAL_NETWORK_PERMISSION_REQUEST_CODE,
        )
    }

    fun requestInstalledAppsPermission(callback: (Boolean) -> Unit) = onMainThread {
        requestInstalledAppsCallback.replace(callback, supersededValue = false)
        val activity = currentActivity()
        if (packageResolver().hasInstalledAppsPermission()) {
            resolveInstalledApps(true)
            return@onMainThread
        }
        if (activity == null) {
            resolveInstalledApps(false)
            return@onMainThread
        }
        ActivityCompat.requestPermissions(
            activity,
            arrayOf(PackageResolver.GET_INSTALLED_APPS),
            INSTALLED_APPS_PERMISSION_REQUEST_CODE,
        )
    }

    fun prepareVpn(request: VpnConsentRequest) = onMainThread {
        vpnConsent.request(request)
    }

    fun cancelAll() {
        vpnConsent.cancelAll()
        resolveNotification(false)
        resolveLocalNetwork(false)
        resolveInstalledApps(false)
    }

    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != VPN_PERMISSION_REQUEST_CODE) {
            return false
        }
        vpnConsent.onResult(resultCode == Activity.RESULT_OK)
        return true
    }

    fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ): Boolean = when (requestCode) {
        NOTIFICATION_PERMISSION_REQUEST_CODE -> {
            skipNotificationPermissionRequest = true
            resolveNotification(true)
            true
        }

        INSTALLED_APPS_PERMISSION_REQUEST_CODE -> {
            resolveInstalledApps(isPermissionGranted(grantResults))
            true
        }

        LOCAL_NETWORK_PERMISSION_REQUEST_CODE -> {
            skipLocalNetworkPermissionRequest = true
            resolveLocalNetwork(isPermissionGranted(grantResults))
            true
        }

        else -> false
    }

    private fun hasPromptedNotification(): Boolean =
        runCatching { preferences.getBoolean(KEY_NOTIFICATION_PROMPTED, false) }.getOrDefault(false)

    private fun markNotificationPrompted() {
        runCatching { preferences.edit { putBoolean(KEY_NOTIFICATION_PROMPTED, true) } }
    }

    private fun hasLocalNetworkPermission(): Boolean = ContextCompat.checkSelfPermission(
        application,
        Manifest.permission.ACCESS_LOCAL_NETWORK,
    ) == PackageManager.PERMISSION_GRANTED

    private fun resolveNotification(shouldStart: Boolean) {
        isRequestingNotificationPermission = false
        requestNotificationCallback.resolve(shouldStart)
    }

    private fun resolveLocalNetwork(granted: Boolean) {
        isRequestingLocalNetworkPermission = false
        requestLocalNetworkCallback.resolve(granted)
    }

    private fun resolveInstalledApps(granted: Boolean) {
        if (granted) {
            packageResolver().invalidate()
        }
        requestInstalledAppsCallback.resolve(granted)
    }

    internal companion object {
        const val VPN_PERMISSION_REQUEST_CODE = 1001
        const val NOTIFICATION_PERMISSION_REQUEST_CODE = 1002
        const val INSTALLED_APPS_PERMISSION_REQUEST_CODE = 1003
        const val LOCAL_NETWORK_PERMISSION_REQUEST_CODE = 1004
        private const val PERMISSION_PREFERENCES = "app_permission_prompts"
        private const val KEY_NOTIFICATION_PROMPTED = "notification_prompted"

        fun isPermissionGranted(grantResults: IntArray): Boolean =
            grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED

        fun shouldSkipNotificationPrompt(
            permissionGranted: Boolean,
            sessionSkipped: Boolean,
            promptedBefore: Boolean,
            activityForeground: Boolean,
        ): Boolean =
            permissionGranted || sessionSkipped || promptedBefore || !activityForeground
    }
}
