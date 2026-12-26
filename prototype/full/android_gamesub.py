"""Android PCM and HUD adapter for the original Veyra multi-resource worker."""

from collections import Counter
from dataclasses import replace
import base64
import hashlib
import json
import os
from pathlib import Path
import sys
from threading import Lock


_digest_lock = Lock()
_metadata_digests = {}


def _file_identity(stat):
    return stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime_ns, stat.st_ctime_ns


def compact_metadata_digest(library):
    """Share the validated digest between the verifier and both discovery lanes."""
    path = Path(library).resolve()
    with _digest_lock, path.open('rb') as stream:
        identity = _file_identity(os.fstat(stream.fileno()))
        cached = _metadata_digests.get(path)
        if cached is not None and cached[0] == identity:
            return cached[1]
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
        if _file_identity(os.fstat(stream.fileno())) != identity:
            raise ValueError('Veyra metadata changed during checksum validation')
        _metadata_digests[path] = identity, digest
        return digest


def configure(native_dir):
    filename = 'gamesub_compat.dll' if os.name == 'nt' else 'libgamesub_compat.so'
    os.environ['GAMESUB_COMPAT_LIBRARY'] = str(Path(native_dir) / filename)
    # Same candidate engine as Veyra's isolated host, inside the APK process.
    os.environ['GAMESUB_GROUPED_COMPAT'] = '1'
    os.environ['GAMESUB_POLICE_SEQUENCE'] = '2'
    os.environ.setdefault('GAMESUB_POLICE_FAST_SCAN', '0')
    os.environ['OPENBLAS_NUM_THREADS'] = '1'
    os.environ['OMP_NUM_THREADS'] = '1'
    try:
        sys.setswitchinterval(0.02)
    except Exception:
        pass
    if not hasattr(hashlib, 'file_digest'):
        # CPython 3.10 is the version with a published Android SciPy wheel.
        def file_digest(fileobj, digest):
            result = hashlib.new(digest) if isinstance(digest, str) else digest()
            for block in iter(lambda: fileobj.read(256 * 1024), b''):
                result.update(block)
            return result
        hashlib.file_digest = file_digest


def _cue(value):
    raw = value.get('source_kind') or value.get('channel') or ''
    kind = 'police' if raw.startswith('police') else raw
    speaker = value.get('speaker') or ''
    speaker_role = value.get('speaker_role') or speaker
    return dict(source=kind, original=value.get('source_text', ''),
                translation=value.get('translated_text', ''), audioId=value.get('audio_id', ''),
                presentationId=value.get('presentation_id', ''), speaker=speaker,
                speakerRole=speaker_role, provisional=bool(value.get('provisional')),
                stableText=value.get('stable_text', ''), provisionalText=value.get('provisional_text', ''))


def _song(song):
    if song is None:
        return None
    return dict(audioId=song['audio_id'], title=song['title'], artist=song['artist'],
                currentIndex=song['current_index'], instrumental=song.get('instrumental', False),
                positionSeconds=song.get('position_seconds'),
                cues=[dict(index=c['index'], original=c['original'], translation=c['translation'],
                           startSeconds=c['start_seconds'], endSeconds=c['end_seconds']) for c in song['cues']])


