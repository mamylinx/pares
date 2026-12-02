package com.pares.app.sync

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

internal const val WIFI_UNAVAILABLE = "No active Wi-Fi connection"

internal class WifiConnection(private val context: Context) {
    private val networkBindingLock = Any()

    companion object {
        private const val WIFI_SSID_TIMEOUT_MS = 1_500L
    }

    fun <T> withWorkspaceNetwork(
        cm: ConnectivityManager,
        network: Network,
        operation: (() -> Boolean) -> T,
    ): T = synchronized(networkBindingLock) {
        val lost = AtomicBoolean(false)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(disconnected: Network) {
                if (disconnected == network) lost.set(true)
            }
        }
        cm.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            callback,
        )
        try {
            check(cm.bindProcessToNetwork(network)) { "Could not bind to Wi-Fi" }
            operation(lost::get)
        } finally {
            cm.bindProcessToNetwork(null)
            cm.unregisterNetworkCallback(callback)
        }
    }

    suspend fun readCurrentWifiSsid(): String? = withContext(Dispatchers.IO) {
        if (!canReadWifiSsid()) return@withContext null
        try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val defaultNetwork = cm.activeNetwork
            val networks = directWifiNetworks(cm)
            val selected = selectWifiNetwork(defaultNetwork, networks) ?: return@withContext null

            var usedLegacyInfo = false
            val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                awaitWifiSsid(cm, selected)
            } else {
                val capabilities = cm.getNetworkCapabilities(selected)
                val networkSsid = extractSsid(capabilities?.transportInfo as? WifiInfo)
                networkSsid ?: if (networks.singleOrNull() == selected) {
                    usedLegacyInfo = true
                    readLegacyWifiSsid()
                } else {
                    null
                }
            } ?: return@withContext null

            val currentDefault = cm.activeNetwork
            val currentNetworks = directWifiNetworks(cm)
            if (selectWifiNetwork(currentDefault, currentNetworks) != selected) return@withContext null
            if (usedLegacyInfo && currentNetworks.singleOrNull() != selected) return@withContext null
            ssid.takeIf { canReadWifiSsid() }
        } catch (_: SecurityException) {
            null
        }
    }

    private fun canReadWifiSsid(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED &&
            context.getSystemService(LocationManager::class.java).isLocationEnabled

    @Suppress("DEPRECATION")
    private fun directWifiNetworks(cm: ConnectivityManager): List<Network> =
        cm.allNetworks.filter { network ->
            val capabilities = cm.getNetworkCapabilities(network) ?: return@filter false
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }

    private fun selectWifiNetwork(defaultNetwork: Network?, networks: List<Network>): Network? =
        if (defaultNetwork in networks) defaultNetwork else networks.singleOrNull()

    fun currentWifiNetwork(cm: ConnectivityManager): Network? =
        selectWifiNetwork(cm.activeNetwork, directWifiNetworks(cm))

    fun connectivityManager(): ConnectivityManager =
        context.getSystemService(ConnectivityManager::class.java)

    @RequiresApi(Build.VERSION_CODES.S)
    private suspend fun awaitWifiSsid(cm: ConnectivityManager, selected: Network): String? {
        val result = CompletableDeferred<String?>()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (network != selected) return
                val ssid = extractSsid(capabilities.transportInfo as? WifiInfo) ?: return
                result.complete(ssid)
            }

            override fun onLost(network: Network) {
                if (network == selected) result.complete(null)
            }
        }

        try {
            cm.registerNetworkCallback(request, callback)
        } catch (_: RuntimeException) {
            return null
        }
        return try {
            withTimeoutOrNull(WIFI_SSID_TIMEOUT_MS.milliseconds) { result.await() }
        } finally {
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
    }

    /**
     * Locates an active non-VPN Wi-Fi network matching [expectedSsid].
     *
     * On Android 12+ (API 31+), synchronous [ConnectivityManager.getNetworkCapabilities]
     * returns a redacted [WifiInfo] (`<unknown ssid>`), so we also register a short-lived
     * [ConnectivityManager.NetworkCallback] with [ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO].
     */
    fun probeOfficeWifiNetwork(
        cm: ConnectivityManager,
        expectedSsid: String,
    ): Pair<Network?, String?> {
        val targetSsid = expectedSsid.trim()
        var hasWifiNetwork = false
        var firstObservedSsid: String? = null

        @Suppress("DEPRECATION")
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
            hasWifiNetwork = true
            val ssid = readSsid(caps)
            if (ssid != null) {
                firstObservedSsid = firstObservedSsid ?: ssid
                if (ssid == targetSsid) {
                    return network to ssid
                }
            }
        }

        if (!hasWifiNetwork || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return null to firstObservedSsid
        }

        val matchedNetwork = AtomicReference<Network?>(null)
        val callbackSsid = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val ssid = extractSsid(networkCapabilities.transportInfo as? WifiInfo) ?: return
                callbackSsid.compareAndSet(null, ssid)
                if (ssid == targetSsid && matchedNetwork.compareAndSet(null, network)) {
                    latch.countDown()
                }
            }
        }

        try {
            cm.registerNetworkCallback(request, callback)
            latch.await(WIFI_SSID_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } finally {
            runCatching { cm.unregisterNetworkCallback(callback) }
        }

        val matched = matchedNetwork.get()
        val observed = if (matched != null) targetSsid else (callbackSsid.get() ?: firstObservedSsid)
        return matched to observed
    }

    fun describeWifiBlock(observedSsid: String?, expectedSsid: String): String {
        return when (observedSsid) {
            null -> "Wi-Fi unavailable or SSID hidden"
            else -> "Connected to $observedSsid. Join $expectedSsid and try again."
        }
    }

    private fun readSsid(caps: NetworkCapabilities): String? =
        extractSsid(caps.transportInfo as? WifiInfo) ?: readLegacyWifiSsid()

    private fun readLegacyWifiSsid(): String? {
        @Suppress("DEPRECATION")
        val legacyInfo = context.applicationContext
            .getSystemService(WifiManager::class.java)
            ?.connectionInfo
        return extractSsid(legacyInfo)
    }

    private fun extractSsid(info: WifiInfo?): String? {
        val raw = info?.ssid ?: return null
        val normalized = raw.removePrefix("\"").removeSuffix("\"")
        return normalized.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
    }
}
