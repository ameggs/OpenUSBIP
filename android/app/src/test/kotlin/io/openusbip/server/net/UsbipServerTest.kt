package io.openusbip.server.net

import io.openusbip.server.protocol.CmdSubmit
import io.openusbip.server.protocol.IsoPacketRequest
import io.openusbip.server.protocol.OpHeader
import io.openusbip.server.protocol.Protocol
import io.openusbip.server.protocol.UsbipDevice
import io.openusbip.server.protocol.UsbipInterface
import io.openusbip.server.protocol.Wire
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.DataOutputStream
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end tests for the server, driven over a real loopback socket with
 * hand-built USB/IP messages.
 *
 * This exercises the parts unit tests on the codecs cannot reach: framing
 * across message boundaries, whether an OUT payload is consumed even when the
 * transfer is refused, and the exclusivity rule. Getting framing wrong does
 * not throw -- it silently shifts every subsequent message by a few bytes.
 */
class UsbipServerTest {

    data class IsoSubmit(
        val cmd: CmdSubmit,
        val outData: ByteArray?,
        val packets: List<IsoPacketRequest>,
    )

    /** Records what it was asked to do and returns canned answers. */
    private class FakeBackend(
        busid: String = "1-4",
        private val canOpen: Boolean = true,
        private val isoReply: ((
            CmdSubmit,
            ByteArray?,
            List<IsoPacketRequest>,
            (IsoOutcome) -> Unit,
        ) -> Boolean)? = null,
        private val discard: (Int) -> Boolean = { false },
        private val reply: (CmdSubmit, ByteArray?) -> UrbResult = { _, _ -> UrbResult.OK },
    ) : UsbBackend {
        val submissions = mutableListOf<Pair<CmdSubmit, ByteArray?>>()
        val isoSubmissions = mutableListOf<IsoSubmit>()
        val discards = mutableListOf<Int>()
        var opened = 0
        var closed = 0

        override val device = UsbipDevice(
            path = "/dev/bus/usb/001/004",
            busid = busid,
            busnum = 1,
            devnum = busid.substringAfter('-').toInt(),
            speed = Protocol.SPEED_HIGH,
            idVendor = 0x0781,
            idProduct = 0x5575,
            bcdDevice = 0x0200,
            deviceClass = 0,
            deviceSubClass = 0,
            deviceProtocol = 0,
            configurationValue = 1,
            numConfigurations = 1,
            numInterfaces = 1,
            interfaces = listOf(UsbipInterface(0x08, 0x06, 0x50)),
        )

        override fun submit(cmd: CmdSubmit, outData: ByteArray?): UrbResult {
            submissions += cmd to outData
            return reply(cmd, outData)
        }

        override fun submitIso(
            cmd: CmdSubmit,
            outData: ByteArray?,
            packets: List<IsoPacketRequest>,
            onComplete: (IsoOutcome) -> Unit,
        ): Boolean {
            isoSubmissions += IsoSubmit(cmd, outData, packets)
            val handler = isoReply ?: return false
            return handler(cmd, outData, packets, onComplete)
        }

        override fun discardIso(seqnum: Int): Boolean {
            discards += seqnum
            return discard(seqnum)
        }

        override fun open(): Boolean { opened++; return canOpen }
        override fun close() { closed++ }
    }

    private lateinit var registry: DeviceRegistry
    private lateinit var server: UsbipServer

    @Before
    fun setUp() {
        registry = DeviceRegistry()
        server = UsbipServer(registry, port = 0)   // 0 = pick a free port
    }

    @After
    fun tearDown() {
        server.stop()
    }

    // --- tiny test client -------------------------------------------------

    private fun connect(): Socket = Socket("127.0.0.1", server.boundPort).apply {
        soTimeout = 5000
        tcpNoDelay = true
    }

    private fun sendOpRequest(out: DataOutputStream, code: Int) {
        out.write(OpHeader(Protocol.VERSION, code, 0).encode())
        out.flush()
    }

    private fun sendImport(out: DataOutputStream, busid: String) {
        sendOpRequest(out, Protocol.OP_REQ_IMPORT)
        val buf = Wire.buffer(Protocol.BUSID_LEN)
        val raw = busid.toByteArray(Charsets.US_ASCII)
        buf.put(raw)
        repeat(Protocol.BUSID_LEN - raw.size) { buf.put(0) }
        out.write(buf.array())
        out.flush()
    }

