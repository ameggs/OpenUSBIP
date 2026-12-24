package io.openusbip.server.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import io.openusbip.server.BuildConfig
import io.openusbip.server.iso.IsoFrameClock
import io.openusbip.server.iso.IsoOutPacer
import io.openusbip.server.iso.IsoStats
import io.openusbip.server.iso.IsoTuning
import io.openusbip.server.iso.IsoUrbChannel
import io.openusbip.server.iso.Usbfs
import io.openusbip.server.net.IsoOutcome
import io.openusbip.server.net.IsoPacketOutcome
import io.openusbip.server.net.UrbResult
import io.openusbip.server.net.UsbBackend
import io.openusbip.server.protocol.CmdSubmit
import io.openusbip.server.protocol.IsoPacketRequest
import io.openusbip.server.protocol.UsbipDevice

/**
 * Forwards URBs to a real USB device plugged into the phone's OTG port.
 *
 * The counterpart to the synthesised devices: instead of inventing answers,
 * this hands each transfer to Android's USB host API and returns whatever the
 * hardware says. Same [UsbBackend] interface, so the server cannot tell the
 * difference.
 *
 * Two hard limits, both from Android rather than from this code:
 *
 *  - **No isochronous transfers.** UsbDeviceConnection offers control, bulk and
 *    interrupt only, so audio interfaces and webcams cannot be passed through.
 *    The server refuses those URBs before they reach here.
 *  - **Interfaces must be claimed exclusively.** Anything Android has already
 *    bound (a keyboard, a mounted stick) has to be detached first, which
 *    claimInterface with force does.
 */