class Session:
    expected = {'music', 'radio', 'npc', 'police_unified'}

    def __init__(self, root, native_dir, capture_gain=1., media_stereo_filter=True):
        configure(native_dir)
        import numpy as np
        from android_native_dsp import StreamingResampler48kTo11025
        from gamesub.compat_group import LegacyPoliceProvider
        from gamesub.multi import MultiEngine
        from gamesub.native_compat import _load_library
        from gamesub.resources import capture_config, load_resources
        from gamesub.veyra_worker import _Stream, _clock_us, FrameType

        if _load_library() is None:
            raise RuntimeError('Veyra 原生候选库未加载')
        resources = load_resources(Path(root) / 'resources.json', 'zh-Hans')
        if {r.id for r in resources} != self.expected:
            raise RuntimeError('Veyra 完整模式需要同版电台、歌曲、NPC 和警频资源')
        # Prioritize CPU & page-cache budget for short-utterance Police and NPC dialogue:
        # songs are minutes long (and radio clips 10-60s), so polling music every 1.5s
        # without the heavy overlap_density=140 second pass frees ~1 full ARM64 core and
        # prevents 53 MiB music index churn from evicting NPC's 68 MiB index.
        tuned = []
        for r in resources:
            if r.id == 'music':
                r = replace(r, config=replace(r.config, interval=1.5, warmup=max(1.5, r.config.warmup), overlap_density=0.0))
            elif r.id == 'radio':
                r = replace(r, config=replace(r.config, interval=0.75, overlap_density=0.0))
            tuned.append(r)
        resources = tuple(tuned)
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
        provider = LegacyPoliceProvider(resources)
        # The HDMI capture is int16 with +-1 LSB idle floor (which can slightly
        # overshoot after polyphase FIR resampling). Skip <= 2 LSB digital silence
        # so silent frames do not trigger white-noise hash storms.
        for lane in (provider, provider.rescue_provider):
            lane.pcm_floor = 2.0 * self.capture_gain / 32768
        self.engine = MultiEngine(resources, npc_mode='completion', candidate_provider=provider)
        try:
            started = self.clock()
            for lane in (provider, provider.rescue_provider):
                lane.preload()
            self.police_preload_ms = round((self.clock() - started) / 1000, 1)
            self.engine.set_npc_mode('completion', 1)
            for ch in self.engine.channels:
                if ch.resource.id == 'npc':
                    # Sample NPC on the 0.25s police cadence (piggybacking on police's
                    # cached density=70 hashes) while preserving Tracker's 0.8s tolerance.
                    ch.npc_cadence = 0.25
            if not self.engine.provider or not any(type(c).__name__ == 'SequenceChannel' for c in self.engine.channels):
                raise RuntimeError('Veyra 警频序列识别未启动')
            cfg = capture_config(resources)
            if getattr(self.engine.provider, 'fast_scan', False):
                cfg = replace(cfg, interval=min(.125, cfg.interval))
            # Resample 48 kHz -> 11,025 Hz once on ingress so every channel receives
            # native 11,025 Hz PCM with zero per-window FIR resampling overhead.
            self.stream = _Stream(cfg, stack_police=True, emit=self.emit, max_ingress_age_us=2_000_000)
            self.stream._accept(FrameType.CONFIG, self.epoch, 0, json.dumps(dict(
                protocol=2, sample_rate=11025, channels=2, channel_mask=3, sample_format='f32le',
                npc_mode='completion', npc_mode_revision=1,
                media_stereo_filter=bool(media_stereo_filter))).encode())
        except BaseException:
            self.resampler.close()
            self.engine.close()
            raise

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

    def record_pcm_reset(self, reason, gap_us, packet_age_us):
        self.pcm_resets[reason] += 1
        self.last_pcm_reset = dict(reason=reason, gap_us=gap_us, packet_age_us=packet_age_us)

    def push(self, pcm, end_ns, discontinuity=False):
        raw = base64.b64decode(pcm, validate=True)
        self.push_bytes(raw, end_ns, discontinuity)

    def push_bytes(self, raw, end_ns, discontinuity=False):
        raw = bytes(raw)
        if len(raw) % 4:
            raise ValueError('HDMI PCM must contain whole 16-bit stereo frames')
        samples = self.np.frombuffer(raw, dtype='<i2').reshape(-1, 2).astype(self.np.float32)
        samples *= self.capture_gain / 32768
        end_us = end_ns // 1000
        if discontinuity:
            self.resampler.reset()
            previous_end = self.stream.last_end_us
            start_48k_us = end_us - len(samples) * 1_000_000 // 48000
            gap_us = None if previous_end is None else start_48k_us - previous_end
            self.stream._accept(self.FrameType.GAP, self.epoch, end_us, b'')
            self.record_pcm_reset('queue_drop', gap_us, self.clock() - start_48k_us)
        out_11k, rem_48k = self.resampler.process(samples)
        if not len(out_11k):
            return
        out_end_us = end_us - rem_48k * 1_000_000 // 48000
        start_us = out_end_us - len(out_11k) * 1_000_000 // 11025
        previous_end = self.stream.last_end_us
        gap_us = None if previous_end is None else start_us - previous_end
        packet_age_us = self.clock() - start_us
        generation = self.stream.generation
        self.stream._receive_audio(self.epoch, start_us, out_11k)
        if generation != self.stream.generation:
            reason = 'timestamp_gap' if self.stream.last_end_us is not None else 'stale_or_future_pcm'
            self.record_pcm_reset(reason, gap_us, packet_age_us)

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
        error = next((c for c in self.engine.channels if c.error), None)
        if error is not None or self.engine.provider is None:
            detail = f'{error.resource.id}: {error.error}' if error else self.engine.provider_error
            raise RuntimeError(f'Veyra 完整识别不可用：{detail}')
        if now_us - self.last_publish >= 50_000:
            self.stream.publish(self.engine, now_us)
            self.last_publish = now_us
        if not self.changed and (self.status is None or now_us - self.last_ui < 250_000):
            return None
        self.changed, self.last_ui = False, now_us
        return json.dumps(dict(caption=dict(channels=self.channels), music=self.music,
                               policeStatus=self.status, timeSeconds=now_us / 1e6),
                          ensure_ascii=False, allow_nan=False, separators=(',', ':'))

    def diagnostics(self):
        channels = {}
        for channel in self.engine.channels:
            with channel.cv:
                display = channel.published
                channels[channel.resource.id] = dict(ready=channel.ready.is_set(), error=channel.error,
                    engine=type(channel).__name__, processed=channel.processed_windows,
                    replaced=getattr(channel, 'replaced_windows', 0),
                    state=getattr(getattr(display, 'line', None), 'state', ''),
                    audio_id=getattr(getattr(display, 'line', None), 'audio_id', '') or '',
                    work_ms=round(getattr(display, 'work_ms', 0.) or 0., 1),
                    level=round(getattr(display, 'level', 0.) or 0., 1))
                seq = getattr(channel, 'sequence', None)
                if seq is not None:
                    channels[channel.resource.id]['seq'] = dict(seq.counters)
        discovery = {}
        for name, worker in (('primary', self.engine.discovery), ('rescue', self.engine.rescue_discovery)):
            if worker is not None:
                last = worker.provider.last_diagnostics
                discovery[name] = dict(processed=worker.processed, replaced=worker.replaced, stale=worker.stale,
                    quiet_windows=worker.provider.quiet_windows, proposals=last.get('proposals', 0),
                    work_ms=round(last.get('work_ms', 0.), 1), extraction_ms=round(last.get('extraction_ms', 0.), 1),
                    candidate_ms=round(last.get('candidate_ms', 0.), 1))
        recent = self.stream.blocks[-1][3] if self.stream.blocks else None
        level = float(self.np.sqrt(self.np.mean(recent * recent))) if recent is not None else 0.
        return json.dumps(dict(channels=channels, npc=self.engine.npc_mode,
                               provider=type(self.engine.provider).__name__, received_frames=self.stream.frames,
                               submitted_frames=self.cursor, clock_us=self.clock(),
                               packet_end_us=self.stream.last_end_us, pcm_rms=round(level, 6),
                               pcm_resets=dict(self.pcm_resets), last_pcm_reset=self.last_pcm_reset,
                               police_preload_ms=self.police_preload_ms, police_discovery=discovery,
                               dialogue_events=dict(self.dialogue_events),
                               fast_scan=bool(getattr(self.engine.provider, 'fast_scan', False))))

    def close(self):
        try:
            self.resampler.close()
        finally:
            self.engine.close()
