package io.openusbip.server.iso;

import com.sun.jna.Library;
import com.sun.jna.Pointer;

/**
 * libc entry points used directly through JNA for usbfs asynchronous ioctls,
 * which android.hardware.usb does not wrap.
 */
public interface LibC extends Library {

    /**
     * Variadic ioctl(int fd, unsigned long request, ...). A usbfs request takes
     * a pointer as its third argument (passed as a {@link Pointer}) or none.
     */
    int ioctl(int fd, long request, Object... args);

    /** Bionic's errno accessor: a pointer to the calling thread's errno. */
    Pointer __errno();
}
