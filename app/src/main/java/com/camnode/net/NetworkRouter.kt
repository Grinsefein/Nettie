package com.camnode.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.camnode.service.NetworkPolicy
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Monitors active Android Networks, enumerates all reachable IPv4 interfaces
 * (wlan0, eth0, tun0 Tailscale/WireGuard, rndis0 USB tethering),
 * binds outbound Push sockets deterministically, and triggers immediate
 * stale-socket eviction when links drop or IP routes change.
 */
class NetworkRouter(
    context: Context,
    private val onActiveRouteChanged: (reason: String) -> Unit
) {
    private val tag = "NetworkRouter"
    private val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    data class InterfaceAddressInfo(val name: String, val ip: String)

    private val availableNetworks = ConcurrentHashMap<Network, NetworkCapabilities>()
    private val linkPropsMap = ConcurrentHashMap<Network, LinkProperties>()
    private val lastRouteKey = AtomicReference("")

    @Volatile private var policy: NetworkPolicy = NetworkPolicy.AUTO
    @Volatile private var pinnedInterfaceName: String = ""
    @Volatile private var callbackRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            cm.getNetworkCapabilities(network)?.let { availableNetworks[network] = it }
            cm.getLinkProperties(network)?.let { linkPropsMap[network] = it }
            checkRouteChange("available")
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            availableNetworks[network] = caps
            checkRouteChange("caps")
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            linkPropsMap[network] = linkProperties
            checkRouteChange("link_props")
        }

        override fun onLost(network: Network) {
            availableNetworks.remove(network)
            linkPropsMap.remove(network)
            checkRouteChange("lost")
        }
    }

    fun start(initialPolicy: NetworkPolicy, pinnedIface: String) {
        policy = initialPolicy
        pinnedInterfaceName = pinnedIface
        if (callbackRegistered) return
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, networkCallback)
            callbackRegistered = true
            seedExistingNetworks()
        } catch (t: Throwable) {
            Log.w(tag, "Failed registering NetworkCallback: ${t.message}")
        }
    }

    fun updatePolicy(newPolicy: NetworkPolicy, pinnedIface: String) {
        val changed = (newPolicy != policy) || (pinnedIface != pinnedInterfaceName)
        policy = newPolicy
        pinnedInterfaceName = pinnedIface
        if (changed) {
            onActiveRouteChanged("policy_changed")
        }
    }

    fun stop() {
        if (!callbackRegistered) return
        try {
            cm.unregisterNetworkCallback(networkCallback)
        } catch (_: Throwable) {}
        callbackRegistered = false
        availableNetworks.clear()
        linkPropsMap.clear()
    }

    /** Binds an outbound TCP/TLS socket to the preferred/pinned Android Network (API 21+). */
    fun bindSocketForPolicy(socket: Socket): Boolean {
        val selected = selectBestNetwork() ?: return false
        return try {
            selected.bindSocket(socket)
            true
        } catch (t: Throwable) {
            Log.w(tag, "bindSocket failed: ${t.message}")
            false
        }
    }

    fun selectBestNetwork(): Network? {
        if (availableNetworks.isEmpty()) seedExistingNetworks()

        val entries = availableNetworks.entries.toList()
        if (entries.isEmpty()) return cm.activeNetwork

        if (policy == NetworkPolicy.PINNED && pinnedInterfaceName.isNotBlank()) {
            for ((net, _) in entries) {
                val iface = linkPropsMap[net]?.interfaceName ?: continue
                if (iface.equals(pinnedInterfaceName, ignoreCase = true)) {
                    return net
                }
            }
            return null // Don't silently leak over unpinned interface
        }

        val candidates = entries.filter { (_, caps) ->
            when (policy) {
                NetworkPolicy.WIFI_ETH_ONLY ->
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                else -> true
            }
        }
        if (candidates.isEmpty()) return null

        // Prefer VPN (routes Tailscale/WireGuard), then Ethernet > Wi-Fi > Cellular
        return candidates.maxByOrNull { (_, caps) ->
            var score = 0
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 10
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> score += 100
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> score += 80
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> score += 60
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> score += 30
                else -> score += 10
            }
            score
        }?.key
    }

    fun getActiveNetworkInfoSnapshot(): Pair<String, String> {
        val net = selectBestNetwork()
        val lp = if (net != null) linkPropsMap[net] ?: try { cm.getLinkProperties(net) } catch (_: Throwable) { null } else null
        if (lp != null) {
            val iface = lp.interfaceName ?: "net"
            val ipv4 = lp.linkAddresses
                .mapNotNull { it.address as? Inet4Address }
                .firstOrNull { !it.isLoopbackAddress }
                ?.hostAddress
            if (!ipv4.isNullOrBlank()) {
                return iface to ipv4
            }
        }
        val first = enumerateIpv4Interfaces().firstOrNull()
        return if (first != null) first.name to first.ip else "none" to "0.0.0.0"
    }

    fun enumerateIpv4Interfaces(): List<InterfaceAddressInfo> {
        val result = ArrayList<InterfaceAddressInfo>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return result
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        result.add(InterfaceAddressInfo(nif.name, ip))
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(tag, "Interface enum failed: ${t.message}")
        }
        // Sort so eth/wlan/tun appear ahead of obscure interfaces
        result.sortBy { info ->
            when {
                info.name.startsWith("eth") -> 0
                info.name.startsWith("wlan") -> 1
                info.name.startsWith("tun") -> 2
                info.name.startsWith("wg") -> 2
                info.name.startsWith("rndis") -> 3
                else -> 5
            }
        }
        return result
    }

    private fun seedExistingNetworks() {
        try {
            @Suppress("DEPRECATION")
            val all = cm.allNetworks
            for (net in all) {
                cm.getNetworkCapabilities(net)?.let { availableNetworks[net] = it }
                cm.getLinkProperties(net)?.let { linkPropsMap[net] = it }
            }
        } catch (_: Throwable) {}
    }

    private fun checkRouteChange(reason: String) {
        val (iface, ip) = getActiveNetworkInfoSnapshot()
        val key = "$iface|$ip"
        val prev = lastRouteKey.getAndSet(key)
        if (prev.isNotEmpty() && prev != key) {
            Log.i(tag, "Active route changed ($reason): $prev -> $key")
            onActiveRouteChanged("$reason:$prev->$key")
        }
    }
}