    private fun submitHeader(
        seqnum: Int,
        direction: Int,
        ep: Int,
        length: Int,
        packets: Int = 0,
    ): ByteArray {
        val buf = Wire.buffer(Protocol.URB_HEADER_SIZE)
        buf.putInt(Protocol.CMD_SUBMIT)
        buf.putInt(seqnum)
        buf.putInt(Protocol.devid(1, 4))
        buf.putInt(direction)
        buf.putInt(ep)
        buf.putInt(0)          // transfer_flags
        buf.putInt(length)
        buf.putInt(0)          // start_frame
        buf.putInt(packets)
        buf.putInt(0)          // interval
        buf.put(ByteArray(8))  // setup
        return buf.array()
    }

    private fun readRetSubmit(input: InputStream): Triple<Int, Int, Int> {
        val buf = Wire.reader(Wire.readExactly(input, Protocol.URB_HEADER_SIZE))
        val command = buf.int
        val seqnum = buf.int
        buf.int      // devid
        buf.int      // direction
        buf.int      // ep
        val status = buf.int
        val actual = buf.int
        assertEquals(Protocol.RET_SUBMIT, command)
        return Triple(seqnum, status, actual)
    }

    private fun isoDescriptors(vararg pairs: Pair<Int, Int>): ByteArray {
        val buf = Wire.buffer(pairs.size * Protocol.ISO_PACKET_DESCRIPTOR_SIZE)
        for ((offset, length) in pairs) {
            buf.putInt(offset)
            buf.putInt(length)
            buf.putInt(0)      // actual_length (submit side, ignored)
            buf.putInt(0)      // status (submit side, ignored)
        }
        return buf.array()
    }

    private data class ReplyHeader(
        val command: Int,
        val seqnum: Int,
        val status: Int,
        val actualLength: Int,
        val startFrame: Int,
        val numberOfPackets: Int,
        val errorCount: Int,
    )

    private fun readReplyHeader(input: InputStream): ReplyHeader {
        val buf = Wire.reader(Wire.readExactly(input, Protocol.URB_HEADER_SIZE))
        val command = buf.int
        val seqnum = buf.int
        buf.int      // devid
        buf.int      // direction
        buf.int      // ep
        val status = buf.int
        val actual = buf.int
        val startFrame = buf.int
        val packets = buf.int
        val errors = buf.int
        return ReplyHeader(command, seqnum, status, actual, startFrame, packets, errors)
    }

    private data class Descriptor(
        val offset: Int,
        val length: Int,
        val actualLength: Int,
        val status: Int,
    )

    private fun readDescriptors(input: InputStream, count: Int): List<Descriptor> {
        val buf = Wire.reader(
            Wire.readExactly(input, count * Protocol.ISO_PACKET_DESCRIPTOR_SIZE),
        )
        return List(count) {
            Descriptor(buf.int, buf.int, buf.int, buf.int)
        }
    }

    private fun readRetUnlink(input: InputStream): Triple<Int, Int, Int> {
        val buf = Wire.reader(Wire.readExactly(input, Protocol.URB_HEADER_SIZE))
        val command = buf.int
        val seqnum = buf.int
        buf.int
        buf.int
        buf.int
        val status = buf.int
        return Triple(command, seqnum, status)
    }

    // --- DEVLIST ---------------------------------------------------------

    @Test
    fun `devlist reports an offered device`() {
        registry.add(FakeBackend())
        server.start()

        connect().use { socket ->
            val out = DataOutputStream(socket.getOutputStream())
            sendOpRequest(out, Protocol.OP_REQ_DEVLIST)

            val input = socket.getInputStream()
            val header = OpHeader.decode(Wire.readExactly(input, Protocol.OP_HEADER_SIZE))
            assertEquals(Protocol.OP_REP_DEVLIST, header.code)
            assertEquals(Protocol.ST_OK, header.status)

            val count = Wire.reader(Wire.readExactly(input, 4)).int
            assertEquals(1, count)

            val device = UsbipDevice.decodeFrom(
                Wire.reader(Wire.readExactly(input, Protocol.USB_DEVICE_SIZE)),
            )
            assertEquals("1-4", device.busid)
            assertEquals(0x0781, device.idVendor)
        }
    }

