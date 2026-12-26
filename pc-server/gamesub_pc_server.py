"""GameSub-TV PC Offload Server — runs full-power Veyra 4-library recognition on PC.

Streams 48 kHz int16 stereo HDMI PCM from the Redmi monitor over LAN TCP (or USB
adb reverse) and pushes HUD JSON snapshots back in real time. Supports UDP LAN
auto-discovery so the TV monitor finds the PC automatically with zero IP typing.
"""

from __future__ import annotations

import argparse
from dataclasses import replace
import json
import os
from pathlib import Path
import select
import socket
import struct
import sys
import threading
import time
import traceback


TCP_PORT_DEFAULT = 37890
UDP_DISCOVERY_PORT = 37891
DISCOVER_MAGIC = b'GAMESUB_DISCOVER_V1'
HEADER_FMT = '!4sBBHIq'  # magic(4), type(1), flags(1), reserved(2), length(4), ts_us(8) = 20 bytes
HEADER_SIZE = struct.calcsize(HEADER_FMT)
FRAME_MAGIC = b'GSP1'

MSG_CONFIG = 1
MSG_PCM = 2
MSG_GAP = 3
MSG_PING = 4


def _default_paths():
    repo = Path(__file__).resolve().parents[1]
    e_data = repo.parent / 'GameSub-TV-Data'
    local_app = e_data if e_data.is_dir() else (Path(os.environ.get('LOCALAPPDATA', str(Path.home()))) / 'GameSub-TV')
    staged_py = repo / 'prototype' / 'full' / 'build' / 'generated' / 'upstream' / 'python'
    deps_dir = local_app / 'veyra-db' / 'verification' / 'full-test-deps'
    db_root = local_app / 'veyra-db' / 'staged-2026.12.7' / 'GameSub'
    # Prefer compiled fast native DLL in pc-server/ or local toolchain
    native_candidates = [
        repo / 'pc-server' / 'native',
        local_app / 'pc-native',
    ]
    return repo, local_app, staged_py, deps_dir, db_root, native_candidates


def _ensure_native_dll(repo: Path, target_dir: Path) -> Path:
    """Locate or build gamesub_compat.dll for Windows x64 full-speed C++20 engines."""
    target_dir.mkdir(parents=True, exist_ok=True)
    dll_path = target_dir / 'gamesub_compat.dll'
    if dll_path.is_file():
        return target_dir
    # Try compiling with MinGW g++ if available (set MINGW_GXX env var or put g++ in PATH)
    gxx_candidates = [Path('g++')]
    if os.environ.get('MINGW_GXX'):
        gxx_candidates.insert(0, Path(os.environ['MINGW_GXX']))
    native_src = repo / 'prototype' / 'full' / 'native'
    peak_src = repo / 'upstream' / 'Veyra-LocalizationPlus' / 'scripts' / 'gamesub' / 'native' / 'compat' / 'peak_loops.cpp'
    for gxx in gxx_candidates:
        if gxx.name == 'g++' or gxx.is_file():
            import subprocess
            try:
                print(f'[PC Server] Compiling native acceleration DLL -> {dll_path} ...', flush=True)
                subprocess.run([
                    str(gxx), '-std=c++2a', '-O3', '-shared', '-static',
                    '-o', str(dll_path),
                    str(native_src / 'compat_fast.cpp'),
                    str(native_src / 'npc_votes_fast.cpp'),
                    str(native_src / 'gs_dsp.cpp'),
                    str(peak_src),
                ], check=True)
                print('[PC Server] Native DLL compiled successfully.', flush=True)
                return target_dir
            except Exception as exc:
                print(f'[PC Server] g++ build skipped ({exc})', flush=True)
    raise RuntimeError(f'Missing native library {dll_path}; please compile gamesub_compat.dll first.')


