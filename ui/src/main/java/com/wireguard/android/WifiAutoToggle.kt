/*
 * Copyright © 2025 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package com.wireguard.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.Build
import android.util.Log
import com.wireguard.android.backend.Tunnel
import com.wireguard.android.util.UserKnobs
import com.wireguard.android.util.applicationScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object WifiAutoToggle {
    private const val TAG = "WireGuard/WifiAutoToggle"
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var weTurnedTunnelsOff = false
    private var currentSsid: String? = null

    fun monitorForWifiChanges() {
        applicationScope.launch {
            UserKnobs.wifiAutoToggleEnabled
                .combine(UserKnobs.wifiAutoToggleSsid) { enabled, ssid -> Pair(enabled, ssid) }
                .collect { (enabled, ssid) ->
                    if (enabled && !ssid.isNullOrBlank()) {
                        startMonitoring(ssid)
                    } else {
                        stopMonitoring()
                    }
                }
        }
    }

    private fun startMonitoring(targetSsid: String) {
        val context = Application.get()
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        stopMonitoring()

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val ssid = extractSsid(networkCapabilities)
                if (ssid != null && normalizeSsid(ssid) == normalizeSsid(targetSsid)) {
                    if (!weTurnedTunnelsOff) {
                        Log.i(TAG, "Connected to trusted WiFi \"$targetSsid\", turning tunnels OFF")
                        currentSsid = normalizeSsid(targetSsid)
                        turnTunnelsOff()
                    }
                } else if (ssid != null && currentSsid != null && normalizeSsid(ssid) != currentSsid) {
                    if (weTurnedTunnelsOff) {
                        Log.i(TAG, "Switched away from trusted WiFi, turning tunnels ON")
                        turnTunnelsOn()
                    }
                }
            }

            override fun onLost(network: Network) {
                if (weTurnedTunnelsOff) {
                    Log.i(TAG, "WiFi lost, turning tunnels ON")
                    turnTunnelsOn()
                }
            }
        }

        try {
            connectivityManager.registerNetworkCallback(request, callback)
            networkCallback = callback
            Log.i(TAG, "WiFi monitoring started for SSID \"$targetSsid\"")
            checkCurrentWifi(connectivityManager, targetSsid)
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to register network callback", e)
        }
    }

    private fun stopMonitoring() {
        val callback = networkCallback ?: return
        try {
            val context = Application.get()
            val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager.unregisterNetworkCallback(callback)
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to unregister network callback", e)
        }
        networkCallback = null
        currentSsid = null
        Log.i(TAG, "WiFi monitoring stopped")
    }

    private fun checkCurrentWifi(connectivityManager: ConnectivityManager, targetSsid: String) {
        val activeNetwork = connectivityManager.activeNetwork ?: return
        val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork) ?: return
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return
        val ssid = extractSsid(capabilities) ?: return
        if (normalizeSsid(ssid) == normalizeSsid(targetSsid) && !weTurnedTunnelsOff) {
            Log.i(TAG, "Already connected to trusted WiFi \"$targetSsid\", turning tunnels OFF")
            currentSsid = normalizeSsid(targetSsid)
            turnTunnelsOff()
        }
    }

    private fun extractSsid(capabilities: NetworkCapabilities): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val wifiInfo = capabilities.transportInfo as? WifiInfo ?: return null
            val ssid = wifiInfo.ssid
            if (ssid == null || ssid == WifiInfo.UNKNOWN_SSID) return null
            return ssid
        } else {
            @Suppress("DEPRECATION")
            val wifiManager = Application.get().applicationContext
                .getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            @Suppress("DEPRECATION")
            val info = wifiManager.connectionInfo ?: return null
            @Suppress("DEPRECATION")
            val ssid = info.ssid
            if (ssid == null || ssid == WifiInfo.UNKNOWN_SSID) return null
            return ssid
        }
    }

    private fun normalizeSsid(ssid: String): String {
        return ssid.removeSurrounding("\"").trim()
    }

    private fun turnTunnelsOff() {
        applicationScope.launch {
            try {
                val tunnelManager = Application.getTunnelManager()
                tunnelManager.saveState()
                val tunnels = tunnelManager.getTunnels()
                val runningTunnels = tunnels.filter { it.state == Tunnel.State.UP }
                if (runningTunnels.isEmpty()) {
                    weTurnedTunnelsOff = false
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    runningTunnels.map { tunnel ->
                        async(SupervisorJob()) {
                            try {
                                tunnelManager.setTunnelState(tunnel, Tunnel.State.DOWN)
                            } catch (e: Throwable) {
                                Log.e(TAG, "Failed to turn off tunnel ${tunnel.name}", e)
                            }
                        }
                    }.awaitAll()
                }
                weTurnedTunnelsOff = true
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to turn tunnels off", e)
            }
        }
    }

    private fun turnTunnelsOn() {
        applicationScope.launch {
            try {
                val tunnelManager = Application.getTunnelManager()
                tunnelManager.restoreState(true)
                weTurnedTunnelsOff = false
                currentSsid = null
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to restore tunnels", e)
            }
        }
    }
}
