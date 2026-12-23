package com.github.kr328.clash.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.getSystemService
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * The phone's LAN IPv4 address, for display next to the LAN sharing port.
 *
 * While the VPN is up the active network is the TUN, so this walks all
 * networks and picks a non-VPN Wi-Fi (then Ethernet) network's link
 * address instead — never the TUN's own 172.19.x.x. Falls back to
 * interface enumeration for the hotspot case, where the AP interface is
 * not a ConnectivityManager network. Returns null when there is no LAN
 * address (e.g. cellular only); the caller hides the line then.
 */
fun Context.queryLanIpv4(): String? {
    val connectivity = getSystemService<ConnectivityManager>() ?: return null

    val candidates = connectivity.allNetworks.mapNotNull { network ->
        val capabilities = connectivity.getNetworkCapabilities(network)
            ?: return@mapNotNull null
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
            return@mapNotNull null
        val priority = when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
            else -> return@mapNotNull null
        }
        val address = connectivity.getLinkProperties(network)
            ?.linkAddresses
            ?.firstOrNull { it.address is Inet4Address && it.address.isSiteLocalAddress }
            ?.address
            ?: return@mapNotNull null
        priority to address.hostAddress
    }

    candidates.minByOrNull { it.first }?.second?.let { return it }

    // Hotspot: wlan*/ap* interfaces carry the gateway address but are not
    // registered as networks.
    return runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .sortedBy {
                when {
                    it.name.startsWith("wlan") -> 0
                    it.name.startsWith("ap") -> 1
                    it.name.startsWith("eth") -> 2
                    else -> 3
                }
            }
            .firstNotNullOfOrNull { iface ->
                if (iface.name.startsWith("tun") || iface.name.startsWith("rmnet"))
                    return@firstNotNullOfOrNull null
                iface.inetAddresses.toList()
                    .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
                    ?.hostAddress
            }
    }.getOrNull()
}
