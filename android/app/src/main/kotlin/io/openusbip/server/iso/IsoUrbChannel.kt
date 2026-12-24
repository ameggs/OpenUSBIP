package io.openusbip.server.iso

import android.util.Log
import com.sun.jna.Memory
import com.sun.jna.Pointer

/**
 * Asynchronous isochronous URB channel over one usbfs file descriptor.
 *
 * `UsbDeviceConnection` only exposes control, bulk and interrupt transfers,
 * but the fd underneath also accepts the kernel's asynchronous iso URBs. This
 * class submits them with `USBDEVFS_SUBMITURB`, drains completions on a
 * dedicated reaper thread with `USBDEVFS_REAPURB`, and cancels with
 * `USBDEVFS_DISCARDURB`.
 *
 * Wire-to-usbfs translation worth knowing about:
 *
 *  - usbfs recomputes each packet's offset as the cumulative sum of packet
 *    lengths and overwrites buffer_length with that sum. Its URB buffer is
 *    therefore always compacted, while USB/IP descriptors carry the client's
 *    original offsets. The caller compacts OUT data on the way in; the
 *    completion compacts IN data back out and the caller re-attaches the
 *    original client offsets to the descriptors.
 *  - usbfs caps a single URB at 128 packets (the USB/IP protocol allows up to
 *    1024). The device audio driver uses one or a handful per URB; anything
 *    larger is refused with -EINVAL instead of being silently truncated.
 *
 * Threading: [submit] and [discard] may be called from any thread.
 * [close] must be called only after no further submit/discard will happen (or
 * races are tolerated: submit returns -ESHUTDOWN). Completions are delivered
 * on the reaper thread, or inline from [close]/failure paths for URBs that
 * never reached the kernel.
 */
class IsoUrbChannel(private val fd: Int) {

    /** One completed isochronous URB, as usbfs reported it. */
    class Result(
        val status: Int,
        val actualLength: Int,
        val startFrame: Int,
        val errorCount: Int,
        val packetActualLengths: IntArray,
        val packetStatuses: IntArray,
        /** Compacted IN payload in packet order; null for OUT. */
        val data: ByteArray?,
    )

    private class Entry(
        val seq: Int,
        val urbMem: Memory,
        val dataMem: Memory,
        val urbSize: Int,
        val dataSize: Int,
        val lengths: IntArray,
        val isIn: Boolean,
        val onComplete: (Result) -> Unit,
    ) {
        /** Typed as Pointer so JNA's varargs marshalling sees a pointer. */
        val urb: Pointer get() = urbMem
        val address: Long get() = Pointer.nativeValue(urbMem)
    }

    private val lock = java.lang.Object()
    private val pending = HashMap<Long, Entry>()
    private val bySeq = HashMap<Int, Entry>()

    /**
     * Recycled native buffers, keyed by byte size. Every URB otherwise
     * allocates two JNA [Memory] blocks whose registration with the cleaner
     * and later collection is a measurable share of the per-URB cost on a
     * stream that carries ~200 URBs/s. Buffers go back only after the kernel
     * has reaped the URB they belonged to.
     */
    private val memPool = HashMap<Int, java.util.ArrayDeque<Memory>>()
    private var queued = 0
    private var running = true
    private var healthy = true
    private var closed = false

    private val reaper = Thread(::reapLoop, "openusbip-iso-reaper").apply {
        isDaemon = true
        start()
    }

