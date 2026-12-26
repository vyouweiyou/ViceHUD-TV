"""Stage the pinned Veyra worker and its Android arm64 native compatibility library."""

import argparse
from pathlib import Path
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET


HERE = Path(__file__).resolve().parent
PROJECT = HERE.parents[1]
VEYRA = PROJECT / 'upstream' / 'Veyra-LocalizationPlus'
SOURCE = VEYRA / 'scripts' / 'gamesub'
ANDROID = 'http://schemas.android.com/apk/res/android'


def worker_adapter(path):
    source = path.read_text('utf-8')
    left, right = source.index('class _Stream:'), source.index('\ndef _serve(lib, fd):')
    body = source[left:right]
    original = 'def __init__(self, cfg, obs=None, *, stack_police=False):'
    if body.count(original) != 1:
        raise ValueError('Veyra worker changed its stream constructor')
    body = body.replace('_write(', 'self.emit(')
    body = body.replace(original, 'def __init__(self, cfg, obs=None, *, stack_police=False, emit=None,\n'
                                  '                 max_ingress_age_us=MAX_AUDIO_AGE_US):\n'
                                  '        self.emit = emit if emit is not None else lambda *args, **kwargs: _write(*args, **kwargs)\n'
                                  '        self.max_ingress_age_us = max_ingress_age_us\n'
                                  '        self.max_terminal_cue_age_s = MAX_AUDIO_AGE_US/1e6')
    ingress = 'now-MAX_AUDIO_AGE_US <= playout_us <= now+MAX_FUTURE_US'
    if body.count(ingress) != 1:
        raise ValueError('Veyra worker changed its PCM ingress clock check')
    body = body.replace(ingress, 'now-self.max_ingress_age_us <= playout_us <= now+MAX_FUTURE_US')
    late_police = '0 <= now-line.match.capture_timestamp <= MAX_AUDIO_AGE_US/1e6'
    if body.count(late_police) != 1:
        raise ValueError('Veyra worker changed its terminal police cue check')
    body = body.replace(late_police, '0 <= now-line.match.capture_timestamp <= self.max_terminal_cue_age_s')
    path.write_text(source[:left] + body + source[right:], 'utf-8')


def patch(path, replacements):
    value = path.read_text('utf-8')
    for original, replacement in replacements:
        if value.count(original) != 1:
            raise ValueError(f'Veyra hook changed in {path.name}: {original[:80]!r}')
        value = value.replace(original, replacement)
    path.write_text(value, 'utf-8')


