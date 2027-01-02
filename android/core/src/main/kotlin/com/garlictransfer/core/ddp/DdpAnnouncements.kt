package com.garlictransfer.core.ddp

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class DdpAnnouncements(
    private val target: VerifiedConsole,
    private val socket: DatagramSocket,
    private val reply: ByteArray,
    private val waitMs: Long = 300_000,
) : AutoCloseable {
    private val stopped = CountDownLatch(1)
    private val deadline = System.nanoTime() + waitMs.coerceIn(1, 300_000) * 1_000_000L

    @Volatile private var search: Pair<Int, Long>? = null
    @Volatile var connected = false

    fun noteSearch(packet: DatagramPacket) {
        if (packet.address == target.peer && packet.port in 1024..65535) {
            search = packet.port to System.nanoTime()
        }
    }

    override fun close() {
        stopped.countDown()
    }

    private fun waiting(): Boolean =
        stopped.count != 0L && !socket.isClosed && System.nanoTime() < deadline

    private fun knownPort(): Int? = search?.takeIf { System.nanoTime() - it.second < 60_000_000_000L }?.first

    fun run(onTimeout: () -> Unit) {
        require(socket.localAddress == target.route.local && socket.localPort >= 1024)
        val packet = DatagramPacket(reply, reply.size, InetSocketAddress(target.peer, 49152))
        var nextPort = 49152
        while (waiting()) {
            val known = knownPort()
            val delay = when {
                connected -> 200L
                known != null -> {
                    packet.port = known
                    socket.send(packet)
                    1000L
                }
                else -> {
                    // PS5 Data Transfer uses a dynamic search port. Only send SRCH replies to the verified peer.
                    for (index in 1..16) {
                        if (!waiting() || connected || knownPort() != null) break
                        packet.port = nextPort
                        socket.send(packet)
                        nextPort = if (nextPort == 65535) 49152 else nextPort + 1
                    }
                    16L
                }
            }
            val remaining = deadline - System.nanoTime()
            if (stopped.await(minOf(TimeUnit.MILLISECONDS.toNanos(delay), remaining), TimeUnit.NANOSECONDS)) return
        }
        if (!connected && stopped.count != 0L && !socket.isClosed) onTimeout()
    }
}
