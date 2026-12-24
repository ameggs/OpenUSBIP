"""
In-process manager for the low-latency USB/IP shim (pc/usbip_proxy.py).

Why it lives in the GUI process
-------------------------------
The shim exists because usbaudio.sys keeps a single isochronous OUT URB in
flight and usbip-win2 completes it only after the server answers over the
network.  Routing the attach through the shim on 127.0.0.1 takes the network
round trip out of that loop, so the controller keeps its real-time cadence.
The USB/IP device itself is still owned by the kernel driver; once attached it
stays attached as long as the shim keeps the loopback socket open.

The GUI runs the shim in a daemon thread, so:
  * the user never starts a python process or types a command;
  * the shim stays alive while the window is minimised to the tray;
  * quitting the GUI closes the socket, which is the same thing as unplugging
    the bridge -- expected, and the next attach starts a fresh one.
"""

from __future__ import annotations

import importlib.util
import os
import socket
import subprocess
import sys
import threading
import time

from src.utils.logger import setup_logger

logger = setup_logger(__name__)

_CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)


def _split_host_port(text: str, default_port: int = 3240) -> tuple[str, int]:
    if ":" in text:
        host, port = text.rsplit(":", 1)
        try:
            return host or "127.0.0.1", int(port)
        except ValueError:
            pass
    return text or "127.0.0.1", default_port


def proxy_script_path() -> str | None:
    """Locate pc/usbip_proxy.py in a source checkout or a frozen build."""
    candidates: list[str] = []
    env = os.environ.get("OPENUSBIP_PROXY_SCRIPT")
    if env:
        candidates.append(env)

    meipass = getattr(sys, "_MEIPASS", None)
    if meipass:
        candidates.append(os.path.join(meipass, "pc", "usbip_proxy.py"))

    # src/core/local_proxy.py -> repository root
    here = os.path.dirname(os.path.abspath(__file__))
    root = os.path.dirname(os.path.dirname(here))
    candidates.append(os.path.join(root, "pc", "usbip_proxy.py"))
    candidates.append(os.path.join(os.getcwd(), "pc", "usbip_proxy.py"))

    for path in candidates:
        if path and os.path.isfile(path):
            return path
    return None


def _port_open(host: str, port: int, timeout: float = 0.4) -> bool:
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


def _decode_console(raw: bytes) -> str:
    """Decode netstat/PowerShell output on a localized Windows console."""
    for encoding in ("mbcs", "utf-8"):
        try:
            return raw.decode(encoding)
        except (UnicodeDecodeError, LookupError):
            continue
    return raw.decode("ascii", errors="ignore")


def _listener_pid(port: int) -> int | None:
    """PID of the process LISTENING on `port` (best effort, Windows)."""
    try:
        proc = subprocess.run(
            ["netstat", "-ano", "-p", "tcp"],
            capture_output=True, timeout=5,
            creationflags=_CREATE_NO_WINDOW,
        )
        out = _decode_console(proc.stdout or b"")
    except Exception:
        return None

    for line in out.splitlines():
        parts = line.split()
        if len(parts) < 5 or parts[0].upper() != "TCP":
            continue
        if parts[3].upper() != "LISTENING":
            continue
        try:
            host, port_text = parts[1].rsplit(":", 1)
            if int(port_text) != port:
                continue
            if host not in ("0.0.0.0", "127.0.0.1", "[::]", "[::1]"):
                continue
            return int(parts[4])
        except (ValueError, IndexError):
            continue
    return None


def _command_line(pid: int) -> str:
    """Command line of `pid` via PowerShell CIM (no wmic on current builds)."""
    try:
        proc = subprocess.run(
            [
                "powershell", "-NoProfile", "-Command",
                f"(Get-CimInstance Win32_Process -Filter 'ProcessId={pid}').CommandLine",
            ],
            capture_output=True, timeout=8,
            creationflags=_CREATE_NO_WINDOW,
        )
        return _decode_console(proc.stdout or b"").strip()
    except Exception:
        return ""