def _create_full_power_session(db_root: Path, native_dir: Path, capture_gain: float):
    """Create a full desktop-power Veyra 4-library Session (zero throttling on PC!)."""
    from android_gamesub import configure, _cue, _song
    configure(str(native_dir))
    import numpy as np
    from android_native_dsp import StreamingResampler48kTo11025
    from gamesub.compat_group import LegacyPoliceProvider
    from gamesub.multi import MultiEngine
    from gamesub.native_compat import _load_library
    from gamesub.resources import capture_config, load_resources
    from gamesub.veyra_worker import _Stream, _clock_us, FrameType
    from collections import Counter

    if _load_library() is None:
        raise RuntimeError('Native gamesub_compat.dll failed to load')

    resources = load_resources(db_root / 'resources.json', 'zh-Hans')
    # On PC, keep FULL desktop quality on ALL 4 libraries (music 0.5s+ov140, radio 0.5s,
    # npc 0.25s+completion, police primary+rescue+SequenceChannel — zero compromises!).
    class PcSession:
        def __init__(self):
            self.np = np
            self.clock = _clock_us
            self.FrameType = FrameType
            self.capture_gain = float(capture_gain)
            self.resampler = StreamingResampler48kTo11025(channels=2)
            self.epoch = 1
            self.generation = 0
            self.cursor = 0
            self.channels, self.music, self.status = [], None, None
            self.changed = True
            self.last_ui = 0
            self.last_publish = 0
            self.pcm_resets = Counter()
            self.last_pcm_reset = None
            self.dialogue_events = Counter()
            self.active_dialogue = set()
            self.clock_offset_us = None  # maps client_ts_us -> pc_clock_us

            provider = LegacyPoliceProvider(resources)
            for lane in (provider, provider.rescue_provider):
                lane.pcm_floor = 2.0 * self.capture_gain / 32768
            self.engine = MultiEngine(resources, npc_mode='completion', candidate_provider=provider)
            started = self.clock()
            for lane in (provider, provider.rescue_provider):
                lane.preload()
            self.police_preload_ms = round((self.clock() - started) / 1000, 1)
            self.engine.set_npc_mode('completion', 1)
            for ch in self.engine.channels:
                if ch.resource.id == 'npc':
                    ch.npc_cadence = 0.25
            cfg = capture_config(resources)
            self.stream = _Stream(cfg, stack_police=True, emit=self.emit, max_ingress_age_us=2_000_000)
            self.stream._accept(FrameType.CONFIG, self.epoch, 0, json.dumps(dict(
                protocol=2, sample_rate=11025, channels=2, channel_mask=3, sample_format='f32le',
                npc_mode='completion', npc_mode_revision=1, media_stereo_filter=True)).encode())

        def wait_ready(self, timeout_s=60.0):
            deadline = time.monotonic() + timeout_s
            while time.monotonic() < deadline:
                self.tick()
                if all(ch.ready.is_set() for ch in self.engine.channels):
                    return
                time.sleep(0.05)
            raise TimeoutError('Timed out waiting for Veyra 4 libraries to load on PC')

        def reset_client_stream(self, capture_gain=12.0, media_stereo_filter=True):
            self.capture_gain = float(capture_gain)
            self.stream.media_stereo_filter = bool(media_stereo_filter)
            for lane in (self.engine.provider, getattr(self.engine.provider, 'rescue_provider', None)):
                if lane is not None:
                    lane.pcm_floor = 2.0 * self.capture_gain / 32768
            self.resampler.reset()
            self.clock_offset_us = None
            self.channels, self.music, self.status = [], None, None
            self.changed = True
            self.active_dialogue.clear()
            self.stream._accept(self.FrameType.GAP, self.epoch, self.clock(), b'')
            self.engine.reset()
            self.generation, self.cursor = self.stream.generation, 0

        def emit(self, event, **values):
            if event == 'caption':
                rows = values.get('channels')
                if rows is None:
                    rows = [dict(values, source_text=values['source'], translated_text=values['translation'])] \
                        if values.get('source') or values.get('translation') else []
                self.channels = [_cue(row) for row in rows]
                dialogue = {(c['source'], c['presentationId'] or c['audioId']) for c in self.channels
                            if c['source'] in ('police', 'npc') and (c['translation'] or c['original'])}
                self.dialogue_events.update(source for source, _ in dialogue - self.active_dialogue)
                self.active_dialogue = dialogue
            elif event == 'music':
                self.music = _song(values['music'])
            elif event == 'police':
                self.status = values['status']
            else:
                return
            self.changed = True

        def push_pcm(self, raw: bytes, client_end_us: int, discontinuity: bool):
            if len(raw) % 4:
                return
            now_us = self.clock()
            if discontinuity or self.clock_offset_us is None:
                self.clock_offset_us = now_us - client_end_us
            mapped_end_us = client_end_us + self.clock_offset_us
            # Gently prevent drift if network jitter shifted initial anchor
            drift = now_us - mapped_end_us
            if abs(drift) > 400_000:
                self.clock_offset_us = now_us - client_end_us
                mapped_end_us = now_us

            samples = self.np.frombuffer(raw, dtype='<i2').reshape(-1, 2).astype(self.np.float32)
            samples *= self.capture_gain / 32768.0
            if discontinuity:
                self.resampler.reset()
                self.stream._accept(self.FrameType.GAP, self.epoch, mapped_end_us, b'')
                self.pcm_resets['queue_drop'] += 1
            out_11k, rem_48k = self.resampler.process(samples)
            if not len(out_11k):
                return
            out_end_us = mapped_end_us - rem_48k * 1_000_000 // 48000
            start_us = out_end_us - len(out_11k) * 1_000_000 // 11025
            gen = self.stream.generation
            self.stream._receive_audio(self.epoch, start_us, out_11k)
            if gen != self.stream.generation:
                self.pcm_resets['stream_reset'] += 1

        def tick(self):
            now_us = self.clock()
            if self.generation != self.stream.generation:
                self.engine.reset()
                self.generation, self.cursor = self.stream.generation, 0
            window = self.stream.window(now_us, self.cursor)
            if window:
                parts, end_us, self.cursor, segment = window
                self.engine.submit(self.np.concatenate(parts[::-1]), 11025, end_us / 1e6, 3,
                                   sample_end=self.cursor, pcm_segment=segment)
            if now_us - self.last_publish >= 40_000:
                self.stream.publish(self.engine, now_us)
                self.last_publish = now_us
            if not self.changed and (self.status is None or now_us - self.last_ui < 250_000):
                return None
            self.changed, self.last_ui = False, now_us
            return json.dumps(dict(caption=dict(channels=self.channels), music=self.music,
                                   policeStatus=self.status, timeSeconds=now_us / 1e6),
                              ensure_ascii=False, allow_nan=False, separators=(',', ':'))

        def diagnostics_summary(self):
            ch = {}
            for c in self.engine.channels:
                with c.cv:
                    d = c.published
                    ch[c.resource.id] = dict(
                        p=c.processed_windows, r=getattr(c, 'replaced_windows', 0),
                        ms=round(getattr(d, 'work_ms', 0.) or 0., 1),
                        st=getattr(getattr(d, 'line', None), 'state', ''))
            pd = {}
            for name, w in (('primary', self.engine.discovery), ('rescue', self.engine.rescue_discovery)):
                if w is not None:
                    last = w.provider.last_diagnostics
                    pd[name] = dict(p=w.processed, r=w.replaced, ms=round(last.get('work_ms', 0.), 1))
            return dict(ch=ch, pd=pd, ev=dict(self.dialogue_events), resets=dict(self.pcm_resets))

        def close(self):
            try:
                self.resampler.close()
            finally:
                self.engine.close()

    return PcSession()