    @Test
    fun `devlist is empty when nothing is offered`() {
        server.start()
        connect().use { socket ->
            sendOpRequest(DataOutputStream(socket.getOutputStream()), Protocol.OP_REQ_DEVLIST)
            val input = socket.getInputStream()
            Wire.readExactly(input, Protocol.OP_HEADER_SIZE)
            assertEquals(0, Wire.reader(Wire.readExactly(input, 4)).int)
        }
    }

    // --- IMPORT and exclusivity ------------------------------------------

    @Test
    fun `import succeeds and opens the backend`() {
        val backend = FakeBackend()
        registry.add(backend)
        server.start()

        connect().use { socket ->
            sendImport(DataOutputStream(socket.getOutputStream()), "1-4")

            val input = socket.getInputStream()
            val header = OpHeader.decode(Wire.readExactly(input, Protocol.OP_HEADER_SIZE))
            assertEquals(Protocol.OP_REP_IMPORT, header.code)
            assertEquals(Protocol.ST_OK, header.status)

            val device = UsbipDevice.decodeFrom(
                Wire.reader(Wire.readExactly(input, Protocol.USB_DEVICE_SIZE)),
            )
            assertEquals("1-4", device.busid)
            assertEquals(1, backend.opened)
        }
    }

    @Test
    fun `importing an unknown busid fails with only a header`() {
        registry.add(FakeBackend(busid = "1-4"))
        server.start()

        connect().use { socket ->
            sendImport(DataOutputStream(socket.getOutputStream()), "9-9")

            val input = socket.getInputStream()
            val header = OpHeader.decode(Wire.readExactly(input, Protocol.OP_HEADER_SIZE))
            assertEquals(Protocol.OP_REP_IMPORT, header.code)
            assertTrue(header.status != Protocol.ST_OK)
            // No device record must follow a failure.
            assertEquals(-1, input.read())
        }
    }

    @Test
    fun `import fails when the backend cannot be opened`() {
        val backend = FakeBackend(canOpen = false)
        registry.add(backend)
        server.start()

        connect().use { socket ->
            sendImport(DataOutputStream(socket.getOutputStream()), "1-4")

            val input = socket.getInputStream()
            val header = OpHeader.decode(Wire.readExactly(input, Protocol.OP_HEADER_SIZE))
            assertEquals(Protocol.OP_REP_IMPORT, header.code)
            assertTrue(header.status != Protocol.ST_OK)
            // No device record must follow a failure.
            assertEquals(-1, input.read())
            assertEquals(1, backend.opened)
            // A failed open must not leave the device claimed.
            assertNull(registry.holderOf("1-4"))
        }
    }

    @Test
    fun `a device already held cannot be imported twice`() {
        registry.add(FakeBackend())
        server.start()

        val first = connect()
        sendImport(DataOutputStream(first.getOutputStream()), "1-4")
        val firstHeader = OpHeader.decode(
            Wire.readExactly(first.getInputStream(), Protocol.OP_HEADER_SIZE),
        )
        assertEquals(Protocol.ST_OK, firstHeader.status)
        Wire.readExactly(first.getInputStream(), Protocol.USB_DEVICE_SIZE)

        // Second client: same device, must be refused.
        connect().use { second ->
            sendImport(DataOutputStream(second.getOutputStream()), "1-4")
            val header = OpHeader.decode(
                Wire.readExactly(second.getInputStream(), Protocol.OP_HEADER_SIZE),
            )
            assertTrue("second import must fail", header.status != Protocol.ST_OK)
        }

        first.close()
    }

    @Test
    fun `a held device disappears from devlist`() {
        registry.add(FakeBackend())
        server.start()

        val holder = connect()
        sendImport(DataOutputStream(holder.getOutputStream()), "1-4")
        Wire.readExactly(holder.getInputStream(), Protocol.OP_HEADER_SIZE)
        Wire.readExactly(holder.getInputStream(), Protocol.USB_DEVICE_SIZE)

        connect().use { browser ->
            sendOpRequest(DataOutputStream(browser.getOutputStream()), Protocol.OP_REQ_DEVLIST)
            val input = browser.getInputStream()
            Wire.readExactly(input, Protocol.OP_HEADER_SIZE)
            // usbipd hides an in-use device rather than flagging it busy.
            assertEquals(0, Wire.reader(Wire.readExactly(input, 4)).int)
        }

        holder.close()
    }

