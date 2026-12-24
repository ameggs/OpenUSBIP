package io.openusbip.server.iso

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Process
import android.util.Log
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Minimal, self-contained usbfs isochronous probe.
 *
 * android.hardware.usb.UsbDeviceConnection only exposes control, bulk and
 * interrupt transfers. Underneath it is just an open usbfs file descriptor,
 * though, and the kernel's usbfs also accepts asynchronous isochronous URBs
 * through USBDEVFS_SUBMITURB. Android never wraps that, but nothing stops an
 * app from calling the ioctl on the fd it already owns.
 *
 * This probe does exactly that, without touching the USB/IP server or any
 * existing backend code: one blocking iso OUT URB, an unlink via
 * USBDEVFS_DISCARDURB, and a short four-URB streaming ring. Every result and
 * errno is reported so a single test run answers whether the tablet's kernel,
 * SELinux policy and xHCI controller allow it.
 *
 * Not production code: no batching, no IN direction, no haptic payload yet.
 */
object IsoProbe {
    private const val TAG = "IsoProbe"

    // include/uapi/linux/usbdevice_fs.h
    private const val URB_TYPE_ISO = 0
    private const val URB_ISO_ASAP = 0x02
    private const val MAX_PACKETS = 128

    // Linux generic errno values (bionic on arm64 uses the same numbers).
    private const val EPERM = 1
    private const val ENOENT = 2
    private const val EINTR = 4
    private const val EAGAIN = 11
    private const val ENOMEM = 12
    private const val EACCES = 13
    private const val EFAULT = 14
    private const val EBUSY = 16
    private const val ENODEV = 19
    private const val EINVAL = 22
    private const val ENOSPC = 28
    private const val EOPNOTSUPP = 95
    private const val ECONNRESET = 104
    private const val ESHUTDOWN = 108
    private const val ETIMEDOUT = 110
    private const val EREMOTEIO = 121

    /*
     * struct usbdevfs_urb (LP64 / ILP32 layouts differ only in pointer size):
     *
     *   0  u8  type              1  u8  endpoint
     *   4  i32 status            8  u32 flags
     *   p  ptr buffer            p+8  i32 buffer_length
     *      i32 actual_length         i32 start_frame
     *      i32 number_of_packets     i32 error_count
     *      u32 signr                 ptr usercontext
     *      struct usbdevfs_iso_packet_desc[]  (12 bytes each: length, actual_length, status)
     *
     * p is 16 on arm64 and 12 on 32-bit, which puts iso_frame_desc at 56 / 44.
     * The ioctl number encodes sizeof(struct usbdevfs_urb), which is that same
     * 56 / 44: iso_frame_desc is a flexible array and does not count.
     */
    private val PTR_SIZE = Native.POINTER_SIZE
    private val OFF_BUFFER = if (PTR_SIZE == 8) 16 else 12
    private val OFF_BUFFER_LENGTH = OFF_BUFFER + PTR_SIZE
    private val OFF_ACTUAL_LENGTH = OFF_BUFFER_LENGTH + 4
    private val OFF_START_FRAME = OFF_ACTUAL_LENGTH + 4
    private val OFF_NUM_PACKETS = OFF_START_FRAME + 4
    private val OFF_ERROR_COUNT = OFF_NUM_PACKETS + 4
    private val OFF_SIGNR = OFF_ERROR_COUNT + 4
    private val OFF_USERCONTEXT = if (PTR_SIZE == 8) 48 else 40
    private val OFF_DESC = OFF_USERCONTEXT + PTR_SIZE
    private const val DESC_SIZE = 12

    /** asm-generic _IOC: dir (0 none, 1 write, 2 read) | size | type | nr. */
    private fun ioc(dir: Int, type: Char, nr: Int, size: Int): Long =
        (dir.toLong() shl 30) or
            ((size.toLong() and 0x3fff) shl 16) or
            ((type.code.toLong() and 0xff) shl 8) or
            (nr.toLong() and 0xff)

    private val USBDEVFS_SETINTERFACE = ioc(2, 'U', 4, 8)
    private val USBDEVFS_SUBMITURB = ioc(2, 'U', 10, OFF_DESC)
    private val USBDEVFS_DISCARDURB = ioc(0, 'U', 11, 0)
    private val USBDEVFS_REAPURB = ioc(1, 'U', 12, PTR_SIZE)
    private val USBDEVFS_REAPURBNDELAY = ioc(1, 'U', 13, PTR_SIZE)
    private val USBDEVFS_CLAIMINTERFACE = ioc(2, 'U', 15, 4)
    private val USBDEVFS_GET_CAPABILITIES = ioc(2, 'U', 26, 4)
    private val USBDEVFS_GET_SPEED = ioc(0, 'U', 31, 0)