def catalog_adapter(root):
    patch(root / 'fingerprint.py', [
        ('def __init__(self,path,cfg,readonly=False):', 'def __init__(self,path,cfg,readonly=False,*,track_loader=None):\n        self._track_loader=track_loader'),
        ("    def _load_tracks(self):\n"
         "        self.tracks={n:(i,title,d) for n,i,title,d in self.db.execute('SELECT n,id,title,duration FROM tracks')}\n"
         '        self.by_id={i:n for n,(i,_,_) in self.tracks.items()}',
         '    def _load_tracks(self):\n'
         '        if self._track_loader is None:\n'
         "            self.tracks={n:(i,title,d) for n,i,title,d in self.db.execute('SELECT n,id,title,duration FROM tracks')}\n"
         '            self.by_id={i:n for n,(i,_,_) in self.tracks.items()}\n'
         '        else:\n'
         '            self.tracks,self.by_id=self._track_loader(self.db)'),
        ('    for c in range(y.shape[1]):\n'
         '        samples=y[:,c]\n'
         '        if not any(np.array_equal(samples,previous) for _,previous in views):\n'
         '            views.append((f\'ch{c}\',samples))',
         '    for c in range(y.shape[1]):\n'
         '        samples=np.ascontiguousarray(y[:,c])\n'
         '        if not any(np.array_equal(samples,previous) for _,previous in views):\n'
         '            views.append((f\'ch{c}\',samples))'),
        ('        return landmarks2hashes(an.peaks2landmarks(an.find_peaks(y,self.cfg.rate)))',
         '        if hasattr(an,\'extract_hashes\'):\n'
         '            out=an.extract_hashes(y,self.cfg.rate)\n'
         '            if out is not None: return out\n'
         '        return landmarks2hashes(an.peaks2landmarks(an.find_peaks(y,self.cfg.rate)))'),
    ])
    patch(root / 'target_fingerprint.py', [
        ('def __init__(self, path, cfg, references=None, options=None, posting_index=None):\n'
         '        super().__init__(path, cfg, readonly=True)',
         'def __init__(self, path, cfg, references=None, options=None, posting_index=None, *, track_loader=None):\n'
         '        super().__init__(path, cfg, readonly=True, track_loader=track_loader)'),
        ('self.track_slots = max(self.tracks, default=0)+1',
         "self.track_slots = (self.tracks.maximum if hasattr(self.tracks, 'maximum') else max(self.tracks, default=0))+1"),
        ("        if self.mode in ('raw', 'adaptive'):\n"
         '            peaks = self.an.find_peaks(y, self.rate)',
         "        if self.mode in ('raw', 'adaptive', 'combined'):\n"
         '            from android_native_dsp import extract_hashes\n'
         "            native = extract_hashes(y, self.rate, self.an.density, 1 if self.mode == 'combined' else 0)\n"
         '            if native is not None:\n'
         '                return native\n'
         "        if self.mode in ('raw', 'adaptive'):\n"
         '            peaks = self.an.find_peaks(y, self.rate)'),
        ("            if cache is not None and isinstance(extractor, TargetExtractor):\n"
         "                key = ('target-extraction', type(extractor).__qualname__, extractor.rate,\n"
         "                       extractor.an.density, extractor.mode,\n"
         "                       hashlib.blake2b(samples.tobytes(), digest_size=16).digest())\n"
         "                rows = cache.once(key, lambda: extractor(samples))",
         "            if cache is not None and isinstance(extractor, TargetExtractor):\n"
         "                digest = hashlib.blake2b(memoryview(np.ascontiguousarray(samples)), digest_size=16).digest()\n"
         "                mode_id = 1 if extractor.mode == 'combined' else (0 if extractor.mode in ('raw', 'adaptive') else extractor.mode)\n"
         "                key = ('gs-hashes', int(extractor.rate), float(extractor.an.density), mode_id, digest)\n"
         "                rows = cache.once(key, lambda: extractor(samples))"),
    ])
    patch(root / 'police_candidates.py', [
        ("        length = lib.tracks[n][2]",
         "        length = lib.track_duration(n)"),
    ])
    patch(root / 'unified_fingerprint.py', [
        ("    def _limit_candidates(self, ranked):\n"
         "        # candidate_limit counts independent public sources, not their variants.\n"
         "        chosen = set()\n"
         "        for row in ranked:\n"
         "            public = self.identities[row['n']][0]\n"
         "            if public not in chosen and len(chosen) < self.options.candidate_limit:\n"
         "                chosen.add(public)\n"
         "        return [row for row in ranked if self.identities[row['n']][0] in chosen]",
         "    def _limit_candidates(self, ranked):\n"
         "        # candidate_limit counts independent public sources, not their variants.\n"
         "        reps = getattr(self.tracks, 'representatives', None)\n"
         "        if reps is not None:\n"
         "            chosen = set()\n"
         "            for row in ranked:\n"
         "                key = int(reps[row['n']])\n"
         "                if key not in chosen and len(chosen) < self.options.candidate_limit:\n"
         "                    chosen.add(key)\n"
         "            return [row for row in ranked if int(reps[row['n']]) in chosen]\n"
         "        cat = getattr(self, 'catalog', None)\n"
         "        if cat is not None and hasattr(cat, 'representative'):\n"
         "            rep = cat.representative\n"
         "            chosen = set()\n"
         "            for row in ranked:\n"
         "                key = rep(row['n'])\n"
         "                if key not in chosen and len(chosen) < self.options.candidate_limit:\n"
         "                    chosen.add(key)\n"
         "            return [row for row in ranked if rep(row['n']) in chosen]\n"
         "        chosen = set()\n"
         "        for row in ranked:\n"
         "            public = self.identities[row['n']][0]\n"
         "            if public not in chosen and len(chosen) < self.options.candidate_limit:\n"
         "                chosen.add(public)\n"
         "        return [row for row in ranked if self.identities[row['n']][0] in chosen]"),
    ])
    patch(root / 'overlap.py', [
        ("def verify_rows(rows,y,center):",
         "def verify_rows(rows,y,center,*,peaks=None):"),
        ("    spec=np.abs(stft.stft(y,n_fft=512,hop_length=256,window=_WINDOW)).T[:,:256]\n"
         "    spec=np.log(np.maximum(spec.max()*1e-6,spec)+1e-10)\n"
         "    contrast=spec-uniform_filter1d(spec,13,axis=1)\n"
         "    contrast-=.75*uniform_filter1d(contrast,21,axis=0)\n"
         "    peaks=(spec>=maximum_filter1d(spec,5,axis=1)) & (contrast>.40)\n"
         "    peaks=maximum_filter1d(peaks,3,axis=0)",
         "    if peaks is None:\n"
         "        from android_native_dsp import overlap_peaks\n"
         "        peaks = overlap_peaks(y)\n"
         "    if peaks is None:\n"
         "        spec=np.abs(stft.stft(y,n_fft=512,hop_length=256,window=_WINDOW)).T[:,:256]\n"
         "        spec=np.log(np.maximum(spec.max()*1e-6,spec)+1e-10)\n"
         "        contrast=spec-uniform_filter1d(spec,13,axis=1)\n"
         "        contrast-=.75*uniform_filter1d(contrast,21,axis=0)\n"
         "        peaks=(spec>=maximum_filter1d(spec,5,axis=1)) & (contrast>.40)\n"
         "        peaks=maximum_filter1d(peaks,3,axis=0)"),
    ])
    patch(root / 'multi.py', [
        ("        key = ('hashes', cfg.signature(), analyzer.density, type(analyzer).__qualname__,\n"
         "               hashlib.blake2b(y.tobytes(), digest_size=16).digest())\n"
         "        return self.once(key, lambda: landmarks2hashes(\n"
         "            analyzer.peaks2landmarks(analyzer.find_peaks(y, cfg.rate))))",
         "        digest = hashlib.blake2b(memoryview(np.ascontiguousarray(y)), digest_size=16).digest()\n"
         "        if hasattr(analyzer, 'extract_hashes'):\n"
         "            key = ('gs-hashes', int(cfg.rate), float(analyzer.density), 0, digest)\n"
         "            return self.once(key, lambda: analyzer.extract_hashes(y, cfg.rate))\n"
         "        key = ('hashes', cfg.signature(), analyzer.density, type(analyzer).__qualname__, digest)\n"
         "        return self.once(key, lambda: landmarks2hashes(\n"
         "            analyzer.peaks2landmarks(analyzer.find_peaks(y, cfg.rate))))"),
        ("            elif self.npc_probe_capable:\n"
         "                cfg=self.resource.config\n"
         "                size=len(window.samples)/window.rate\n"
         "                stock_due=(size>=cfg.warmup and (self.last_stock_submission is None\n"
         "                           or window.end-self.last_stock_submission>=cfg.interval-1e-5))",
         "            elif self.npc_probe_capable:\n"
         "                cfg=self.resource.config\n"
         "                size=len(window.samples)/window.rate\n"
         "                cadence=getattr(self, 'npc_cadence', cfg.interval)\n"
         "                stock_due=(size>=cfg.warmup and (self.last_stock_submission is None\n"
         "                           or window.end-self.last_stock_submission>=cadence-1e-5))"),
    ])
    patch(root / 'police_fingerprint.py', [
        ('        def peaks2landmarks(self, peaks):\n'
         '            a = np.asarray(peaks, dtype=np.int64).reshape(-1, 2)\n'
         '            return pair(a, self.mindt, self.targetdt, self.targetdf, self.maxpairsperpeak)',
         '        def peaks2landmarks(self, peaks):\n'
         '            a = np.asarray(peaks, dtype=np.int64).reshape(-1, 2)\n'
         '            return pair(a, self.mindt, self.targetdt, self.targetdf, self.maxpairsperpeak)\n\n'
         '        def extract_hashes(self, d, sr):\n'
         '            from android_native_dsp import extract_hashes\n'
         '            return extract_hashes(d, sr, self.density, 0)'),
    ])
    patch(root / 'spectral_templates.py', [
        ("        short_ids=np.asarray(sorted(n for n,secs in rows if 0<secs<SHORT_SECONDS),dtype='<u4')",
         "        short_ids=(np.fromiter(tracks.short_tracks(SHORT_SECONDS),dtype='<u4')\n"
         "                   if hasattr(tracks,'short_tracks') else\n"
         "                   np.asarray(sorted(n for n,secs in rows if 0<secs<SHORT_SECONDS),dtype='<u4'))"),
    ])
    patch(root / 'resources.py', [
        ("                if self.id=='npc':\n"
         '                    from .npc_native import open_npc_library\n'
         '                    lib=open_npc_library(self.database,self.config,index=posting)\n'
         '                if lib is None:\n'
         '                    lib = CompactLibrary(self.database, self.config, posting)\n',
         '                from .npc_native import open_npc_library\n'
         '                from .native_compat import NativeCompatError\n'
         '                try:\n'
         '                    lib=open_npc_library(self.database,self.config,index=posting)\n'
         '                except NativeCompatError:\n'
         "                    if self.id=='npc': raise\n"
         '                    lib=None\n'
         '                if lib is None:\n'
         '                    lib = CompactLibrary(self.database, self.config, posting)\n'
         ),
        ('                    from .unified_fingerprint import UnifiedTargetLibrary\n'
         '                    lib = UnifiedTargetLibrary(self.database, self.config, posting_index=posting)',
         '                    from android_veyra_catalog import AndroidUnifiedTargetLibrary\n'
         '                    lib = AndroidUnifiedTargetLibrary(self.database, self.config, posting_index=posting)'),
    ])