def _stop_orphan_proxy(port: int) -> bool:
    """Stop a leftover command-line usbip_proxy.py that owns `port`.

    The shim used to be started by hand with `python pc/usbip_proxy.py
    --target ...`; such a process is not tied to the GUI's lifetime and may
    point at the wrong server.  If the listener is that script, take the port
    back so the GUI's own shim (correct upstream, clean shutdown) can bind.
    Anything else on the port is left alone.
    """
    pid = _listener_pid(port)
    if not pid or pid == os.getpid():
        return False
    cmdline = _command_line(pid).lower()
    if "usbip_proxy.py" not in cmdline:
        return False
    try:
        subprocess.run(
            ["taskkill", "/PID", str(pid), "/F"],
            capture_output=True, text=True, errors="ignore", timeout=5,
            creationflags=_CREATE_NO_WINDOW,
        )
    except Exception:
        return False
    for _ in range(15):
        time.sleep(0.1)
        if not _port_open("127.0.0.1", port):
            break
    logger.info("Stopped leftover usbip_proxy.py (PID %s) on port %s", pid, port)
    return True


class LocalProxyManager:
    """Owns the shim thread and its current upstream (host, port)."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._thread: threading.Thread | None = None
        self._stop: threading.Event | None = None
        self._upstream: tuple[str, int] | None = None
        self._listen: str | None = None
        self._module = None

    @property
    def upstream(self) -> tuple[str, int] | None:
        return self._upstream

    @property
    def listen(self) -> str | None:
        return self._listen

    def is_running(self) -> bool:
        return self._thread is not None and self._thread.is_alive()

    def _load_module(self):
        if self._module is not None:
            return self._module
        path = proxy_script_path()
        if not path:
            raise FileNotFoundError("pc/usbip_proxy.py not found")
        spec = importlib.util.spec_from_file_location("_openusbip_usbip_proxy", path)
        if spec is None or spec.loader is None:
            raise ImportError(f"cannot load {path}")
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        self._module = module
        return module

    def _stop_locked(self) -> None:
        if self._stop is not None:
            self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=2.0)
        self._thread = None
        self._stop = None
        self._upstream = None
        self._listen = None

    def stop(self) -> None:
        with self._lock:
            self._stop_locked()

    def ensure(self, upstream_host: str, upstream_port: int,
               listen: str = "127.0.0.1:3240") -> tuple[bool, str]:
        """Make sure a shim is listening on `listen` and forwarding upstream.

        Returns (ok, message). If the upstream differs from the running shim,
        the old shim is stopped and a new one is started. If something already
        owns the listen port (for example a shim started from a terminal), it is
        reused as-is.
        """
        upstream = (upstream_host, int(upstream_port))

        with self._lock:
            if (self.is_running() and self._upstream == upstream
                    and self._listen == listen):
                return True, f"proxy running on {listen} -> {upstream_host}:{upstream_port}"

            self._stop_locked()

            listen_host, listen_port = _split_host_port(listen)
            if _port_open(listen_host, listen_port):
                # Take the port back from a leftover command-line proxy first;
                # otherwise reuse whatever is already listening (e.g. a proxy
                # the user started deliberately for a different upstream).
                _stop_orphan_proxy(listen_port)

            if _port_open(listen_host, listen_port):
                self._upstream = upstream
                self._listen = listen
                logger.info(
                    "Reusing existing listener on %s (assumed upstream %s:%s)",
                    listen, upstream_host, upstream_port,
                )
                return True, f"using existing listener on {listen}"

            try:
                module = self._load_module()
            except Exception as exc:  # noqa: BLE001
                logger.error("Cannot load proxy module: %s", exc)
                return False, f"cannot load local proxy: {exc}"

            stop_event = threading.Event()
            ready_event = threading.Event()
            error: dict[str, str] = {}

            def run() -> None:
                try:
                    module.serve(
                        listen=listen,
                        target=f"{upstream_host}:{upstream_port}",
                        verbose=False,
                        stop_event=stop_event,
                        ready_event=ready_event,
                    )
                except Exception as exc:  # noqa: BLE001
                    error["message"] = str(exc)
                    logger.error("Local proxy failed: %s", exc)
                finally:
                    ready_event.set()

            thread = threading.Thread(
                target=run, name="openusbip-local-proxy", daemon=True
            )
            thread.start()

            if not ready_event.wait(4.0):
                stop_event.set()
                return False, "local proxy did not start in time"
            if error:
                stop_event.set()
                return False, error.get("message", "local proxy failed to start")
            if not thread.is_alive():
                return False, "local proxy exited immediately"

            self._thread = thread
            self._stop = stop_event
            self._upstream = upstream
            self._listen = listen
            logger.info("Local proxy started on %s -> %s:%s", listen, upstream_host, upstream_port)
            return True, f"proxy started on {listen} -> {upstream_host}:{upstream_port}"


_MANAGER = LocalProxyManager()


def get_proxy_manager() -> LocalProxyManager:
    return _MANAGER
