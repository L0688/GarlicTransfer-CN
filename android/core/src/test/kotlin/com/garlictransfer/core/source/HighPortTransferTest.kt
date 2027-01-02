package com.garlictransfer.core.source

import com.garlictransfer.core.DiscoveredConsole
import com.garlictransfer.core.TransferEvent
import com.garlictransfer.core.UploadConfig
import com.garlictransfer.core.channel.Downloads
import com.garlictransfer.core.channel.DtChannel
import com.garlictransfer.core.ddp.Ddp
import com.garlictransfer.core.ddp.DdpAnnouncements
import com.garlictransfer.core.ddp.LanRoute
import com.garlictransfer.core.ddp.VerifiedConsole
import com.garlictransfer.core.gfp5.Gfp5
import com.garlictransfer.core.metadata.EntryManifest
import com.garlictransfer.core.metadata.Metadata
import com.garlictransfer.core.metadata.PayloadFile
import com.garlictransfer.core.metadata.toJson
import com.garlictransfer.core.oracle.LocalPskDeriver
import com.garlictransfer.core.power.Power
import com.garlictransfer.core.util.toHex
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

@Timeout(30)
class HighPortTransferTest {
    @TempDir lateinit var dir: File
    private val phone = LanRoute(requireNotNull(LanRoute.ipv4("127.0.0.2")), 8, "lo")
    private val console = DiscoveredConsole("127.0.0.1", "PS5", "PS5", "5C843CC6D727", "14200007", "1004", "", "")
    private val target = VerifiedConsole(phone, console)
    private val events = Events()
    private val keys = LocalPskDeriver()
    private val metadata get() = File(dir, "metadata.db")
    private val assets get() = File(dir, "assets")

    private fun configuration(): UploadConfig {
        val command = generateSequence { TestPorts.take() }.first { port ->
            port < 65535 && runCatching { ServerSocket(port + 1, 1, phone.local).close() }.isSuccess
        }
        return UploadConfig(metadata.path, assets.path, commandPort = command, dataPort = command + 1,
            discoveryPort = TestPorts.take(), highPortTarget = target, autoPowerDelayMs = 20,
            expectedHostId = console.hostId, useLocalPsk = true)
    }

    private fun receiver(): DatagramSocket = (49152..49167).firstNotNullOf { port ->
        runCatching { DatagramSocket(port, target.peer) }.getOrNull()
    }.apply { soTimeout = 3000 }

    private fun power(host: String = console.hostId): ByteArray =
        Power.buildPowerRequestBody(0x14200007, 2, host, Power.accountHashPrefix("72623859790382856"))

    @Test
    fun `a save travels over the announced command port and adjacent data port without prior SRCH`() {
        val config = configuration()
        val payload = ByteArray(256 * 1024) { (it % 251).toByte() }
        val path = "/user/home/138c0dbf/savedata_prospero/PPSA01289/sdimg0"
        File(assets, "137").mkdirs()
        File(assets, "137/sdimg0").writeBytes(payload)
        val file = PayloadFile(path, "sdimg0", payload.size.toLong(),
            MessageDigest.getInstance("SHA-256").digest(payload).toHex(),
            Gfp5.build(137L, payload.size.toLong(), path).toHex())
        File(assets, "manifest.json").writeText(EntryManifest(137L, mutableListOf(file), Gfp5.finalHeader(137L).toHex()).toJson())
        Metadata.createMetadata(dbFactory = jdbcSqlDbFactory(), output = metadata, userId = "138c0dbf",
            titleId = "PPSA01289", entryId = 137L, assets = assets, userName = "emulated")

        val connectedPorts = mutableListOf<Int>()
        val route = LanRoute(target.peer, 8, "lo", bindStream = { socket ->
            assertEquals(target.peer, socket.localAddress)
            connectedPorts += socket.localPort
        })
        receiver().use { search ->
            UploadServer(config, jdbcSqlDbFactory(), events).use { server ->
                server.start()
                val packet = DatagramPacket(ByteArray(1024), 1024)
                search.receive(packet)
                assertEquals(phone.local, packet.address)
                assertEquals(config.discoveryPort, packet.port)
                val reply = String(packet.data, 0, packet.length)
                val commandPort = requireNotNull(Ddp.field(reply, "host-request-port")).toInt()
                assertEquals(config.commandPort, commandPort)
                assertEquals("GarlicTransfer", Ddp.field(reply, "host-name"))
                DtChannel(phone.localIp, commandPort, keys, route = route).use { control ->
                    control.connect()
                    val sub = control.request(0x91, power())
                    assertEquals(33L, control.response(0x91, sub).result)
                    val approval = control.response(0x91, sub)
                    assertEquals(0L, approval.result)
                    assertArrayEquals(ipv4MappedBytes(phone.local.address), approval.body.copyOfRange(48, 64))
                    DtChannel(phone.localIp, commandPort + 1, keys, route = route).use { data ->
                        data.connect()
                        val output = File(dir, "received").apply { mkdirs() }
                        assertArrayEquals(metadata.readBytes(), Downloads.downloadMetadata(data, output).readBytes())
                        Downloads.downloadEntry(data, 137L, output)
                        assertArrayEquals(payload, File(output, "137/sdimg0").readBytes())
                        assertEquals(setOf(137L), Downloads.indexDownloadedManifests(output))
                    }
                    assertEquals(0L, control.response(0x94, control.request(0x94, ByteArray(8))).result)
                }
                assertEquals(2, connectedPorts.size)
                assertTrue(connectedPorts.all { it >= 1024 })
                assertTrue(server.isRunning)
                assertFalse(events.snapshot().any { it is TransferEvent.Error })
            }
        }
        DatagramSocket(config.discoveryPort, phone.local).close()
    }

