package io.openusbip.server.iso

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.LongAdder

/**
 * Lightweight counters and recent events for the isochronous path.
 *
 * The tablet's logcat buffer is not readable over adb on this ROM, so the only
 * way to see what the USB/IP service is doing with audio URBs is to write it
 * to a file inside the app's own storage. This object stays deliberately
 * tiny: a map of counters plus a bounded ring of events, flushed once a second.
 *
 * Counters are lock-free ([LongAdder] in a [ConcurrentHashMap]) because the
 * reader thread, the iso reaper and the interrupt-IN worker all bump them on
 * every transfer; a single global monitor there caused heavy contention and
 * adaptive spinning that cost far more than the diagnostics were worth.
 */
object IsoStats {

    private const val TAG = "IsoStats"
    private const val MAX_EVENTS = 80

    private val counters = ConcurrentHashMap<String, LongAdder>()
    private val gauges = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()
    private val eventLock = Any()
    private val events = ArrayDeque<String>()
    private val stampFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }

    @Volatile
    private var file: File? = null
    private var started = false

    /** Begin periodic dump to [target]. Safe to call more than once. */
    fun start(target: File) {
        synchronized(this) {
            if (started) return
            started = true
            file = target
        }
        val thread = Thread({
            while (true) {
                try {
                    Thread.sleep(1000)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                write()
            }
        }, "openusbip-iso-stats")
        thread.isDaemon = true
        thread.start()
        write()
    }

    private fun adder(key: String): LongAdder {
        val existing = counters[key]
        if (existing != null) return existing
        val fresh = LongAdder()
        val raced = counters.putIfAbsent(key, fresh)
        return raced ?: fresh
    }

    fun add(key: String, delta: Long = 1) {
        adder(key).add(delta)
    }

    /** A last-value gauge (buffer depth, tuned setting), unlike additive counters. */
    fun gauge(key: String, value: Long) {
        gauges.getOrPut(key) { java.util.concurrent.atomic.AtomicLong() }.set(value)
    }

    fun event(text: String) {
        val line = stampFormat.get()!!.format(Date()) + " " + text
        synchronized(eventLock) {
            events.addLast(line)
            while (events.size > MAX_EVENTS) events.removeFirst()
        }
    }

    /** Record the message only the first [limit] times a given [key] fires. */
    fun eventFirst(key: String, limit: Int, text: () -> String) {
        val counter = adder("evt.$key")
        // Called from several threads; a rare duplicate line is harmless.
        if (counter.sum() >= limit) return
        counter.increment()
        if (counter.sum() <= limit) event(text())
    }

    fun snapshot(): String {
        val flat = ArrayList<Pair<String, Long>>(counters.size)
        for ((key, value) in counters) flat.add(key to value.sum())
        flat.sortBy { it.first }

        val sb = StringBuilder()
        sb.append("iso_stats pid=").append(android.os.Process.myPid())
            .append(" time=")
            .append(SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()))
            .append('\n')
        for ((key, value) in flat) sb.append(key).append(" = ").append(value).append('\n')
        for ((key, value) in gauges.toSortedMap()) sb.append(key).append(" = ").append(value.get()).append('\n')
        sb.append("-- events --\n")
        synchronized(eventLock) { for (line in events) sb.append(line).append('\n') }
        return sb.toString()
    }

    private fun write() {
        val target = file ?: return
        val text = snapshot()
        try {
            target.writeText(text)
        } catch (t: Throwable) {
            Log.w(TAG, "could not write ${target.name}", t)
        }
    }
}
