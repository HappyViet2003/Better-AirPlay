package io.github.happyviet2003.betterairplay.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import io.github.happyviet2003.betterairplay.R
import java.net.Inet4Address

/** Meldet das Netz, über das der Mac den Fernseher erreicht, oder null. Kabel geht vor WLAN. */
class NetworkMonitor(private val context: Context, private val onChanged: (NetworkState?) -> Unit) {
    private class Entry(val rank: Int, val state: NetworkState)

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val networks = LinkedHashMap<Network, Entry>()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        // Vor Android 8 folgt auf onAvailable kein onLinkPropertiesChanged.
        override fun onAvailable(network: Network) = refresh(network, connectivity.getLinkProperties(network))

        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = refresh(network, properties)

        override fun onLost(network: Network) {
            networks -= network
            publish()
        }
    }

    // Absichtlich ohne INTERNET-Fähigkeit: Der Spiegelung reicht das Heimnetz.
    fun start() = connectivity.registerNetworkCallback(NetworkRequest.Builder().build(), callback)

    fun stop() = connectivity.unregisterNetworkCallback(callback)

    private fun refresh(network: Network, properties: LinkProperties?) {
        val ip = properties?.linkAddresses.orEmpty().map { it.address }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
        val capabilities = connectivity.getNetworkCapabilities(network)
        val entry = when {
            ip == null || capabilities == null -> null
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ->
                Entry(0, NetworkState(context.getString(R.string.network_ethernet), ip))
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ->
                Entry(1, NetworkState(wifiName() ?: context.getString(R.string.network_wifi), ip))
            else -> Entry(2, NetworkState(context.getString(R.string.network_other), ip))
        }
        if (entry == null) networks -= network else networks[network] = entry
        publish()
    }

    private fun publish() = onChanged(networks.values.minByOrNull { it.rank }?.state)

    /** Ab Android 8.1 nur mit Standortfreigabe lesbar, dann bleibt es beim allgemeinen Namen. */
    @Suppress("DEPRECATION")
    private fun wifiName(): String? = context.applicationContext.getSystemService(WifiManager::class.java)
        .connectionInfo?.ssid?.trim('"')?.takeUnless { it.isBlank() || it == "<unknown ssid>" }
}
