package io.openusbip.server.iso

import android.util.Log
import java.io.File

/**
 * Runtime tunables for the isochronous path, read from the diagnostics
 * directory so they can be changed over adb without rebuilding the APK.
 *
 * `iso_cushion_ms.txt` holds an integer number of milliseconds. The OUT
 * stream is delayed by that much before its first URB reaches the
 * controller, which builds a receive cushion that absorbs network jitter
 * (the PC-side proxy answers OUT URBs locally, so data arrives at real-time
 * pace but bursty). Raise it for tunnels/remote links, lower it for LAN.
 */
object IsoTuning {

    private const val TAG = "IsoTuning"
    private const val DEFAULT_CUSHION_MS = 40
    private const val MAX_CUSHION_MS = 2000

    @Volatile
    var cushionMs: Int = DEFAULT_CUSHION_MS
        private set

    private var started = false

    fun start(dir: File) {
        synchronized(this) {
            if (started) return
            started = true
        }
        val file = File(dir, "iso_cushion_ms.txt")
        val thread = Thread({
            var lastText: String? = null
            while (true) {
                try {
                    val text = if (file.isFile) file.readText().trim() else ""
                    if (text != lastText) {
                        lastText = text
                        val parsed = text.toIntOrNull()
                        if (parsed != null && parsed in 0..MAX_CUSHION_MS) {
                            if (parsed != cushionMs) {
                                cushionMs = parsed
                                IsoStats.event("cushion_ms -> $parsed")
                                IsoStats.gauge("iso.tune.cushion_ms", parsed.toLong())
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "could not read ${file.name}", t)
                }
                try {
                    Thread.sleep(1000)
                } catch (e: InterruptedException) {
                    return@Thread
                }
            }
        }, "openusbip-iso-tuning")
        thread.isDaemon = true
        thread.start()
        IsoStats.gauge("iso.tune.cushion_ms", cushionMs.toLong())
    }
}