def _recv_exact(sock: socket.socket, n: int) -> bytes | None:
    buf = bytearray(n)
    view = memoryview(buf)
    got = 0
    while got < n:
        chunk = sock.recv(n - got)
        if not chunk:
            return None
        view[got:got + len(chunk)] = chunk
        got += len(chunk)
    return bytes(buf)


def _send_json_packet(sock: socket.socket, payload_text: str):
    data = payload_text.encode('utf-8')
    sock.sendall(struct.pack('!I', len(data)) + data)


def _discovery_loop(tcp_port: int, stop_event: threading.Event, ready_flag: threading.Event):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(('', UDP_DISCOVERY_PORT))
    sock.settimeout(1.0)
    hostname = socket.gethostname()
    print(f'[PC Server] UDP auto-discovery listening on port {UDP_DISCOVERY_PORT} (host={hostname})', flush=True)
    while not stop_event.is_set():
        try:
            data, addr = sock.recvfrom(512)
        except socket.timeout:
            continue
        except OSError:
            break
        if data.startswith(DISCOVER_MAGIC):
            reply = json.dumps(dict(
                service='gamesub-tv-pc',
                version=1,
                host=hostname,
                port=tcp_port,
                ready=ready_flag.is_set(),
            ), ensure_ascii=False).encode('utf-8')
            try:
                sock.sendto(reply, addr)
            except OSError:
                pass
    sock.close()


