package io.openusbip.server.iso

import android.util.Log
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer

/**
 * Minimal libc access for the handful of usbfs ioctls Android does not wrap.
 *
 * `UsbDeviceConnection` is backed by an open usbfs file descriptor; the kernel
 * also accepts asynchronous URB ioctls on that same fd, but neither the Java
 * API nor the NDK expose them. JNA reaches libc's `ioctl` directly, which is
 * enough. One shared instance keeps the libc handle (and its loading cost)
 * for the whole process; the probe and the production channel both use it.
 */
internal object Usbfs {

    private const val TAG = "Usbfs"

    private val libc: LibC? = try {
        Native.load("c", LibC::class.java)
    } catch (t: Throwable) {
        try {
            Native.load("libc.so", LibC::class.java)
        } catch (t2: Throwable) {
            Log.w(TAG, "libc not reachable through JNA", t2)
            null
        }
    }

    /** True when JNA managed to bind libc; false means isochronous is unavailable. */
    val available: Boolean get() = libc != null

    val pointerSize: Int = Native.POINTER_SIZE

    // struct usbdevfs_urb is 56 bytes on LP64 and 44 on ILP32 (flexible array
    // iso_frame_desc[] adds nothing to sizeof).
    const val URB_HEADER_SIZE: Int = 56
    const val URB_HEADER_SIZE_32: Int = 44

    const val URB_TYPE_ISO = 0
    const val URB_ISO_ASAP = 0x02

    // asm-generic _IOC: dir (0 none, 1 write, 2 read) | size | type | nr
    private fun ioc(dir: Int, type: Char, nr: Int, size: Int): Long =
        (dir.toLong() shl 30) or
            ((size.toLong() and 0x3fff) shl 16) or
            ((type.code.toLong() and 0xff) shl 8) or
            (nr.toLong() and 0xff)

    val SETINTERFACE: Long = ioc(2, 'U', 4, 8)
    val SUBMITURB: Long = ioc(2, 'U', 10, if (pointerSize == 8) URB_HEADER_SIZE else URB_HEADER_SIZE_32)
    val DISCARDURB: Long = ioc(0, 'U', 11, 0)
    val REAPURB: Long = ioc(1, 'U', 12, pointerSize)
    val REAPURBNDELAY: Long = ioc(1, 'U', 13, pointerSize)

    fun ioctl(fd: Int, request: Long, arg: Pointer? = null): Int {
        val c = libc ?: return -1
        return if (arg == null) c.ioctl(fd, request) else c.ioctl(fd, request, arg)
    }

    fun errno(): Int {
        val c = libc ?: return Native.getLastError()
        return try {
            c.__errno().getInt(0)
        } catch (t: Throwable) {
            Native.getLastError()
        }
    }

    /**
     * Change one interface's alternate setting.
     *
     * This goes through usb_set_interface(): unlike forwarding a standard
     * SET_INTERFACE control request, it also updates the kernel's recorded
     * cur_altsetting so the isochronous endpoints become visible to
     * USBDEVFS_SUBMITURB, and reserves their bandwidth on the host controller.
     *
     * @return 0 on success, negative errno on failure, -1 if libc unavailable.
     */
    fun setInterface(fd: Int, interfaceNumber: Int, alternateSetting: Int): Int {
        val c = libc ?: return -1
        val arg = Memory(8)
        arg.setInt(0, interfaceNumber)
        arg.setInt(4, alternateSetting)
        val ret = c.ioctl(fd, SETINTERFACE, arg)
        return if (ret < 0) -errno() else 0
    }
}