    @Test
    fun `dropping the connection releases the device`() {
        val backend = FakeBackend()
        registry.add(backend)
        server.start()

        val released = CountDownLatch(1)
        val watched = UsbipServer(
            registry, port = 0,
            listener = object : UsbipServer.Listener {
                override fun onDeviceReleased(client: String, busid: String) = released.countDown()
            },
        )
        watched.start()

        Socket("127.0.0.1", watched.boundPort).use { socket ->
            sendImport(DataOutputStream(socket.getOutputStream()), "1-4")
            Wire.readExactly(socket.getInputStream(), Protocol.OP_HEADER_SIZE)
            Wire.readExactly(socket.getInputStream(), Protocol.USB_DEVICE_SIZE)
        }

        assertTrue(
            "device should be released when the client goes away",
            released.await(5, TimeUnit.SECONDS),
        )
        assertNull(registry.holderOf("1-4"))
        watched.stop()
    }

    // --- URB phase -------------------------------------------------------

    private fun importAndGetStreams(socket: Socket) {
        sendImport(DataOutputStream(socket.getOutputStream()), "1-4")
        Wire.readExactly(socket.getInputStream(), Protocol.OP_HEADER_SIZE)
        Wire.readExactly(socket.getInputStream(), Protocol.USB_DEVICE_SIZE)
    }

    @Test
    fun `an IN transfer returns the backend payload`() {
        val payload = "hello usb".toByteArray()
        registry.add(FakeBackend { _, _ -> UrbResult.ok(payload) })
        server.start()

        connect().use { socket ->
            importAndGetStreams(socket)
            val out = socket.getOutputStream()
            out.write(submitHeader(seqnum = 1, direction = Protocol.DIR_IN, ep = 1, length = 64))
            out.flush()

            val (seq, status, actual) = readRetSubmit(socket.getInputStream())
            assertEquals(1, seq)
            assertEquals(0, status)
            assertEquals(payload.size, actual)
            assertArrayEquals(payload, Wire.readExactly(socket.getInputStream(), actual))
        }
    }

    @Test
    fun `an IN transfer is truncated to what the client asked for`() {
        // Returning more than transfer_buffer_length would overrun the
        // client's buffer and desynchronise the stream.
        registry.add(FakeBackend { _, _ -> UrbResult.ok(ByteArray(100) { it.toByte() }) })
        server.start()

        connect().use { socket ->
            importAndGetStreams(socket)
            val out = socket.getOutputStream()
            out.write(submitHeader(seqnum = 2, direction = Protocol.DIR_IN, ep = 1, length = 8))
            out.flush()

            val (_, _, actual) = readRetSubmit(socket.getInputStream())
            assertEquals(8, actual)
            assertEquals(8, Wire.readExactly(socket.getInputStream(), actual).size)
        }
    }

    @Test
    fun `an OUT payload reaches the backend intact`() {
        val backend = FakeBackend()
        registry.add(backend)
        server.start()

        val payload = "written to device".toByteArray()
        connect().use { socket ->
            importAndGetStreams(socket)
            val out = socket.getOutputStream()
            out.write(
                submitHeader(
                    seqnum = 3, direction = Protocol.DIR_OUT, ep = 2, length = payload.size,
                ),
            )
            out.write(payload)
            out.flush()

            readRetSubmit(socket.getInputStream())
            assertEquals(1, backend.submissions.size)
            assertArrayEquals(payload, backend.submissions[0].second)
        }
    }