def _handle_client(conn: socket.socket, addr, session, session_lock: threading.Lock):
    conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    conn.settimeout(5.0)
    try:
        _send_json_packet(conn, json.dumps(dict(serverStatus='PC 算力协同中 · 满血四库'), ensure_ascii=False))
    except OSError:
        try:
            conn.close()
        except OSError:
            pass
        return

    # Quick probe check: if client disconnects cleanly within 150ms without sending a frame, skip resetting stream
    ready_init, _, _ = select.select([conn], [], [], 0.15)
    if ready_init:
        first_hdr = _recv_exact(conn, HEADER_SIZE)
        if first_hdr is None:
            try:
                conn.close()
            except OSError:
                pass
            return
    else:
        first_hdr = None

    print(f'[PC Server] Client connected: {addr[0]}:{addr[1]}', flush=True)
    with session_lock:
        session.reset_client_stream(capture_gain=12.0)
        last_diag = time.monotonic()
        pending_hdr = first_hdr
        try:
            while True:
                if pending_hdr is not None:
                    hdr = pending_hdr
                    pending_hdr = None
                else:
                    # Drain any ready frames without blocking the 25ms tick loop
                    ready_r, _, _ = select.select([conn], [], [], 0.025)
                    if ready_r:
                        hdr = _recv_exact(conn, HEADER_SIZE)
                        if hdr is None:
                            break
                    else:
                        hdr = None
                if hdr is not None:
                    magic, mtype, flags, _, length, ts_us = struct.unpack(HEADER_FMT, hdr)
                    if magic != FRAME_MAGIC or length > 2_000_000:
                        print(f'[PC Server] Invalid frame header from {addr}', flush=True)
                        break
                    payload = _recv_exact(conn, length) if length else b''
                    if payload is None:
                        break
                    if mtype == MSG_CONFIG:
                        cfg = json.loads(payload.decode('utf-8'))
                        gain = float(cfg.get('inputGain', 12.0))
                        filter_stereo = bool(cfg.get('mediaStereoFilter', True))
                        session.reset_client_stream(capture_gain=gain, media_stereo_filter=filter_stereo)
                        print(f'[PC Server] Configured client stream: gain={gain}, mediaStereoFilter={filter_stereo}', flush=True)
                    elif mtype == MSG_PCM:
                        session.push_pcm(payload, ts_us, bool(flags & 1))
                    elif mtype == MSG_GAP:
                        session.reset_client_stream(capture_gain=session.capture_gain,
                                                    media_stereo_filter=session.stream.media_stereo_filter)
                out = session.tick()
                if out is not None:
                    _send_json_packet(conn, out)
                now = time.monotonic()
                if now - last_diag >= 10.0:
                    print(f'[PC Server] diag {json.dumps(session.diagnostics_summary(), ensure_ascii=False)}', flush=True)
                    last_diag = now
        except (ConnectionError, OSError) as exc:
            print(f'[PC Server] Client disconnected ({addr[0]}): {exc}', flush=True)
        except Exception:
            traceback.print_exc()
        finally:
            try:
                conn.close()
            except OSError:
                pass


def main():
    repo, local_app, staged_py, deps_dir, default_db, native_candidates = _default_paths()
    if sys.stdout is None or sys.stderr is None:
        local_app.mkdir(parents=True, exist_ok=True)
        log_file = open(local_app / 'pc-server.log', 'a', encoding='utf-8', buffering=1)
        if sys.stdout is None:
            sys.stdout = log_file
        if sys.stderr is None:
            sys.stderr = log_file
    parser = argparse.ArgumentParser(description='GameSub-TV PC Offload Server')
    parser.add_argument('--db', type=Path, default=default_db, help='Path to Veyra GameSub resource root')
    parser.add_argument('--port', type=int, default=TCP_PORT_DEFAULT, help='TCP listen port')
    args = parser.parse_args()

    # Bind TCP port upfront to guarantee single-instance cleanly
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        server.bind(('0.0.0.0', args.port))
    except OSError as exc:
        print(f'[PC Server] Port {args.port} already in use ({exc}); exiting duplicate instance.', flush=True)
        return
    server.listen(2)
    server.settimeout(1.0)

    if not staged_py.is_dir():
        server.close()
        raise RuntimeError(f'Staged Python directory not found: {staged_py}. Run prototype/full/prepare.py first.')
    sys.path.insert(0, str(staged_py))
    if deps_dir.is_dir():
        sys.path.insert(0, str(deps_dir))

    native_dir = _ensure_native_dll(repo, native_candidates[0])
    print(f'[PC Server] Loading Veyra 4 libraries from {args.db} ...', flush=True)

    stop_event = threading.Event()
    ready_flag = threading.Event()
    disc_thread = threading.Thread(target=_discovery_loop, args=(args.port, stop_event, ready_flag), daemon=True)
    disc_thread.start()

    session = _create_full_power_session(args.db, native_dir, capture_gain=12.0)
    session.wait_ready()
    ready_flag.set()
    print(f'[PC Server] Ready! Preload={session.police_preload_ms}ms. Listening on TCP 0.0.0.0:{args.port}', flush=True)

    session_lock = threading.Lock()

    try:
        while True:
            try:
                conn, addr = server.accept()
            except socket.timeout:
                continue
            _handle_client(conn, addr, session, session_lock)
    except KeyboardInterrupt:
        print('\n[PC Server] Shutting down...', flush=True)
    finally:
        stop_event.set()
        server.close()
        session.close()


if __name__ == '__main__':
    main()