def police_provider_adapter(path):
    patch(path, [
        ("    def track_duration(self, n):\n"
         "        return self.tracks[n][2]\n",
         "    def track_duration(self, n):\n"
         "        return self.tracks.duration(n)\n"),
        ("        self.maximum, = self.db.execute('SELECT coalesce(max(n),0) FROM tracks').fetchone()\n",
         "        self.maximum, = self.db.execute('SELECT coalesce(max(n),0) FROM tracks').fetchone()\n"
         "        from android_veyra_catalog import shared_durations\n"
         "        self.durations = shared_durations(self.db, self.maximum)\n\n"
         "    def duration(self, n):\n"
         "        if 0 <= n < len(self.durations):\n"
         "            d = float(self.durations[n])\n"
         "            if d >= 0.0:\n"
         "                return d\n"
         "        return self[n][2]\n"),
        ("        self.representatives = np.arange(self.maximum+1, dtype=np.uint32)\n"
         "        for n, representative in self.db.execute('SELECT r.n,g.first_n FROM reference_sources AS r JOIN (SELECT canonical_source_id,min(n) AS first_n FROM reference_sources GROUP BY canonical_source_id HAVING count(*)>1) AS g ON r.canonical_source_id=g.canonical_source_id'):\n"
         "            self.representatives[n] = representative\n",
         "        from android_veyra_catalog import shared_representatives\n"
         "        self.representatives = shared_representatives(self.db, self.maximum)\n"),
        ('    def _open(self):\n',
         '    def preload(self):\n'
         '        with self.lock:\n'
         '            self._open()\n\n'
         '    def _open(self):\n'),
        ('        self.last_diagnostics = {}\n        # Each lane',
         '        self.last_diagnostics = {}\n'
         '        self.pcm_floor = 0.\n'
         '        self.quiet_windows = 0\n'
         '        # Each lane'),
        ('            started = time.perf_counter()\n            self._open()\n',
         '            started = time.perf_counter()\n'
         '            if self.pcm_floor and np.max(np.abs(window.samples)) <= self.pcm_floor:\n'
         '                self.quiet_windows += 1\n'
         '                self.last_diagnostics = dict(work_ms=(time.perf_counter()-started)*1000)\n'
         '                return {}\n'
         '            self._open()\n'),
        ('            feature_views = candidate_calls = 0\n',
         '            feature_views = candidate_calls = 0\n'
         '            extraction_seconds = candidate_seconds = 0.\n'),
        ('                        extractor._add(query, samples, extractor.raw, shifts)\n',
         '                        phase_start = time.perf_counter()\n'
         '                        extractor._add(query, samples, extractor.raw, shifts)\n'
         '                        extraction_seconds += time.perf_counter() - phase_start\n'),
        ('                                rows = lib._candidates(query, duration)\n',
         '                                phase_start = time.perf_counter()\n'
         '                                rows = lib._candidates(query, duration)\n'
         '                                candidate_seconds += time.perf_counter() - phase_start\n'),
        ("                            if options.extra_phases:\n",
         '                            phase_start = time.perf_counter()\n'
         '                            if options.extra_phases:\n'),
        ('                            for name, lib in members:\n'
         '                                rows = (lib._candidates(query, duration, short_rescue=True)\n',
         '                            extraction_seconds += time.perf_counter() - phase_start\n'
         '                            for name, lib in members:\n'
         '                                phase_start = time.perf_counter()\n'
         '                                rows = (lib._candidates(query, duration, short_rescue=True)\n'),
        ('                                        else lib._candidates(query, duration))\n',
         '                                        else lib._candidates(query, duration))\n'
         '                                candidate_seconds += time.perf_counter() - phase_start\n'),
        ('                loaded_track_rows={name: len(lib.tracks.cache) for name, lib in self.libraries.items()})\n',
         '                loaded_track_rows={name: len(lib.tracks.cache) for name, lib in self.libraries.items()},\n'
         '                extraction_ms=extraction_seconds*1000, candidate_ms=candidate_seconds*1000,\n'
         '                proposals=sum(len(proposal.rows) for group in output.values() for proposal in group))\n'),
    ])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--ndk', type=Path, required=True)
    parser.add_argument('--out', type=Path, default=HERE / 'build' / 'generated' / 'upstream')
    args = parser.parse_args()
    stage = args.out.resolve()
    python = stage / 'python'
    jni = stage / 'jniLibs' / 'arm64-v8a'
    jni.mkdir(parents=True, exist_ok=True)
    shutil.copytree(SOURCE / 'python' / 'gamesub', python / 'gamesub', dirs_exist_ok=True,
                    ignore=shutil.ignore_patterns('__pycache__', '*.pyc', '*.dll', '*.so', '*.dylib'))
    worker_adapter(python / 'gamesub' / 'veyra_worker.py')
    catalog_adapter(python / 'gamesub')
    police_provider_adapter(python / 'gamesub' / 'compat_group.py')
    patch(python / 'gamesub' / 'police_sequence.py', [
        ("                hit=verify_rows(rr,raw,center)\n",
         "                pk_key=('overlap-peaks',h.view)\n"
         "                if pk_key not in cache:\n"
         "                    from android_native_dsp import overlap_peaks\n"
         "                    cache[pk_key]=overlap_peaks(raw)\n"
         "                hit=verify_rows(rr,raw,center,peaks=cache[pk_key])\n"),
        ("            visible=wall-o-duration<=.35 and (o>=self.last_origin-.18 or bool(row.get('joint')))\n",
         "            visible=wall-o-duration<=1.5 and (o>=self.last_origin-1.5 or bool(row.get('joint')))\n"),
        ("                presenter=saved[1];presenter.offset_ms=round(offset*1000)\n",
         "                presenter=saved[1];presenter.offset_ms=round(offset*1000)\n"
         "                # Android discovery can confirm after the last cue has ended.\n"
         "                presenter.max_terminal_cue_age_s = 2.0\n"),
    ])
    patch(python / 'gamesub' / 'compact_postings.py', [
        ("            with Path(library).open('rb') as stream:\n"
         "                digest = hashlib.file_digest(stream, 'sha256').hexdigest()\n",
         '            from android_gamesub import compact_metadata_digest\n'
         '            digest = compact_metadata_digest(library)\n'),
    ])
    shutil.copy2(HERE / 'android_gamesub.py', python)
    shutil.copy2(HERE / 'android_veyra_catalog.py', python)
    shutil.copy2(HERE / 'android_native_dsp.py', python)
    assets = stage / 'assets'
    shutil.copytree(VEYRA / 'qml/Veyra/overlay/fonts', assets / 'fonts', dirs_exist_ok=True)
    shutil.copy2(VEYRA / 'LICENSE', assets / 'LICENSE-Veyra.txt')

    ET.register_namespace('android', ANDROID)
    manifest = ET.parse(HERE.parent / 'tif' / 'AndroidManifest.xml')
    manifest.getroot().attrib.pop('package', None)
    ET.SubElement(manifest.getroot().find('application'), 'meta-data', {
        f'{{{ANDROID}}}name': 'local.gamesubtv.upstream', f'{{{ANDROID}}}value': 'true',
    })
    manifest.write(stage / 'AndroidManifest.xml', encoding='utf-8', xml_declaration=True)

    host = 'windows-x86_64' if sys.platform == 'win32' else 'linux-x86_64'
    compiler = args.ndk.resolve() / 'toolchains' / 'llvm' / 'prebuilt' / host / 'bin' / (
        'clang++.exe' if sys.platform == 'win32' else 'clang++')
    compat = SOURCE / 'native' / 'compat'
    native = HERE / 'native'
    subprocess.run([str(compiler), '--target=aarch64-linux-android26', '-std=c++20', '-O3',
                    '-fvisibility=hidden', '-ffunction-sections', '-fdata-sections', '-Wl,--gc-sections',
                    '-fPIC', '-shared', '-static-libstdc++', '-o', str(jni / 'libgamesub_compat.so'),
                    str(native / 'compat_fast.cpp'),
                    str(native / 'npc_votes_fast.cpp'),
                    str(native / 'gs_dsp.cpp'),
                    str(compat / 'peak_loops.cpp'), '-ldl'], check=True)
    print(stage)


if __name__ == '__main__':
    main()