    // USBDEVFS_CAP_* bits, for the capability report.
    private const val CAP_MMAP = 0x20
    private const val CAP_REAP_AFTER_DISCONNECT = 0x10

    private data class IsoEndpoint(val iface: UsbInterface, val ep: UsbEndpoint, val alt: Int)

    /** Pick a device worth probing: the DualSense first, else any iso-capable one. */
    fun findTarget(devices: Collection<UsbDevice>): UsbDevice? {
        val ordered = devices.sortedByDescending {
            when {
                it.vendorId == 0x054c && it.productId == 0x0ce6 -> 2
                it.vendorId == 0x054c -> 1
                else -> 0
            }
        }
        return ordered.firstOrNull { chooseEndpoint(it) != null }
    }

    fun hasIsoEndpoint(device: UsbDevice): Boolean = chooseEndpoint(device) != null

    private fun isoEndpoints(device: UsbDevice): List<IsoEndpoint> {
        val result = ArrayList<IsoEndpoint>()
        for (i in 0 until device.interfaceCount) {
            val iface = try {
                device.getInterface(i)
            } catch (t: Throwable) {
                continue
            }
            val alt = try {
                iface.alternateSetting
            } catch (t: Throwable) {
                0
            }
            for (e in 0 until iface.endpointCount) {
                val ep = try {
                    iface.getEndpoint(e)
                } catch (t: Throwable) {
                    continue
                }
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC) {
                    result += IsoEndpoint(iface, ep, alt)
                }
            }
        }
        return result
    }

    private fun chooseEndpoint(device: UsbDevice): IsoEndpoint? {
        val all = isoEndpoints(device)
        if (all.isEmpty()) return null
        val outs = all.filter { it.ep.direction == UsbConstants.USB_DIR_OUT }
        val pool = if (outs.isNotEmpty()) outs else all
        // The DualSense audio OUT endpoint advertises 392 bytes per packet.
        return pool.firstOrNull { it.ep.maxPacketSize == 392 }
            ?: pool.maxByOrNull { it.ep.maxPacketSize }
    }

    // --- USBDEVFS_URB_TYPE_ISO buffer ------------------------------------

    private class IsoUrb(val packets: Int, val packetLen: Int) {
        private val bytes = OFF_DESC + packets * DESC_SIZE
        val mem = Memory(bytes.toLong())
        val payload = Memory((packets * packetLen).toLong())
        val ptr: Pointer get() = mem

        init {
            payload.clear()
        }

        /** Fill the header and every packet descriptor for an OUT request. */
        fun arm(epAddress: Int, flags: Int = URB_ISO_ASAP) {
            mem.setMemory(0, bytes.toLong(), 0)
            mem.setByte(0, URB_TYPE_ISO.toByte())
            mem.setByte(1, epAddress.toByte())
            mem.setInt(4, 0) // status (completion result)
            mem.setInt(8, flags)
            mem.setPointer(OFF_BUFFER.toLong(), payload)
            mem.setInt(OFF_BUFFER_LENGTH.toLong(), packets * packetLen)
            mem.setInt(OFF_ACTUAL_LENGTH.toLong(), 0)
            mem.setInt(OFF_START_FRAME.toLong(), 0)
            mem.setInt(OFF_NUM_PACKETS.toLong(), packets)
            mem.setInt(OFF_ERROR_COUNT.toLong(), 0)
            mem.setInt(OFF_SIGNR.toLong(), 0)
            mem.setPointer(OFF_USERCONTEXT.toLong(), null)
            for (i in 0 until packets) {
                val base = (OFF_DESC + i * DESC_SIZE).toLong()
                mem.setInt(base, packetLen)
                mem.setInt(base + 4, 0) // actual_length
                mem.setInt(base + 8, 0) // status
            }
        }

        fun status(): Int = mem.getInt(4)
        fun actualLength(): Int = mem.getInt(OFF_ACTUAL_LENGTH.toLong())
        fun errorCount(): Int = mem.getInt(OFF_ERROR_COUNT.toLong())
        fun descActual(i: Int): Int = mem.getInt((OFF_DESC + i * DESC_SIZE + 4).toLong())
        fun descStatus(i: Int): Int = mem.getInt((OFF_DESC + i * DESC_SIZE + 8).toLong())
    }

    private class ReapInfo(
        val ret: Int,
        val errno: Int,
        val ptr: Long,
        val discardTried: Boolean,
        val discardRet: Int,
        val discardErrno: Int,
    )

    /**
     * Blocking USBDEVFS_REAPURB with a watchdog. If the URB does not complete
     * in time, the watchdog issues USBDEVFS_DISCARDURB so the blocking ioctl
     * returns instead of hanging the probe forever.
     */
    private fun reapBlocking(libc: LibC, fd: Int, urb: Pointer, timeoutMs: Long): ReapInfo {
        val out = Memory(PTR_SIZE.toLong())
        val finished = AtomicBoolean(false)
        val discardTried = AtomicBoolean(false)
        val discardRet = AtomicInteger(0)
        val discardErrno = AtomicInteger(0)

        val watchdog = Thread({
            try {
                Thread.sleep(timeoutMs)
                if (!finished.get()) {
                    discardTried.set(true)
                    val ret = libc.ioctl(fd, USBDEVFS_DISCARDURB, urb)
                    discardRet.set(ret)
                    if (ret < 0) discardErrno.set(readErrno(libc))
                }
            } catch (e: InterruptedException) {
                // The reap returned in time; nothing to do.
            }
        }, "iso-probe-watchdog")
        watchdog.isDaemon = true
        watchdog.start()

        val ret = libc.ioctl(fd, USBDEVFS_REAPURB, out)
        val err = if (ret < 0) readErrno(libc) else 0
        finished.set(true)
        watchdog.interrupt()
        runCatching { watchdog.join(500) }
        val ptr = if (ret == 0) Pointer.nativeValue(out.getPointer(0)) else 0L
        return ReapInfo(ret, err, ptr, discardTried.get(), discardRet.get(), discardErrno.get())
    }

    // --- probe entry point -------------------------------------------------

    fun run(context: Context, device: UsbDevice, log: (String) -> Unit) {
        val started = System.currentTimeMillis()
        fun line(text: String) {
            Log.i(TAG, text)
            log(text)
        }

        line("== OpenUSBIP isochronous probe ==")
        line("time: " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(started)))
        line("device: ${device.deviceName}  %04x:%04x".format(device.vendorId, device.productId))
        line("system: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) / ${Build.SUPPORTED_ABIS.joinToString()}")
        line("kernel: ${System.getProperty("os.version")}")
        line("process: uid=${Process.myUid()} jna=${Native.VERSION} ptrSize=$PTR_SIZE")
        line("layout: urbHeader=$OFF_DESC isoDescSize=$DESC_SIZE (descriptors at +$OFF_DESC)")
        line(
            "ioctl: SUBMITURB=0x%x REAPURB=0x%x REAPURBNDELAY=0x%x DISCARDURB=0x%x".format(
                USBDEVFS_SUBMITURB, USBDEVFS_REAPURB, USBDEVFS_REAPURBNDELAY, USBDEVFS_DISCARDURB,
            ),
        )

        val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager

        line("--- interfaces (framework view) ---")
        for (i in 0 until device.interfaceCount) {
            val iface = try {
                device.getInterface(i)
            } catch (t: Throwable) {
                line("iface[$i]: unreadable: $t")
                continue
            }
            line(
                "iface[$i] id=${iface.id} alt=${iface.alternateSetting} " +
                    "class=${iface.interfaceClass}/${iface.interfaceSubclass}/${iface.interfaceProtocol} eps=${iface.endpointCount}",
            )
            for (e in 0 until iface.endpointCount) {
                val ep = try {
                    iface.getEndpoint(e)
                } catch (t: Throwable) {
                    continue
                }
                line(
                    "  ep 0x%02x %s type=%d maxPacket=%d interval=%d".format(
                        ep.address,
                        if (ep.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT",
                        ep.type, ep.maxPacketSize, ep.interval,
                    ),
                )
            }
        }

        val target = chooseEndpoint(device)
        if (target == null) {
            line("ABORT: no isochronous endpoint found on this device")
            return
        }
        line("--- target ---")
        line(
            "iface id=${target.iface.id} alt=${target.alt} ep=0x%02x %s maxPacket=%d".format(
                target.ep.address,
                if (target.ep.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT",
                target.ep.maxPacketSize,
            ),
        )

        if (!manager.hasPermission(device)) {
            line("ABORT: USB permission not granted for this device")
            return
        }

        val libc = try {
            loadLibC()
        } catch (t: Throwable) {
            line("ABORT: could not load libc via JNA: ${t.javaClass.name}: ${t.message}")
            return
        }

        val conn = manager.openDevice(device)
        if (conn == null) {
            line("ABORT: UsbManager.openDevice() returned null")
            return
        }

        val ifaceId = target.iface.id
        var claimed = false
        try {
            val fd = conn.fileDescriptor
            line("openDevice: ok, fd=$fd")
            if (fd < 0) {
                line("ABORT: invalid file descriptor from UsbDeviceConnection")
                return
            }

            claimed = try {
                conn.claimInterface(target.iface, true)
            } catch (t: Throwable) {
                line("claimInterface threw: ${t.javaClass.name}: ${t.message}")
                false
            }
            line("claimInterface(id=$ifaceId, force=true) -> $claimed")
            if (!claimed) {
                line("  raw CLAIMINTERFACE -> ${rawClaim(libc, fd, ifaceId)}")
                line("  EBUSY usually means a client still has the device attached, or another owner holds the interface")
                return
            }

            // The iso endpoint exists only in its alternate setting. This must
            // be USBDEVFS_SETINTERFACE, not a raw standard SET_INTERFACE
            // control transfer: the control request changes the device but
            // leaves the kernel's active altsetting at 0, so ep_to_host_endpoint
            // cannot find the endpoint and SUBMITURB fails with ENOENT.
            // USBDEVFS_SETINTERFACE goes through usb_set_interface(), which
            // updates the kernel's cur_altsetting and reserves bandwidth.
            val alt = target.alt
            val (setRet, setErr) = setAlternate(libc, fd, ifaceId, alt)
            line(
                "ioctl(SETINTERFACE iface=$ifaceId alt=$alt) -> $setRet" +
                    if (setRet < 0) " errno=$setErr (${errnoName(setErr)})" else "",
            )
            if (setRet < 0) {
                line("ABORT: could not select the alternate setting: ${hintForErrno(setErr)}")
                return
            }

            val capsMem = Memory(4)
            capsMem.setInt(0, 0)
            val capsRet = libc.ioctl(fd, USBDEVFS_GET_CAPABILITIES, capsMem)
            if (capsRet < 0) {
                val e = readErrno(libc)
                line("ioctl(GET_CAPABILITIES) -> $capsRet errno=$e (${errnoName(e)})")
            } else {
                val caps = capsMem.getInt(0)
                line(
                    "ioctl(GET_CAPABILITIES) -> $capsRet caps=0x%08x (mmap=%s reap_after_disconnect=%s)".format(
                        caps, (caps and CAP_MMAP) != 0, (caps and CAP_REAP_AFTER_DISCONNECT) != 0,
                    ),
                )
            }
            val speedRet = libc.ioctl(fd, USBDEVFS_GET_SPEED, 0L)
            if (speedRet < 0) {
                val e = readErrno(libc)
                line("ioctl(GET_SPEED) -> errno=$e (${errnoName(e)})")
            } else {
                line("ioctl(GET_SPEED) -> ${speedName(speedRet)} (speed=$speedRet)")
            }

            // --- test 1: one iso OUT URB, blocking reap ------------------
            line("--- test 1: single iso OUT URB (blocking REAPURB) ---")
            val singleLen = target.ep.maxPacketSize.coerceAtMost(384).coerceAtLeast(1)
            val single = IsoUrb(1, singleLen)
            single.arm(target.ep.address)
            line(
                "SUBMITURB type=ISO ep=0x%02x flags=ISO_ASAP packets=1 len=%d".format(
                    target.ep.address, singleLen,
                ),
            )
            val subRet = libc.ioctl(fd, USBDEVFS_SUBMITURB, single.ptr)
            var singlePassed = false
            if (subRet < 0) {
                val e = readErrno(libc)
                line("SUBMITURB -> $subRet errno=$e (${errnoName(e)})  ${hintForErrno(e)}")
            } else {
                line("SUBMITURB -> 0 (queued)")
                val r = reapBlocking(libc, fd, single.ptr, 3000)
                if (r.ret < 0) {
                    line("REAPURB -> ${r.ret} errno=${r.errno} (${errnoName(r.errno)})")
                } else {
                    val expected = Pointer.nativeValue(single.ptr)
                    val ptrDesc = if (r.ptr == expected) {
                        "MATCH"
                    } else {
                        "0x%x (expected 0x%x)".format(r.ptr, expected)
                    }
                    val wd = if (r.discardTried) {
                        "  watchdog DISCARDURB=${r.discardRet} errno=${r.discardErrno}(${errnoName(r.discardErrno)})"
                    } else {
                        ""
                    }
                    line("REAPURB -> 0 returnedPtr=$ptrDesc$wd")
                    val st = single.status()
                    line(
                        "  urb.status=$st (${statusName(st)}) actual_length=${single.actualLength()} " +
                            "error_count=${single.errorCount()}",
                    )
                    line(
                        "  packet[0]: requested=$singleLen actual=${single.descActual(0)} " +
                            "status=${single.descStatus(0)} (${statusName(single.descStatus(0))})",
                    )
                    singlePassed = st == 0 && r.ptr == expected && !r.discardTried
                }
            }

            // --- test 2: DISCARDURB on an in-flight URB -------------------
            if (singlePassed) {
                line("--- test 2: DISCARDURB on a pending 128-packet iso URB ---")
                val longUrb = IsoUrb(MAX_PACKETS, 384)
                longUrb.arm(target.ep.address)
                val s2 = libc.ioctl(fd, USBDEVFS_SUBMITURB, longUrb.ptr)
                if (s2 < 0) {
                    val e = readErrno(libc)
                    line("SUBMITURB(128 packets) -> $s2 errno=$e (${errnoName(e)})")
                } else {
                    val dRet = libc.ioctl(fd, USBDEVFS_DISCARDURB, longUrb.ptr)
                    val dErr = if (dRet < 0) readErrno(libc) else 0
                    line("DISCARDURB -> $dRet errno=$dErr (${errnoName(dErr)})")
                    val r2 = reapBlocking(libc, fd, longUrb.ptr, 3000)
                    if (r2.ret < 0) {
                        line("REAPURB -> ${r2.ret} errno=${r2.errno} (${errnoName(r2.errno)})")
                    } else {
                        val expected = Pointer.nativeValue(longUrb.ptr)
                        val match = if (r2.ptr == expected) "MATCH" else "0x%x (expected 0x%x)".format(r2.ptr, expected)
                        val st2 = longUrb.status()
                        line(
                            "REAPURB -> 0 returnedPtr=$match urb.status=$st2 (${statusName(st2)}) " +
                                "actual=${longUrb.actualLength()} error_count=${longUrb.errorCount()}",
                        )
                        line("  (a successful discard should surface as a negative status such as -ENOENT or -ECONNRESET)")
                    }
                }
            }

            // --- test 3: streaming ring -----------------------------------
            if (singlePassed) {
                line("--- test 3: streaming ring (4 in flight, 1 x 384B per URB, 200 URBs) ---")
                val ringSize = 4
                val packetsPerUrb = 1
                val packetLen = 384
                val wanted = 200
                val ring = Array(ringSize) { IsoUrb(packetsPerUrb, packetLen) }
                val addrToSlot = HashMap<Long, Int>()
                for (i in 0 until ringSize) addrToSlot[Pointer.nativeValue(ring[i].ptr)] = i

                val inFlight = BooleanArray(ringSize)
                var inFlightCount = 0
                var attempts = 0
                var submittedOk = 0
                var submitErrors = 0
                var reaped = 0
                var reapErrors = 0
                var okStatus = 0
                var badStatus = 0
                var zeroActual = 0
                var packetsChecked = 0
                var packetStatusErrors = 0
                val submitErrKinds = LinkedHashMap<Int, Int>()
                val reapErrKinds = LinkedHashMap<Int, Int>()
                val statusKinds = LinkedHashMap<Int, Int>()
                val notes = ArrayList<String>()
                val out = Memory(PTR_SIZE.toLong())
                val startNs = System.nanoTime()
                val deadlineNs = startNs + TimeUnit.SECONDS.toNanos(10)

                fun submitSlot(slot: Int) {
                    attempts++
                    val urb = ring[slot]
                    urb.arm(target.ep.address)
                    val ret = libc.ioctl(fd, USBDEVFS_SUBMITURB, urb.ptr)
                    if (ret < 0) {
                        val e = readErrno(libc)
                        submitErrors++
                        submitErrKinds[e] = (submitErrKinds[e] ?: 0) + 1
                        inFlight[slot] = false
                        if (notes.size < 4) notes += "submit errno=$e(${errnoName(e)})"
                    } else {
                        inFlight[slot] = true
                        inFlightCount++
                        submittedOk++
                    }
                }

                fun fillFreeSlots() {
                    for (i in 0 until ringSize) {
                        if (!inFlight[i] && attempts < wanted) submitSlot(i)
                    }
                }

                fillFreeSlots()
                while (System.nanoTime() < deadlineNs) {
                    if (inFlightCount == 0 && attempts >= wanted) break
                    if (inFlightCount == 0) {
                        fillFreeSlots()
                        if (inFlightCount == 0 && attempts >= wanted) break
                        continue
                    }
                    out.clear()
                    val rr = libc.ioctl(fd, USBDEVFS_REAPURBNDELAY, out)
                    if (rr == 0) {
                        val ptr = Pointer.nativeValue(out.getPointer(0))
                        val slot = addrToSlot[ptr]
                        if (slot == null) {
                            reapErrors++
                            reapErrKinds[999] = (reapErrKinds[999] ?: 0) + 1
                            if (reapErrKinds.size >= 3) break
                            continue
                        }
                        val urb = ring[slot]
                        inFlight[slot] = false
                        inFlightCount--
                        reaped++
                        val st = urb.status()
                        if (st == 0) {
                            okStatus++
                        } else {
                            badStatus++
                            statusKinds[st] = (statusKinds[st] ?: 0) + 1
                        }
                        if (urb.actualLength() == 0) zeroActual++
                        for (p in 0 until packetsPerUrb) {
                            packetsChecked++
                            if (urb.descStatus(p) != 0) packetStatusErrors++
                        }
                        if (attempts < wanted) fillFreeSlots()
                        if (reaped >= wanted && attempts >= wanted) break
                    } else {
                        val e = readErrno(libc)
                        when (e) {
                            EAGAIN -> {
                                if (inFlightCount == 0) fillFreeSlots()
                                Thread.sleep(1)
                            }
                            EINTR -> {
                                // Retry immediately.
                            }
                            else -> {
                                reapErrors++
                                reapErrKinds[e] = (reapErrKinds[e] ?: 0) + 1
                                if (reapErrKinds.size >= 3) break
                                Thread.sleep(1)
                            }
                        }
                    }
                }
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000

                // Clean up anything still queued so the next test sees an idle endpoint.
                var leftovers = 0
                for (i in 0 until ringSize) {
                    if (inFlight[i]) {
                        leftovers++
                        val dr = libc.ioctl(fd, USBDEVFS_DISCARDURB, ring[i].ptr)
                        val de = if (dr < 0) readErrno(libc) else 0
                        val r = reapBlocking(libc, fd, ring[i].ptr, 2000)
                        val st = ring[i].status()
                        line("  leftover slot $i: DISCARDURB=$dr errno=$de(${errnoName(de)}) reap=${r.ret}/${r.errno} status=$st(${statusName(st)})")
                        inFlight[i] = false
                    }
                }

                line(
                    "ring: attempts=$attempts submittedOk=$submittedOk submitErrors=$submitErrors " +
                        "reaped=$reaped okStatus=$okStatus badStatus=$badStatus",
                )
                line(
                    "ring: packets=$packetsChecked packetStatusErrors=$packetStatusErrors " +
                        "zeroActualUrbs=$zeroActual elapsed=${elapsedMs}ms leftovers=$leftovers",
                )
                if (submitErrKinds.isNotEmpty()) {
                    line("ring: submit errno " + submitErrKinds.entries.joinToString { "${errnoName(it.key)}(${it.key})x${it.value}" })
                }
                if (reapErrKinds.isNotEmpty()) {
                    line(
                        "ring: reap errors " + reapErrKinds.entries.joinToString {
                            val name = if (it.key == 999) "unknown-ptr" else "${errnoName(it.key)}(${it.key})"
                            "${name}x${it.value}"
                        },
                    )
                }
                if (statusKinds.isNotEmpty()) {
                    line("ring: completion status " + statusKinds.entries.joinToString { "${statusName(it.key)}x${it.value}" })
                }
                if (notes.isNotEmpty()) line("ring: first anomalies " + notes.joinToString("; "))
            }

            val (resetRet, resetErr) = setAlternate(libc, fd, ifaceId, 0)
            line(
                "ioctl(SETINTERFACE iface=$ifaceId alt=0) -> $resetRet" +
                    if (resetRet < 0) " errno=$resetErr (${errnoName(resetErr)})" else "",
            )

            line("== RESULT ==")
            if (singlePassed) {
                line("PASS: USBDEVFS_SUBMITURB(USBDEVFS_URB_TYPE_ISO) completed with status 0 on ep 0x%02x".format(target.ep.address))
            } else {
                line("FAIL: single isochronous OUT URB did not complete successfully; see first error above")
            }
        } catch (t: Throwable) {
            line("PROBE EXCEPTION: ${t.javaClass.name}: ${t.message}")
            Log.w(TAG, "probe failed", t)
        } finally {
            if (claimed) runCatching { conn.releaseInterface(target.iface) }
            runCatching { conn.close() }
            line("done in ${System.currentTimeMillis() - started}ms")
        }
    }

    // --- diagnostics -------------------------------------------------------

    private fun loadLibC(): LibC = try {
        Native.load("c", LibC::class.java)
    } catch (t: Throwable) {
        Log.w(TAG, "Native.load(\"c\") failed, trying libc.so", t)
        Native.load("libc.so", LibC::class.java)
    }

    private fun readErrno(libc: LibC): Int =
        try {
            libc.__errno().getInt(0)
        } catch (t: Throwable) {
            Native.getLastError()
        }

    /** USBDEVFS_SETINTERFACE: takes struct usbdevfs_setinterface { u32 interface, altsetting }. */
    private fun setAlternate(libc: LibC, fd: Int, ifaceId: Int, alt: Int): Pair<Int, Int> {
        val arg = Memory(8)
        arg.setInt(0, ifaceId)
        arg.setInt(4, alt)
        val ret = libc.ioctl(fd, USBDEVFS_SETINTERFACE, arg)
        return ret to if (ret < 0) readErrno(libc) else 0
    }

    private fun rawClaim(libc: LibC, fd: Int, ifaceId: Int): String {
        val mem = Memory(4)
        mem.setInt(0, ifaceId)
        val ret = libc.ioctl(fd, USBDEVFS_CLAIMINTERFACE, mem)
        return if (ret < 0) {
            val e = readErrno(libc)
            "ret=$ret errno=$e (${errnoName(e)})"
        } else {
            "ret=0"
        }
    }

    private fun errnoName(e: Int): String = when (e) {
        EPERM -> "EPERM"
        ENOENT -> "ENOENT"
        EINTR -> "EINTR"
        EAGAIN -> "EAGAIN"
        ENOMEM -> "ENOMEM"
        EACCES -> "EACCES"
        EFAULT -> "EFAULT"
        EBUSY -> "EBUSY"
        ENODEV -> "ENODEV"
        EINVAL -> "EINVAL"
        ENOSPC -> "ENOSPC"
        EOPNOTSUPP -> "EOPNOTSUPP"
        ECONNRESET -> "ECONNRESET"
        ESHUTDOWN -> "ESHUTDOWN"
        ETIMEDOUT -> "ETIMEDOUT"
        EREMOTEIO -> "EREMOTEIO"
        else -> "ERR$e"
    }

    private fun statusName(status: Int): String =
        if (status == 0) "OK" else "-${errnoName(-status)}($status)"

    private fun speedName(speed: Int): String = when (speed) {
        1 -> "low"
        2 -> "full"
        3 -> "high"
        4 -> "wireless"
        5 -> "super"
        6 -> "super-plus"
        else -> "unknown"
    }

    private fun hintForErrno(e: Int): String = when (e) {
        EPERM, EACCES -> "permission/SELinux or vendor LSM blocked the ioctl"
        ENOENT -> "endpoint not in the active alt setting (did SET_INTERFACE fail?) or wrong endpoint address"
        EBUSY -> "interface is claimed by another owner"
        EINVAL -> "argument rejected (packets>128, bad flags/length or type/endpoint mismatch)"
        EFAULT -> "bad structure pointer or field layout"
        ENOSPC -> "host controller could not reserve isochronous bandwidth"
        ENOMEM -> "usbfs memory accounting exhausted"
        ENODEV -> "device disconnected"
        ESHUTDOWN -> "endpoint or device shut down"
        EOPNOTSUPP -> "host controller or kernel does not support isochronous transfers"
        ETIMEDOUT, EREMOTEIO -> "transfer error / no response from the device"
        else -> ""
    }
}
