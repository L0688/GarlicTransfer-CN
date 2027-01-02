package com.garlictransfer.core.pair

import com.garlictransfer.core.DtException
import com.garlictransfer.core.DiscoveredConsole
import com.garlictransfer.core.ddp.LanRoute
import com.garlictransfer.core.ddp.VerifiedConsole
import com.garlictransfer.core.PairingOptions
import com.garlictransfer.core.TransferEvent
import com.garlictransfer.core.TransferListener
import com.garlictransfer.core.oracle.KeyDeriver
import com.garlictransfer.core.oracle.LocalPskDeriver
import com.garlictransfer.core.source.Events
import com.garlictransfer.core.source.FakeConsole
import com.garlictransfer.core.source.TestPorts
import com.garlictransfer.core.source.udpExchange
import com.garlictransfer.core.util.toHex
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir

@Timeout(30)
class PairingTest {

    @TempDir
    lateinit var tempDir: File

    private fun options(discoveryPort: Int = TestPorts.take(), commandPort: Int = TestPorts.take(), duration: Int = 5): PairingOptions =
        PairingOptions(
            ps5Ip = "127.0.0.1",
            hostId = "202122232425",
            systemVersion = "14220000",
            oracleHost = "127.0.0.1",
            oraclePort = 9022,
            prefixPath = File(tempDir, "pairing-prefix.bin").absolutePath,
            durationSec = duration,
            bindIp = "127.0.0.1",
            discoveryPort = discoveryPort,
            commandPort = commandPort,
        )

    private class PairRun(val thread: Thread, val error: AtomicReference<Throwable?>, val result: AtomicReference<File?>)

    private fun runPair(options: PairingOptions, deriver: KeyDeriver = LocalPskDeriver(), listener: TransferListener? = null, stop: Pairing.Stop = Pairing.Stop()): PairRun {
        val error = AtomicReference<Throwable?>()
        val result = AtomicReference<File?>()
        val thread = Thread({
            try {
                result.set(Pairing.pair(options, deriver, listener, stop))
            } catch (t: Throwable) {
                error.set(t)
            }
        }, "pair-under-test")
        thread.isDaemon = true
        thread.start()
        return PairRun(thread, error, result)
    }

    private fun awaitFinished(run: PairRun) {
        run.thread.join(25_000)
        assertFalse(run.thread.isAlive, "pair() did not finish")
    }

    @Test
    fun `discovery reply advertises the selected firmware and route`() {
        val search = String(Pairing.discoveryReply("SRCH", "192.0.2.5", "14220000", 1004)!!)
        assertTrue(search.contains("host-name:GarlicTransfer Pairing\n"))
        assertTrue(search.contains("system-version:14220000\n"))
        assertTrue(search.contains("host-request-port:1004\n"))
        val launch = String(Pairing.discoveryReply("LAUNCH4", "192.0.2.5", "14220000", 1004)!!)
        assertTrue(launch.contains("host-address:00000000000000000000ffffc0000205\n"))
        assertNull(Pairing.discoveryReply("OTHER", "192.0.2.5", "14220000", 1004))
    }

    @Test
    fun `validation rejects bad target host version and path`() {
        val base = options()
        base.copy(hostId = "not-a-host").let { assertThrows(DtException::class.java) { Pairing.pair(it, LocalPskDeriver()) } }
        base.copy(hostId = "2021222324").let { assertThrows(DtException::class.java) { Pairing.pair(it, LocalPskDeriver()) } }
        base.copy(systemVersion = "14.22").let { assertThrows(DtException::class.java) { Pairing.pair(it, LocalPskDeriver()) } }
        base.copy(ps5Ip = "::1").let { assertThrows(DtException::class.java) { Pairing.pair(it, LocalPskDeriver()) } }
        base.copy(ps5Ip = "not-an-ip").let { assertThrows(DtException::class.java) { Pairing.pair(it, LocalPskDeriver()) } }
        base.copy(oraclePort = 0).let { assertThrows(DtException::class.java) { Pairing.pair(it, LocalPskDeriver()) } }
        base.copy(oraclePort = 65536).let { assertThrows(DtException::class.java) { Pairing.pair(it, LocalPskDeriver()) } }
        base.copy(prefixPath = "").let { assertThrows(DtException::class.java) { Pairing.pair(it, LocalPskDeriver()) } }
        base.copy(prefixPath = "relative-prefix.bin").let { assertThrows(DtException::class.java) { Pairing.pair(it, LocalPskDeriver()) } }
        base.copy(durationSec = 0).let { assertThrows(DtException::class.java) { Pairing.pair(it, LocalPskDeriver()) } }
        base.copy(durationSec = 1801).let { assertThrows(DtException::class.java) { Pairing.pair(it, LocalPskDeriver()) } }
    }

