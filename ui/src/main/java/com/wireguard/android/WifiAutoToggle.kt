/*
 * Copyright © 2025 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package com.wireguard.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.wireguard.android.backend.Tunnel
import com.wireguard.android.util.UserKnobs
import com.wireguard.android.util.applicationScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object WifiAutoToggle {
    private const val TAG = "WireGuard/WifiAutoToggle"
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var wifiStateReceiver: BroadcastReceiver? = null
    private var weTurnedTunnelsOff = false
    private var currentSsid: String? = null
    private var targetSsidCache: String? = null
    private var pollingJob: kotlinx.coroutines.Job? = null
    private val lock = Any()

    fun monitorForWifiChanges() {
        Log.i(TAG, "Initializing WiFi auto-toggle monitor")
        applicationScope.launch {
            val persisted = UserKnobs.wifiAutoToggleTurnedOff.first()
            synchronized(lock) {
                weTurnedTunnelsOff = persisted
                if (persisted) {
                    Log.i(TAG, "Restored persisted state: weTurnedOff=true (process was restarted while tunnels were off)")
                }
            }
            UserKnobs.wifiAutoToggleEnabled
                .combine(UserKnobs.wifiAutoToggleSsid) { enabled, ssid -> Pair(enabled, ssid) }
                .collect { (enabled, ssid) ->
                    Log.i(TAG, "Preferences updated: enabled=$enabled, ssid=$ssid")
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

        synchronized(lock) {
            if (targetSsidCache == targetSsid && networkCallback != null) {
                Log.d(TAG, "Already monitoring SSID \"$targetSsid\", skipping restart")
                return
            }
            stopMonitoring()
            targetSsidCache = targetSsid
        }

        // Log location services status on API 29+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val isGpsEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
            val isNetworkEnabled = locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            Log.i(TAG, "Location providers: gps=$isGpsEnabled, network=$isNetworkEnabled")
            if (!isGpsEnabled && !isNetworkEnabled) {
                Log.w(TAG, "Location services are DISABLED. SSID reading will fail on Android 10+. Enable Location in system settings.")
            }
        }

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.d(TAG, "NetworkCallback.onAvailable")
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val ssid = extractSsid(networkCapabilities)
                val (turnedOff, cachedSsid) = synchronized(lock) { weTurnedTunnelsOff to currentSsid }
                Log.d(TAG, "onCapabilitiesChanged: raw SSID=$ssid, target=$targetSsid, weTurnedOff=$turnedOff, current=$cachedSsid")
                if (ssid != null) {
                    if (normalizeSsid(ssid) == normalizeSsid(targetSsid)) {
                        if (!turnedOff) {
                            Log.i(TAG, "Connected to trusted WiFi \"$targetSsid\", turning tunnels OFF")
                            synchronized(lock) { currentSsid = normalizeSsid(targetSsid) }
                            turnTunnelsOff()
                        }
                    } else if (cachedSsid != null && normalizeSsid(ssid) != cachedSsid) {
                        if (turnedOff) {
                            Log.i(TAG, "Switched away from trusted WiFi (now on \"$ssid\"), turning tunnels ON")
                            turnTunnelsOn()
                        }
                    }
                }
            }

            override fun onLost(network: Network) {
                val turnedOff = synchronized(lock) { weTurnedTunnelsOff }
                Log.d(TAG, "NetworkCallback.onLost: weTurnedOff=$turnedOff, current=$currentSsid")
                if (turnedOff) {
                    Log.i(TAG, "WiFi network lost, turning tunnels ON")
                    turnTunnelsOn()
                }
            }

            override fun onUnavailable() {
                val turnedOff = synchronized(lock) { weTurnedTunnelsOff }
                Log.d(TAG, "NetworkCallback.onUnavailable: weTurnedOff=$turnedOff, current=$currentSsid")
                if (turnedOff) {
                    Log.i(TAG, "WiFi network unavailable, turning tunnels ON")
                    turnTunnelsOn()
                }
            }
        }

        try {
            connectivityManager.registerNetworkCallback(request, callback)
            networkCallback = callback
            Log.i(TAG, "NetworkCallback registered for target SSID \"$targetSsid\"")
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to register network callback", e)
        }

        // Register fallback broadcast receiver for WiFi state changes
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent?) {
                    val action = intent?.action ?: return
                    Log.d(TAG, "BroadcastReceiver action=$action")
                    when (action) {
                        WifiManager.NETWORK_STATE_CHANGED_ACTION -> {
                            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                            @Suppress("DEPRECATION")
                            val wifiInfo = wifiManager.connectionInfo
                            val ssid = wifiInfo?.ssid
                            val bssid = wifiInfo?.bssid
                            Log.d(TAG, "NETWORK_STATE_CHANGED: SSID=$ssid, BSSID=$bssid")
                            if (ssid != null && ssid != "<unknown ssid>") {
                                evaluateSsid(ssid, targetSsid)
                            } else if (ssid == null || ssid == "<unknown ssid>") {
                                // WiFi disconnected or SSID unavailable — if we previously turned tunnels off, turn them back on
                                val turnedOff = synchronized(lock) { weTurnedTunnelsOff }
                                if (turnedOff) {
                                    Log.i(TAG, "Fallback receiver: WiFi disconnected (SSID unavailable), turning tunnels ON")
                                    turnTunnelsOn()
                                }
                            }
                        }
                        WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                            val state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
                            Log.d(TAG, "WIFI_STATE_CHANGED: state=$state")
                            val turnedOff = synchronized(lock) { weTurnedTunnelsOff }
                            if (state == WifiManager.WIFI_STATE_DISABLED && turnedOff) {
                                Log.i(TAG, "WiFi disabled, turning tunnels ON")
                                turnTunnelsOn()
                            }
                        }
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
                addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            }
            context.registerReceiver(receiver, filter)
            wifiStateReceiver = receiver
            Log.i(TAG, "Fallback WifiStateReceiver registered")
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to register WifiStateReceiver", e)
        }

        pollingJob = applicationScope.launch {
            while (true) {
                delay(5000)
                val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                val info = wifiManager.connectionInfo
                val ssid = info?.ssid
                val bssid = info?.bssid
                val turnedOff = synchronized(lock) { weTurnedTunnelsOff }
                Log.d(TAG, "poll: ssid=$ssid, bssid=$bssid, weTurnedOff=$turnedOff")
                if (ssid != null && ssid != "<unknown ssid>") {
                    evaluateSsid(ssid, targetSsid)
                } else if ((ssid == null || ssid == "<unknown ssid>") && bssid == null) {
                    if (turnedOff) {
                        Log.i(TAG, "poll: WiFi disconnected, turning tunnels ON")
                        turnTunnelsOn()
                    }
                }
            }
        }
    }

    private fun evaluateSsid(detectedSsid: String, targetSsid: String) {
        Log.d(TAG, "evaluateSsid: detected=\"$detectedSsid\", target=\"$targetSsid\"")
        val turnedOff = synchronized(lock) { weTurnedTunnelsOff }
        if (normalizeSsid(detectedSsid) == normalizeSsid(targetSsid)) {
            if (!turnedOff) {
                Log.i(TAG, "Fallback receiver: trusted WiFi detected, turning tunnels OFF")
                synchronized(lock) { currentSsid = normalizeSsid(targetSsid) }
                turnTunnelsOff()
            }
        } else {
            if (turnedOff) {
                Log.i(TAG, "Fallback receiver: left trusted WiFi, turning tunnels ON")
                turnTunnelsOn()
            }
        }
    }

    private fun stopMonitoring() {
        val context = Application.get()

        networkCallback?.let { callback ->
            try {
                val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                connectivityManager.unregisterNetworkCallback(callback)
                Log.i(TAG, "NetworkCallback unregistered")
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to unregister network callback", e)
            }
            networkCallback = null
        }

        wifiStateReceiver?.let { receiver ->
            try {
                context.unregisterReceiver(receiver)
                Log.i(TAG, "WifiStateReceiver unregistered")
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to unregister WifiStateReceiver", e)
            }
            wifiStateReceiver = null
        }

        pollingJob?.let {
            it.cancel()
            pollingJob = null
            Log.i(TAG, "Polling job cancelled")
        }

        synchronized(lock) {
            currentSsid = null
            targetSsidCache = null
        }
        Log.i(TAG, "WiFi monitoring stopped")
    }

    private fun extractSsid(capabilities: NetworkCapabilities): String? {
        var ssid: String? = null

        // Method 1: NetworkCapabilities.transportInfo (API 29+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val transportInfo = capabilities.transportInfo
            if (transportInfo != null) {
                val wifiInfo = transportInfo as? WifiInfo
                if (wifiInfo != null) {
                    ssid = wifiInfo.ssid
                    Log.d(TAG, "extractSsid(method1): raw SSID from NetworkCapabilities WifiInfo=$ssid")
                } else {
                    Log.d(TAG, "extractSsid(method1): transportInfo is not WifiInfo (type=${transportInfo.javaClass.name})")
                }
            } else {
                Log.d(TAG, "extractSsid(method1): transportInfo is null")
            }
        }

        // Method 2: WifiManager.connectionInfo (all APIs, deprecated but still works on most devices)
        if (ssid == null || ssid == "<unknown ssid>") {
            @Suppress("DEPRECATION")
            val wifiManager = Application.get().applicationContext
                .getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val info = wifiManager.connectionInfo
            if (info != null) {
                @Suppress("DEPRECATION")
                val fallbackSsid = info.ssid
                Log.d(TAG, "extractSsid(method2): connectionInfo.ssid=$fallbackSsid, bssid=${info.bssid}")
                if (fallbackSsid != null && fallbackSsid != "<unknown ssid>") {
                    ssid = fallbackSsid
                }
            } else {
                Log.d(TAG, "extractSsid(method2): WifiManager.connectionInfo is null")
            }
        }

        // Method 3: WifiManager.getScanResults() — workaround for ColorOS and other restrictive ROMs
        if (ssid == null || ssid == "<unknown ssid>") {
            try {
                @Suppress("DEPRECATION")
                val wifiManager = Application.get().applicationContext
                    .getSystemService(Context.WIFI_SERVICE) as WifiManager
                val scanResults = wifiManager.scanResults
                Log.d(TAG, "extractSsid(method3): scanResults count=${scanResults?.size}")
                if (!scanResults.isNullOrEmpty()) {
                    // Find the scan result with the strongest signal
                    val bestResult = scanResults.maxByOrNull { it.level }
                    if (bestResult != null) {
                        val scanSsid = bestResult.SSID
                        Log.d(TAG, "extractSsid(method3): best scan result SSID=$scanSsid, level=${bestResult.level}")
                        if (!scanSsid.isNullOrBlank()) {
                            ssid = scanSsid
                        }
                    }
                }
            } catch (e: SecurityException) {
                Log.w(TAG, "extractSsid(method3): SecurityException accessing scanResults", e)
            } catch (e: Throwable) {
                Log.w(TAG, "extractSsid(method3): error accessing scanResults", e)
            }
        }

        if (ssid == null) {
            Log.w(TAG, "extractSsid: SSID is null after all 3 methods")
            return null
        }
        if (ssid == "<unknown ssid>") {
            Log.w(TAG, "extractSsid: SSID is <unknown ssid> after all 3 methods. This ROM may block SSID access entirely.")
            return null
        }
        return ssid
    }

    private fun normalizeSsid(ssid: String): String {
        return ssid.removeSurrounding("\"").trim()
    }

    private fun turnTunnelsOff() {
        applicationScope.launch {
            try {
                val tunnelManager = Application.getTunnelManager()
                val tunnels = tunnelManager.getTunnels()
                val runningTunnels = tunnels.filter { it.state == Tunnel.State.UP }
                val runningTunnelNames = runningTunnels.map { it.name }.toSet()
                Log.d(TAG, "turnTunnelsOff: ${runningTunnels.size} tunnels currently running: $runningTunnelNames")
                if (runningTunnels.isEmpty()) {
                    synchronized(lock) { weTurnedTunnelsOff = true }
                    Log.i(TAG, "No tunnels running, nothing to turn off")
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    runningTunnels.map { tunnel ->
                        async(SupervisorJob()) {
                            try {
                                tunnelManager.setTunnelState(tunnel, Tunnel.State.DOWN)
                                Log.i(TAG, "Turned off tunnel ${tunnel.name}")
                            } catch (e: Throwable) {
                                Log.e(TAG, "Failed to turn off tunnel ${tunnel.name}", e)
                            }
                        }
                    }.awaitAll()
                }
                UserKnobs.setRunningTunnels(runningTunnelNames)
                UserKnobs.setWifiAutoToggleTurnedOff(true)
                synchronized(lock) { weTurnedTunnelsOff = true }
                Log.i(TAG, "All running tunnels turned off, saved state: $runningTunnelNames")
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to turn tunnels off", e)
            }
        }
    }

    private fun turnTunnelsOn() {
        applicationScope.launch {
            try {
                val tunnelManager = Application.getTunnelManager()
                val currentlyRunning = tunnelManager.getTunnels().filter { it.state == Tunnel.State.UP }
                Log.d(TAG, "turnTunnelsOn: ${currentlyRunning.size} tunnels currently running before restore")
                val savedTunnels = UserKnobs.runningTunnels.first()
                Log.d(TAG, "turnTunnelsOn: saved tunnels in DataStore = $savedTunnels")
                tunnelManager.restoreState(true)
                UserKnobs.setWifiAutoToggleTurnedOff(false)
                synchronized(lock) {
                    weTurnedTunnelsOff = false
                    currentSsid = null
                }
                Log.i(TAG, "Tunnels restored")
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to restore tunnels", e)
            }
        }
    }
}
