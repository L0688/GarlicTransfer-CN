package com.garlictransfer.core.source

import com.garlictransfer.core.DtException
import com.garlictransfer.core.TransferEvent
import com.garlictransfer.core.TransferListener
import com.garlictransfer.core.UploadConfig
import com.garlictransfer.core.crypto.BODY_CHUNK_SIZE
import com.garlictransfer.core.crypto.CommandHeader
import com.garlictransfer.core.crypto.RECORD_MAX_SIZE
import com.garlictransfer.core.crypto.RecordLayer
import com.garlictransfer.core.crypto.SessionKeys
import com.garlictransfer.core.ddp.DdpAnnouncements
import com.garlictransfer.core.gfp5.Gfp5
import com.garlictransfer.core.metadata.Metadata
import com.garlictransfer.core.metadata.SqlDbFactory
import com.garlictransfer.core.metadata.toJson
import com.garlictransfer.core.oracle.KeyDeriver
import com.garlictransfer.core.oracle.LocalPskDeriver
import com.garlictransfer.core.oracle.OracleDeriver
import com.garlictransfer.core.pair.Pairing
import com.garlictransfer.core.util.hexToBytes
import com.garlictransfer.core.util.leBuffer
import com.garlictransfer.core.util.leReader
import com.garlictransfer.core.util.recvExact
import com.garlictransfer.core.util.toHex
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.StandardProtocolFamily
import java.nio.channels.ServerSocketChannel
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val POWER_REQUEST_BODY_SIZE = 88
private const val EXTENDED_FLAG_OFFSET = 52
private val EXTENDED_REQUEST_FLAG = byteArrayOf(1.toByte(), 0, 0, 0)
private const val ECHO_QUIRK_SIZE = 4_000_000L
private const val SESSION_TIMEOUT_MS = 0
private const val POWER_TIMEOUT_SECONDS = 310L

// A PS5 sends 01000000 at bytes 52-55 of its power request (0x91/0x93) only
// when it reads the newer console-info layout and connects for data over IPv6;
// 00000000 (even on hardware 3) expects the original reply byte for byte.
internal fun wantsExtendedConsoleInfo(body: ByteArray): Boolean =
    body.size >= POWER_REQUEST_BODY_SIZE &&
        leReader(body).apply { position(44) }.int == 3 &&
        body.copyOfRange(EXTENDED_FLAG_OFFSET, EXTENDED_FLAG_OFFSET + 4).contentEquals(EXTENDED_REQUEST_FLAG)

/** Global unicast IPv6 (2000::/3) only: link-local fe80::, unique-local fc00::/7 and IPv4-mapped addresses don't count. */
internal fun pickGlobalIpv6(addresses: List<InetAddress>): ByteArray? =
    addresses
        .filterIsInstance<Inet6Address>()
        .map { it.address }
        .filter { !isIpv4MappedBytes(it) && (it[0].toInt() and 0xE0) == 0x20 }
        .minByOrNull { BigInteger(1, it) }

private val IPV4_REGEX = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")

internal fun parseIpv4Bytes(text: String): ByteArray? {
    val match = IPV4_REGEX.matchEntire(text) ?: return null
    val out = ByteArray(4)
    for (i in 0 until 4) {
        val value = match.groupValues[i + 1].toIntOrNull() ?: return null
        if (value > 255) return null
        out[i] = value.toByte()
    }
    return out
}