    @Test
    fun `valid options with no console time out`() {
        val opts = options(duration = 1)
        val events = Events()
        val error = assertThrows(DtException::class.java) { Pairing.pair(opts, LocalPskDeriver(), events) }
        assertEquals("pairing timed out", error.message)
        assertTrue(events.snapshot().any { it is TransferEvent.Error })
    }

    // Cancel left the listener, and the ports opened with root, until the end of the wait.
    @Test
    fun `cancel closes the listener at once and frees the ports`() {
        val options = options(duration = 1800)
        val stop = Pairing.Stop()
        val events = Events()
        val run = runPair(options, listener = events, stop = stop)
        Thread.sleep(300)
        val started = System.nanoTime()
        stop.stop()
        run.thread.join(5_000)
        assertFalse(run.thread.isAlive)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000)
        assertTrue(run.error.get() is Pairing.Stopped)
        java.net.ServerSocket(options.commandPort).close()
        DatagramSocket(options.discoveryPort).close()
    }

    @Test
    fun `cancel also ends the wait for the keys`() {
        val stop = Pairing.Stop()
        val thread = Thread { runCatching { stop.sleep(600_000) } }.apply { start() }
        Thread.sleep(200)
        stop.stop()
        thread.join(2_000)
        assertFalse(thread.isAlive)
        assertThrows(Pairing.Stopped::class.java) { stop.sleep(1) }
    }

    @Test
    fun `high port pairing announces only to the selected console and frees its listener`() {
        val route = LanRoute(requireNotNull(LanRoute.ipv4("127.0.0.2")), 8, "lo")
        val base = options()
        val console = DiscoveredConsole(base.ps5Ip, "Test", "PS5", base.hostId, base.systemVersion, "1004", "", "")
        val opts = base.copy(highPortTarget = VerifiedConsole(route, console))
        val events = Events()
        val stop = Pairing.Stop()
        val run = runPair(opts, listener = events, stop = stop)
        try {
            assertTrue(events.waitFor { it is TransferEvent.Status })
            DatagramSocket(0, InetAddress.getByName(opts.ps5Ip)).use { peer ->
                val search = "SRCH * HTTP/1.1\n".toByteArray()
                peer.send(DatagramPacket(search, search.size, route.local, opts.discoveryPort))
                peer.soTimeout = 2500
                val packet = DatagramPacket(ByteArray(512), 512)
                repeat(2) {
                    peer.receive(packet)
                    assertEquals(route.local, packet.address)
                    assertEquals(opts.discoveryPort, packet.port)
                    val text = String(packet.data, 0, packet.length)
                    assertTrue(text.contains("host-request-port:${opts.commandPort}\n"))
                    assertTrue(text.contains("host-name:GarlicTransfer Pairing"))
                }
            }
            FakeConsole(route.localIp, opts.commandPort).use { client ->
                client.handshake()
                client.request(0x91, ByteArray(88) { it.toByte() })
                assertEquals(-1, client.socket.getInputStream().read())
            }
            awaitFinished(run)
            assertNull(run.error.get())
            assertArrayEquals(ByteArray(32) { it.toByte() }, run.result.get()!!.readBytes())
            DatagramSocket(opts.discoveryPort, route.local).close()
        } finally {
            stop.stop()
        }
    }

    @Test
    fun `cancelling a high port pairing releases both listeners without saving a prefix`() {
        val route = LanRoute(requireNotNull(LanRoute.ipv4("127.0.0.2")), 8, "lo")
        val base = options(duration = 300)
        val console = DiscoveredConsole(base.ps5Ip, "Test", "PS5", base.hostId, base.systemVersion, "1004", "", "")
        val opts = base.copy(highPortTarget = VerifiedConsole(route, console))
        val events = Events()
        val stop = Pairing.Stop()
        val run = runPair(opts, listener = events, stop = stop)
        try {
            assertTrue(events.waitFor { it is TransferEvent.Status })
        } finally {
            stop.stop()
        }
        awaitFinished(run)
        assertTrue(run.error.get() is Pairing.Stopped)
        assertFalse(File(opts.prefixPath).exists())
        DatagramSocket(opts.discoveryPort, route.local).close()
        java.net.ServerSocket(opts.commandPort, 1, route.local).close()
    }

    @Test
    fun `one encrypted request pairs without an answer`() {
        val opts = options()
        val events = Events()
        val run = runPair(opts, listener = events)
        assertTrue(events.waitFor(5000) { it is TransferEvent.Status && it.message.contains("Pairing listener ready") })

        val search = udpExchange(opts.discoveryPort, "SRCH * HTTP/1.1\n")
        assertTrue(search.contains("host-name:GarlicTransfer Pairing\n"))
        assertTrue(search.contains("system-version:14220000\n"))
        assertTrue(search.contains("host-request-port:${opts.commandPort}\n"))
        val launch = udpExchange(opts.discoveryPort, "LAUNCH4 * HTTP/1.1\n")
        assertTrue(launch.contains("host-network:0\n"))
        assertTrue(launch.contains("host-address:00000000000000000000ffff7f000001\n"))

        val prefix = ByteArray(32) { it.toByte() }
        val body = prefix + ByteArray(56) { (32 + it).toByte() }
        FakeConsole("127.0.0.1", opts.commandPort).use { client ->
            client.handshake()
            client.request(0x91, body)
            assertEquals(-1, client.socket.getInputStream().read(), "pairing must not send an encrypted response")
        }
        awaitFinished(run)
        assertNull(run.error.get())
        val saved = run.result.get()
        assertNotNull(saved)
        assertEquals(File(opts.prefixPath), saved)
        assertArrayEquals(prefix, saved!!.readBytes())
        assertTrue(events.snapshot().any { it is TransferEvent.Done && it.message == "paired" })
    }

    @Test
    fun `a PS5 that hangs up is paired when the keys arrive`() {
        val opts = options(duration = 2)
        val events = Events()
        val slow = KeyDeriver { client, server ->
            Thread.sleep(1500)
            LocalPskDeriver().derive(client, server)
        }
        val run = runPair(opts, slow, events)
        assertTrue(events.waitFor(5000) { it is TransferEvent.Status && it.message.contains("Pairing listener ready") })
        val prefix = ByteArray(32) { it.toByte() }
        // A first try that leaves before its request does not end the pairing.
        FakeConsole("127.0.0.1", opts.commandPort).use { it.handshake() }
        assertTrue(events.waitFor(5000) { it is TransferEvent.Status && it.message.contains("Still listening") })
        Thread.sleep(800)
        FakeConsole("127.0.0.1", opts.commandPort).use { client ->
            client.handshake()
            client.request(0x91, prefix + ByteArray(56) { (32 + it).toByte() })
        }
        awaitFinished(run)
        assertNull(run.error.get())
        assertArrayEquals(prefix, run.result.get()!!.readBytes())
    }

    @Test
    fun `host id mismatch saves nothing and fails`() {
        val opts = options()
        val events = Events()
        val run = runPair(opts, listener = events)
        assertTrue(events.waitFor(5000) { it is TransferEvent.Status && it.message.contains("Pairing listener ready") })

        val prefix = ByteArray(32) { (0xA0 + it).toByte() }
        val body = prefix + ByteArray(56) { (32 + it).toByte() }
        body[32] = 0x00
        body[33] = 0x11
        FakeConsole("127.0.0.1", opts.commandPort).use { client ->
            client.handshake()
            client.request(0x91, body)
            assertEquals(-1, client.socket.getInputStream().read())
        }
        awaitFinished(run)
        val error = run.error.get()
        assertTrue(error is DtException)
        assertEquals("Data Transfer request did not match the selected console", error!!.message)
        assertFalse(File(opts.prefixPath).exists())
        val reported = events.snapshot().filterIsInstance<TransferEvent.Error>().first().message
        assertFalse(reported.contains(prefix.toHex()), "the error must not echo the request: $reported")
    }

    @Test
    fun `non empty completion record fails the handshake`() {
        val opts = options()
        val events = Events()
        val run = runPair(opts, listener = events)
        assertTrue(events.waitFor(5000) { it is TransferEvent.Status && it.message.contains("Pairing listener ready") })

        FakeConsole("127.0.0.1", opts.commandPort).use { client ->
            client.handshake(completion = byteArrayOf(1))
            client.request(0x91, ByteArray(88))
            assertEquals(-1, client.socket.getInputStream().read())
        }
        awaitFinished(run)
        assertTrue(run.error.get() is DtException)
        assertEquals("unexpected handshake completion", run.error.get()!!.message)
        assertFalse(File(opts.prefixPath).exists())
    }

    @Test
    fun `body overshoot fails the request`() {
        val opts = options()
        val events = Events()
        val run = runPair(opts, listener = events)
        assertTrue(events.waitFor(5000) { it is TransferEvent.Status && it.message.contains("Pairing listener ready") })

        FakeConsole("127.0.0.1", opts.commandPort).use { client ->
            client.handshake()
            client.sendRecord(com.garlictransfer.core.crypto.CommandHeader(0x91, 2, 0x130, 0, 88).pack())
            client.sendRecord(ByteArray(100))
            assertEquals(-1, client.socket.getInputStream().read())
        }
        awaitFinished(run)
        assertTrue(run.error.get() is DtException)
        assertEquals("invalid Data Transfer request length", run.error.get()!!.message)
        assertFalse(File(opts.prefixPath).exists())
    }

    @Test
    fun `packets and connections from another address are ignored`() {
        val opts = options(duration = 2).let { it.copy(ps5Ip = "127.0.0.2", bindIp = null) }
        val events = Events()
        val run = runPair(opts, listener = events)
        assertTrue(events.waitFor(5000) { it is TransferEvent.Status && it.message.contains("Pairing listener ready") })

        val udp = DatagramSocket()
        udp.soTimeout = 800
        try {
            val payload = "SRCH * HTTP/1.1\n".toByteArray(Charsets.US_ASCII)
            udp.send(DatagramPacket(payload, payload.size, InetAddress.getByName("127.0.0.1"), opts.discoveryPort))
            assertThrows(SocketTimeoutException::class.java) { udp.receive(DatagramPacket(ByteArray(256), 256)) }
        } finally {
            udp.close()
        }
        java.net.Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress("127.0.0.1", opts.commandPort), 2000)
            socket.soTimeout = 3000
            assertEquals(-1, socket.getInputStream().read(), "a connection from the wrong address must be closed unanswered")
        }
        awaitFinished(run)
        assertTrue(run.error.get() is DtException)
        assertEquals("pairing timed out", run.error.get()!!.message)
        assertFalse(File(opts.prefixPath).exists())
    }

    @Test
    fun `save prefix writes exactly 32 bytes and replaces atomically`() {
        val dest = File(tempDir, "private/pairing-prefix.bin")
        Pairing.savePrefix(ByteArray(32) { it.toByte() }, dest)
        assertArrayEquals(ByteArray(32) { it.toByte() }, dest.readBytes())

        Pairing.savePrefix(ByteArray(32) { (31 - it).toByte() }, dest)
        assertArrayEquals(ByteArray(32) { (31 - it).toByte() }, dest.readBytes())
        assertEquals(listOf(dest.name), dest.parentFile.list()!!.toList(), "no temporary files may be left behind")

        assertThrows(DtException::class.java) { Pairing.savePrefix(ByteArray(5), dest) }
        assertThrows(DtException::class.java) { Pairing.savePrefix(ByteArray(33), dest) }
        assertArrayEquals(ByteArray(32) { (31 - it).toByte() }, dest.readBytes(), "a failed write must keep the old prefix")

        if (dest.toPath().fileSystem.supportedFileAttributeViews().contains("posix")) {
            assertEquals(
                PosixFilePermissions.fromString("rw-------"),
                Files.getPosixFilePermissions(dest.toPath()),
            )
            assertEquals(
                PosixFilePermissions.fromString("rwx------"),
                Files.getPosixFilePermissions(dest.parentFile.toPath()),
            )
        }
    }
}
