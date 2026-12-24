#!/usr/bin/env python3
"""Low-latency USB/IP shim for usbip-win2 + OpenUSBIP.

Sits between the Windows USB/IP client (usbip.exe / usbip2_ude.sys) and the
real USB/IP server (the Android OpenUSBIP app) and removes the network round
trip from the isochronous OUT pacing loop.

Why this is enough:
  usbaudio.sys keeps only one isochronous OUT URB in flight. It submits the
  next 5 ms audio chunk only after the previous URB completes, and completion
  normally means "the server answered over the network". With Wi-Fi that loop
  costs ~6 ms per 5 ms of audio, so chunks are late and haptics pulse. Over a
  WAN tunnel it is hopeless.

What the shim does:
  * isochronous OUT SUBMITs (audio/haptics to the controller):
      - immediately answer the client locally with a synthetic RET_SUBMIT
        (status 0, full length, start_frame = current USB frame the client
        understands, per-packet status 0) so usbaudio keeps producing and
        submitting at its own real-time pace;
      - forward the real SUBMIT to the server so the data still reaches the
        controller; when the server's real RET comes back it is swallowed
        here (the client already completed that request, extra acks would be
        dropped there anyway).
  * CLEAR_FEATURE(ENDPOINT_HALT) control requests: answered locally with
    success and NOT forwarded. USB 2.0 does not define halt for isochronous
    endpoints and usbaudio.sys emits one of these after every OUT URB when it
    thinks the stream slipped; the server-side code already fakes the same
    answer, doing it here keeps even that packet off the wire.
  * everything else (control, interrupt IN/OUT, isochronous IN) is relayed
    byte-for-byte, frame by frame.

The server (Android app) is expected to buffer the forwarded isochronous
stream by a configured cushion and replay it to the controller at an exact
1 ms packet cadence; see the Linux/setting in the app's private files dir.

Usage:
    python usbip_proxy.py --target 192.168.1.103:3240
    usbip attach -r 127.0.0.1 -b 2-2 --receive-mode low-latency --once
"""

import argparse
import collections
import ctypes
import socket
import struct
import sys
import threading
import time

# ---------------------------------------------------------------------------
# USB/IP constants
# ---------------------------------------------------------------------------
CMD_SUBMIT = 1
CMD_UNLINK = 2
RET_SUBMIT = 3
RET_UNLINK = 4

OP_REQ_DEVLIST = 0x8005
OP_REQ_IMPORT = 0x8003
OP_REP_DEVLIST = 0x0005
OP_REP_IMPORT = 0x0003

HDR_SIZE = 48
ISO_DESC_SIZE = 16

DIR_OUT = 0
DIR_IN = 1