class PassthroughBackend(
    private val usbManager: UsbManager,
    private val usbDevice: UsbDevice,
    override val device: UsbipDevice,
) : UsbBackend {

    private var connection: UsbDeviceConnection? = null

    /** Isochronous channel over the connection's usbfs fd; created on first iso URB. */
    private val isoLock = Any()
    private var isoChannel: IsoUrbChannel? = null

    /**
     * Delays forwarded isochronous OUT URBs by [IsoTuning.cushionMs] and
     * releases them to the kernel one audio URB at a time, smoothing the
     * bursts the PC-side shim produces into a steady controller feed.
     */
    private val isoOutPacer = IsoOutPacer(
        cushionNs = { IsoTuning.cushionMs * 1_000_000L },
        submit = { job ->
            submitIsoKernel(
                job.seq, job.endpointAddress, job.lengths, job.data, job.onKernelResult,
            )
        },
    )

    /** Single worker for interrupt IN polling so the reader thread never blocks on it. */
    private var interruptInExecutor: java.util.concurrent.ExecutorService? = null

    /**
     * The device's own descriptor blob: device descriptor followed by the
     * configuration descriptor and its children.
     *
     * Enumeration requests are answered from this rather than forwarded. The
     * phone's kernel has already enumerated and configured the device and owns
     * its address, so a userspace app cannot issue SET_ADDRESS or re-fetch
     * descriptors -- forwarding them fails, the client sees a broken device and
     * resets it in a loop.
     */
    private var rawDescriptors: ByteArray = ByteArray(0)
    private val claimed = mutableListOf<UsbInterface>()

    /** Endpoint lookup by (number, direction), built once on open. */
    private val endpoints = HashMap<Int, UsbEndpoint>()

    /** Which interface owns each endpoint, so a halt can be cleared on it. */
    private val owningInterface = HashMap<Int, UsbInterface>()

    /** Isochronous endpoint address -> (interface number, alternate setting). */
    private val isoAltOf = HashMap<Int, Pair<Int, Int>>()

    /** Last alternate setting this session selected per interface number. */
    private val activeAlt = HashMap<Int, Int>()

    override fun open(): Boolean {
        if (connection != null) return true

        val conn = usbManager.openDevice(usbDevice)
        if (conn == null) {
            Log.e(TAG, "could not open ${usbDevice.deviceName}; permission not granted?")
            return false
        }
        connection = conn
        // The registry keeps this backend across sessions; close() stopped the
        // OUT pacer at the end of the previous one, so re-arm it here.
        isoOutPacer.reset()

        for (i in 0 until usbDevice.interfaceCount) {
            val iface = usbDevice.getInterface(i)
            // Learn every isochronous endpoint's alternate setting up front.
            // The client may never send SET_INTERFACE as a control URB (it can
            // be handled inside the client's own USB stack), so submitIso has
            // to be able to select the alt setting itself.
            for (e in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC) {
                    isoAltOf[ep.address] = iface.id to iface.alternateSetting
                    IsoStats.event(
                        "iso map ep=0x%02x -> iface=%d alt=%d maxPacket=%d interval=%d".format(
                            ep.address, iface.id, iface.alternateSetting,
                            ep.maxPacketSize, ep.interval,
                        ),
                    )
                }
            }
            // force=true detaches whatever kernel driver already holds it.
            // Without this a stick Android has mounted cannot be exported.
            if (conn.claimInterface(iface, true)) {
                claimed += iface
                for (e in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(e)
                    val k = key(ep.endpointNumber, ep.direction)
                    endpoints[k] = ep
                    owningInterface[k] = iface
                }
            } else {
                Log.w(TAG, "could not claim interface $i")
            }
        }
        rawDescriptors = runCatching { conn.rawDescriptors ?: ByteArray(0) }.getOrDefault(ByteArray(0))
        Log.i(TAG, "endpoints: " + endpoints.values.joinToString {
            "0x%02x(type=%d,max=%d)".format(it.address, it.type, it.maxPacketSize)
        })
        Log.i(
            TAG,
            "opened ${usbDevice.deviceName}: ${claimed.size} interface(s), " +
                "${endpoints.size} endpoint(s), ${rawDescriptors.size} descriptor bytes",
        )
        return true
    }

    override fun close() {
        // Stop the OUT pacer before tearing the channel down, so no job can
        // reach a closed channel and no callback fires after close.
        isoOutPacer.close()
        val channel = synchronized(isoLock) { isoChannel.also { isoChannel = null } }
        runCatching { channel?.close() }
        val executor = synchronized(isoLock) {
            interruptInExecutor.also { interruptInExecutor = null }
        }
        runCatching { executor?.shutdownNow() }
        val conn = connection ?: return
        claimed.forEach { runCatching { conn.releaseInterface(it) } }
        claimed.clear()
        endpoints.clear()
        owningInterface.clear()
        runCatching { conn.close() }
        connection = null
        Log.i(TAG, "released ${usbDevice.deviceName}")
    }

    override fun submit(cmd: CmdSubmit, outData: ByteArray?): UrbResult {
        val conn = connection ?: return UrbResult.noDevice()

        return try {
            val result = if (cmd.isControl) controlTransfer(conn, cmd, outData)
            else dataTransfer(conn, cmd, outData)
            if (DEBUG) {
                val dir = if (cmd.header.isIn) "IN " else "OUT"
                val setup = if (cmd.isControl) cmd.setup.joinToString("") { "%02x".format(it) } else ""
                Log.d(TAG, "ep${cmd.header.ep} $dir len=${cmd.transferBufferLength} $setup -> " +
                    "status=${result.status} bytes=${result.actualLength}")
            }
            result
        } catch (e: Exception) {
            Log.w(TAG, "transfer failed on ep${cmd.header.ep}", e)
            UrbResult.stall()
        }
    }

    override fun submitAsync(
        cmd: CmdSubmit,
        outData: ByteArray?,
        onDone: (UrbResult) -> Unit,
    ): Boolean {
        if (cmd.isIsochronous || cmd.isControl || !cmd.header.isIn) return false
        val conn = connection ?: return false
        val endpoint = endpoints[key(cmd.header.ep, UsbConstants.USB_DIR_IN)] ?: return false
        if (endpoint.type != UsbConstants.USB_ENDPOINT_XFER_INT) return false
        val executor = synchronized(isoLock) {
            interruptInExecutor ?: java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread({
                    runCatching {
                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                    }
                    r.run()
                }, "openusbip-int-in").apply { isDaemon = true }
            }.also { interruptInExecutor = it }
        }
        return try {
            executor.execute {
                val result = try {
                    dataTransfer(conn, cmd, outData)
                } catch (e: Exception) {
                    Log.w(TAG, "interrupt IN ep${cmd.header.ep} failed", e)
                    UrbResult.stall()
                }
                try {
                    onDone(result)
                } catch (t: Throwable) {
                    Log.w(TAG, "interrupt IN reply failed", t)
                }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "interrupt IN rejected", e)
            false
        }
    }

    // --- isochronous URBs via usbfs ---------------------------------------

    /**
     * Hand an isochronous URB to the kernel's async usbfs queue.
     *
     * Android's `UsbDeviceConnection` has no API for these, but the fd it
     * wraps does accept them (see [IsoUrbChannel]). The Android-facing
     * endpoint table is not used: the kernel validates the endpoint address
     * against the active alternate setting itself, and rejects with -ENOENT
     * if the host has not selected it yet.
     */
    override fun submitIso(
        cmd: CmdSubmit,
        outData: ByteArray?,
        packets: List<IsoPacketRequest>,
        onComplete: (IsoOutcome) -> Unit,
    ): Boolean {
        val conn = connection
        if (conn == null) {
            onComplete(failureOutcome(packets, cmd.header.isIn, -19))
            return true
        }
        if (!Usbfs.available) return false   // old quiet-success fallback

        val channel = synchronized(isoLock) {
            isoChannel ?: runCatching { IsoUrbChannel(conn.fileDescriptor) }
                .onFailure { Log.w(TAG, "could not create iso channel", it) }
                .getOrNull()
                ?.also { isoChannel = it }
        }
        if (channel == null) return false

        val n = packets.size
        if (n < 1 || n > MAX_ISO_PACKETS) {
            Log.w(TAG, "iso URB with $n packets refused (usbfs limit $MAX_ISO_PACKETS)")
            onComplete(failureOutcome(packets, cmd.header.isIn, -22))
            return true
        }
        var total = 0L
        for (p in packets) {
            if (p.offset < 0 || p.length < 0 || p.length > MAX_ISO_PACKET_BYTES) {
                onComplete(failureOutcome(packets, cmd.header.isIn, -22))
                return true
            }
            total += p.length
        }
        if (total > MAX_ISO_TRANSFER_BYTES) {
            onComplete(failureOutcome(packets, cmd.header.isIn, -22))
            return true
        }

        val isIn = cmd.header.isIn
        val endpointAddress = (cmd.header.ep and 0x0F) or (if (isIn) 0x80 else 0)

        // Make sure the phone's kernel has selected the alt setting that owns
        // this iso endpoint. Android enumerated every interface at alt 0, and
        // if the PC handled SET_INTERFACE inside its own driver no control URB
        // ever reached us; usbfs then rejects every SUBMITURB with -ENOENT.
        val tA = System.nanoTime()
        ensureIsoAlt(conn, endpointAddress)
        val tB = System.nanoTime()

        IsoStats.add(if (isIn) "iso.cmd.in" else "iso.cmd.out")
        IsoStats.add("iso.cmd.bytes", total)
        IsoStats.eventFirst(
            "submit.$endpointAddress",
            3,
        ) {
            "iso submit ep=0x%02x n=%d total=%d firstLen=%d".format(
                endpointAddress, n, total, packets.firstOrNull()?.length ?: -1,
            )
        }

        val lengths = IntArray(n) { packets[it].length }
        val data = if (isIn) null else compactOutData(outData, packets, total.toInt())
        val tC = System.nanoTime()
        IsoStats.add("iso.ensure.us", (tB - tA) / 1000)
        IsoStats.add("iso.prep.us", (tC - tB) / 1000)

        // Kernel completion bookkeeping. For OUT it only feeds diagnostics
        // because the client has already been answered (see early ack below);
        // for IN the payload arrives here and must still be returned.
        fun recordKernelResult(result: IsoUrbChannel.Result) {
            IsoStats.add("iso.done")
            IsoStats.add("iso.done.bytes", result.actualLength.toLong())
            IsoStats.add(if (result.status == 0) "iso.done.ok" else "iso.done.err.${result.status}")
            var badPackets = 0
            var movedPackets = 0
            for (i in 0 until n) {
                if (result.packetStatuses[i] != 0) badPackets++
                if (result.packetActualLengths[i] > 0) movedPackets++
            }
            IsoStats.add("iso.pkt.total", n.toLong())
            IsoStats.add("iso.pkt.bad", badPackets.toLong())
            IsoStats.add("iso.pkt.moved", movedPackets.toLong())
            IsoStats.eventFirst(
                "done.$endpointAddress",
                4,
            ) {
                "iso done ep=0x%02x urbStatus=%d actual=%d pkts=%d badPkts=%d".format(
                    endpointAddress, result.status, result.actualLength, n, badPackets,
                )
            }
        }

        val onKernelResult: (IsoUrbChannel.Result) -> Unit = { result ->
            recordKernelResult(result)
            if (isIn) {
                val outcomes = ArrayList<IsoPacketOutcome>(n)
                for (i in 0 until n) {
                    outcomes += IsoPacketOutcome(
                        offset = packets[i].offset,
                        length = packets[i].length,
                        actualLength = result.packetActualLengths[i],
                        status = result.packetStatuses[i],
                    )
                }
                onComplete(
                    IsoOutcome(
                        status = result.status,
                        actualLength = result.actualLength,
                        startFrame = IsoFrameClock.next(),
                        errorCount = result.errorCount,
                        packets = outcomes,
                        data = result.data,
                    ),
                )
            }
        }

        if (!isIn) {
            // Acknowledge an OUT URB BEFORE handing it to the kernel. The
            // client keeps only one URB in flight, so every microsecond this
            // thread spends before the reply is charged directly to the
            // audio pacing budget (~5 ms per URB). The kernel write itself
            // does not change what the reply reports, and doing it after the
            // reply lets the next request be processed while this URB is
            // still being queued -- removing the SUBMITURB cost (~0.4 ms)
            // from the client's round trip.
            IsoStats.add("iso.early.ack")
            val tE = System.nanoTime()
            onComplete(
                IsoOutcome(
                    status = 0,
                    actualLength = total.toInt(),
                    startFrame = IsoFrameClock.next(),
                    errorCount = 0,
                    packets = packets.map {
                        IsoPacketOutcome(it.offset, it.length, it.length, 0)
                    },
                    data = null,
                ),
            )
            IsoStats.add("iso.ack.us", (System.nanoTime() - tE) / 1000)
        }

        if (isIn) {
            val ret = submitIsoKernel(
                cmd.header.seqnum, endpointAddress, lengths, data, onKernelResult,
            )
            if (ret < 0) onComplete(failureOutcome(packets, isIn, ret))
        } else {
            val job = IsoOutPacer.Job(
                seq = cmd.header.seqnum,
                endpointAddress = endpointAddress,
                lengths = lengths,
                data = data,
                onKernelResult = onKernelResult,
            )
            // Enqueue first: returns false when the cushion is 0 or the
            // pacer is shut down, in which case submit directly as before.
            if (isoOutPacer.enqueue(job)) {
                IsoStats.add("iso.out.pacer.queued")
            } else {
                submitIsoKernel(
                    cmd.header.seqnum, endpointAddress, lengths, data, onKernelResult,
                )
            }
        }
        return true
    }

    /**
     * Hand one isochronous URB to usbfs, with the alt-setting retry.
     *
     * Returns 0 on success or the negative errno from the channel. Runs on
     * the connection thread for IN and on the pacer thread for OUT.
     */
    private fun submitIsoKernel(
        seq: Int,
        endpointAddress: Int,
        lengths: IntArray,
        data: ByteArray?,
        onKernelResult: (IsoUrbChannel.Result) -> Unit,
    ): Int {
        val conn = connection
        val channel = synchronized(isoLock) { isoChannel }
        if (conn == null || channel == null) {
            IsoStats.add("iso.kernel.submit.err.19")
            IsoStats.add("iso.kernel.submit.drop")
            return -19
        }
        val t0 = System.nanoTime()
        var ret = channel.submit(seq, endpointAddress, lengths, data, onKernelResult)
        IsoStats.add("iso.chan.us", (System.nanoTime() - t0) / 1000)
        if (ret == -2) {
            // Something (usually an interface release/claim from halt
            // recovery) put the kernel's altsetting back to 0 without our
            // bookkeeping noticing. Re-select it and retry once; if the
            // retry also fails the caller gets the error as usual.
            IsoStats.add("iso.kernel.submit.retry")
            ensureIsoAlt(conn, endpointAddress, force = true)
            ret = channel.submit(seq, endpointAddress, lengths, data, onKernelResult)
        }
        if (ret < 0) {
            IsoStats.add("iso.kernel.submit.err.${-ret}")
            IsoStats.eventFirst(
                "kerr.$endpointAddress.${-ret}",
                5,
            ) {
                "iso kernel submit ep=0x%02x failed: $ret".format(endpointAddress)
            }
            if (DEBUG) Log.d(TAG, "iso submit ep=0x%02x failed: $ret".format(endpointAddress))
            // For OUT the client was already acknowledged; the kernel
            // dropped this chunk, which shows up as an audio underrun.
            IsoStats.add("iso.kernel.submit.drop")
        } else {
            IsoStats.add("iso.kernel.submit.ok")
        }
        return ret
    }

    /**
     * Select the alternate setting that owns [endpointAddress] when needed.
     *
     * Android exposes no isochronous endpoints at the default alt 0, and
     * usbfs resolves `USBDEVFS_SUBMITURB` endpoints against its recorded
     * cur_altsetting. A client that services SET_INTERFACE in its own driver
     * never asks the device over USB/IP, so the alt setting has to be applied
     * here before the first iso URB of a stream.
     */
    private fun ensureIsoAlt(conn: UsbDeviceConnection, endpointAddress: Int, force: Boolean = false) {
        val mapping = synchronized(isoLock) { isoAltOf[endpointAddress] } ?: return
        val interfaceNumber = mapping.first
        val alt = mapping.second
        val current = synchronized(isoLock) { activeAlt[interfaceNumber] ?: 0 }
        if (!force && current == alt) return

        val fd = conn.fileDescriptor
        if (fd < 0) {
            IsoStats.add("iso.alt.auto.fd")
            return
        }
        val rc = Usbfs.setInterface(fd, interfaceNumber, alt)
        if (rc == 0) {
            synchronized(isoLock) { activeAlt[interfaceNumber] = alt }
            IsoStats.add("iso.alt.auto.ok")
            IsoStats.event(
                "auto SET_INTERFACE iface=$interfaceNumber alt=$alt (ep=0x%02x) -> 0"
                    .format(endpointAddress),
            )
        } else {
            IsoStats.add("iso.alt.auto.err.${-rc}")
            IsoStats.eventFirst(
                "alt.err.$interfaceNumber.$alt",
                5,
            ) {
                "auto SET_INTERFACE iface=$interfaceNumber alt=$alt (ep=0x%02x) -> $rc"
                    .format(endpointAddress)
            }
        }
    }

    override fun discardIso(seqnum: Int): Boolean {
        // Still buffered by the cushion pacer: nothing reached the kernel yet.
        if (isoOutPacer.cancel(seqnum)) return true
        val channel = synchronized(isoLock) { isoChannel } ?: return false
        return channel.discard(seqnum)
    }

    /**
     * Re-pack the client's OUT payload into the compact form usbfs expects.
     *
     * USB/IP descriptors carry offsets into the client's transfer buffer,
     * which may have gaps between packets. usbfs recomputes offsets as the
     * cumulative sum of lengths, so packet bytes must be copied back to back.
     */
    private fun compactOutData(
        outData: ByteArray?,
        packets: List<IsoPacketRequest>,
        total: Int,
    ): ByteArray {
        val out = ByteArray(total)
        val src = outData ?: return out
        // Common case (host packs the descriptors back to back): the client
        // buffer is already the compact form, so avoid copying it per URB.
        var contiguous = src.size >= total
        var expected = 0
        if (contiguous) {
            for (p in packets) {
                if (p.offset != expected) {
                    contiguous = false
                    break
                }
                expected += p.length
            }
        }
        if (contiguous) return if (src.size == total) src else src.copyOf(total)
        var dst = 0
        for (p in packets) {
            if (p.length == 0) continue
            if (p.offset in src.indices) {
                val available = minOf(p.length, src.size - p.offset)
                System.arraycopy(src, p.offset, out, dst, available)
            }
            dst += p.length
        }
        return out
    }

    private fun failureOutcome(
        packets: List<IsoPacketRequest>,
        isIn: Boolean,
        status: Int,
    ): IsoOutcome = IsoOutcome(
        status = status,
        actualLength = 0,
        startFrame = 0,
        errorCount = packets.size,
        packets = packets.map { IsoPacketOutcome(it.offset, it.length, 0, status) },
        data = if (isIn) ByteArray(0) else null,
    )

    // --- endpoint 0 -------------------------------------------------------

    private fun controlTransfer(
        conn: UsbDeviceConnection,
        cmd: CmdSubmit,
        outData: ByteArray?,
    ): UrbResult {
        val setup = cmd.setup
        if (setup.size < 8) return UrbResult.protocolError()

        val requestType = setup[0].toInt() and 0xFF
        val request = setup[1].toInt() and 0xFF
        val value = le16(setup, 2)
        val index = le16(setup, 4)
        val length = le16(setup, 6)

        val isIn = (requestType and 0x80) != 0
        IsoStats.add("ctl.%02x.%02x".format(requestType, request))
        if (request == REQ_SET_INTERFACE || request == 0x0A) {
            IsoStats.eventFirst(
                "ctlreq.$request.$index.$value",
                4,
            ) {
                "ctl type=0x%02x req=0x%02x value=%d index=%d len=%d".format(
                    requestType, request, value, index, length,
                )
            }
        }

        // Endpoint halt recovery, which needs more than forwarding.
        if (requestType == RECIPIENT_ENDPOINT_OUT && request == REQ_CLEAR_FEATURE &&
            value == FEATURE_ENDPOINT_HALT
        ) {
            // Isochronous endpoints cannot halt (USB 2.0 9.4.5 / 5.6.4); the
            // bus stack suppresses this request for them on real hardware.
            // The client still emits one per URB, and every millisecond spent
            // on the wire here is charged to the next iso submission because
            // the connection services commands in order. Acknowledge locally.
            val number = index and 0x0F
            val direction = if (index and 0x80 != 0) UsbConstants.USB_DIR_IN else UsbConstants.USB_DIR_OUT
            if (endpoints[key(number, direction)]?.type == UsbConstants.USB_ENDPOINT_XFER_ISOC) {
                IsoStats.add("ctl.clearhalt.iso.local")
                return UrbResult.OK
            }
            conn.controlTransfer(requestType, request, value, index, null, 0, TIMEOUT_MS)
            clearHalt(index)
            return UrbResult.OK
        }

        // Standard SET_INTERFACE must go through USBDEVFS_SETINTERFACE, not
        // just be forwarded: the control request switches the device, but
        // usbfs keeps its own cur_altsetting at 0, so every isochronous
        // submission afterwards fails with -ENOENT. The ioctl updates that
        // bookkeeping and reserves bandwidth on the host controller.
        if ((requestType and 0x60) == 0x00 && request == REQ_SET_INTERFACE && !isIn) {
            val fd = conn.fileDescriptor
            if (fd >= 0 && Usbfs.available) {
                val set = Usbfs.setInterface(fd, index and 0xFF, value and 0xFF)
                if (set == 0) {
                    synchronized(isoLock) { activeAlt[index and 0xFF] = value and 0xFF }
                    IsoStats.add("ctl.setintf.ok")
                    IsoStats.event(
                        "SET_INTERFACE iface=${index and 0xFF} alt=${value and 0xFF} (usbfs) -> 0",
                    )
                    Log.i(
                        TAG,
                        "SET_INTERFACE iface=${index and 0xFF} alt=${value and 0xFF} (usbfs)",
                    )
                    return UrbResult.OK
                }
                IsoStats.add("ctl.setintf.err.${-set}")
                IsoStats.event(
                    "SET_INTERFACE iface=${index and 0xFF} alt=${value and 0xFF} (usbfs) -> $set",
                )
                Log.w(
                    TAG,
                    "usbfs SETINTERFACE(iface=${index and 0xFF}, alt=${value and 0xFF}) " +
                        "failed: $set; falling back to control transfer",
                )
            }
        }

        // Standard device requests are answered here, not on the wire. See
        // rawDescriptors for why.
        if ((requestType and 0x60) == 0x00) {
            localStandardRequest(request, value, length)?.let { return it }
        }

        val buffer = if (isIn) ByteArray(length) else (outData ?: ByteArray(0))

        val moved = conn.controlTransfer(
            requestType, request, value, index, buffer, buffer.size, TIMEOUT_MS,
        )
        // A negative return is a failure, not a byte count.
        if (moved < 0) return UrbResult.stall()

        return if (isIn) UrbResult.ok(buffer.copyOf(moved)) else UrbResult(0, ByteArray(moved))
    }

    /**
     * Answer the standard requests a host issues while enumerating.
     *
     * Returns null for anything better handled by the device itself.
     */
    private fun localStandardRequest(request: Int, value: Int, length: Int): UrbResult? =
        when (request) {
            REQ_GET_DESCRIPTOR -> {
                val type = (value shr 8) and 0xFF
                val index = value and 0xFF
                when (type) {
                    DESC_DEVICE -> deviceDescriptor()?.let { UrbResult.ok(clip(it, length)) }
                    DESC_CONFIGURATION -> configDescriptor()?.let { UrbResult.ok(clip(it, length)) }
                    // Strings live on the device and it will answer for them.
                    DESC_STRING -> null
                    else -> null
                }
            }

            // The device is already addressed and configured by Android; the
            // client only needs these acknowledged.
            REQ_SET_ADDRESS, REQ_SET_CONFIGURATION -> UrbResult.OK
            REQ_GET_CONFIGURATION -> UrbResult.ok(byteArrayOf(1))
            REQ_GET_STATUS -> UrbResult.ok(byteArrayOf(0, 0))
            else -> null
        }

    /**
     * Clear a halted endpoint.
     *
     * Forwarding CLEAR_FEATURE to the device is not enough on its own: the
     * phone's own kernel also tracks the halt, and while it thinks the endpoint
     * is stalled every transfer keeps failing with -EPIPE. Releasing and
     * re-claiming the interface is the only lever Android exposes that resets
     * that state, so a client's stall recovery actually recovers.
     */
    private fun clearHalt(endpointAddress: Int): Boolean {
        val conn = connection ?: return false
        val number = endpointAddress and 0x0F
        val direction = if (endpointAddress and 0x80 != 0) {
            UsbConstants.USB_DIR_IN
        } else {
            UsbConstants.USB_DIR_OUT
        }
        val iface = owningInterface[key(number, direction)] ?: return false
        IsoStats.eventFirst("clearhalt.$number", 4) {
            "CLEAR_FEATURE halt ep=0x%02x -> iface=%d".format(endpointAddress, iface.id)
        }

        // Isochronous endpoints cannot halt, and releasing/re-claiming their
        // interface makes the USB core call usb_set_interface(alt=0): that
        // kills every in-flight iso URB, drops the bandwidth reservation and
        // leaves all later submissions failing with -ENOENT. Just forward the
        // request.
        val endpoint = endpoints[key(number, direction)]
        if (endpoint?.type == UsbConstants.USB_ENDPOINT_XFER_ISOC) {
            IsoStats.eventFirst("clearhalt.iso.$number", 3) {
                "CLEAR_FEATURE halt on iso ep=0x%02x (not reclaiming)".format(endpointAddress)
            }
            return conn.controlTransfer(
                RECIPIENT_ENDPOINT_OUT, REQ_CLEAR_FEATURE, FEATURE_ENDPOINT_HALT,
                endpointAddress, null, 0, TIMEOUT_MS,
            ) >= 0
        }

        return runCatching {
            conn.releaseInterface(iface)
            conn.claimInterface(iface, true)
            // usb_unbind_interface() resets the interface to alt 0; forget
            // what we thought was selected so the next iso URB re-applies it.
            synchronized(isoLock) { activeAlt.remove(iface.id) }
            true
        }.onFailure { Log.w(TAG, "clearHalt failed for ep$number", it) }
            .getOrDefault(false)
            .also { Log.i(TAG, "cleared halt on endpoint 0x%02x -> $it".format(endpointAddress)) }
    }

    private fun deviceDescriptor(): ByteArray? {
        if (rawDescriptors.size < 18) return null
        return rawDescriptors.copyOf(18)
    }

    /** The first configuration descriptor, using its own wTotalLength. */
    private fun configDescriptor(): ByteArray? {
        if (rawDescriptors.size < 18 + 9) return null
        val start = 18
        val total = (rawDescriptors[start + 2].toInt() and 0xFF) or
            ((rawDescriptors[start + 3].toInt() and 0xFF) shl 8)
        if (total <= 0 || start + total > rawDescriptors.size) return null
        return rawDescriptors.copyOfRange(start, start + total)
    }

    private fun clip(data: ByteArray, length: Int): ByteArray =
        if (length in 0 until data.size) data.copyOf(length) else data

    // --- bulk and interrupt ----------------------------------------------

    private fun dataTransfer(
        conn: UsbDeviceConnection,
        cmd: CmdSubmit,
        outData: ByteArray?,
    ): UrbResult {
        IsoStats.add("xfer." + (if (cmd.header.isIn) "in" else "out") + ".ep" + cmd.header.ep)
        val direction =
            if (cmd.header.isIn) UsbConstants.USB_DIR_IN else UsbConstants.USB_DIR_OUT
        val endpoint = endpoints[key(cmd.header.ep, direction)]
        if (endpoint == null) {
            // Distinct from a device stall: we never found the endpoint at all.
            Log.w(
                TAG,
                "no endpoint for ep${cmd.header.ep} dir=$direction; known: " +
                    endpoints.values.joinToString { "0x%02x".format(it.address) },
            )
            return UrbResult.stall()
        }

        return if (cmd.header.isIn) {
            // Read into at least one full packet, whatever the host asked for.
            //
            // Android drops the transfer when the buffer is smaller than the
            // endpoint's maximum packet size. Bulk-Only Transport hits this on
            // every command: the 13-byte CSW read against a 512-byte endpoint
            // came back empty, usb-storage saw a command that never completed,
            // and reset the device in a loop.
            val packet = endpoint.maxPacketSize.coerceAtLeast(1)
            val wanted = cmd.transferBufferLength
            val buffer = ByteArray(maxOf(wanted, packet))

            val startedNs = System.nanoTime()
            val moved = conn.bulkTransfer(endpoint, buffer, buffer.size, TIMEOUT_MS)
            IsoStats.add(
                "xfer.in.ep${cmd.header.ep}.ms",
                (System.nanoTime() - startedNs) / 1_000_000,
            )
            if (DEBUG) {
                Log.d(
                    TAG,
                    "  bulkIn ep=0x%02x maxPacket=%d asked=%d buffer=%d -> moved=%d"
                        .format(endpoint.address, packet, wanted, buffer.size, moved),
                )
            }
            // A timeout on an IN endpoint is normal for a device with nothing
            // to say -- report an empty success rather than an error, or a
            // polling driver treats every idle poll as a fault.
            if (moved < 0) {
                UrbResult.ok(ByteArray(0))
            } else {
                // Never hand back more than the host has room for.
                UrbResult.ok(buffer.copyOf(minOf(moved, wanted)))
            }
        } else {
            val payload = outData ?: ByteArray(0)
            var moved = conn.bulkTransfer(endpoint, payload, payload.size, TIMEOUT_MS)

            // One re-claim and retry before reporting a stall. Re-claiming the
            // interface is the only reset Android exposes, and a first bulk
            // write straight after enumeration can fail while the endpoint is
            // still in whatever state the previous owner left it.
            if (moved < 0) {
                Log.w(TAG, "bulkOut ep=0x%02x failed, re-claiming and retrying".format(endpoint.address))
                if (clearHalt(endpoint.address)) {
                    endpoints[key(endpoint.endpointNumber, endpoint.direction)]?.let { fresh ->
                        moved = conn.bulkTransfer(fresh, payload, payload.size, TIMEOUT_MS)
                    }
                }
            }

            if (DEBUG) {
                Log.d(
                    TAG,
                    "  bulkOut ep=0x%02x len=%d -> moved=%d".format(endpoint.address, payload.size, moved),
                )
            }
            if (moved < 0) UrbResult.stall() else UrbResult(0, ByteArray(moved))
        }
    }

    private fun key(number: Int, direction: Int) = (number shl 1) or (direction ushr 7)

    companion object {
        private const val TAG = "UsbipPassthru"
        private val DEBUG = BuildConfig.DEBUG

        /**
         * Long enough for a slow device to answer, short enough that a wedged
         * one does not block the connection's URB queue indefinitely.
         */
        private const val TIMEOUT_MS = 5000

        private const val REQ_GET_STATUS = 0x00
        private const val REQ_CLEAR_FEATURE = 0x01
        private const val RECIPIENT_ENDPOINT_OUT = 0x02
        private const val FEATURE_ENDPOINT_HALT = 0x00
        private const val REQ_SET_ADDRESS = 0x05
        private const val REQ_GET_DESCRIPTOR = 0x06
        private const val REQ_GET_CONFIGURATION = 0x08
        private const val REQ_SET_CONFIGURATION = 0x09
        private const val REQ_SET_INTERFACE = 0x0B

        /** usbfs refuses more than 128 packets in one URB. */
        private const val MAX_ISO_PACKETS = IsoUrbChannel.MAX_PACKETS

        /** Same 96 KiB per-packet cap usbfs enforces. */
        private const val MAX_ISO_PACKET_BYTES = 98304

        /** Sanity cap for one transfer buffer, matching the channel's guard. */
        private const val MAX_ISO_TRANSFER_BYTES = 1L shl 20

        private const val DESC_DEVICE = 0x01
        private const val DESC_CONFIGURATION = 0x02
        private const val DESC_STRING = 0x03

        fun le16(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
    }
}