internal fun parseIpv6Bytes(text: String): ByteArray? {
    var input = text
    if ('.' in input) {
        val idx = input.lastIndexOf(':')
        if (idx < 0) return null
        val v4 = parseIpv4Bytes(input.substring(idx + 1)) ?: return null
        input = input.substring(0, idx) + ":" + "%02x%02x:%02x%02x".format(
            v4[0].toInt() and 0xFF, v4[1].toInt() and 0xFF, v4[2].toInt() and 0xFF, v4[3].toInt() and 0xFF,
        )
    }
    val compression = input.indexOf("::")
    if (compression >= 0 && input.indexOf("::", compression + 2) >= 0) return null
    val head = if (compression >= 0) input.substring(0, compression) else input
    val tail = if (compression >= 0) input.substring(compression + 2) else ""
    val headGroups = if (head.isEmpty()) emptyList() else head.split(":")
    val tailGroups = if (tail.isEmpty()) emptyList() else tail.split(":")
    if (compression < 0 && headGroups.size != 8) return null
    val fill = 8 - headGroups.size - tailGroups.size
    if (compression >= 0 && fill < 1) return null
    fun groupValue(group: String): Int? {
        if (group.isEmpty() || group.length > 4) return null
        if (!group.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return group.toInt(16)
    }
    val groups = ArrayList<Int>(8)
    for (group in headGroups) groups += groupValue(group) ?: return null
    repeat(fill) { groups += 0 }
    for (group in tailGroups) groups += groupValue(group) ?: return null
    if (groups.size != 8) return null
    val out = ByteArray(16)
    groups.forEachIndexed { i, value ->
        out[2 * i] = (value shr 8).toByte()
        out[2 * i + 1] = value.toByte()
    }
    return out
}

/** The 16-byte DDP host-address form of an IPv4 address. */
internal fun ipv4MappedBytes(ip: ByteArray): ByteArray {
    require(ip.size == 4)
    return ByteArray(10) + byteArrayOf(0xFF.toByte(), 0xFF.toByte()) + ip
}

/** Parses an IPv4 or IPv6 literal into the 16 bytes DDP expects (IPv4 in mapped form). */
internal fun packedDataAddress(text: String): ByteArray {
    if (':' in text) {
        return parseIpv6Bytes(text) ?: throw DtException("not a valid IP address: $text")
    }
    val v4 = parseIpv4Bytes(text) ?: throw DtException("not a valid IP address: $text")
    return ipv4MappedBytes(v4)
}

internal fun isIpv4MappedBytes(bytes: ByteArray): Boolean =
    bytes.size == 16 &&
        bytes[10] == 0xFF.toByte() &&
        bytes[11] == 0xFF.toByte() &&
        (0 until 10).all { bytes[it] == 0.toByte() }

/** Builds the 72-byte console info answer; [extended] is the hardware-3 PS5 Pro layout. */
internal fun buildConsoleInfo(
    hostId: ByteArray,
    hardware: Int,
    productCode: Int,
    npEnv: ByteArray,
    versionA: Int,
    versionB: Int,
    address: ByteArray,
    extended: Boolean,
): ByteArray {
    require(address.size == 16) { "data address must contain 16 bytes" }
    val body = ByteArray(72)
    System.arraycopy(hostId, 0, body, 0, minOf(hostId.size, 6))
    body[6] = 1
    val writer = leReader(body)
    writer.putInt(8, hardware)
    writer.putInt(12, productCode)
    writer.putShort(18, 1)
    System.arraycopy(npEnv, 0, body, 20, minOf(npEnv.size, 17))
    writer.putInt(32, versionA)
    if (extended) {
        writer.putShort(16, 0)
        writer.putInt(40, versionA)
        writer.putInt(48, 1)
        writer.putInt(52, versionB)
        System.arraycopy(address, 0, body, 56, 16)
    } else {
        writer.putShort(16, 1)
        writer.putInt(40, 1)
        writer.putInt(44, versionB)
        System.arraycopy(address, 0, body, 48, 16)
    }
    return body
}

internal fun describeAddress(bytes: ByteArray): String =
    runCatching { InetAddress.getByAddress(bytes).hostAddress }.getOrElse { bytes.toHex() }

/**
 * Upload path: emulates a PS5 "source" console on this device (port of poc/dt_source.py).
 * Binds the local UDP discovery and TCP command/data ports selected for this transfer.
 */
class UploadServer(
    val config: UploadConfig,
    val dbFactory: SqlDbFactory,
    val listener: TransferListener? = null,
    val deriverOverride: com.garlictransfer.core.oracle.KeyDeriver? = null,
) : AutoCloseable {

    companion object {
        internal val FALLBACK_DATA_ADDRESS: ByteArray = "00000000000000000000ffffc0a8006f".hexToBytes()
    }

    @Volatile
    private var running = false

    @Volatile
    private var dataAddress: ByteArray = FALLBACK_DATA_ADDRESS.copyOf()

    @Volatile
    private var sawB3 = false

    @Volatile
    private var powerLatch = CountDownLatch(1)

    private val stateLock = Any()
    private val threads = CopyOnWriteArrayList<Thread>()
    private val sessions = ConcurrentHashMap.newKeySet<Socket>()
    private var discoverySocket: DatagramSocket? = null
    @Volatile private var announcements: DdpAnnouncements? = null
    @Volatile private var consoleConfirmed = false
    private val verifiedIpv6 = config.highPortTarget?.console?.address
        ?.takeIf { it.matches(Regex("[A-Fa-f0-9]{32}")) }
        ?.let { InetAddress.getByAddress(it.hexToBytes()) as? Inet6Address }
        ?.takeUnless { it.isMulticastAddress || it.isAnyLocalAddress || it.isLoopbackAddress }
    private var replySocket: DatagramSocket? = null
    private var commandListener: ServerSocket? = null
    private var dataListener: ServerSocket? = null
    private var ipv6DataListener: ServerSocket? = null
    private val random = SecureRandom()

    val isRunning: Boolean
        get() = running

    /** Binds all sockets and spawns the server threads; returns immediately. */
    fun start() {
        synchronized(stateLock) {
            if (running) return
            val target = config.highPortTarget
            consoleConfirmed = false
            if (target != null) {
                require(config.expectedHostId.equals(target.console.hostId, true))
                require(config.replyPort == null && config.advertisedCommandPort == null)
                require(config.commandPort in 1024..65534 && config.dataPort == config.commandPort + 1)
                require(config.discoveryPort in 1024..65535)
                dataAddress = ipv4MappedBytes(target.route.local.address)
            } else {
                config.advertiseAddress?.let { dataAddress = packedDataAddress(it) }
            }
            val bind = target?.route?.local ?: config.bindAddress?.let { InetAddress.getByName(it) }
            try {
                val udp = DatagramSocket(null)
                discoverySocket = udp
                replySocket = config.replyPort?.let { port ->
                    DatagramSocket(null).apply {
                        reuseAddress = true
                        bind(if (bind != null) InetSocketAddress(bind, port) else InetSocketAddress(port))
                    }
                }
                if (target != null) {
                    target.route.bind(udp, config.discoveryPort)
                    announcements = DdpAnnouncements(target, udp, discoveryReply("SRCH"))
                } else {
                    udp.reuseAddress = true
                    udp.bind(if (bind != null) InetSocketAddress(bind, config.discoveryPort) else InetSocketAddress(config.discoveryPort))
                }
                val command = ServerSocket()
                commandListener = command
                command.reuseAddress = true
                command.bind(if (bind != null) InetSocketAddress(bind, config.commandPort) else InetSocketAddress(config.commandPort), 1)
                val data = ServerSocket()
                dataListener = data
                data.reuseAddress = true
                data.bind(if (bind != null) InetSocketAddress(bind, config.dataPort) else InetSocketAddress(config.dataPort), 1)
                running = true
                spawn("gt-ddp") { discoveryLoop(udp) }
                spawn("gt-cmd-accept") { acceptLoop(command, "cmd") { socket -> serveCommand(socket) } }
                spawn("gt-data-accept") { acceptLoop(data, "data") { socket -> serveData(socket) } }
                announcements?.let { sender ->
                    spawn("gt-upload-announce") {
                        try {
                            sender.run { stop("Timed out waiting for the selected PS5", sender) }
                        } catch (failure: Exception) {
                            stop("PS5 announcement failed: ${failure.message}", sender)
                        }
                    }
                }
            } catch (e: Exception) {
                running = false
                announcements?.close()
                announcements = null
                runCatching { discoverySocket?.close() }
                runCatching { replySocket?.close() }
                replySocket = null
                runCatching { commandListener?.close() }
                runCatching { dataListener?.close() }
                discoverySocket = null
                commandListener = null
                dataListener = null
                if (e is DtException) throw e
                throw DtException("failed to bind the upload server ports: ${e.message}", e)
            }
            emit(TransferEvent.Status("upload", "source listening on port ${config.commandPort}; select ${config.hostName} on the PS5"))
        }
    }

    /** Releases the power-button wait (0x91) as if the console's power button was pressed. */
    fun signalPower() {
        synchronized(stateLock) { powerLatch }.countDown()
    }

    fun stop() = stop(null)

    private fun stop(error: String?, waitingFor: DdpAnnouncements? = null) {
        val toJoin: List<Thread>
        synchronized(stateLock) {
            if (waitingFor != null && waitingFor !== announcements) return
            if (!running && discoverySocket == null && commandListener == null && dataListener == null &&
                ipv6DataListener == null
            ) return
            running = false
            sawB3 = false
            announcements?.close()
            announcements = null
            runCatching { discoverySocket?.close() }
            runCatching { replySocket?.close() }
            replySocket = null
            runCatching { commandListener?.close() }
            runCatching { dataListener?.close() }
            runCatching { ipv6DataListener?.close() }
            discoverySocket = null
            commandListener = null
            dataListener = null
            ipv6DataListener = null
            powerLatch.countDown()
            for (session in sessions) runCatching { session.close() }
            sessions.clear()
            toJoin = threads.toTypedArray().asList()
            threads.clear()
            for (thread in toJoin) {
                if (thread != Thread.currentThread()) thread.interrupt()
            }
        }
        if (error != null) emit(TransferEvent.Error(error))
        for (thread in toJoin) {
            if (thread != Thread.currentThread()) runCatching { thread.join(2000) }
        }
    }

    override fun close(): Unit = stop()

    private fun emit(event: TransferEvent) {
        try {
            listener?.onEvent(event)
        } catch (_: Exception) {
        }
    }

    private fun log(message: String) = emit(TransferEvent.Log(message))

    private fun spawn(name: String, block: () -> Unit): Thread {
        val thread = Thread({
            try {
                block()
            } catch (e: Exception) {
                if (running) log("[dt] $name failed: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                threads.remove(Thread.currentThread())
            }
        }, name)
        thread.isDaemon = true
        threads += thread
        thread.start()
        return thread
    }

    private fun selectDeriver(): KeyDeriver {
        deriverOverride?.let { return it }
        if (config.useLocalPsk) return LocalPskDeriver()
        return OracleDeriver(config.oracleHost, config.oraclePort)
    }

    /** True when [socket]'s local side is IPv4 or an IPv4-mapped dual-stack address. */
    private fun ipv4Command(socket: Socket): Boolean {
        val bytes = socket.localAddress?.address ?: return false
        return bytes.size == 4 || isIpv4MappedBytes(bytes)
    }

    /** All addresses on the adapter carrying [socket]'s local endpoint. */
    private fun adapterAddresses(socket: Socket): List<InetAddress> {
        val local = socket.localAddress?.address
            ?: throw DtException("hardware-3 transfers need IPv6 on the adapter used by this connection; enable IPv6 and retry")
        val normalized = if (isIpv4MappedBytes(local)) local.copyOfRange(12, 16) else local
        val interfaces = NetworkInterface.getNetworkInterfaces()
            ?: throw DtException("hardware-3 transfers need IPv6 on the adapter used by this connection; enable IPv6 and retry")
        for (iface in interfaces) {
            val addresses = iface.inetAddresses.toList()
            if (addresses.any { it.address.contentEquals(normalized) }) return addresses
        }
        throw DtException("hardware-3 transfers need IPv6 on the adapter used by this connection; enable IPv6 and retry")
    }

    /** Finds the link-local IPv6 address on the adapter carrying [socket]'s local endpoint. */
    private fun localLinkLocal(socket: Socket): ByteArray {
        val candidates = adapterAddresses(socket)
            .filterIsInstance<Inet6Address>()
            .filter { it.isLinkLocalAddress && !isIpv4MappedBytes(it.address) }
        if (candidates.isNotEmpty()) {
            return candidates.minByOrNull { BigInteger(1, it.address) }!!.address
        }
        throw DtException("hardware-3 transfers need IPv6 on the adapter used by this connection; enable IPv6 and retry")
    }

    private fun prepareIpv6DataListener(socket: Socket, address: ByteArray) {
        synchronized(stateLock) {
            if (!running) throw DtException("Upload stopped")
            if (ipv6DataListener != null) return
            if (dataListener?.inetAddress is Inet6Address) {
                // Android (and dual-stack JDKs) bind wildcard listeners to :: and accept IPv4 + IPv6.
                log("[compat] IPv6 data listener ready")
                return
            }
            val listener = try {
                if (config.highPortTarget == null) openIpv6OnlyDataListener() else {
                    val local = adapterAddresses(socket).first { it.address.contentEquals(address) }
                    ServerSocket(config.dataPort, 1, local)
                }
            } catch (e: Throwable) {
                throw DtException("could not bind an IPv6 data listener: ${e.message ?: e.javaClass.simpleName}", e)
            }
            ipv6DataListener = listener
            spawn("gt-data6-accept") { acceptLoop(listener, "data6") { socket -> serveData(socket) } }
            log("[compat] IPv6 data listener ready")
        }
    }

    @Suppress("DEPRECATION")
    private fun openIpv6OnlyDataListener(): ServerSocket {
        val wildcard = InetSocketAddress(InetAddress.getByAddress(ByteArray(16)), config.dataPort)
        try {
            val channel = ServerSocketChannel.open(StandardProtocolFamily.INET6)
            try {
                channel.bind(wildcard, 1)
                val server = channel.socket()
                server.reuseAddress = true
                return server
            } catch (e: Throwable) {
                runCatching { channel.close() }
                throw e
            }
        } catch (e: Throwable) {
            val server = ServerSocket()
            server.reuseAddress = true
            server.bind(wildcard, 1)
            return server
        }
    }

    /** Picks the data address + console-info layout; only a hardware-3 PS5 that asks for it gets the extended IPv6 layout. */
    private fun powerDataAddress(socket: Socket, hardware: Int, extendedRequested: Boolean): Pair<ByteArray, Boolean> {
        if (hardware != 3) return dataAddress to false
        if (!extendedRequested) {
            log("[compat] hardware 3 did not ask for the extended console info: legacy console info and IPv4 data")
            return dataAddress to false
        }
        try {
            if (config.highPortTarget != null && verifiedIpv6 == null) {
                throw DtException("the selected PS5 did not supply an IPv6 address")
            }
            val linkLocal = localLinkLocal(socket)
            log("[compat] hardware 3: extended console info and IPv6 data")
            if (config.advertiseGlobalIpv6) {
                val global = pickGlobalIpv6(adapterAddresses(socket))
                if (global != null) {
                    prepareIpv6DataListener(socket, global)
                    log("[compat] advertising the global IPv6 data address")
                    return global to true
                }
                log("[compat] no global IPv6 on the adapter facing the PS5; using the link-local address")
            }
            prepareIpv6DataListener(socket, linkLocal)
            return linkLocal to true
        } catch (failure: Exception) {
            if (!ipv4Command(socket)) throw failure
            log("[compat] hardware 3 without IPv6 (${failure.message}); IPv4 data and legacy console info")
            return dataAddress to false
        }
    }

    // --- Discovery responder ---

    private fun discoveryReply(verb: String): ByteArray {
        val common = "HTTP/1.1 200 Ok\n" +
            "host-id:${config.hostId}\n" +
            "host-request-port:${config.advertisedCommandPort ?: config.commandPort}\n" +
            "device-discovery-protocol-version:00030010\n"
        val reply = if (verb == "SRCH") {
            common + "host-type:PS5\nhost-name:${config.hostName}\nsystem-version:${config.systemVersion}\n"
        } else {
            common + "host-network:0\nhost-address:${dataAddress.toHex()}\n"
        }
        return reply.toByteArray(Charsets.US_ASCII)
    }

    private fun discoveryLoop(socket: DatagramSocket) {
        val buffer = ByteArray(4096)
        while (running) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (e: Exception) {
                if (running && !socket.isClosed) continue else break
            }
            val target = config.highPortTarget
            if (target != null && packet.address != target.peer) continue
            val verb = String(packet.data, packet.offset, packet.length, Charsets.US_ASCII).substringBefore(' ')
            if (verb != "SRCH" && verb != "LAUNCH4") continue
            log("[ddp] ${packet.address.hostAddress}: $verb")
            if (target == null) detectDataAddress(packet.address)
            if (verb == "SRCH") announcements?.noteSearch(packet)
            try {
                val bytes = discoveryReply(verb)
                socket.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port))
                // Redirected ports: the same answer from the high port that
                // root makes leave from UDP 1006 (see UploadConfig.replyPort).
                replySocket?.let { runCatching { it.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port)) } }
            } catch (e: Exception) {
                if (!running || socket.isClosed) break
            }
        }
    }

    private fun detectDataAddress(peer: InetAddress) {
        if (config.advertiseAddress != null || peer !is Inet4Address) return
        val detected = try {
            DatagramSocket().use { probe ->
                probe.connect(peer, 9)
                probe.localAddress
            }
        } catch (e: Exception) {
            null
        }
        if (detected is Inet4Address && !detected.isAnyLocalAddress) {
            val mapped = ipv4MappedBytes(detected.address)
            if (!mapped.contentEquals(dataAddress)) {
                dataAddress = mapped
                log("[ddp] advertising data address ${detected.hostAddress} (route toward ${peer.hostAddress}), data port ${config.dataPort}")
            }
        }
    }

    // --- Shared channel plumbing ---

    private fun acceptLoop(server: ServerSocket, tag: String, handler: (Socket) -> Unit) {
        while (running) {
            val socket = try {
                server.accept()
            } catch (e: Exception) {
                break
            }
            val target = config.highPortTarget
            val expectedPeer = if (tag == "data6") verifiedIpv6 else target?.peer
            if (target != null && (socket.inetAddress != expectedPeer || tag != "cmd" && !consoleConfirmed)) {
                runCatching { socket.close() }
                continue
            }
            synchronized(stateLock) {
                if (!running || server.isClosed) {
                    socket.close()
                    return
                }
                if (tag == "cmd") {
                    announcements?.close()
                    announcements = null
                }
                sessions += socket
            }
            log("[$tag] connection from ${socket.remoteSocketAddress}")
            spawn("gt-$tag-session") {
                try {
                    handler(socket)
                } finally {
                    sessions -= socket
                    runCatching { socket.close() }
                }
            }
        }
    }

    private fun sendResponse(
        records: RecordLayer,
        keys: SessionKeys,
        sendSequence: Long,
        header: CommandHeader,
        result: Long,
        body: ByteArray,
        declaredSize: Long = body.size.toLong(),
    ): Long {
        var sequence = sendSequence
        records.send(keys.sendKey, keys.sendNoncePrefix, sequence++, CommandHeader(header.cmd, header.sub, header.version, result, declaredSize).pack())
        var offset = 0
        while (offset < body.size) {
            val end = minOf(offset + BODY_CHUNK_SIZE, body.size)
            records.send(keys.sendKey, keys.sendNoncePrefix, sequence++, body.copyOfRange(offset, end))
            offset = end
        }
        return sequence
    }

    private fun recvBody(records: RecordLayer, keys: SessionKeys, startSequence: Long, size: Long): Pair<ByteArray, Long> {
        val out = ByteArrayOutputStream()
        var sequence = startSequence
        var remaining = size
        while (remaining > 0) {
            val chunk = records.recv(keys.recvKey, keys.recvNoncePrefix, sequence++)
            if (chunk.isEmpty()) throw DtException("empty body chunk")
            out.write(chunk)
            remaining -= chunk.size
        }
        return out.toByteArray() to sequence
    }

    private fun consoleInfo(
        hardware: Int,
        productCode: Int,
        npEnv: ByteArray,
        versionA: Int,
        versionB: Int,
        address: ByteArray = dataAddress,
        extended: Boolean = false,
    ): ByteArray = buildConsoleInfo(
        config.hostId.hexToBytes().copyOf(6), hardware, productCode, npEnv, versionA, versionB, address, extended,
    )

    private fun cachePairingPrefix(body: ByteArray) {
        val destination = config.pairingPrefixPath ?: return
        if (body.size != POWER_REQUEST_BODY_SIZE) {
            throw DtException("cannot cache a pairing prefix from a malformed power request")
        }
        val expected = config.expectedHostId?.lowercase() ?: ""
        val observed = body.copyOfRange(32, 38).toHex()
        if (observed != expected) {
            throw DtException("power request console ID does not match the selected console")
        }
        Pairing.savePrefix(body.copyOf(32), File(destination))
        log("[pairing] cached console approval for future metadata downloads")
    }

    private fun awaitPower() {
        val latch = CountDownLatch(1)
        synchronized(stateLock) { powerLatch = latch }
        val delay = config.autoPowerDelayMs
        if (delay != null) {
            spawn("gt-auto-power") {
                Thread.sleep(delay)
                latch.countDown()
                log("[dt] power-button simulation signalled")
            }
        }
        emit(TransferEvent.PowerRequired("press the console power button briefly to enter Data Transfer mode"))
        log("[power] press the console power button")
        if (!latch.await(POWER_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw DtException("power-button simulation timed out")
        }
    }

    // --- Command channel ---

    private fun blockGlobalRegistry(header: CommandHeader): Boolean {
        if (header.cmd != 0xB4) return false
        stop("Upload stopped. Uncheck Copy Console Settings on the PS5 and start a new transfer.")
        return true
    }

    private fun serveCommand(socket: Socket) {
        socket.soTimeout = SESSION_TIMEOUT_MS
        var reason = "session closed"
        try {
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val serverValue = ByteArray(16).also(random::nextBytes)
            output.write(serverValue + ByteArray(48))
            output.flush()
            val clientValue = recvExact(input, 64).copyOf(16)
            val keys = selectDeriver().derive(clientValue, serverValue).swapped()
            val records = RecordLayer(input, output)
            val completion = records.recv(keys.recvKey, keys.recvNoncePrefix, 0)
            log("[cmd] completion: ${completion.toHex()}")
            var recvSequence = 1L
            var sendSequence = 0L
            while (running) {
                val header = CommandHeader.parse(records.recv(keys.recvKey, keys.recvNoncePrefix, recvSequence++))
                if (blockGlobalRegistry(header)) return
                log("[cmd] cmd=0x%02x sub=%d version=0x%x body=%d".format(header.cmd, header.sub, header.version, header.bodySize))
                var body = ByteArray(0)
                if (header.bodySize != 0L && !(header.cmd == 0x92 && header.bodySize == ECHO_QUIRK_SIZE)) {
                    body = records.recv(keys.recvKey, keys.recvNoncePrefix, recvSequence++)
                }
                var result = 0L
                var responseBody = ByteArray(0)
                when (header.cmd) {
                    0x91, 0x93 -> {
                        if (body.size < POWER_REQUEST_BODY_SIZE) throw DtException("malformed power request: ${body.size} bytes")
                        if (config.highPortTarget != null &&
                            !body.copyOfRange(32, 38).toHex().equals(config.expectedHostId, true)) {
                            stop("Power request console ID does not match the selected console")
                            return
                        }
                        val reader = leReader(body)
                        val hardware = reader.apply { position(44) }.int
                        val productCode = reader.apply { position(48) }.int
                        val extendedFlag = reader.apply { position(EXTENDED_FLAG_OFFSET) }.int
                        val extendedRequested = wantsExtendedConsoleInfo(body)
                        val npEnv = body.copyOfRange(56, 73)
                        val versionA = reader.apply { position(76) }.int
                        val versionB = reader.apply { position(84) }.int
                        log("[compat] power request hardware=$hardware extendedFlag=0x%x product=0x%x".format(extendedFlag, productCode))
                        val (address, extended) = powerDataAddress(socket, hardware, extendedRequested)
                        log("[compat] console info advertises data address ${describeAddress(address)} extended=$extended")
                        responseBody = consoleInfo(hardware, productCode, npEnv, versionA, versionB, address, extended)
                        if (header.cmd == 0x91) {
                            cachePairingPrefix(body)
                            sendSequence = sendResponse(records, keys, sendSequence, header, 33, ByteArray(0))
                            log("[cmd] response complete cmd=0x91 result=33")
                            awaitPower()
                            consoleConfirmed = true
                        }
                    }
                    0x92 -> responseBody = body
                    0xA1, 0x94, 0xB0, 0xB1, 0xB3 -> Unit
                    else -> result = 2L
                }
                if (header.cmd == 0xB3) sawB3 = true
                sendSequence = sendResponse(records, keys, sendSequence, header, result, responseBody)
                if (header.cmd == 0xA1) {
                    records.send(keys.sendKey, keys.sendNoncePrefix, sendSequence++, leBuffer(4).putInt(1000).array())
                }
                log("[cmd] response complete cmd=0x%02x result=%d".format(header.cmd, result))
                if (header.cmd == 0x92 || header.cmd !in listOf(0x91, 0x93, 0xA1, 0xB3)) {
                    reason = "cmd=0x%02x".format(header.cmd)
                    break
                }
            }
        } catch (e: Exception) {
            reason = e.message ?: e.javaClass.simpleName
        } finally {
            log("[cmd] session ended: $reason")
            if (running && sawB3) {
                sawB3 = false
                emit(TransferEvent.Done("console closed the transfer session"))
            }
        }
    }

    // --- Data channel ---

    private fun serveData(socket: Socket) {
        socket.soTimeout = SESSION_TIMEOUT_MS
        var reason = "session closed"
        try {
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val clientValue = recvExact(input, 64).copyOf(16)
            val serverValue = ByteArray(16).also(random::nextBytes)
            output.write(serverValue + ByteArray(48))
            output.flush()
            val keys = selectDeriver().derive(clientValue, serverValue).swapped()
            val records = RecordLayer(input, output)
            val completion = records.recv(keys.recvKey, keys.recvNoncePrefix, 0)
            log("[data] completion: ${completion.toHex()}")
            var recvSequence = 1L
            var sendSequence = 0L
            while (running) {
                val header = CommandHeader.parse(records.recv(keys.recvKey, keys.recvNoncePrefix, recvSequence++))
                if (blockGlobalRegistry(header)) return
                log("[data] cmd=0x%02x sub=%d version=0x%x body=%d".format(header.cmd, header.sub, header.version, header.bodySize))
                if (header.cmd == 0x92) {
                    sendSequence = sendResponse(records, keys, sendSequence, header, 0, ByteArray(0), declaredSize = header.bodySize)
                    var remaining = header.bodySize
                    while (remaining > 0) {
                        val chunk = records.recv(keys.recvKey, keys.recvNoncePrefix, recvSequence++)
                        records.send(keys.sendKey, keys.sendNoncePrefix, sendSequence++, chunk)
                        remaining -= chunk.size
                    }
                    log("[data] response complete cmd=0x92 result=0")
                    reason = "cmd=0x92"
                    break
                }
                var body = ByteArray(0)
                if (header.bodySize != 0L) {
                    val accumulated = recvBody(records, keys, recvSequence, header.bodySize)
                    body = accumulated.first
                    recvSequence = accumulated.second
                }
                var result = 0L
                var responded = true
                var endAfter = false
                when (header.cmd) {
                    0xA0 -> {
                        for (step in 0..6) {
                            records.send(
                                keys.sendKey, keys.sendNoncePrefix, sendSequence++,
                                CommandHeader(header.cmd, header.sub, header.version, if (step < 6) 0x23L else 0L, 0).pack(),
                            )
                        }
                    }
                    0xB2 -> sendSequence = serveEntryFiles(records, keys, sendSequence, header, body)
                    0xB5 -> sendSequence = serveUserRegistry(records, keys, sendSequence, header, body)
                    0xB1 -> sendSequence = sendResponse(records, keys, sendSequence, header, 0, ByteArray(0))
                    0xB3 -> {
                        sawB3 = true
                        sendSequence = sendResponse(records, keys, sendSequence, header, 0, ByteArray(0))
                        endAfter = true
                    }
                    else -> responded = false
                }
                if (!responded) {
                    reason = "unknown cmd=0x%02x".format(header.cmd)
                    break
                }
                log("[data] response complete cmd=0x%02x result=%d".format(header.cmd, result))
                if (endAfter) {
                    reason = "cmd=0xb3"
                    break
                }
            }
        } catch (e: Exception) {
            reason = e.message ?: e.javaClass.simpleName
        } finally {
            log("[data] session ended: $reason")
        }
    }

    private fun serveEntryFiles(records: RecordLayer, keys: SessionKeys, sendSequence: Long, header: CommandHeader, body: ByteArray): Long {
        if (body.size < 8) throw DtException("malformed 0xb2 request")
        val reader = leReader(body)
        val fileType = reader.int.toLong() and 0xFFFFFFFFL
        val fileId = reader.apply { position(4) }.int.toLong() and 0xFFFFFFFFL
        var sequence = sendSequence
        if (fileType == 1L) {
            val metadata = File(config.metadataPath).readBytes()
            sequence = sendResponse(records, keys, sequence, header, 0, metadata)
        } else {
            sequence = sendResponse(records, keys, sequence, header, 0, ByteArray(0))
            sequence = sendSaveChunks(records, keys, sequence, fileType, fileId)
        }
        return sequence
    }

    private fun resolvePayload(assets: File, entryId: Long, name: String): File {
        val inEntry = File(assets, "$entryId/$name")
        if (inEntry.isFile) return inEntry
        val inRoot = File(assets, name)
        return if (inRoot.isFile) inRoot else inEntry
    }

    private fun sendSaveChunks(records: RecordLayer, keys: SessionKeys, sendSequence: Long, fileType: Long, fileId: Long): Long {
        val assets = File(config.assetsPath)
        var sequence = sendSequence
        val manifestExists = File(config.manifestPath).isFile ||
            File(assets, "manifest.json").isFile ||
            File(assets, "$fileId/manifest.json").isFile
        val loaded = if (!manifestExists) {
            null
        } else {
            try {
                Metadata.loadManifest(assets, fileId)
            } catch (e: Exception) {
                log("[data] GFP5 id=$fileId manifest unusable: ${e.message ?: e.javaClass.simpleName}")
                null
            }
        }
        var finalHeader: ByteArray
        val resolved = if (loaded != null && (fileType == 2L || fileType == 3L)) {
            loaded.second.files.map { it to resolvePayload(assets, loaded.first, it.file) }
        } else {
            emptyList()
        }
        if (loaded != null && resolved.isNotEmpty() && resolved.all { it.second.isFile }) {
            val (entryId, manifest) = loaded
            dbFactory.open(File(config.metadataPath)).use { db ->
                if (config.uploadKind == "other") {
                    Metadata.syncOtherMetadata(db, entryId, manifest.files)
                } else {
                    Metadata.syncUploadMetadata(db, entryId, Metadata.inferTitleId(manifest.files.map { it.path }), manifest.files)
                }
            }
            // Never replace the shared index with just the last requested entry.
            val report = File(config.manifestPath)
            if (report.canonicalFile != File(assets, "manifest.json").canonicalFile) {
                report.writeText(manifest.toJson())
            }
            for ((item, file) in resolved) {
                log("[data] GFP5 id=$entryId type=$fileType path=${item.path} size=${item.size}")
                records.send(keys.sendKey, keys.sendNoncePrefix, sequence++, item.header.hexToBytes())
                if (fileType == 2L) {
                    var sent = 0L
                    file.inputStream().use { stream ->
                        val buffer = ByteArray(BODY_CHUNK_SIZE)
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            records.send(keys.sendKey, keys.sendNoncePrefix, sequence++, buffer.copyOf(count))
                            sent += count
                        }
                    }
                    log("[data] GFP5 file complete id=$entryId bytes=$sent")
                }
            }
            finalHeader = manifest.finalHeader.hexToBytes()
        } else {
            log("[data] GFP5 id=$fileId type=$fileType noent")
            finalHeader = Gfp5.finalHeader(fileId)
        }
        records.send(keys.sendKey, keys.sendNoncePrefix, sequence++, finalHeader)
        log("[data] GFP5 final header id=$fileId bytes=${finalHeader.size}")
        return sequence
    }

    private fun serveUserRegistry(records: RecordLayer, keys: SessionKeys, sendSequence: Long, header: CommandHeader, body: ByteArray): Long {
        if (body.size < 24) throw DtException("malformed 0xb5 request")
        val reader = leReader(body)
        val userId = reader.int.toLong() and 0xFFFFFFFFL
        val key = reader.int.toLong() and 0xFFFFFFFFL
        val valueType = reader.int.toLong() and 0xFFFFFFFFL
        reader.int
        val size = reader.long
        if (size < 0 || size > RECORD_MAX_SIZE) throw DtException("malformed 0xb5 value size")
        var value = ByteArray(0)
        if (key == 0x101L && valueType == 1L) {
            dbFactory.open(File(config.metadataPath)).use { db ->
                val login = db.queryOne("SELECT login_id FROM user_info_tbl WHERE user_id = ?", userId) { it.getString(0) }
                if (!login.isNullOrEmpty()) value = (login + "\u0000").toByteArray(Charsets.UTF_8)
            }
        }
        if (value.isEmpty()) {
            log("[data] no registry value for user=0x${userId.toString(16)} key=0x${key.toString(16)} type=$valueType")
        }
        value = value.copyOf(size.toInt())
        var sequence = sendResponse(records, keys, sendSequence, header, 0, ByteArray(0))
        val descriptor = leBuffer(4).putInt(0x35525547).array() + body.copyOfRange(0, 12) + body.copyOfRange(16, 24)
        records.send(keys.sendKey, keys.sendNoncePrefix, sequence++, descriptor)
        records.send(keys.sendKey, keys.sendNoncePrefix, sequence++, value)
        return sequence
    }
}