    @Test
    fun `unselected peers and early data cannot start sessions and a wrong console ID aborts`() {
        val config = configuration()
        UploadServer(config, jdbcSqlDbFactory(), events).use { server ->
            server.start()
            Socket().use { other ->
                other.bind(InetSocketAddress("127.0.0.3", 0))
                other.connect(InetSocketAddress(phone.local, config.commandPort))
                other.soTimeout = 1500
                assertEquals(-1, other.getInputStream().read())
            }
            Socket(phone.local, config.dataPort).use { early ->
                early.soTimeout = 1500
                assertEquals(-1, early.getInputStream().read())
            }
            FakeConsole(phone.localIp, config.commandPort).use { client ->
                client.handshake()
                client.request(0x91, power("000000000001"))
                assertTrue(events.waitFor { it is TransferEvent.Error && "console ID" in it.message })
                assertFalse(server.isRunning)
            }
        }
    }

    @Test
    fun `cancelling while waiting releases all three high ports immediately`() {
        val config = configuration()
        repeat(2) {
            receiver().use { peer ->
                UploadServer(config, jdbcSqlDbFactory(), events).use { server ->
                    server.start()
                    peer.receive(DatagramPacket(ByteArray(512), 512))
                    server.stop()
                    assertFalse(server.isRunning)
                }
            }
            DatagramSocket(config.discoveryPort, phone.local).close()
            ServerSocket(config.commandPort, 1, phone.local).close()
            ServerSocket(config.dataPort, 1, phone.local).close()
        }
        assertFalse(events.snapshot().any { it is TransferEvent.Error })
    }

    @Test
    fun `announcements expire independently of open sockets and can be cancelled`() {
        DatagramSocket(0, phone.local).use { sender ->
            DatagramSocket(0, target.peer).use { search ->
                val packet = DatagramPacket(ByteArray(128), 128, target.peer, search.localPort)
                var expired = false
                val message = "HTTP/1.1 200 Ok\nhost-request-port:11004\n".toByteArray()
                val announcer = DdpAnnouncements(target, sender, message, waitMs = 100)
                announcer.noteSearch(packet)
                announcer.run { expired = true }
                assertTrue(expired)
                assertFalse(sender.isClosed)
                search.soTimeout = 300
                search.receive(packet)
                assertEquals(sender.localPort, packet.port)
                val cancelled = DdpAnnouncements(target, sender, message)
                cancelled.noteSearch(DatagramPacket(ByteArray(1), 1, target.peer, search.localPort))
                cancelled.close()
                cancelled.run { error("cancelled announcement timed out") }
                assertThrows<SocketTimeoutException> { search.receive(packet) }
            }
        }
    }
}