    @Test
    fun `framing survives several urbs in a row`() {
        // The real risk with fixed-size headers plus variable payloads is
        // drifting by a few bytes, which only shows up after the first message.
        registry.add(FakeBackend { cmd, _ -> UrbResult.ok(ByteArray(cmd.transferBufferLength) { 0x41 }) })
        server.start()

        connect().use { socket ->
            importAndGetStreams(socket)
            val out = socket.getOutputStream()
            val input = socket.getInputStream()

            for (seq in 1..25) {
                val length = seq * 3
                out.write(submitHeader(seq, Protocol.DIR_IN, ep = 1, length = length))
                out.flush()

                val (gotSeq, status, actual) = readRetSubmit(input)
                assertEquals("seqnum drift at $seq", seq, gotSeq)
                assertEquals(0, status)
                assertEquals(length, actual)
                Wire.readExactly(input, actual)
            }
        }
    }

    @Test
    fun `an isochronous urb is answered empty and its descriptors consumed`() {
        // Android cannot do isochronous, but usbip-win2 treats a short reply
        // as a broken request. Drain the payload and the per-packet
        // descriptors, then answer success with one empty descriptor each, so
        // the audio interface goes quiet instead of tearing the device down.
        // (Leaving the descriptors unread shifted every later message.)
        val backend = FakeBackend()
        registry.add(backend)
        server.start()

        connect().use { socket ->
            importAndGetStreams(socket)
            val out = socket.getOutputStream()
            val input = socket.getInputStream()
            out.write(
                submitHeader(
                    seqnum = 7, direction = Protocol.DIR_OUT, ep = 3, length = 16, packets = 4,
                ),
            )
            out.write(ByteArray(16))
            out.write(ByteArray(4 * Protocol.ISO_PACKET_DESCRIPTOR_SIZE))
            out.flush()

            val (seq, status, actual) = readRetSubmit(input)
            assertEquals(7, seq)
            assertEquals("isochronous must not fail", 0, status)
            assertEquals(0, actual)
            val descriptors = Wire.readExactly(input, 4 * Protocol.ISO_PACKET_DESCRIPTOR_SIZE)
            assertEquals(64, descriptors.size)
            assertTrue("no packet may carry data", descriptors.all { it == 0.toByte() })
            assertTrue("backend must not see an iso urb", backend.submissions.isEmpty())

            // The stream must still be usable.
            out.write(submitHeader(seqnum = 8, direction = Protocol.DIR_IN, ep = 1, length = 4))
            out.flush()
            assertEquals(8, readRetSubmit(input).first)
        }
    }

    @Test
    fun `an iso IN completion carries payload then descriptors`() {
        val submitted = CountDownLatch(1)
        val complete = AtomicReference<(IsoOutcome) -> Unit>()
        val backend = FakeBackend(
            isoReply = { _, _, _, onComplete ->
                complete.set(onComplete)
                submitted.countDown()
                true
            },
        )
        registry.add(backend)
        server.start()

        connect().use { socket ->
            importAndGetStreams(socket)
            val out = socket.getOutputStream()
            val input = socket.getInputStream()

            // IN iso: header followed directly by the descriptors.
            out.write(
                submitHeader(
                    seqnum = 21, direction = Protocol.DIR_IN, ep = 2, length = 16, packets = 2,
                ),
            )
            out.write(isoDescriptors(0 to 8, 8 to 8))
            out.flush()

            assertTrue("submission should reach the backend", submitted.await(2, TimeUnit.SECONDS))

            // While the iso URB is still in flight the reader thread keeps
            // serving ordinary URBs: an iso submit must never block it.
            out.write(submitHeader(seqnum = 22, direction = Protocol.DIR_IN, ep = 1, length = 4))
            out.flush()
            val sync = readReplyHeader(input)
            assertEquals(Protocol.RET_SUBMIT, sync.command)
            assertEquals(22, sync.seqnum)
            assertEquals(0, sync.status)

            // Complete the iso URB from another thread, like the reaper does.
            val outcome = IsoOutcome(
                status = 0,
                actualLength = 5,
                startFrame = 7,
                errorCount = 0,
                packets = listOf(
                    IsoPacketOutcome(offset = 0, length = 8, actualLength = 2, status = 0),
                    IsoPacketOutcome(offset = 8, length = 8, actualLength = 3, status = 0),
                ),
                data = byteArrayOf(1, 2, 3, 4, 5),
            )
            Thread { complete.get()(outcome) }.apply { start(); join(2000) }

            val reply = readReplyHeader(input)
            assertEquals(Protocol.RET_SUBMIT, reply.command)
            assertEquals(21, reply.seqnum)
            assertEquals(0, reply.status)
            assertEquals(5, reply.actualLength)
            assertEquals(7, reply.startFrame)
            assertEquals(2, reply.numberOfPackets)
            assertEquals(0, reply.errorCount)

            // Layout: compact payload first, then one descriptor per packet
            // carrying the client's original offsets.
            assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), Wire.readExactly(input, 5))
            val descriptors = readDescriptors(input, 2)
            assertEquals(0, descriptors[0].offset)
            assertEquals(8, descriptors[1].offset)
            assertEquals(8, descriptors[0].length)
            assertEquals(2, descriptors[0].actualLength)
            assertEquals(3, descriptors[1].actualLength)
            assertEquals(0, descriptors[0].status)
            assertEquals(0, descriptors[1].status)