    /**
     * Queue one isochronous URB.
     *
     * [endpointAddress] includes the direction bit (0x80 for IN). [lengths]
     * are the per-packet sizes; [data] must contain `sum(lengths)` compact
     * bytes for OUT and is ignored for IN. [seq] is the USB/IP sequence
     * number, used by [discard] and required to be unique while in flight.
     *
     * Returns 0 when the kernel accepted the URB; in that case [onComplete]
     * will be invoked exactly once. Returns a negative errno otherwise, and
     * [onComplete] is not invoked.
     */
    fun submit(
        seq: Int,
        endpointAddress: Int,
        lengths: IntArray,
        data: ByteArray?,
        onComplete: (Result) -> Unit,
    ): Int {
        if (!Usbfs.available) return -ENOSYS
        val n = lengths.size
        if (n < 1 || n > MAX_PACKETS) return -EINVAL
        var total = 0
        for (len in lengths) {
            if (len < 0 || len > MAX_PACKET_LENGTH) return -EINVAL
            total += len
            if (total > MAX_TRANSFER_LENGTH) return -EINVAL
        }
        val isIn = (endpointAddress and 0x80) != 0
        if (!isIn && data != null && data.size < total) return -EINVAL

        // usbfs recomputes offsets as the cumulative sum of lengths, so the
        // buffer is simply the compact payload of sum(lengths) bytes.
        val urbSize = OFF_DESC + n * DESC_SIZE
        val bufferSize = maxOf(total, 1)
        val (urbMem, dataMem) = synchronized(lock) {
            val u = memPool[urbSize]?.pollLast() ?: Memory(urbSize.toLong())
            val d = memPool[bufferSize]?.pollLast() ?: Memory(bufferSize.toLong())
            u to d
        }
        urbMem.setMemory(0, urbSize.toLong(), 0)
        if (!isIn && data != null && total > 0) {
            dataMem.write(0, data, 0, total)
        }

        urbMem.setByte(0, Usbfs.URB_TYPE_ISO.toByte())     // type
        urbMem.setByte(1, endpointAddress.toByte())         // endpoint
        urbMem.setInt(4, 0)                                 // status
        urbMem.setInt(8, Usbfs.URB_ISO_ASAP)                // flags
        urbMem.setPointer(OFF_BUFFER.toLong(), dataMem)
        urbMem.setInt(OFF_BUFFER_LENGTH.toLong(), total)
        urbMem.setInt(OFF_ACTUAL_LENGTH.toLong(), 0)
        urbMem.setInt(OFF_START_FRAME.toLong(), 0)
        urbMem.setInt(OFF_NUM_PACKETS.toLong(), n)
        urbMem.setInt(OFF_ERROR_COUNT.toLong(), 0)
        urbMem.setInt(OFF_SIGNR.toLong(), 0)
        urbMem.setPointer(OFF_USERCONTEXT.toLong(), null)
        for (i in 0 until n) {
            val base = OFF_DESC + i * DESC_SIZE
            urbMem.setInt(base.toLong(), lengths[i])        // length
            urbMem.setInt((base + 4).toLong(), 0)           // actual_length
            urbMem.setInt((base + 8).toLong(), 0)           // status
        }

        val entry = Entry(seq, urbMem, dataMem, urbSize, bufferSize, lengths, isIn, onComplete)
        synchronized(lock) {
            if (!running || !healthy) return -ESHUTDOWN
            if (bySeq.containsKey(seq)) return -EBUSY
            pending[entry.address] = entry
            bySeq[seq] = entry
            val ret = Usbfs.ioctl(fd, Usbfs.SUBMITURB, entry.urb)
            if (ret < 0) {
                val e = Usbfs.errno()
                pending.remove(entry.address)
                bySeq.remove(seq, entry)
                return if (e == 0) -EINVAL else -e
            }
            queued += 1
            lock.notifyAll()
        }
        return 0
    }

    /**
     * Request cancellation of the pending URB with [seq].
     *
     * Returns true when the URB was known to be pending; the kernel completes
     * it (normally with a cancellation status) and that completion still
     * runs through the original callback. Returns false when nothing is
     * pending under that seqnum.
     */
    fun discard(seq: Int): Boolean {
        val entry = synchronized(lock) {
            if (!running || !healthy) null else bySeq[seq]
        } ?: return false
        val ret = Usbfs.ioctl(fd, Usbfs.DISCARDURB, entry.urb)
        if (ret < 0) {
            val e = Usbfs.errno()
            // ENOENT/EINVAL means the URB finished (or is finishing) on its
            // own between lookup and ioctl; its completion still arrives.
            if (e != ENOENT && e != EINVAL) return false
        }
        return true
    }

