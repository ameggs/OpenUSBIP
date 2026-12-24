package io.openusbip.server.iso

import android.util.Log

/**
 * Jitter buffer and pacer for isochronous OUT URBs.
 *
 * With the PC-side shim answering every OUT URB locally, usbaudio submits at
 * its own audio-clock pace (a 5 ms chunk every 5 ms; occasionally a 1+4
 * packet split). Forwarded over Wi-Fi or a tunnel those URBs reach the phone
 * in bursts with gaps. Passing a burst straight to the controller empties the
 * host controller queue as soon as the burst is played, so the next network
 * gap starves the device and haptics pulse (and audio crackles).
 *
 * This class schedules each URB against a playout clock [cushionNs] ahead of
 * real time (the configured cushion) and feeds the kernel one URB per
 * `packets * 1 ms` of audio time. The cushion is the jitter absorption depth:
 * queued URBs are released at the controller's consumption pace, so the
 * controller queue stays evenly fed instead of bursting. Each URB covers
 * exactly `packets` milliseconds of audio (one packet per 1 ms USB frame).
 * When the source runs slower than that clock the schedule falls behind and
 * rebuilds the cushion once the lag exceeds one URB (counted as an underrun);
 * faster arrivals are held back by the schedule, bounded by [MAX_QUEUED].
 *
 * Threading: [enqueue] and [cancel] may be called from any thread; the
 * submitted callback runs on the pacer thread. Nothing is submitted after
 * [close] returns.
 */
class IsoOutPacer(
    private val cushionNs: () -> Long,
    private val submit: (Job) -> Unit,
) {

    class Job(
        val seq: Int,
        val endpointAddress: Int,
        val lengths: IntArray,
        val data: ByteArray?,
        val onKernelResult: (IsoUrbChannel.Result) -> Unit,
    )

    private class Entry(val job: Job, val dueNs: Long)

    private val lock = Object()
    private val queue = ArrayDeque<Entry>()
    private val bySeq = HashMap<Int, Entry>()
    private var running = true
    private var thread: Thread? = null

    /**
     * One isochronous packet interval. USB full-speed frames (and high-speed
     * audio endpoints that use a 1 ms service interval) are 1 ms; keep this
     * independent of any particular device model.
     */
    private val packetNs = 1_000_000L

    /** Scheduled submission time of the next URB. */
    private var playNs = 0L
    /** Whether [playNs] is valid for the current stream. */
    private var primed = false

    /**
     * Queue one isochronous OUT URB.
     *
     * Returns false when the pacer has been closed or the cushion is zero, in
     * which case the caller submits directly to usbfs.
     */
    fun enqueue(job: Job): Boolean {
        val cushion = cushionNs()
        if (cushion <= 0L) return false
        val now = System.nanoTime()
        val durNs = job.lengths.size.coerceAtLeast(1) * packetNs
        synchronized(lock) {
            if (!running) return false

            // Start of stream, or the schedule fell more than one URB behind
            // real time (the source stalled / clock ran slow): rebuild the
            // cushion from now. Otherwise follow the schedule; an URB that
            // arrives slightly late is submitted at once, since the
            // controller plays it as soon as it has room.
            if (!primed || now - playNs > durNs) {
                if (primed) IsoStats.add("iso.out.pacer.underrun")
                playNs = now + cushion - durNs
                if (playNs < now) playNs = now
                primed = true
            }
            val due = if (playNs < now) now else playNs
            // If the source floods faster than the device consumes, do not
            // let the schedule slide seconds into the future: drop the
            // newest chunk and keep playing at the real-time cadence.
            if (due - now > cushion + maxOf(durNs * 4, 100_000_000L)) {
                IsoStats.add("iso.out.pacer.dropped")
                return true
            }
            playNs = due + durNs

            while (queue.size >= MAX_QUEUED) {
                val dropped = queue.removeFirst()
                bySeq.remove(dropped.job.seq)
                IsoStats.add("iso.out.pacer.dropped")
            }
            val entry = Entry(job, due)
            queue.addLast(entry)
            bySeq[job.seq] = entry
            if (thread == null) startLocked()
            lock.notifyAll()
        }
        return true
    }

    /**
     * Re-arm the pacer for a new session. The backend is kept in the device
     * registry across detach/attach, and [close] stops the pacer for good
     * (running=false); without this reset every later session would silently
     * fall back to submitting OUT URBs directly, with no cushion at all.
     */
    fun reset() {
        synchronized(lock) {
            queue.clear()
            bySeq.clear()
            primed = false
            playNs = 0L
            thread = null
            running = true
        }
    }

    /** Remove [seq] from the queue; true when it had not reached the kernel. */
    fun cancel(seq: Int): Boolean = synchronized(lock) {
        val entry = bySeq.remove(seq) ?: return false
        queue.remove(entry)
        IsoStats.add("iso.out.pacer.cancelled")
        true
    }

    fun close() {
        val t: Thread?
        synchronized(lock) {
            if (!running) return
            running = false
            queue.clear()
            bySeq.clear()
            t = thread
            thread = null
            lock.notifyAll()
        }
        t?.join(500)
    }

    private fun startLocked() {
        val t = Thread(::loop, "openusbip-iso-out-pacer")
        t.isDaemon = true
        t.priority = Thread.MAX_PRIORITY
        thread = t
        t.start()
    }

    private fun loop() {
        runCatching {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        }
        var submitted = 0L
        while (true) {
            val job = synchronized(lock) {
                while (true) {
                    val head = queue.firstOrNull()
                    if (head == null) {
                        if (!running) return@synchronized null
                        try {
                            lock.wait()
                        } catch (e: InterruptedException) {
                        }
                        continue
                    }
                    val waitNs = head.dueNs - System.nanoTime()
                    if (waitNs > 0L) {
                        val ms = waitNs / 1_000_000L
                        val ns = (waitNs % 1_000_000L).toInt()
                        try {
                            lock.wait(ms, ns)
                        } catch (e: InterruptedException) {
                        }
                        continue
                    }
                    queue.removeFirst()
                    bySeq.remove(head.job.seq)
                    return@synchronized head.job
                }
                @Suppress("UNREACHABLE_CODE")
                null
            } ?: return
            try {
                submit(job)
            } catch (t: Throwable) {
                Log.w(TAG, "submit of queued iso OUT URB failed", t)
            }
            submitted++
            if ((submitted and 31L) == 0L) {
                val depth = synchronized(lock) {
                    val tail = queue.lastOrNull() ?: return@synchronized 0L
                    ((tail.dueNs - System.nanoTime()).coerceAtLeast(0L) / 1_000_000L)
                }
                IsoStats.gauge("iso.out.pacer.depth_ms", depth)
            }
        }
    }

    companion object {
        private const val TAG = "IsoOutPacer"

        /** ~2.5 s of 5 ms URBs; well past any sane cushion. */
        private const val MAX_QUEUED = 512
    }
}
