package com.paos.phoneagent.localmodel

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * Checks whether the device currently has an active internet-capable network connection.
 * Supports an explicit in-memory test override for deterministic offline E2E verification.
 */
class NetworkConnectivityChecker(private val context: Context) {

    @Volatile
    var testNetworkAvailableOverride: Boolean? = null

    fun isNetworkAvailable(): Boolean {
        testNetworkAvailableOverride?.let { return it }
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
    }
}
