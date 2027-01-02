package com.garlictransfer.core.ddp

import com.garlictransfer.core.DiscoveredConsole
import com.garlictransfer.core.DtException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer

class LanRoute(
    val local: Inet4Address,
    val prefix: Int,
    val name: String,
    private val bindDatagram: (DatagramSocket) -> Unit = {},
    private val bindStream: (Socket) -> Unit = {},
) {
    init {
        require(prefix in 1..32)
    }

    private val mask = -1 shl (32 - prefix)
    private val subnet = ByteBuffer.wrap(local.address).int and mask
    val localIp: String get() = local.hostAddress
    val broadcast: String? get() = if (prefix > 30) null else
        InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(subnet or mask.inv()).array()).hostAddress

    fun containsPeer(host: String): Boolean {
        val peer = ipv4(host) ?: return false
        if (peer == local || peer.isLoopbackAddress != local.isLoopbackAddress) return false
        val value = ByteBuffer.wrap(peer.address).int
        return value and mask == subnet &&
            (prefix == 31 || value != subnet && value != (subnet or mask.inv()))
    }

    fun bind(socket: DatagramSocket, port: Int = 0) {
        socket.bind(InetSocketAddress(local, port))
        bindDatagram(socket)
    }

    fun bind(socket: Socket, host: String) {
        if (':' !in host) socket.bind(InetSocketAddress(local, 0))
        bindStream(socket)
    }

    companion object {
        fun ipv4(host: String): Inet4Address? {
            val parts = host.split('.')
            if (parts.size != 4) return null
            val bytes = ByteArray(4)
            for ((index, part) in parts.withIndex()) {
                val octet = part.toIntOrNull() ?: return null
                if (octet !in 0..255 || part != octet.toString()) return null
                bytes[index] = octet.toByte()
            }
            if (bytes[0].toInt() and 255 !in 1..223) return null
            return InetAddress.getByAddress(bytes) as Inet4Address
        }
    }
}

class ConsoleMismatch : DtException("The PS5 does not match the selected console")

class VerifiedConsole internal constructor(val route: LanRoute, val console: DiscoveredConsole) {
    val peer = requireNotNull(LanRoute.ipv4(console.host))

    init {
        require(route.containsPeer(console.host))
        require(peer.isSiteLocalAddress || peer.isLinkLocalAddress || peer.isLoopbackAddress)
        require(Ddp.isPs5(console))
    }
}