def _load_pc_clock():
    """Milliseconds since boot from the same clock the client's QueryBusTime uses.

    usbip-win2 0.9.8.1's filter answers QueryBusTime with
    KeQueryInterruptTime() / 10000, which on Windows is the same base as
    QueryInterruptTime() (100 ns since boot). start_frame must be in that
    epoch, otherwise usbaudio.sys computes the age of a completion as the
    machine uptime and resets the audio pipe.
    """
    try:
        k32 = ctypes.WinDLL("kernelbase.dll")
        qit = k32.QueryInterruptTime
        qit.argtypes = [ctypes.POINTER(ctypes.c_ulonglong)]
        qit.restype = None
        v = ctypes.c_ulonglong(0)

        def now_ms():
            qit(ctypes.byref(v))
            return (v.value // 10000) & 0xFFFFFFFF
        return now_ms
    except Exception:
        # Fallback: monotonic since proxy start, aligned to "now" anyway.
        t0 = time.monotonic()

        def now_ms():
            return int((time.monotonic() - t0) * 1000.0) + 0x10000000
        return now_ms


def _enable_1ms_timer():
    """Raise the Windows timer resolution to 1 ms for this process.

    The default 15.6 ms tick makes Condition.wait() overshoot every short
    pacing wait, delivering synthetic completions in 15 ms clumps and
    costing ~12% of the audio throughput.
    """
    try:
        winmm = ctypes.WinDLL("winmm")
        winmm.timeBeginPeriod(1)
        return True
    except Exception:
        return False


pc_ms = _load_pc_clock()


class Stats:
    def __init__(self):
        self.lock = threading.Lock()
        self.iso_out = 0          # iso OUT URBs answered locally + forwarded
        self.iso_out_bytes = 0
        self.iso_out_done = 0     # synthetic RET_SUBMITs emitted to the client
        self.pace_clamped = 0     # burst dues compressed to stay on time
        self.pace_anchor = 0      # schedule restarted after falling behind
        self.iso_pkts = 0         # packets (audio ms) across iso OUT URBs
        self.clear_halt = 0       # CLEAR_FEATURE(ENDPOINT_HALT) eaten locally
        self.ret_dropped = 0      # late server RETs swallowed
        self.ret_forwarded = 0
        self.cmd_forwarded = 0
        self.iso_gaps_ms = collections.deque(maxlen=64)
        self.ep_counts = collections.Counter()   # direction:ep -> SUBMIT count
        self.ctl_setups = collections.Counter()  # control setup heads -> count

    def bump(self, name, n=1):
        with self.lock:
            setattr(self, name, getattr(self, name) + n)

    def note_submit(self, direction, ep, frame):
        key = f"{direction}:{ep:#04x}"
        with self.lock:
            self.ep_counts[key] += 1
            if ep == 0:
                t, r, v, i = struct.unpack_from(">BBHH", frame, 40)
                self.ctl_setups[f"{t:02x}/{r:02x}/v{v:04x}/i{i}"] += 1

    def dump(self):
        with self.lock:
            gaps = list(self.iso_gaps_ms)
            gtxt = ""
            if gaps:
                gaps.sort()
                gtxt = (f" gap_med={gaps[len(gaps)//2]:.2f}ms"
                        f" gap_p90={gaps[int(len(gaps)*0.9)]:.2f}ms")
            eps = ",".join(f"{k}={v}" for k, v in self.ep_counts.most_common(6))
            ctls = ",".join(f"{k}:{v}" for k, v in self.ctl_setups.most_common(4))
            return (f"iso_out={self.iso_out} ({self.iso_out_bytes} B) "
                    f"iso_done={self.iso_out_done} iso_pkts={self.iso_pkts} "
                    f"clamped={self.pace_clamped} anchor={self.pace_anchor} "
                    f"clear_halt={self.clear_halt} ret_dropped={self.ret_dropped} "
                    f"ret_fwd={self.ret_forwarded} cmd_fwd={self.cmd_forwarded}{gtxt} "
                    f"eps=[{eps}] ctls=[{ctls}]")


def recv_into(sock, buf, n):
    """Read until buf has at least n bytes on top of what it already holds."""
    while len(buf) < n:
        d = sock.recv(65536)
        if not d:
            return False
        buf += d
    return True


def relay_op_phase(client, up, stats, session):
    """Relay the 8-byte op handshake until an IMPORT succeeds.

    Returns True when the connection has switched to the URB phase.
    """
    trace = session.get("trace")
    cbuf = bytearray()
    while True:
        if not recv_into(client, cbuf, 8):
            return False
        ver, code, status = struct.unpack_from(">HHI", cbuf, 0)
        if trace:
            print(f"op req code={code:#x} ver={ver:#x}", flush=True)
        if code == OP_REQ_IMPORT:
            if not recv_into(client, cbuf, 8 + 32):
                return False
            req = bytes(cbuf[:40]); del cbuf[:40]
            up.sendall(req)
            sbuf = bytearray()
            if not recv_into(up, sbuf, 8):
                return False
            rver, rcode, rst = struct.unpack_from(">HHI", sbuf, 0)
            if trace:
                print(f"op rep code={rcode:#x} status={rst}", flush=True)
            if rcode != OP_REP_IMPORT:
                return False
            if not recv_into(up, sbuf, 8 + 312):
                return False
            rep = bytes(sbuf[:320]); del sbuf[:320]
            # Any bytes the server sent after the op reply belong to the URB phase.
            if sbuf:
                session["pending_prefix"] = bytes(sbuf)
            client.sendall(rep)
            return True
        elif code == OP_REQ_DEVLIST:
            req = bytes(cbuf[:8]); del cbuf[:8]
            up.sendall(req)
            # Read the reply: 8 header + 4 count, then devices.
            sbuf = bytearray()
            if not recv_into(up, sbuf, 12):
                return False
            _v, rcode, _st = struct.unpack_from(">HHI", sbuf, 0)
            if rcode != OP_REP_DEVLIST:
                return False
            (ndev,) = struct.unpack_from(">I", sbuf, 8)
            pos = 12
            for _ in range(ndev):
                if not recv_into(up, sbuf, pos + 312):
                    return False
                nif = sbuf[pos + 311]
                pos += 312 + 4 * nif
                if not recv_into(up, sbuf, pos):
                    return False
            client.sendall(bytes(sbuf[:pos]))
            del sbuf[:pos]
            # Continue: more op requests may follow on this connection.
        else:
            # Unknown op code: relay 8 bytes and give up on protocol logic.
            return False


def _fake_ret_iso_out(frame, npkt, total, seq, devid, direction, ep):
    """Build a RET_SUBMIT for an isochronous OUT URB.

    Wire layout on both directions: 48-byte header, the IN payload when there
    is one (none for OUT), then number_of_packets 16-byte descriptors. In the
    SUBMIT frame the OUT payload sits before the descriptors; in the reply it
    does not, so read them from `48 + total` and write them from `48`."""
    hdr = struct.pack(
        ">IIIIIIIIII",
        RET_SUBMIT, seq, devid, direction, ep,
        0,                 # status
        total,             # actual_length
        pc_ms(),           # start_frame (epoch of QueryBusTime)
        npkt,              # number_of_packets
        0,                 # error_count
    ) + b"\x00" * 8
    out = bytearray(hdr)
    desc_base = HDR_SIZE + total  # SUBMIT: OUT payload precedes descriptors
    for i in range(npkt):
        off, length, _al, _st = struct.unpack_from(">IIII", frame, desc_base + ISO_DESC_SIZE * i)
        # For OUT the driver only uses Status from these, but mirror the request.
        out += struct.pack(">IIII", off, length, length, 0)
    return bytes(out)


def _client_send(session, data):
    """Serialise writes to the client socket (pacer, replies and acks)."""
    try:
        with session["send_lock"]:
            session["client"].sendall(data)
        return True
    except OSError:
        session["stop"] = True
        return False


class IsoOutPacer:
    """Emit the synthetic RET_SUBMIT for forwarded isochronous OUT URBs at
    the controller's real playback cadence.

    usbaudio.sys paces its next OUT URB off the previous URB's completion;
    answering instantly lets it run its submission loop flat out (~900
    URB/s observed) instead of the nominal 200 URB/s, which just floods the
    server. Here each URB is completed one packet-time (1 ms) after the
    previous completion, anchored to the local monotonic clock and completely
    independent of the network round trip. The forwarded copy goes to the
    server at full speed and is played there with the cushion.
    """

    PACKET_NS = 1_000_000
    MAX_SCHEDULE_NS = 200_000_000   # cap catch-up after a client stall
    # How far ahead of wall time the anchored schedule may run: one URB plus
    # this slack. A catch-up burst that would push past it re-anchors here.
    SLACK_NS = 2_000_000
    STALL_NS = 30_000_000
    REANCHOR_GAP_NS = 150_000

    def __init__(self, session, stats):
        self.session = session
        self.stats = stats
        self.lock = threading.Lock()
        self.cv = threading.Condition(self.lock)
        self.queue = collections.deque()
        self.next_due = 0
        self.last_send_ns = 0
        self.last_frame = None    # start_frame of the most recent iso OUT URB
        self.last_npkt = 0
        self.last_add_s = 0.0
        self.running = True
        self.thread = threading.Thread(target=self._run, daemon=True)
        self.thread.start()

    def add(self, fake, npkt):
        dur = max(1, npkt) * self.PACKET_NS
        self.stats.bump("iso_pkts", npkt)
        self.last_frame = struct.unpack_from(">I", fake, 28)[0]
        self.last_npkt = npkt
        self.last_add_s = time.monotonic()
        now = time.monotonic_ns()
        _ring(self.session, now, "A", self.last_frame, npkt)
        with self.cv:
            if not self.running:
                return
            if self.last_send_ns:
                with self.stats.lock:
                    self.stats.iso_gaps_ms.append((now - self.last_send_ns) / 1e6)
            # Anchored cadence: each completion is due exactly `dur` after the
            # previous one. Never derive the deadline from "now": that lets a
            # slow client cycle (completion -> reset -> submit) lock the
            # stream into permanently late completions and frame skips. With
            # an anchored schedule the pacer's own wake-up overshoot cancels
            # against the client's turnaround, so the completion consistently
            # lands just before the frame boundary.
            if not self.next_due or now - self.next_due > self.STALL_NS:
                self.next_due = now
            due = self.next_due + dur
            if due < now:
                # Schedule fell behind wall time (real stall): restart here.
                self.stats.bump("pace_anchor")
                due = now + dur
            elif due > now + dur + self.SLACK_NS:
                # A burst of URBs (usbaudio catching up after a reset) must
                # not push completions far into the future: re-anchor at this
                # arrival instead of queueing the whole burst.
                self.stats.bump("pace_clamped")
                last = self.queue[-1][0] if self.queue else 0
                due = max(now + dur, last + self.REANCHOR_GAP_NS)
            self.next_due = due
            _ring(self.session, now, "D", 0, int((due - now) // 1000))
            self.queue.append((due, fake))
            self.cv.notify_all()

    def close(self):
        with self.cv:
            self.running = False
            self.queue.clear()
            self.cv.notify_all()

    def _run(self):
        while True:
            with self.cv:
                while True:
                    if not self.running:
                        return
                    if not self.queue:
                        self.cv.wait()
                        continue
                    due, fake = self.queue[0]
                    wait = due - time.monotonic_ns()
                    if wait > 0:
                        self.cv.wait(wait / 1e9)
                        continue
                    self.queue.popleft()
                    break
            fake = self._patch_start_frame(fake)
            if not _client_send(self.session, fake):
                return
            self.last_send_ns = time.monotonic_ns()
            _ring(self.session, self.last_send_ns, "S",
                  struct.unpack_from(">I", fake, 4)[0],
                  (int((self.last_send_ns - due) // 1000)) if isinstance(due, int) else 0)
            self.stats.bump("iso_out_done")

    def _patch_start_frame(self, fake):
        """Rewrite start_frame so the completion looks on time at the client.

        usbaudio computes latency = QueryBusTime() - URB.StartFrame. With
        StartFrame = now the completion we deliver before the URB's last
        frame is seen as early/invalid and triggers a pipe reset. Place
        StartFrame `npkt` ms in the past so StartFrame + npkt == now.
        """
        npkt = struct.unpack_from(">I", fake, 32)[0]
        sf = (pc_ms() - max(1, npkt)) & 0xFFFFFFFF
        b = bytearray(fake)
        struct.pack_into(">I", b, 28, sf)
        return bytes(b)


def _is_clear_halt(setup):
    # bmRequestType=0x02 (host->device, standard, endpoint), bRequest=0x01
    # (CLEAR_FEATURE), wValue=0x0000 (ENDPOINT_HALT), wLength=0.
    return (setup[0] == 0x02 and setup[1] == 0x01 and
            setup[2] == 0x00 and setup[3] == 0x00 and
            setup[6] == 0x00 and setup[7] == 0x00)


def _trace(session, msg):
    if session.get("trace") and session.get("trace_n", 0) < 60:
        session["trace_n"] = session.get("trace_n", 0) + 1
        print("  " + msg, flush=True)


def _ring(session, t_ns, kind, a=0, b=0):
    """Record one iso OUT event for the event-level diagnostic dump."""
    r = session.get("ring")
    if r is None:
        r = collections.deque(maxlen=160)
        session["ring"] = r
    r.append((t_ns, kind, a, b))


def _ring_dump(session, limit=22):
    r = list(session.get("ring") or [])
    if not r:
        return ""
    t0 = r[-1][0]
    parts = []
    for t, k, a, b in r[-limit:]:
        if k == "A":
            parts.append(f"A{(t - t0) / 1e6:+.1f}({a & 0xFFFF},n{b})")
        elif k == "S":
            parts.append(f"S{(t - t0) / 1e6:+.1f}[{b:+d}us]")
        elif k == "D":
            parts.append(f"D[{b:+d}us]")
        else:
            parts.append(f"{k}{(t - t0) / 1e6:+.1f}")
    return " ".join(parts)


def client_to_server(client, up, faked, stats, session, pacer):
    """Consume frames from the client, fake-ack what can be acked locally and
    forward the rest."""
    buf = bytearray()
    while not session["stop"]:
        try:
            d = client.recv(65536)
        except OSError:
            break
        if not d:
            break
        buf += d
        while True:
            if len(buf) < HDR_SIZE:
                break
            cmd, seq, devid, direction, ep = struct.unpack_from(">IIIII", buf, 0)
            if cmd == CMD_SUBMIT:
                _flags, tlen, _start, npkt, _err = struct.unpack_from(">IIIII", buf, 20)
                iso = npkt if 0 < npkt <= 1024 else 0
                payload = tlen if direction == DIR_OUT else 0
                need = HDR_SIZE + payload + ISO_DESC_SIZE * iso
                if len(buf) < need:
                    break
                frame = bytes(buf[:need]); del buf[:need]

                if ep != 0 and direction == DIR_OUT and iso:
                    # Isochronous OUT: forwarded to the server, completed on
                    # the client at the controller's playback cadence.
                    _trace(session, f"C isoOUT seq={seq} len={tlen} npkt={npkt} ep={ep:#x} -> fake RET")
                    if session.get("trace") and session.get("iso_trace_n", 0) < 24:
                        session["iso_trace_n"] = session.get("iso_trace_n", 0) + 1
                        print(f"    isoOUT t={time.monotonic():.4f} seq={seq} npkt={npkt}", flush=True)
                    fake = _fake_ret_iso_out(frame, iso, tlen, seq, devid, direction, ep)
                    if session.get("trace") and session.get("iso_trace_n", 0) <= 3:
                        print(f"    fakeRET len={len(fake)} hdr={fake[:48].hex()} "
                              f"desc0={fake[48:64].hex()}", flush=True)
                    with session["faked_lock"]:
                        faked[seq] = time.monotonic()
                    stats.bump("iso_out")
                    stats.bump("iso_out_bytes", tlen)
                    pacer.add(fake, iso)
                    try:
                        up.sendall(frame)
                    except OSError:
                        session["stop"] = True
                        break
                elif ep == 0 and direction == DIR_OUT and _is_clear_halt(frame[40:48]):
                    # usbaudio's per-URB pipe reset: answer success locally.
                    _trace(session, f"C clear_halt seq={seq} -> local OK")
                    _ring(session, time.monotonic_ns(), "H")
                    if session.get("trace"):
                        n = session.get("clearhalt_trace_n", 0) + 1
                        session["clearhalt_trace_n"] = n
                    else:
                        n = 0
                    if session.get("trace") and (n <= 24 or (n % 80) == 1):
                        now_s = time.monotonic()
                        try:
                            qlen = len(pacer.queue)
                        except Exception:
                            qlen = -1
                        print(f"    clearHALT t={now_s:.4f} pc_ms={pc_ms()} "
                              f"since_iso_ms={(now_s - pacer.last_add_s) * 1000:.2f} "
                              f"last_frame={pacer.last_frame} last_npkt={pacer.last_npkt} "
                              f"qlen={qlen} since_send_ms={(now_s - pacer.last_send_ns / 1e9) * 1000:.2f}",
                              flush=True)
                        if n <= 6 or (n % 80) == 1:
                            print("      ring: " + _ring_dump(session), flush=True)
                    hdr = struct.pack(
                        ">IIIIIIIIII",
                        RET_SUBMIT, seq, devid, direction, ep, 0, 0, pc_ms(), 0, 0,
                    ) + b"\x00" * 8
                    if not _client_send(session, hdr):
                        break
                    stats.bump("clear_halt")
                else:
                    _trace(session, f"C fwd seq={seq} ep={ep:#x} dir={direction} len={tlen} npkt={npkt}")
                    stats.note_submit(direction, ep, frame)
                    try:
                        up.sendall(frame)
                    except OSError:
                        session["stop"] = True
                        break
                    stats.bump("cmd_forwarded")
            elif cmd == CMD_UNLINK:
                if len(buf) < HDR_SIZE:
                    break
                frame = bytes(buf[:HDR_SIZE]); del buf[:HDR_SIZE]
                _trace(session, f"C UNLINK seq={seq}")
                try:
                    up.sendall(frame)
                except OSError:
                    session["stop"] = True
                    break
            else:
                session["stop"] = True
                break
    session["stop"] = True


def server_to_client(client, up, faked, stats, session):
    buf = bytearray()
    prefix = session.get("pending_prefix", b"")
    if prefix:
        buf += prefix
    trace = session.get("trace")
    while not session["stop"]:
        # process complete frames already buffered first
        while True:
            if len(buf) < HDR_SIZE:
                break
            cmd, seq, devid, direction, ep = struct.unpack_from(">IIIII", buf, 0)
            if cmd == RET_SUBMIT:
                status, alen, _start, npkt, _err = struct.unpack_from(">IIIII", buf, 20)
                iso = npkt if 0 < npkt <= 1024 else 0
                payload = alen if direction == DIR_IN else 0
                need = HDR_SIZE + payload + ISO_DESC_SIZE * iso
                if len(buf) < need:
                    break
                frame = bytes(buf[:need]); del buf[:need]
                with session["faked_lock"]:
                    was_faked = faked.pop(seq, None) is not None
                if was_faked:
                    stats.bump("ret_dropped")
                else:
                    _trace(session, f"S fwd RET seq={seq} ep={ep:#x} dir={direction} st={status} act={alen} npkt={npkt}")
                    if not _client_send(session, frame):
                        return
                    stats.bump("ret_forwarded")
            elif cmd == RET_UNLINK:
                if len(buf) < HDR_SIZE:
                    break
                frame = bytes(buf[:HDR_SIZE]); del buf[:HDR_SIZE]
                if not _client_send(session, frame):
                    return
                stats.bump("ret_forwarded")
            else:
                session["stop"] = True
                return
        try:
            d = up.recv(65536)
        except OSError:
            break
        if not d:
            break
        buf += d
    session["stop"] = True


def handle_connection(client, target, stats, verbose):
    client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    try:
        up = socket.create_connection(target, timeout=5)
    except OSError as e:
        if verbose:
            print(f"connect {target} failed: {e}", flush=True)
        client.close()
        return
    up.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    up.settimeout(None)

    session = {"stop": False, "faked_lock": threading.Lock(),
               "send_lock": threading.Lock(), "client": client,
               "trace": verbose, "pending_prefix": b""}
    try:
        if not relay_op_phase(client, up, stats, session):
            return
    except OSError:
        return

    faked = {}
    pacer = IsoOutPacer(session, stats)
    t1 = threading.Thread(target=client_to_server,
                          args=(client, up, faked, stats, session, pacer), daemon=True)
    t2 = threading.Thread(target=server_to_client,
                          args=(client, up, faked, stats, session), daemon=True)
    t1.start(); t2.start()
    t1.join(); t2.join()
    session["stop"] = True
    pacer.close()
    for s in (client, up):
        try:
            s.close()
        except OSError:
            pass
    if verbose:
        print("session closed: " + stats.dump(), flush=True)


def serve(listen="127.0.0.1:3240", target="192.168.1.103:3240", verbose=False,
          status_interval=5.0, stop_event=None, ready_event=None):
    """Run the shim until stop_event is set (or forever when it is None).

    Both the command-line entry point and the GUI call this: the GUI runs it
    in a daemon thread so the user never has to start a separate console.
    Raises OSError if the listen address cannot be bound.
    """
    _enable_1ms_timer()

    lh, lp = listen.rsplit(":", 1)
    th, tp = target.rsplit(":", 1)
    target_addr = (th, int(tp))

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        srv.bind((lh, int(lp)))
    except OSError:
        srv.close()
        raise
    srv.listen(4)
    srv.settimeout(0.5)
    print(f"listening on {listen} -> {target}", flush=True)
    if ready_event is not None:
        ready_event.set()

    stats = Stats()

    def status_loop():
        last = None
        while stop_event is None or not stop_event.is_set():
            time.sleep(min(status_interval, 0.5) if stop_event is not None else status_interval)
            cur = stats.dump()
            if cur != last:
                print(f"[{time.strftime('%H:%M:%S')}] {cur}", flush=True)
                last = cur

    threading.Thread(target=status_loop, daemon=True).start()

    try:
        while stop_event is None or not stop_event.is_set():
            try:
                client, addr = srv.accept()
            except socket.timeout:
                continue
            except KeyboardInterrupt:
                break
            except OSError:
                break
            if verbose:
                print(f"client {addr}", flush=True)
            threading.Thread(target=handle_connection,
                             args=(client, target_addr, stats, verbose), daemon=True).start()
    finally:
        srv.close()


def main():
    ap = argparse.ArgumentParser(description="Low-latency USB/IP shim for usbip-win2")
    ap.add_argument("--listen", default="127.0.0.1:3240")
    ap.add_argument("--target", default="192.168.1.103:3240")
    ap.add_argument("--verbose", action="store_true")
    ap.add_argument("--status-interval", type=float, default=5.0)
    args = ap.parse_args()
    try:
        serve(args.listen, args.target, args.verbose, args.status_interval)
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
