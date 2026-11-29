package com.will.ambienthome

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.util.Log

/**
 * Наблюдатели системных событий (изменения пакетов и состояния сети) для MainActivity.
 * Подключаются строго в onResume() и отключаются в onPause() (0% фоновой работы).
 */
internal class MainSystemObservers(
    context: Context,
    private val mainHandler: Handler,
    private val onPackagesChanged: () -> Unit,
    private val onNetworkChanged: () -> Unit
) {

    private companion object {
        const val TAG = "AmbientHome"
    }

    private val appCtx: Context = context.applicationContext
    private var packageReceiver: BroadcastReceiver? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var active: Boolean = false

    fun start() {
        active = true
        registerPackageReceiver()
        registerNetworkObserver()
    }

    fun stop() {
        active = false
        unregisterPackageReceiver()
        unregisterNetworkObserver()
    }

    private fun registerPackageReceiver() {
        if (packageReceiver != null) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!active || packageReceiver !== this) return
                val action = intent?.action ?: return
                val replacing = try {
                    intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                } catch (_: Throwable) {
                    false
                }
                if (!shouldConsumePackageBroadcast(action, replacing)) return
                onPackagesChanged()
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                appCtx.registerReceiver(receiver, filter)
            }
            packageReceiver = receiver
        } catch (t: Throwable) {
            Log.w(TAG, "registerReceiver(package) failed", t)
        }
    }

    private fun unregisterPackageReceiver() {
        val r = packageReceiver ?: return
        packageReceiver = null
        try {
            appCtx.unregisterReceiver(r)
        } catch (_: Throwable) {
        }
    }

    private fun registerNetworkObserver() {
        if (netCallback != null) return
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = dispatchNetwork(this)
            override fun onLost(network: Network) = dispatchNetwork(this)
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = dispatchNetwork(this)
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = dispatchNetwork(this)
        }
        try {
            cm.registerDefaultNetworkCallback(cb, mainHandler)
            netCallback = cb
        } catch (t: Throwable) {
            Log.w(TAG, "registerDefaultNetworkCallback failed", t)
        }
    }

    private fun dispatchNetwork(sender: ConnectivityManager.NetworkCallback) {
        if (active && netCallback === sender) onNetworkChanged()
    }

    private fun unregisterNetworkObserver() {
        val cb = netCallback ?: return
        netCallback = null
        try {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Throwable) {
        }
    }
}
