package io.openusbip.server.net

import io.openusbip.server.iso.IsoStats
import io.openusbip.server.protocol.CmdSubmit
import io.openusbip.server.protocol.CmdUnlink
import io.openusbip.server.protocol.IsoPacketDescriptor
import io.openusbip.server.protocol.IsoPacketRequest
import io.openusbip.server.protocol.OpHeader
import io.openusbip.server.protocol.OpReply
import io.openusbip.server.protocol.Protocol
import io.openusbip.server.protocol.RetSubmit
import io.openusbip.server.protocol.RetUnlink
import io.openusbip.server.protocol.Wire
import io.openusbip.server.protocol.decodeIsoPacketRequests
import io.openusbip.server.protocol.encodeIsoPacketDescriptors
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import android.util.Log

/**
 * A USB/IP server: the network half of exporting devices from this phone.
 *
 * Protocol shape, which drives the structure below:
 *
 *  - A connection begins in the "op" phase with an 8-byte header.
 *  - OP_REQ_DEVLIST is answered and the connection then ends. The reference
 *    client opens a fresh connection to import, so holding it open serves no
 *    purpose.
 *  - OP_REQ_IMPORT claims one device and the connection switches permanently
 *    to the URB phase, becoming a stream of 48-byte commands until it drops.
 *  - Control, bulk and interrupt URBs are serviced synchronously on the
 *    connection's reader thread. Isochronous URBs cannot be: a real audio
 *    stream runs at ~1000 URBs/s and a synchronous submit/reap would serialise
 *    a Wi-Fi round trip into every millisecond. Those are handed to the
 *    backend and answered from its completion thread, so replies can overtake
 *    one another. All writes therefore go through one lock-guarded
 *    [ConnectionWriter], and nothing may assume reply order -- USB/IP matches
 *    replies to requests by seqnum.
 */