    /**
     * Cancel whatever is still pending and stop the reaper.
     *
     * Completions for cancelled URBs are delivered before this returns when
     * the kernel reaps them in time; anything left over is failed with
     * -ESHUTDOWN so callers are never left waiting.
     */
    fun close() {
        val targets: List<Entry>
        synchronized(lock) {
            if (closed) return
            closed = true
            running = false
            targets = pending.values.toList()
            lock.notifyAll()
        }
        for (entry in targets) {
            runCatching { Usbfs.ioctl(fd, Usbfs.DISCARDURB, entry.urb) }
        }
        runCatching { reaper.join(1500) }

        val leftovers: List<Entry>
        synchronized(lock) {
            healthy = false
            leftovers = pending.values.toList()
            pending.clear()
            bySeq.clear()
            queued = 0
            memPool.clear()
            lock.notifyAll()
        }
        for (entry in leftovers) deliverFailure(entry, -ESHUTDOWN)
    }

    // --- reaper -----------------------------------------------------------

    private fun reapLoop() {
        runCatching {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        }
        val out = Memory(Usbfs.pointerSize.toLong())
        while (true) {
            synchronized(lock) {
                while (running && healthy && queued == 0) {
                    try {
                        lock.wait()
                    } catch (e: InterruptedException) {
                        // shutdown is signalled through flags, not interrupts
                    }
                }
                if (!healthy) {
                    while (running) {
                        try {
                            lock.wait()
                        } catch (e: InterruptedException) {
                        }
                    }
                    return
                }
                if (queued == 0) return   // running == false and nothing queued
            }

            out.clear()
            val ret = Usbfs.ioctl(fd, Usbfs.REAPURB, out)
            if (ret < 0) {
                val e = Usbfs.errno()
                if (e == EINTR) continue
                if (e == EAGAIN) {
                    // Blocking reap should not return EAGAIN; avoid a hot spin if it does.
                    Thread.sleep(1)
                    continue
                }
                failQueued(-if (e == 0) ENODEV else e)
                continue
            }

            val address = Pointer.nativeValue(out.getPointer(0))
            val entry: Entry? = synchronized(lock) {
                val found = pending.remove(address)
                if (found != null) {
                    bySeq.remove(found.seq, found)
                    queued = (queued - 1).coerceAtLeast(0)
                }
                found
            }
            if (entry != null) deliver(entry)
        }
    }

    private fun failQueued(status: Int) {
        val entries: List<Entry> = synchronized(lock) {
            healthy = false
            val list = pending.values.toList()
            pending.clear()
            bySeq.clear()
            queued = 0
            lock.notifyAll()
            list
        }
        Log.w(TAG, "usbfs reap failed ($status); failing ${entries.size} in-flight iso URB(s)")
        for (entry in entries) deliverFailure(entry, status)
    }

    private fun deliver(entry: Entry) {
        val result = try {
            buildResult(entry)
        } catch (t: Throwable) {
            Log.w(TAG, "could not read completed iso URB", t)
            failureResult(entry, -EIO)
        }
        try {
            entry.onComplete(result)
        } catch (t: Throwable) {
            Log.w(TAG, "iso completion callback threw", t)
        }
        recycle(entry)
    }

    /** Return a reaped URB's native buffers to [memPool]. */
    private fun recycle(entry: Entry) {
        synchronized(lock) {
            if (!healthy) return
            pool(entry.urbSize, entry.urbMem)
            pool(entry.dataSize, entry.dataMem)
        }
    }

    private fun pool(size: Int, mem: Memory) {
        val queue = memPool[size]
        if (queue == null) {
            val fresh = java.util.ArrayDeque<Memory>(4)
            fresh.addLast(mem)
            memPool[size] = fresh
        } else if (queue.size < 8) {
            queue.addLast(mem)
        }
    }

    private fun deliverFailure(entry: Entry, status: Int) {
        try {
            entry.onComplete(failureResult(entry, status))
        } catch (t: Throwable) {
            Log.w(TAG, "iso completion callback threw", t)
        }
    }