            assertEquals(
                listOf(IsoPacketRequest(0, 8), IsoPacketRequest(8, 8)),
                backend.isoSubmissions[0].packets,
            )
        }
    }

    @Test
    fun `an iso OUT urb passes payload and descriptors to the backend`() {
        val backend = FakeBackend(
            isoReply = { _, _, packets, onComplete ->
                // Synchronous completion from inside submitIso: the server
                // must already have registered the URB before calling out.
                onComplete(
                    IsoOutcome(
                        status = 0,
                        actualLength = 8,
                        startFrame = 0,
                        errorCount = 0,
                        packets = packets.map {
                            IsoPacketOutcome(it.offset, it.length, it.length, 0)
                        },
                        data = null,
                    ),
                )
                true
            },
        )
        registry.add(backend)
        server.start()

        val payload = ByteArray(12) { (it + 1).toByte() }
        connect().use { socket ->
            importAndGetStreams(socket)
            val out = socket.getOutputStream()
            val input = socket.getInputStream()
            out.write(
                submitHeader(
                    seqnum = 30, direction = Protocol.DIR_OUT, ep = 1, length = 12, packets = 2,
                ),
            )
            out.write(payload)
            out.write(isoDescriptors(0 to 4, 8 to 4))
            out.flush()

            val reply = readReplyHeader(input)
            assertEquals(Protocol.RET_SUBMIT, reply.command)
            assertEquals(30, reply.seqnum)
            assertEquals(0, reply.status)
            assertEquals(8, reply.actualLength)
            assertEquals(2, reply.numberOfPackets)

            // OUT has no IN payload: descriptors follow the header directly.
            val descriptors = readDescriptors(input, 2)
            assertEquals(0, descriptors[0].offset)
            assertEquals(8, descriptors[1].offset)
            assertEquals(4, descriptors[0].actualLength)
            assertEquals(4, descriptors[1].actualLength)

            assertEquals(1, backend.isoSubmissions.size)
            val sent = backend.isoSubmissions[0]
            assertArrayEquals(payload, sent.outData)
            assertEquals(
                listOf(IsoPacketRequest(0, 4), IsoPacketRequest(8, 4)),
                sent.packets,
            )
            assertTrue("iso must not go through the synchronous path", backend.submissions.isEmpty())
        }
    }

    @Test
    fun `unlinking a pending iso urb defers the answer to its completion`() {
        val submitted = CountDownLatch(1)
        val complete = AtomicReference<(IsoOutcome) -> Unit>()
        val backend = FakeBackend(
            isoReply = { _, _, _, onComplete ->
                complete.set(onComplete)
                submitted.countDown()
                true
            },
            discard = { true },
        )
        registry.add(backend)
        server.start()

        connect().use { socket ->
            importAndGetStreams(socket)
            val out = socket.getOutputStream()
            val input = socket.getInputStream()
            out.write(
                submitHeader(
                    seqnum = 40, direction = Protocol.DIR_IN, ep = 2, length = 8, packets = 1,
                ),
            )
            out.write(isoDescriptors(0 to 8))
            out.flush()
            assertTrue(submitted.await(2, TimeUnit.SECONDS))

            val unlink = Wire.buffer(Protocol.URB_HEADER_SIZE)
            unlink.putInt(Protocol.CMD_UNLINK)
            unlink.putInt(41)                         // unlink request seqnum
            unlink.putInt(Protocol.devid(1, 4))
            unlink.putInt(Protocol.DIR_OUT)
            unlink.putInt(0)
            unlink.putInt(40)                         // target seqnum
            out.write(unlink.array())
            out.flush()

            // No reply may be sent before the cancelled URB completes.
            socket.soTimeout = 150
            try {
                assertEquals("no early unlink reply", -1, input.read())
            } catch (e: SocketTimeoutException) {
                // expected: nothing yet
            }
            assertEquals(listOf(40), backend.discards)

            val cancelled = IsoOutcome(
                status = -104,
                actualLength = 0,
                errorCount = 1,
                packets = listOf(IsoPacketOutcome(0, 8, 0, -104)),
                data = ByteArray(0),
            )
            Thread { complete.get()(cancelled) }.apply { start(); join(2000) }

            socket.soTimeout = 2000
            val reply = readRetUnlink(input)
            assertEquals(Protocol.RET_UNLINK, reply.first)
            assertEquals(41, reply.second)
            assertEquals(-104, reply.third)

            // The original URB must not also be answered with RET_SUBMIT.
            socket.soTimeout = 150
            try {
                assertEquals("no RET_SUBMIT after RET_UNLINK", -1, input.read())
            } catch (e: SocketTimeoutException) {
                // expected: silence
            }
        }
    }

    @Test
    fun `a backend exception becomes a stall rather than killing the session`() {
        registry.add(FakeBackend { _, _ -> throw IllegalStateException("device exploded") })
        server.start()

        connect().use { socket ->
            importAndGetStreams(socket)
            val out = socket.getOutputStream()
            out.write(submitHeader(seqnum = 11, direction = Protocol.DIR_IN, ep = 1, length = 8))
            out.flush()

            val (seq, status, _) = readRetSubmit(socket.getInputStream())
            assertEquals(11, seq)
            assertEquals(-32, status)   // -EPIPE, a stall the driver can handle
        }
    }

    @Test
    fun `unlink is answered so the client is not left waiting`() {
        registry.add(FakeBackend())
        server.start()

        connect().use { socket ->
            importAndGetStreams(socket)
            val out = socket.getOutputStream()

            val buf = Wire.buffer(Protocol.URB_HEADER_SIZE)
            buf.putInt(Protocol.CMD_UNLINK)
            buf.putInt(50)                        // this message's seqnum
            buf.putInt(Protocol.devid(1, 4))
            buf.putInt(Protocol.DIR_OUT)
            buf.putInt(0)
            buf.putInt(42)                        // seqnum to unlink
            out.write(buf.array())
            out.flush()

            val reply = Wire.reader(
                Wire.readExactly(socket.getInputStream(), Protocol.URB_HEADER_SIZE),
            )
            assertEquals(Protocol.RET_UNLINK, reply.int)
            assertEquals(50, reply.int)
        }
    }

    // --- actual_length on OUT transfers -----------------------------------

    @Test
    fun `an OUT transfer reports the bytes accepted, not zero`() {
        // Found on real hardware. The backend answers OK with no data, so
        // result.actualLength is 0; reporting that told the kernel only 0 of 31
        // bytes were written. usb-storage read the CBW as truncated and reset
        // the device in a loop, and enumeration never completed.
        registry.add(FakeBackend())
        server.start()

        val payload = ByteArray(31) { it.toByte() }
        connect().use { socket ->
            importAndGetStreams(socket)
            val out = socket.getOutputStream()
            out.write(submitHeader(1, Protocol.DIR_OUT, ep = 2, length = payload.size))
            out.write(payload)
            out.flush()

            val (_, status, actual) = readRetSubmit(socket.getInputStream())
            assertEquals(0, status)
            assertEquals("must report the full write", payload.size, actual)
        }
    }

    @Test
    fun `a failed OUT transfer reports zero bytes moved`() {
        registry.add(FakeBackend { _, _ -> UrbResult.stall() })
        server.start()

        connect().use { socket ->
            importAndGetStreams(socket)
            val out = socket.getOutputStream()
            out.write(submitHeader(1, Protocol.DIR_OUT, ep = 2, length = 16))
            out.write(ByteArray(16))
            out.flush()

            val (_, status, actual) = readRetSubmit(socket.getInputStream())
            assertTrue(status != 0)
            assertEquals(0, actual)
        }
    }
}
