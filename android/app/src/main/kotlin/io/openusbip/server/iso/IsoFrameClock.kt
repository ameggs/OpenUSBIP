package io.openusbip.server.iso

import android.os.SystemClock
import java.io.File

/**
 * Provides the `start_frame` reported back to the USB/IP client for isochronous
 * URBs.
 *
 * usbip-win2 0.9.8.1's root-hub filter answers `QueryBusTime` with the
 * client's uptime in milliseconds (since boot) while the URB `StartFrame` is
 * taken verbatim from our RET_SUBMIT. Isochronous class drivers such as
 * usbaudio.sys subtract the two to get the age of a completed transfer; with
 * `start_frame = 0` that difference is the whole client uptime, and the audio
 * driver treats the stream position as out of bounds and resets the pipe after
 * every URB. (Fixed upstream in usbip-win2 by commit 8bb05235, which is not in
 * the 0.9.8.1 release.)
 *
 * When a host-written `frame_sync.txt` is available in the app's files
 * directory (`"<clientUptimeMs> <ourElapsedRealtimeMs>"`), mirror the client's
 * epoch so the derived transfer age stays near zero. Without it the epoch is
 * unknown and the historical 0 is reported.
 */
object IsoFrameClock {

    private val lock = Any()

    @Volatile
    private var loaded = false

    /** Client uptime (ms) sampled at the instant our elapsedRealtime was [anchorElapsed]. */
    private var anchorUptime = 0L
    private var anchorElapsed = 0L

    fun start(dir: File) {
        synchronized(lock) {
            source = File(dir, "frame_sync.txt")
            loaded = false
        }
    }

    private var source: File? = null

    private fun loadIfNeeded() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            loaded = true
            val f = source ?: return
            val text = runCatching { if (f.exists()) f.readText().trim() else "" }.getOrDefault("")
            val parts = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (parts.size >= 2) {
                val uptime = parts[0].toLongOrNull() ?: return
                val elapsed = parts[1].toLongOrNull() ?: return
                anchorUptime = uptime
                anchorElapsed = elapsed
                IsoStats.add("iso.frame.synced")
            }
        }
    }

    /**
     * Frame number to put into the next RET_SUBMIT, or 0 when no client epoch
     * has been supplied.
     */
    fun next(): Int {
        loadIfNeeded()
        val base = anchorUptime
        if (base <= 0L) return 0
        val now = base + (SystemClock.elapsedRealtime() - anchorElapsed)
        return (now and 0xFFFFFFFFL).toInt()
    }
}