    private fun failureResult(entry: Entry, status: Int): Result {
        val n = entry.lengths.size
        return Result(
            status = status,
            actualLength = 0,
            startFrame = 0,
            errorCount = n,
            packetActualLengths = IntArray(n),
            packetStatuses = IntArray(n) { status },
            data = if (entry.isIn) ByteArray(0) else null,
        )
    }

    private fun buildResult(entry: Entry): Result {
        val urb = entry.urbMem
        val n = entry.lengths.size
        val status = urb.getInt(4)
        val startFrame = urb.getInt(OFF_START_FRAME.toLong())
        val errorCount = urb.getInt(OFF_ERROR_COUNT.toLong())
        val actualLengths = IntArray(n)
        val statuses = IntArray(n)
        var sum = 0
        for (i in 0 until n) {
            val base = OFF_DESC + i * DESC_SIZE
            actualLengths[i] = urb.getInt((base + 4).toLong())
            statuses[i] = urb.getInt((base + 8).toLong())
            sum += actualLengths[i]
        }

        val data: ByteArray? = if (entry.isIn) {
            // Each packet's bytes sit at the cumulative requested-length
            // offset in the usbfs buffer; USB/IP wants them back to back.
            val out = ByteArray(sum)
            var dst = 0
            var srcBase = 0
            for (i in 0 until n) {
                val len = actualLengths[i]
                if (len > 0) {
                    dataMemCopy(entry.dataMem, srcBase, out, dst, len)
                    dst += len
                }
                srcBase += entry.lengths[i]
            }
            out
        } else {
            null
        }

        return Result(
            status = status,
            actualLength = sum,
            startFrame = startFrame,
            errorCount = errorCount,
            packetActualLengths = actualLengths,
            packetStatuses = statuses,
            data = data,
        )
    }

    private fun dataMemCopy(mem: Memory, srcOffset: Int, dst: ByteArray, dstOffset: Int, length: Int) {
        mem.read(srcOffset.toLong(), dst, dstOffset, length)
    }

    companion object {
        private const val TAG = "IsoUrbChannel"

        /** usbfs's per-URB packet cap (drivers/usb/core/devio.c). */
        const val MAX_PACKETS = 128

        /** Per-packet cap from the same kernel check. */
        private const val MAX_PACKET_LENGTH = 98304

        /** Sanity cap so a malformed client cannot make us allocate unbounded buffers. */
        private const val MAX_TRANSFER_LENGTH = 1 shl 20

        private const val ENOENT = 2
        private const val EINTR = 4
        private const val EAGAIN = 11
        private const val EBUSY = 16
        private const val EINVAL = 22
        private const val ENOSYS = 38
        private const val EIO = 5
        private const val ESHUTDOWN = 108
        private const val ENODEV = 19

        /*
         * struct usbdevfs_urb layout (see drivers/usb/core/devio.c and
         * include/uapi/linux/usbdevice_fs.h):
         *
         *   0  u8  type               1  u8  endpoint
         *   4  i32 status             8  u32 flags
         *   p  ptr buffer              p+8  i32 buffer_length
         *      i32 actual_length          i32 start_frame
         *      i32 number_of_packets      i32 error_count
         *      u32 signr                  ptr usercontext
         *      struct usbdevfs_iso_packet_desc[]  (12 bytes: length, actual_length, status)
         *
         * p is 16 on LP64 / 12 on ILP32, so the flexible array starts at 56 / 44.
         */
        private val PTR = Usbfs.pointerSize
        private val OFF_BUFFER = if (PTR == 8) 16 else 12
        private val OFF_BUFFER_LENGTH = OFF_BUFFER + PTR
        private val OFF_ACTUAL_LENGTH = OFF_BUFFER_LENGTH + 4
        private val OFF_START_FRAME = OFF_ACTUAL_LENGTH + 4
        private val OFF_NUM_PACKETS = OFF_START_FRAME + 4
        private val OFF_ERROR_COUNT = OFF_NUM_PACKETS + 4
        private val OFF_SIGNR = OFF_ERROR_COUNT + 4
        private val OFF_USERCONTEXT = if (PTR == 8) 48 else 40
        private val OFF_DESC = OFF_USERCONTEXT + PTR
        private const val DESC_SIZE = 12
    }
}
