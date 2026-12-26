"""SQLite-backed lookup for Veyra's million-track verifier on memory-limited Android."""

from collections import OrderedDict
from collections.abc import Mapping
from functools import lru_cache
import os
from pathlib import Path
from threading import Lock

import numpy as np

from gamesub.compat_group import _Identities
from gamesub.target_fingerprint import TargetLibrary
from gamesub.unified_fingerprint import IDENTITY, UnifiedTargetLibrary


_array_lock = Lock()
_durations_cache = {}
_representatives_cache = {}


def _db_key(db, maximum):
    for _, name, filename in db.execute('PRAGMA database_list'):
        if name == 'main' and filename:
            p = Path(filename).resolve()
            st = p.stat()
            return str(p), st.st_size, st.st_mtime_ns, int(maximum)
    return None


def shared_durations(db, maximum):
    """Return a shared read-only float64 array mapping track n -> duration (-1.0 if absent)."""
    key = _db_key(db, maximum)
    if key is not None:
        with _array_lock:
            cached = _durations_cache.get(key)
            if cached is not None:
                return cached
    arr = np.full(int(maximum) + 1, -1.0, dtype=np.float64)
    for n, duration in db.execute('SELECT n, duration FROM tracks'):
        if 0 <= n <= maximum:
            arr[n] = duration
    arr.setflags(write=False)
    if key is not None:
        with _array_lock:
            _durations_cache[key] = arr
    return arr


def shared_representatives(db, maximum):
    """Return a shared read-only uint32 array mapping track n -> canonical source representative."""
    key = _db_key(db, maximum)
    if key is not None:
        with _array_lock:
            cached = _representatives_cache.get(key)
            if cached is not None:
                return cached
    arr = np.arange(int(maximum) + 1, dtype=np.uint32)
    for n, representative in db.execute(
            'SELECT r.n,g.first_n FROM reference_sources AS r '
            'JOIN (SELECT canonical_source_id,min(n) AS first_n FROM reference_sources '
            'GROUP BY canonical_source_id HAVING count(*)>1) AS g '
            'ON r.canonical_source_id=g.canonical_source_id'):
        if 0 <= n <= maximum:
            arr[n] = representative
    arr.setflags(write=False)
    if key is not None:
        with _array_lock:
            _representatives_cache[key] = arr
    return arr


class TrackRows(Mapping):
    def __init__(self, db):
        self.db = db
        self.count, self.maximum = db.execute('SELECT count(*),coalesce(max(n),0) FROM tracks').fetchone()
        self.durations = shared_durations(db, self.maximum)
        self.rows = OrderedDict()
        self.reverse = TrackIds(self)
        self.identities = OrderedDict()

    def duration(self, n):
        if 0 <= n < len(self.durations):
            d = float(self.durations[n])
            if d >= 0.0:
                return d
        return self[n][2]

    def representative(self, n):
        reps = getattr(self, 'representatives', None)
        if reps is not None and 0 <= n < len(reps):
            return int(reps[n])
        return int(n)

    def duration_items(self):
        return ((n, float(self.durations[n])) for n in self)

    def close(self):
        self.rows.clear()
        self.identities.clear()

    def __len__(self):
        return self.count

    def __iter__(self):
        return (n for n, in self.db.execute('SELECT n FROM tracks ORDER BY n'))

    def short_tracks(self, maximum):
        return (n for n, in self.db.execute('SELECT n FROM tracks WHERE duration>0 AND duration<? ORDER BY n',
                                            (maximum,)))

    def __getitem__(self, n):
        if n not in self.rows:
            row = self.db.execute('SELECT id,title,duration FROM tracks WHERE n=?', (n,)).fetchone()
            if row is None:
                raise KeyError(n)
            self.rows[n] = row
            if len(self.rows) > 8192:
                self.rows.popitem(last=False)
        self.rows.move_to_end(n)
        return self.rows[n]

    def identity(self, n):
        if n not in self.identities:
            row = self.db.execute('SELECT source_asset_id,canonical_source_id,variant FROM reference_sources WHERE n=?', (n,)).fetchone()
            if row is None:
                raise KeyError(n)
            source, public, variant = row
            if not (public and variant and source) or self[n][0] != f'{variant}:{source}':
                raise ValueError('Invalid unified reference identity')
            self.identities[n] = (public, variant)
            if len(self.identities) > 8192:
                self.identities.popitem(last=False)
        self.identities.move_to_end(n)
        return self.identities[n]


class TrackIds:
    def __init__(self, tracks):
        self.tracks = tracks

    @lru_cache(maxsize=8192)
    def __getitem__(self, audio_id):
        db = self.tracks.db
        row = db.execute('SELECT n FROM tracks WHERE id=?', (audio_id,)).fetchone()
        if row is None:
            row = db.execute('SELECT n FROM reference_sources WHERE canonical_source_id=? ORDER BY n LIMIT 1',
                             (audio_id,)).fetchone()
        if row is None:
            raise KeyError(audio_id)
        return row[0]

    def __contains__(self, audio_id):
        try:
            self[audio_id]
        except KeyError:
            return False
        return True


def _load(db):
    tracks = TrackRows(db)
    return tracks, tracks.reverse


class AndroidUnifiedTargetLibrary(UnifiedTargetLibrary):
    """Only catalog storage changes; Veyra still verifies, scores and projects every cue."""
    def _load_tracks(self):
        self.tracks, self.by_id = _load(self.db)
        self.catalog = self.tracks
        self.subtitle_conflicts = OrderedDict()
        marker = self.db.execute("SELECT value FROM meta WHERE key='reference_identity'").fetchone()
        count, = self.db.execute('SELECT count(*) FROM reference_sources').fetchone()
        if marker != (IDENTITY,) or count != len(self.tracks):
            raise ValueError('Unified reference catalog differs from tracks')
        self.tracks.representatives = shared_representatives(self.db, self.tracks.maximum)
        self.identities = _Identities(self.tracks)
        self._baseline_selected = {}

    def __init__(self, path, cfg, posting_index):
        TargetLibrary.__init__(self, path, cfg, posting_index=posting_index, track_loader=_load)

    def track_duration(self, n):
        return self.tracks.duration(n)

    def close(self):
        try:
            super().close()
        finally:
            TrackIds.__getitem__.cache_clear()
