package com.garlictransfer.android.session

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.garlictransfer.android.R
import com.garlictransfer.android.root.PortLease
import com.garlictransfer.android.settings.ListenerPorts
import com.garlictransfer.core.DtException
import com.garlictransfer.core.ddp.ConsoleMismatch
import com.garlictransfer.core.ddp.Ddp
import com.garlictransfer.core.ddp.LanRoute
import com.garlictransfer.core.ddp.VerifiedConsole
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException

object ConsoleLan {
    @Suppress("DEPRECATION")
    fun routes(context: Context): List<LanRoute> {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val active = manager.activeNetwork
        return manager.allNetworks.sortedByDescending { it == active }.flatMap { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@flatMap emptyList()
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return@flatMap emptyList()
            val properties = manager.getLinkProperties(network) ?: return@flatMap emptyList()
            properties.linkAddresses.mapNotNull { link ->
                val local = link.address as? Inet4Address ?: return@mapNotNull null
                if (local.isLoopbackAddress || local.isAnyLocalAddress || link.prefixLength !in 1..32) return@mapNotNull null
                LanRoute(local, link.prefixLength, properties.interfaceName.orEmpty(), network::bindSocket, network::bindSocket)
            }
        }
    }

    fun select(routes: List<LanRoute>, host: String): LanRoute? =
        routes.filter { it.containsPeer(host) }.maxByOrNull { it.prefix }

    fun verify(context: Context, host: String, hostId: String?, firmware: String? = null): VerifiedConsole {
        val peer = LanRoute.ipv4(host)
        if (peer == null || !peer.isSiteLocalAddress && !peer.isLinkLocalAddress) {
            throw DtException(context.getString(R.string.lan_invalid_ip))
        }
        val routes = routes(context)
        if (routes.any { it.local == peer }) throw DtException(context.getString(R.string.lan_invalid_ip))
        val route = select(routes, host) ?: throw DtException(context.getString(R.string.lan_no_route))
        try {
            val target = Ddp.verify(route, host, hostId)
            if (firmware != null && !firmware.equals(target.console.firmware, true)) throw ConsoleMismatch()
            return target
        } catch (failure: ConsoleMismatch) {
            throw DtException(context.getString(R.string.upload_host_changed), failure)
        } catch (failure: SocketTimeoutException) {
            throw DtException(context.getString(R.string.lan_unreachable, host), failure)
        }
    }

    fun describe(route: LanRoute) = "${route.name} ${route.localIp}/${route.prefix}"

    fun diagnostics(context: Context): String {
        val routes = routes(context)
        if (routes.isEmpty()) return context.getString(R.string.lan_no_route)
        if (!PortLease.reserve("diagnostics")) return context.getString(R.string.ports_busy)
        return try {
            routes.joinToString("\n\n") { route ->
                val ports = ListenerPorts.HIGH
                val status = runCatching {
                    ServerSocket().use { command ->
                        command.bind(InetSocketAddress(route.local, ports.command))
                        ServerSocket().use { data ->
                            data.bind(InetSocketAddress(route.local, ports.data))
                            DatagramSocket(null).use { route.bind(it, ports.discovery) }
                        }
                    }
                    context.getString(R.string.lan_ports_ok)
                }.getOrElse { it.message.orEmpty().take(160) }
                "${describe(route)}\nTCP ${ports.command}/${ports.data} · UDP ${ports.discovery}\n$status"
            }
        } finally {
            PortLease.free("diagnostics")
        }
    }
}