class UsbipServer(
    private val registry: DeviceRegistry,
    private val port: Int = Protocol.DEFAULT_PORT,
    private val listener: Listener = Listener.NONE,
) {

    /** Hooks for the UI, so it can show what is happening without polling. */
    interface Listener {
        fun onClientConnected(client: String) {}
        fun onClientDisconnected(client: String) {}
        fun onDeviceImported(client: String, busid: String) {}
        fun onDeviceReleased(client: String, busid: String) {}
        fun onError(context: String, error: Throwable) {}

        companion object {
            val NONE = object : Listener {}
        }
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val workers = Executors.newCachedThreadPool()

    val isRunning: Boolean get() = running.get()

    /** The port actually bound, useful when [port] was 0 in tests. */
    val boundPort: Int get() = serverSocket?.localPort ?: -1

    /**
     * Bind and begin accepting. Returns once listening, with the accept loop
     * running on its own thread.
     */
    fun start() {
        if (running.getAndSet(true)) return
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(port))
        serverSocket = socket

        workers.execute {
            while (running.get()) {
                try {
                    val client = socket.accept()
                    workers.execute { serveConnection(client) }
                } catch (e: IOException) {
                    // A close() during accept() lands here; only report it if
                    // we did not ask for the shutdown.
                    if (running.get()) listener.onError("accept", e)
                }
            }
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        workers.shutdownNow()
    }

    /**
     * Serialises writes from the reader thread and any iso completion threads.
     * Each call is one complete USB/IP message (header + payload +
     * descriptors), written and flushed atomically so replies never interleave.
     * A client that vanished is not an error worth propagating: the reader
     * loop notices the EOF and tears the session down.
     */
    private class ConnectionWriter(private val output: OutputStream) {
        private val lock = Any()

        fun send(vararg parts: ByteArray) {
            synchronized(lock) {
                try {
                    for (part in parts) if (part.isNotEmpty()) output.write(part)
                    output.flush()
                } catch (e: IOException) {
                    // Peer closed; nothing useful to do from a completion thread.
                }
            }
        }
    }

    // --- per-connection handling -----------------------------------------

    private fun serveConnection(socket: Socket) {
        // The reader services one request/response round trip per isochronous
        // URB, so any preemption here lands directly in the audio stream's
        // latency budget (which is only a few milliseconds).
        runCatching {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        }
        val client = "${socket.inetAddress.hostAddress}:${socket.port}"
        listener.onClientConnected(client)

        // Nagle would batch small URB replies and add latency to every
        // request/response round trip, which USB is very sensitive to.
        runCatching { socket.tcpNoDelay = true }

        val isoSession = IsoSession()
        try {
            val writer = ConnectionWriter(BufferedOutputStream(socket.getOutputStream()))
            socket.getInputStream().use { raw ->
                // Every isochronous URB arrives as three writes (header,
                // payload, descriptors); an unbuffered stream turns each
                // into its own read syscall. A block buffer lets one recv
                // pick up the whole message burst.
                val input = java.io.BufferedInputStream(raw, 64 * 1024)
                runOpPhase(client, input, writer, isoSession)
            }
        } catch (e: java.io.EOFException) {
            // A client that connects and closes without sending is routine --
            // usbip probes this way. Not worth surfacing as an error.
        } catch (e: Exception) {
            if (running.get()) listener.onError("session $client", e)
        } finally {
            isoSession.close()
            registry.releaseAll(client)
            runCatching { socket.close() }
            listener.onClientDisconnected(client)
        }
    }

    private fun runOpPhase(
        client: String,
        input: InputStream,
        writer: ConnectionWriter,
        isoSession: IsoSession,
    ) {
        val header = OpHeader.decode(Wire.readExactly(input, Protocol.OP_HEADER_SIZE))

        when (header.code) {
            Protocol.OP_REQ_DEVLIST -> {
                writer.send(OpReply.devlist(registry.availableDevices()))
                // The client closes after a devlist; nothing more to do.
            }

            Protocol.OP_REQ_IMPORT -> {
                val busidBytes = Wire.readExactly(input, Protocol.BUSID_LEN)
                val busid = Wire.reader(busidBytes).let { buf ->
                    val raw = ByteArray(Protocol.BUSID_LEN)
                    buf.get(raw)
                    val end = raw.indexOfFirst { it == 0.toByte() }
                        .let { if (it < 0) raw.size else it }
                    String(raw, 0, end, Charsets.US_ASCII)
                }

                val backend = registry.claim(busid, client)
                Log.i(
                    "UsbipServer",
                    "IMPORT '$busid' from $client -> ${if (backend == null) "REFUSED" else "ok"}" +
                        " (known: ${registry.all().map { it.first.busid }})",
                )
                if (backend == null) {
                    // Unknown or already held. The failure reply is the bare
                    // header -- see OpReply.importFailure.
                    writer.send(OpReply.importFailure())
                    return
                }

                val reply = OpReply.importSuccess(backend.device)
                Log.i(
                    "UsbipServer",
                    "IMPORT reply ${reply.size} bytes, dev busid=${backend.device.busid} " +
                        "busnum=${backend.device.busnum} devnum=${backend.device.devnum} " +
                        "speed=${backend.device.speed} ifaces=${backend.device.numInterfaces} " +
                        "path=${backend.device.path}",
                )
                writer.send(reply)
                listener.onDeviceImported(client, busid)

                try {
                    runUrbPhase(backend, input, writer, isoSession)
                } finally {
                    registry.release(busid, client)
                    listener.onDeviceReleased(client, busid)
                }
            }

            else -> {
                // Unknown opcode: say nothing and drop the connection rather
                // than guessing at a reply shape the client would misparse.
                listener.onError(
                    "op phase",
                    IllegalArgumentException("unsupported opcode 0x%04x".format(header.code)),
                )
            }
        }
    }

    /**
     * Pump URBs until the connection closes.
     *
     * Every message here is a fixed 48-byte header. For an OUT transfer the
     * payload follows immediately and must be consumed even if the transfer is
     * going to be refused -- leaving it in the stream desynchronises everything
     * after it. Isochronous messages also carry a descriptor array that must
     * be consumed whether or not the backend can honour it.
     */
    private fun runUrbPhase(
        backend: UsbBackend,
        input: InputStream,
        writer: ConnectionWriter,
        isoSession: IsoSession,
    ) {
        while (running.get()) {
            val headerBytes = try {
                Wire.readExactly(input, Protocol.URB_HEADER_SIZE)
            } catch (e: IOException) {
                return   // client detached
            }

            val command = Wire.reader(headerBytes).int

            when (command) {
                Protocol.CMD_SUBMIT -> handleSubmit(backend, headerBytes, input, writer, isoSession)

                Protocol.CMD_UNLINK -> {
                    val unlink = CmdUnlink.decode(headerBytes)
                    val target = unlink.unlinkSeqnum
                    var deferred = false
                    if (backend.discardIso(target)) {
                        if (isoSession.markUnlinked(target, unlink.header.seqnum) ==
                            IsoSession.Mark.MARKED
                        ) {
                            // The URB's completion will answer this unlink with
                            // its real status (kernel stub does the same).
                            deferred = true
                        }
                    }
                    if (!deferred) {
                        // Nothing pending under that seqnum: either it already
                        // completed synchronously, or its completion is in
                        // flight. Status 0 means "already complete".
                        writer.send(
                            RetUnlink(
                                seqnum = unlink.header.seqnum,
                                devid = unlink.header.devid,
                                status = 0,
                            ).encode(),
                        )
                    }
                }

                else -> {
                    listener.onError(
                        "urb phase",
                        IllegalArgumentException("unsupported command 0x%08x".format(command)),
                    )
                    return
                }
            }
        }
    }

    private fun handleSubmit(
        backend: UsbBackend,
        headerBytes: ByteArray,
        input: InputStream,
        writer: ConnectionWriter,
        isoSession: IsoSession,
    ) {
        val tParse = System.nanoTime()
        val cmd = CmdSubmit.decode(headerBytes)

        // Consume an OUT payload unconditionally: it is already on the wire,
        // and skipping it would corrupt every following message.
        val outData = if (!cmd.header.isIn && cmd.transferBufferLength > 0) {
            Wire.readExactly(input, cmd.transferBufferLength)
        } else {
            null
        }

        val isoPackets = if (cmd.isIsochronous) cmd.numberOfPackets else 0
        require(isoPackets <= Protocol.MAX_ISO_PACKETS) {
            "isochronous URB with $isoPackets packets"
        }
        if (isoPackets > 0) {
            // Descriptors follow the OUT payload (or the header directly for
            // IN) and must be drained even if we end up refusing the URB, or
            // every later message is shifted.
            val descriptorBytes =
                Wire.readExactly(input, isoPackets * Protocol.ISO_PACKET_DESCRIPTOR_SIZE)
            val requests = decodeIsoPacketRequests(descriptorBytes)
            IsoStats.add("urb.parse.us", (System.nanoTime() - tParse) / 1000)
            submitIso(backend, cmd, outData, requests, writer, isoSession)
            return
        }

        val offloaded = try {
            backend.submitAsync(cmd, outData) { result ->
                sendResult(cmd, result, outData, writer)
            }
        } catch (e: Exception) {
            listener.onError("urb ep${cmd.header.ep}", e)
            sendResult(cmd, UrbResult.stall(), outData, writer)
            true
        }
        if (offloaded) return

        val result = try {
            backend.submit(cmd, outData)
        } catch (e: Exception) {
            listener.onError("urb ep${cmd.header.ep}", e)
            UrbResult.stall()
        }
        sendResult(cmd, result, outData, writer)
    }

    /** Encode and send the RET_SUBMIT for one non-isochronous URB. */
    private fun sendResult(
        cmd: CmdSubmit,
        result: UrbResult,
        outData: ByteArray?,
        writer: ConnectionWriter,
    ) {
        // An IN transfer must never claim more than the client asked for.
        val payload = if (cmd.header.isIn) {
            result.data?.let {
                if (it.size > cmd.transferBufferLength) {
                    it.copyOf(cmd.transferBufferLength)
                } else {
                    it
                }
            }
        } else {
            null
        }

        // actual_length is how many bytes actually moved. For OUT that is the
        // payload we accepted, NOT whatever the backend chose to return: a
        // backend answering "OK" with no data would otherwise report a
        // zero-length write, which the client reads as a short transfer. That
        // is fatal for Bulk-Only Transport -- usb-storage sees a truncated CBW,
        // gives up on the command and resets the device in a loop.
        val actual = when {
            cmd.header.isIn -> payload?.size ?: 0
            result.status != 0 -> 0
            else -> outData?.size ?: 0
        }

        val ret = RetSubmit(
            seqnum = cmd.header.seqnum,
            devid = cmd.header.devid,
            direction = cmd.header.direction,
            ep = cmd.header.ep,
            status = result.status,
            actualLength = actual,
        )

        if (payload != null && payload.isNotEmpty()) {
            writer.send(ret.encode(), payload)
        } else {
            writer.send(ret.encode())
        }
    }

    /**
     * Hand an isochronous URB to the backend.
     *
     * If the backend cannot service isochronous transfers at all (synthesised
     * devices), answer success with zero bytes per packet as before. If it can,
     * it will call [IsoSession.complete] exactly once when the hardware is
     * done, on whatever thread it likes.
     */
    private fun submitIso(
        backend: UsbBackend,
        cmd: CmdSubmit,
        outData: ByteArray?,
        requests: List<IsoPacketRequest>,
        writer: ConnectionWriter,
        isoSession: IsoSession,
    ) {
        val state = isoSession.register(cmd) ?: return

        val tSubmit = System.nanoTime()
        val accepted = try {
            backend.submitIso(cmd, outData, requests) { outcome ->
                isoSession.complete(state, outcome, writer)
            }
        } catch (e: Exception) {
            listener.onError("urb iso ep${cmd.header.ep}", e)
            isoSession.complete(state, quietOutcome(requests, isIn = cmd.header.isIn, status = -32), writer)
            true
        }

        IsoStats.add("iso.submit.us", (System.nanoTime() - tSubmit) / 1000)
        if (!accepted) {
            // Android's USB API has no isochronous transfers on the synthetic
            // backends; complete every packet with zero bytes rather than an
            // error, which drivers retry forever. The descriptors must still
            // be sent -- the client matches their count against its URB.
            isoSession.complete(state, quietOutcome(requests, cmd.header.isIn), writer)
        }
    }

    private fun quietOutcome(
        requests: List<IsoPacketRequest>,
        isIn: Boolean,
        status: Int = 0,
    ): IsoOutcome = IsoOutcome(
        status = status,
        actualLength = 0,
        startFrame = 0,
        errorCount = if (status == 0) 0 else requests.size,
        packets = requests.map {
            IsoPacketOutcome(
                offset = it.offset,
                length = it.length,
                actualLength = 0,
                status = status,
            )
        },
        data = if (isIn) ByteArray(0) else null,
        )

    /**
     * Tracks isochronous URBs of one connection so a late completion and an
     * unlink request race on one lock instead of on the socket.
     */
    private class IsoSession {

        class Pending(
            val seqnum: Int,
            val devid: Int,
            val direction: Int,
            val ep: Int,
        ) {
            var done = false
            var unlinkSeqnum: Int? = null
        }

        /** Outcome of attaching an unlink request to a pending iso URB. */
        enum class Mark {
            /** Target is still in flight; its completion must answer the unlink. */
            MARKED,
            /** Target already completed (or was already being unlinked). */
            ALREADY_DONE,
            /** No such pending iso URB. */
            UNKNOWN,
        }

        private val lock = Any()
        private val pending = HashMap<Int, Pending>()
        private var closed = false

        fun register(cmd: CmdSubmit): Pending? = synchronized(lock) {
            if (closed) return null
            val state = Pending(
                seqnum = cmd.header.seqnum,
                devid = cmd.header.devid,
                direction = cmd.header.direction,
                ep = cmd.header.ep,
            )
            pending[state.seqnum] = state
            state
        }

        /**
         * Bind [unlinkSeqnum] to the pending URB [targetSeqnum].
         *
         * Returns MARKED only when the completion that runs later will see the
         * binding and answer RET_UNLINK itself; in every other case no reply
         * has been sent yet for the unlink, so the caller answers it at once.
         */
        fun markUnlinked(targetSeqnum: Int, unlinkSeqnum: Int): Mark = synchronized(lock) {
            if (closed) return Mark.ALREADY_DONE
            val state = pending[targetSeqnum] ?: return Mark.UNKNOWN
            if (state.done) return Mark.ALREADY_DONE
            if (state.unlinkSeqnum != null) return Mark.ALREADY_DONE
            state.unlinkSeqnum = unlinkSeqnum
            Mark.MARKED
        }

        fun complete(state: Pending, outcome: IsoOutcome, writer: ConnectionWriter) {
            var shouldSend = false
            var unlinkSeq: Int? = null
            synchronized(lock) {
                if (state.done) return
                state.done = true
                if (pending[state.seqnum] === state) pending.remove(state.seqnum)
                if (!closed) {
                    shouldSend = true
                    unlinkSeq = state.unlinkSeqnum
                }
            }
            if (!shouldSend) return

            val unlink = unlinkSeq
            if (unlink != null) {
                // Kernel stub semantics: when an unlink beats completion, the
                // completion is reported as RET_UNLINK carrying the unlink
                // request's seqnum and the URB's final status.
                writer.send(
                    RetUnlink(
                        seqnum = unlink,
                        devid = state.devid,
                        status = outcome.status,
                    ).encode(),
                )
                return
            }

            val descriptors = outcome.packets.map {
                IsoPacketDescriptor(
                    offset = it.offset,
                    length = it.length,
                    actualLength = it.actualLength,
                    status = it.status,
                )
            }
            val ret = RetSubmit(
                seqnum = state.seqnum,
                devid = state.devid,
                direction = state.direction,
                ep = state.ep,
                status = outcome.status,
                actualLength = outcome.actualLength,
                startFrame = outcome.startFrame,
                numberOfPackets = descriptors.size,
                errorCount = outcome.errorCount,
            )
            // Layout: 48-byte header, IN payload (if any), descriptor array.
            val payload = outcome.data
            val tSend = System.nanoTime()
            if (payload != null && payload.isNotEmpty()) {
                writer.send(ret.encode(), payload, encodeIsoPacketDescriptors(descriptors))
            } else {
                writer.send(ret.encode(), encodeIsoPacketDescriptors(descriptors))
            }
            if (state.ep != 0) {
                IsoStats.add("iso.reply.us", (System.nanoTime() - tSend) / 1000)
            }
        }

        fun close() = synchronized(lock) {
            closed = true
            pending.values.forEach { it.done = true }
            pending.clear()
        }
    }
}
