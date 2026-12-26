"""Bridge to native GIL-free DSP, streaming resampler, and madvise hints in libgamesub_compat."""

import ctypes as ct
from functools import lru_cache
import threading

import numpy as np


_tls = threading.local()


@lru_cache(maxsize=1)
def _dsp_lib():
    from gamesub.native_compat import _load_library
    lib = _load_library()
    if lib is None or not hasattr(lib, 'gs_extract_hashes'):
        return None
    ptr, u32, u64, i64, f64 = ct.c_void_p, ct.c_uint32, ct.c_uint64, ct.c_int64, ct.c_double
    lib.gs_extract_hashes.argtypes = [ptr, u64, u32, f64, u32, ptr, u64]
    lib.gs_extract_hashes.restype = i64
    if hasattr(lib, 'gs_overlap_peaks'):
        lib.gs_overlap_peaks.argtypes = [ptr, u64, ptr, u64]
        lib.gs_overlap_peaks.restype = i64
    lib.gs_resampler_create.argtypes = [u32, ct.POINTER(ptr)]
    lib.gs_resampler_create.restype = ct.c_int
    lib.gs_resampler_reset.argtypes = [ptr]
    lib.gs_resampler_reset.restype = None
    lib.gs_resampler_process.argtypes = [ptr, ptr, u64, ptr, u64]
    lib.gs_resampler_process.restype = i64
    lib.gs_resampler_free.argtypes = [ptr]
    lib.gs_resampler_free.restype = None
    lib.gs_madvise_random.argtypes = [ptr, u64]
    lib.gs_madvise_random.restype = ct.c_int
    return lib


def extract_hashes(pcm, sr, density, mode=0):
    """Extract audfprint (time, hash) int32 pairs in one GIL-free C++ call."""
    lib = _dsp_lib()
    if lib is None:
        return None
    arr = np.ascontiguousarray(pcm, dtype=np.float32)
    if arr.ndim != 1 or len(arr) < 512:
        return np.zeros((0, 2), dtype=np.int32)
    cap = getattr(_tls, 'hash_cap', 0)
    buf = getattr(_tls, 'hash_buf', None)
    needed = max(4096, (len(arr) // 256 + 2) * 32)
    if buf is None or cap < needed:
        buf = np.empty((needed, 2), dtype=np.int32)
        _tls.hash_buf = buf
        _tls.hash_cap = needed
    n = lib.gs_extract_hashes(
        arr.ctypes.data, len(arr), int(sr), float(density), int(mode),
        buf.ctypes.data, len(buf))
    if n < 0:
        # Retry once with larger buffer in case of very dense peak bursts.
        needed = max(len(buf) * 4, 65536)
        buf = np.empty((needed, 2), dtype=np.int32)
        _tls.hash_buf = buf
        _tls.hash_cap = needed
        n = lib.gs_extract_hashes(
            arr.ctypes.data, len(arr), int(sr), float(density), int(mode),
            buf.ctypes.data, len(buf))
        if n < 0:
            raise RuntimeError(f'Native hash extraction failed (status {n})')
    return buf[:n].copy()


def overlap_peaks(pcm):
    """Compute overlap spectral peak mask (frames, 256) bool in one GIL-free C++ call."""
    lib = _dsp_lib()
    if lib is None or not hasattr(lib, 'gs_overlap_peaks'):
        return None
    arr = np.ascontiguousarray(pcm, dtype=np.float32)
    if arr.ndim != 1 or len(arr) < 512:
        return None
    frames = 1 + len(arr) // 256
    out = np.empty((frames, 256), dtype=np.uint8)
    n = lib.gs_overlap_peaks(arr.ctypes.data, len(arr), out.ctypes.data, frames)
    if n != frames:
        return None
    return out.view(np.bool_)


def madvise_random(array):
    """Hint Linux kernel not to do 128 KB readaheads on random-access mmap'd postings."""
    lib = _dsp_lib()
    if lib is None or array is None:
        return
    try:
        arr = np.asarray(array)
        if arr.nbytes >= 1_048_576:
            lib.gs_madvise_random(arr.ctypes.data, arr.nbytes)
    except Exception:
        pass


class StreamingResampler48kTo11025:
    """Zero-drift, zero-group-delay polyphase 48 kHz -> 11,025 Hz streaming resampler."""

    def __init__(self, channels=2):
        lib = _dsp_lib()
        if lib is None:
            raise RuntimeError('Native resampler unavailable')
        self._lib = lib
        self._channels = int(channels)
        self._handle = ct.c_void_p()
        status = lib.gs_resampler_create(self._channels, ct.byref(self._handle))
        if status or not self._handle:
            raise RuntimeError(f'Failed to create native resampler (status {status})')
        self.in_frames = 0
        self.out_blocks = 0  # each block = 640 input frames -> 147 output frames

    def reset(self):
        if self._handle:
            self._lib.gs_resampler_reset(self._handle)
        self.in_frames = 0
        self.out_blocks = 0

    def process(self, samples):
        """Push float32 (N, C) at 48 kHz; return (M, C) float32 at 11,025 Hz and remaining 48 kHz frames."""
        arr = np.ascontiguousarray(samples, dtype=np.float32)
        in_frames = len(arr)
        max_out = ((in_frames + 1280) // 640 + 2) * 147
        out = np.empty((max_out, self._channels), dtype=np.float32)
        n = self._lib.gs_resampler_process(
            self._handle, arr.ctypes.data, in_frames, out.ctypes.data, max_out)
        if n < 0:
            raise RuntimeError(f'Native resampler failed (status {n})')
        self.in_frames += in_frames
        self.out_blocks += int(n) // 147
        rem_48k = self.in_frames - self.out_blocks * 640
        return out[:n], rem_48k

    def close(self):
        if getattr(self, '_handle', None):
            self._lib.gs_resampler_free(self._handle)
            self._handle = None

    def __del__(self):
        self.close()
