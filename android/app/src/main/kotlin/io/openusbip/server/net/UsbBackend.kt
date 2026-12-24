package io.openusbip.server.net

import io.openusbip.server.protocol.CmdSubmit
import io.openusbip.server.protocol.IsoPacketRequest
import io.openusbip.server.protocol.UsbipDevice

/**
 * One packet's outcome inside an isochronous URB, in the same order and with
 * the same [offset]/[length] the client described on submit.
 */
data class IsoPacketOutcome(
    val offset: Int,
    val length: Int,
    val actualLength: Int,
    val status: Int,
)

/**
 * Completion of one isochronous URB.
 *
 * [actualLength] is the total moved; [data] carries the IN payload compacted
 * in packet order (no per-packet padding), or is null/empty for OUT.
 */
class IsoOutcome(
    val status: Int,
    val actualLength: Int,
    val startFrame: Int = 0,
    val errorCount: Int = 0,
    val packets: List<IsoPacketOutcome>,
    val data: ByteArray? = null,
)

/**
 * The outcome of servicing one URB.
 *
 * [status] follows the kernel's URB convention: 0 for success, a negative
 * errno otherwise (-EPIPE for a stall, -EPROTO for a malformed request). The
 * client surfaces these to whatever driver issued the transfer, so returning
 * a sensible errno matters -- a driver can retry a stall but not a lie.
 */
data class UrbResult(
    val status: Int,
    val data: ByteArray? = null,
) {
    /** Bytes actually moved. For IN this is the payload length. */
    val actualLength: Int get() = data?.size ?: 0

    companion object {
        val OK = UrbResult(0)

        fun ok(data: ByteArray) = UrbResult(0, data)

        /** -EPIPE: endpoint stalled. The standard "I don't support that". */
        fun stall() = UrbResult(-32)

        /** -EPROTO: the request itself made no sense. */
        fun protocolError() = UrbResult(-71)

        /** -ENODEV: the device is gone. */
        fun noDevice() = UrbResult(-19)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UrbResult) return false
        return status == other.status && (data?.contentEquals(other.data) ?: (other.data == null))
    }

    override fun hashCode(): Int = 31 * status + (data?.contentHashCode() ?: 0)
}

/**
 * Something that can be exported over USB/IP.
 *
 * Two implementations exist: one forwards URBs to a real device attached to
 * the phone's OTG port, the other synthesises a USB mass-storage device backed
 * by files on the phone. The server does not care which it is talking to,
 * which is the whole point of this interface -- internal storage and real
 * peripherals reach a client through exactly the same path.
 */
interface UsbBackend {

    /** What DEVLIST and IMPORT advertise for this device. */
    val device: UsbipDevice

    /** Stable identity used to claim and release, matching [device].busid. */
    val busid: String get() = device.busid

    /**
     * Service one URB.
     *
     * [outData] carries the payload for an OUT transfer and is null for IN.
     * Implementations must not block indefinitely: a wedged backend stalls the
     * client's whole USB stack, since URBs on one device are serialised here.
     */
    fun submit(cmd: CmdSubmit, outData: ByteArray?): UrbResult

    /**
     * Offload a blocking transfer to a worker thread.
     *
     * Returns true when the backend took the request and will invoke
     * [onDone] exactly once, from any thread; the server replies then instead
     * of blocking its connection reader. Returns false for anything the
     * backend handles synchronously (or does not want to offload).
     *
     * Needed for interrupt IN polling: a full-speed/high-speed HID report
     * only arrives every few milliseconds, and waiting for it inline on the
     * connection thread stalls the reads of unrelated isochronous URBs on
     * the same device.
     */
    fun submitAsync(
        cmd: CmdSubmit,
        outData: ByteArray?,
        onDone: (UrbResult) -> Unit,
    ): Boolean = false

    /**
     * Queue one isochronous URB.
     *
     * Returns true when the backend took responsibility for it and will call
     * [onComplete] exactly once (possibly before this returns, possibly from
     * another thread). Returning false means the backend cannot do
     * isochronous transfers at all; the server then answers with a quiet
     * zero-length success instead, which keeps older clients alive.
     *
     * Default implementations return false, so synthesised devices keep the
     * old behaviour without knowing isochronous transfers exist.
     */
    fun submitIso(
        cmd: CmdSubmit,
        outData: ByteArray?,
        packets: List<IsoPacketRequest>,
        onComplete: (IsoOutcome) -> Unit,
    ): Boolean = false

    /**
     * Ask to cancel a pending isochronous URB by its USB/IP seqnum.
     *
     * Returns true when the URB was still pending and cancellation was
     * requested; its completion still arrives through the original callback
     * with a cancelled status. Returns false when there is nothing pending
     * (already complete or unknown) -- the server then answers the unlink
     * immediately.
     */
    fun discardIso(seqnum: Int): Boolean = false

    /** Called when a client detaches or the connection drops. */
    fun close() {}

    /**
     * Called when a client successfully imports this device.
     *
     * Returns false if the device could not actually be opened. A claim must
     * fail in that case rather than hand out a session whose every transfer
     * will return -ENODEV: the client would enumerate a ghost device that
     * appears and then fails, which looks exactly like a disconnect.
     */
    fun open(): Boolean = true
}
