// Native GIL-free DSP pipeline for GameSub-TV on Android ARM64.
// Implements bit-compatible STFT, audfprint peak pruning/pairing/hashing
// (both raw and combined/target modes), polyphase 48kHz->11025Hz resampling,
// and Linux madvise hints for large mmap'd posting arrays.

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <memory>
#include <vector>

#ifdef _WIN32
#define GS_EXPORT extern "C" __declspec(dllexport)
#else
#include <sys/mman.h>
#include <unistd.h>
#define GS_EXPORT extern "C" __attribute__((visibility("default")))
#endif

namespace {

constexpr double kPi = 3.14159265358979323846264338327950288;
constexpr uint32_t kFftSize = 512;
constexpr uint32_t kHalfBins = kFftSize / 2 + 1;  // 257
constexpr uint32_t kHop = 256;
constexpr double kFsd = 30.0;
constexpr uint32_t kMaxPeaksPerFrame = 5;
constexpr uint32_t kMinDt = 2;
constexpr uint32_t kTargetDt = 63;
constexpr int32_t kTargetDf = 31;
constexpr uint32_t kFanout = 3;

// Precomputed tables for 512-point real FFT (via 256-point complex FFT) and Hann window.
struct Fft512 {
    static constexpr uint32_t kM = kFftSize / 2;  // 256
    std::array<uint8_t, kM> bitrev{};
    std::array<double, kM / 2> c256{};
    std::array<double, kM / 2> s256{};
    std::array<double, kM / 2 + 1> c512{};
    std::array<double, kM / 2 + 1> s512{};
    std::array<double, kFftSize> hann{};  // np.hanning(514)[1:-1]

    Fft512() {
        for (uint32_t i = 0; i < kM; ++i) {
            uint32_t x = i, r = 0;
            for (int b = 0; b < 8; ++b) {
                r = (r << 1) | (x & 1u);
                x >>= 1;
            }
            bitrev[i] = static_cast<uint8_t>(r);
        }
        for (uint32_t k = 0; k < kM / 2; ++k) {
            const double ang = -2.0 * kPi * static_cast<double>(k) / static_cast<double>(kM);
            c256[k] = std::cos(ang);
            s256[k] = std::sin(ang);
        }
        for (uint32_t k = 0; k <= kM / 2; ++k) {
            const double ang = -2.0 * kPi * static_cast<double>(k) / static_cast<double>(kFftSize);
            c512[k] = std::cos(ang);
            s512[k] = std::sin(ang);
        }
        // np.hanning(514)[1:-1]: 0.5 - 0.5*cos(2*pi*n / 513) for n = 1..512
        for (uint32_t i = 0; i < kFftSize; ++i) {
            hann[i] = 0.5 - 0.5 * std::cos(2.0 * kPi * static_cast<double>(i + 1) / 513.0);
        }
    }

    // Compute magnitude spectrum of 512 real samples (first 257 bins) using a 256-pt complex FFT.
    void rfft_mag(const double* in, double* mag_out) const noexcept {
        double re[kM];
        double im[kM];
        for (uint32_t i = 0; i < kM; ++i) {
            const uint32_t j = bitrev[i];
            re[j] = in[2 * i];
            im[j] = in[2 * i + 1];
        }
        for (uint32_t len = 2; len <= kM; len <<= 1) {
            const uint32_t half = len >> 1;
            const uint32_t step = kM / len;
            for (uint32_t i = 0; i < kM; i += len) {
                for (uint32_t j = 0; j < half; ++j) {
                    const uint32_t tw = j * step;
                    const double wr = c256[tw];
                    const double wi = s256[tw];
                    const uint32_t u = i + j;
                    const uint32_t v = u + half;
                    const double tr = re[v] * wr - im[v] * wi;
                    const double ti = re[v] * wi + im[v] * wr;
                    re[v] = re[u] - tr;
                    im[v] = im[u] - ti;
                    re[u] += tr;
                    im[u] += ti;
                }
            }
        }
        mag_out[0] = std::fabs(re[0] + im[0]);
        mag_out[kM] = std::fabs(re[0] - im[0]);
        for (uint32_t k = 1; k < kM / 2; ++k) {
            const uint32_t mk = kM - k;
            const double er = 0.5 * (re[k] + re[mk]);
            const double ei = 0.5 * (im[k] - im[mk]);
            const double or_ = 0.5 * (im[k] + im[mk]);
            const double oi = -0.5 * (re[k] - re[mk]);
            const double wr = c512[k];
            const double wi = s512[k];
            const double tr = or_ * wr - oi * wi;
            const double ti = or_ * wi + oi * wr;
            const double xr1 = er + tr, xi1 = ei + ti;
            const double xr2 = er - tr, xi2 = ti - ei;
            mag_out[k] = std::sqrt(xr1 * xr1 + xi1 * xi1);
            mag_out[mk] = std::sqrt(xr2 * xr2 + xi2 * xi2);
        }
        // k = 128 (kM / 2): re[128] - i*im[128]
        mag_out[kM / 2] = std::sqrt(re[kM / 2] * re[kM / 2] + im[kM / 2] * im[kM / 2]);
    }
};

const Fft512& fft512() {
    static const Fft512 instance;
    return instance;
}

// Compute reflect-padded sample index matching np.pad(y, 256, mode='reflect').
inline float sample_reflect(const float* y, int64_t n, int64_t idx) noexcept {
    // Shift by -256 into original coordinates; reflect across 0 and n-1 without repeating edge.
    int64_t p = idx - static_cast<int64_t>(kFftSize / 2);
    while (p < 0 || p >= n) {
        if (p < 0) p = -p;
        if (p >= n) p = 2 * (n - 1) - p;
    }
    return y[p];
}

// Exact match to Analyzer.spreadpeaksinvector(vec, f_sd=30.0)
void spread_peaks_in_vector(const double* vec, uint32_t rows, const double* gaussian, double* out) {
    std::fill(out, out + rows, 0.0);
    for (uint32_t f = 0; f < rows; ++f) {
        const double v = vec[f];
        const bool ge_prev = (f == 0) || (v >= vec[f - 1]);
        const bool gt_next = (f + 1 == rows) || (v > vec[f + 1]);
        if (ge_prev && gt_next) {
            const double* g = gaussian + (rows - f);
            for (uint32_t j = 0; j < rows; ++j) {
                const double scaled = v * g[j];
                if (scaled > out[j]) out[j] = scaled;
            }
        }
    }
}

// Column-major peak pruning (s[col * rows + f]), matching peak_loops.cpp exactly.
void prune_band(uint32_t rows, uint32_t cols, const double* s, double decay,
                std::vector<double>& threshold, std::vector<double>& gaussian,
                std::vector<uint8_t>& peaks,
                std::vector<std::pair<double, uint32_t>>& candidates,
                std::vector<double>& init_vec) {
    gaussian.resize(2 * rows + 1);
    for (int32_t k = -static_cast<int32_t>(rows); k <= static_cast<int32_t>(rows); ++k) {
        const double x = static_cast<double>(k) / kFsd;
        gaussian[static_cast<size_t>(k + static_cast<int32_t>(rows))] = std::exp(-0.5 * x * x);
    }

    // Forward pass initialization: max over first min(10, cols) columns.
    const uint32_t init_cols = std::min<uint32_t>(10, cols);
    init_vec.resize(rows);
    for (uint32_t f = 0; f < rows; ++f) {
        double m = s[f];
        for (uint32_t c = 1; c < init_cols; ++c) {
            const double v = s[static_cast<size_t>(c) * rows + f];
            if (v > m) m = v;
        }
        init_vec[f] = m;
    }
    threshold.resize(rows);
    spread_peaks_in_vector(init_vec.data(), rows, gaussian.data(), threshold.data());

    peaks.assign(static_cast<size_t>(cols) * rows, 0);
    candidates.reserve(rows);

    // Forward pass
    for (uint32_t col = 0; col < cols; ++col) {
        const double* scol = s + static_cast<size_t>(col) * rows;
        uint8_t* pcol = peaks.data() + static_cast<size_t>(col) * rows;
        candidates.clear();
        for (uint32_t f = 0; f < rows; ++f) {
            const double v = scol[f];
            if ((f == 0 || v >= scol[f - 1]) &&
                (f + 1 == rows || scol[f + 1] < v) &&
                v > threshold[f]) {
                candidates.emplace_back(v, f);
            }
        }
        const size_t used = std::min<size_t>(candidates.size(), kMaxPeaksPerFrame);
        std::partial_sort(candidates.begin(), candidates.begin() + used, candidates.end(), std::greater<>{});
        for (size_t k = 0; k < used; ++k) {
            const auto [v, f] = candidates[k];
            const double* g = gaussian.data() + (rows - f);
            for (uint32_t j = 0; j < rows; ++j) {
                const double scaled = v * g[j];
                if (scaled > threshold[j]) threshold[j] = scaled;
            }
            pcol[f] = 1;
        }
        for (uint32_t f = 0; f < rows; ++f) threshold[f] *= decay;
    }

    // Backward pass
    const double* last_col = s + static_cast<size_t>(cols - 1) * rows;
    spread_peaks_in_vector(last_col, rows, gaussian.data(), threshold.data());
    for (uint32_t step = 0; step < cols; ++step) {
        const uint32_t col = cols - 1 - step;
        const double* scol = s + static_cast<size_t>(col) * rows;
        uint8_t* pcol = peaks.data() + static_cast<size_t>(col) * rows;
        candidates.clear();
        for (uint32_t f = 0; f < rows; ++f) {
            if (pcol[f]) candidates.emplace_back(scol[f], f);
        }
        std::sort(candidates.begin(), candidates.end(), std::greater<>{});
        for (const auto& [v, f] : candidates) {
            if (v >= threshold[f]) {
                const double* g = gaussian.data() + (rows - f);
                for (uint32_t j = 0; j < rows; ++j) {
                    const double scaled = v * g[j];
                    if (scaled > threshold[j]) threshold[j] = scaled;
                }
                if (col + 1 < cols) {
                    peaks[static_cast<size_t>(col + 1) * rows + f] = 0;
                }
            } else {
                pcol[f] = 0;
            }
        }
        for (uint32_t f = 0; f < rows; ++f) threshold[f] *= decay;
    }
}

// Fast 21-element median along time with mode='nearest'.
inline double median21(double* buf) noexcept {
    std::nth_element(buf, buf + 10, buf + 21);
    return buf[10];
}

// Precomputed 1D Gaussian kernel matching scipy.ndimage.gaussian_filter1d(sigma=5, truncate=4.0).
const std::array<double, 41>& gaussian_sigma5_kernel() {
    static const std::array<double, 41> kernel = [] {
        std::array<double, 41> k{};
        double sum = 0.0;
        for (int i = -20; i <= 20; ++i) {
            double v = std::exp(-0.5 * (static_cast<double>(i) * i) / 25.0);
            k[static_cast<size_t>(i + 20)] = v;
            sum += v;
        }
        for (double& v : k) v /= sum;
        return k;
    }();
    return kernel;
}

// SciPy ndimage reflect boundary: d c b a | a b c d | d c b a
inline int reflect_ndimage(int idx, int n) noexcept {
    while (idx < 0 || idx >= n) {
        if (idx < 0) idx = -idx - 1;
        if (idx >= n) idx = 2 * n - 1 - idx;
    }
    return idx;
}

// Python round-half-to-even for positive values.
inline uint32_t py_round_u32(double x) noexcept {
    double f = std::floor(x);
    double diff = x - f;
    if (diff > 0.5) return static_cast<uint32_t>(f + 1.0);
    if (diff < 0.5) return static_cast<uint32_t>(f);
    uint32_t iv = static_cast<uint32_t>(f);
    return (iv & 1u) ? (iv + 1u) : iv;
}

// Thread-local scratch space so repeated calls perform zero heap allocations.
struct DspScratch {
    std::vector<double> sgram;      // cols * 257 (column-major: frame c, bin f -> sgram[c*257 + f])
    std::vector<double> filtered;   // cols * 256 (column-major)
    std::vector<double> med_buf;    // cols * 257 (for combined mode)
    std::vector<double> band_buf;
    std::vector<double> threshold;
    std::vector<double> gaussian;
    std::vector<double> init_vec;
    std::vector<uint8_t> peaks;
    std::vector<std::pair<double, uint32_t>> candidates;
    std::vector<std::pair<uint32_t, uint32_t>> peak_list;  // (col, freq)
    std::vector<double> ov_spec;      // frames * 256
    std::vector<double> ov_contrast;  // frames * 256
    std::vector<double> ov_col;       // frames + 20
    std::vector<uint8_t> ov_peaks0;   // frames * 256
};

thread_local DspScratch tls_dsp;

// Extract (time, hash) pairs for one mono PCM array.
// mode == 0: raw (FastAnalyzer / TargetExtractor('raw'))
// mode == 1: combined (TargetExtractor('combined'))
// Returns number of pairs written, or -1 if capacity exceeded / invalid args.
int64_t extract_single(const float* y, uint64_t len, uint32_t sr, double density, uint32_t mode,
                       int32_t* out_pairs, uint64_t capacity) {
    if (len < kFftSize || !y) return 0;
    bool any_nonzero = false;
    for (uint64_t i = 0; i < len; ++i) {
        if (y[i] != 0.0f) { any_nonzero = true; break; }
    }
    if (!any_nonzero) return 0;

    const uint32_t cols = static_cast<uint32_t>(1 + len / kHop);
    auto& sc = tls_dsp;
    sc.sgram.resize(static_cast<size_t>(cols) * kHalfBins);

    const auto& fft = fft512();
    double frame_buf[kFftSize];
    double s_max = 0.0;
    for (uint32_t c = 0; c < cols; ++c) {
        const int64_t base = static_cast<int64_t>(c) * kHop;
        for (uint32_t i = 0; i < kFftSize; ++i) {
            frame_buf[i] = static_cast<double>(sample_reflect(y, static_cast<int64_t>(len), base + i)) * fft.hann[i];
        }
        double* dst = sc.sgram.data() + static_cast<size_t>(c) * kHalfBins;
        fft.rfft_mag(frame_buf, dst);
        for (uint32_t f = 0; f < kHalfBins; ++f) {
            if (dst[f] > s_max) s_max = dst[f];
        }
    }

    const size_t total_bins = static_cast<size_t>(cols) * kHalfBins;
    if (mode == 0) {
        if (s_max > 0.0) {
            const double floor_val = s_max / 1e6;
            double sum = 0.0;
            for (size_t i = 0; i < total_bins; ++i) {
                const double v = std::log(sc.sgram[i] > floor_val ? sc.sgram[i] : floor_val);
                sc.sgram[i] = v;
                sum += v;
            }
            const double mean = sum / static_cast<double>(total_bins);
            for (size_t i = 0; i < total_bins; ++i) sc.sgram[i] -= mean;
        }
    } else {
        // combined mode: always applies log(max(s, max(1e-15, s_max)/1e6)) and subtracts mean.
        const double floor_val = (s_max > 1e-15 ? s_max : 1e-15) / 1e6;
        double sum = 0.0;
        for (size_t i = 0; i < total_bins; ++i) {
            const double v = std::log(sc.sgram[i] > floor_val ? sc.sgram[i] : floor_val);
            sc.sgram[i] = v;
            sum += v;
        }
        const double mean = sum / static_cast<double>(total_bins);
        for (size_t i = 0; i < total_bins; ++i) sc.sgram[i] -= mean;

        // 1) s -= 0.65 * median_filter(s, size=(1, 21), mode='nearest')
        // Use a sliding sorted 21-element window per frequency bin (O(cols) with ~10 ops/sample).
        sc.med_buf.resize(total_bins);
        double sorted[21];
        std::vector<double> row(cols);
        for (uint32_t f = 0; f < kHalfBins; ++f) {
            for (uint32_t c = 0; c < cols; ++c) {
                row[c] = sc.sgram[static_cast<size_t>(c) * kHalfBins + f];
            }
            for (int k = -10; k <= 10; ++k) {
                int cc = k;
                if (cc < 0) cc = 0;
                else if (cc >= static_cast<int>(cols)) cc = static_cast<int>(cols) - 1;
                sorted[k + 10] = row[cc];
            }
            std::sort(sorted, sorted + 21);
            sc.med_buf[f] = row[0] - 0.65 * sorted[10];
            for (uint32_t c = 1; c < cols; ++c) {
                const int old_idx = static_cast<int>(c) - 11;
                const int new_idx = static_cast<int>(c) + 10;
                const double old_v = row[old_idx < 0 ? 0 : old_idx];
                const double new_v = row[new_idx >= static_cast<int>(cols) ? (cols - 1) : static_cast<uint32_t>(new_idx)];
                if (old_v != new_v) {
                    int pos = 0;
                    while (pos < 20 && sorted[pos] < old_v) ++pos;
                    if (new_v > old_v) {
                        while (pos < 20 && sorted[pos + 1] < new_v) {
                            sorted[pos] = sorted[pos + 1];
                            ++pos;
                        }
                    } else {
                        while (pos > 0 && sorted[pos - 1] > new_v) {
                            sorted[pos] = sorted[pos - 1];
                            --pos;
                        }
                    }
                    sorted[pos] = new_v;
                }
                sc.med_buf[static_cast<size_t>(c) * kHalfBins + f] = row[c] - 0.65 * sorted[10];
            }
        }
        // 2) s -= 0.35 * gaussian_filter1d(s, 5, axis=0)
        // Branchless interior loop for ARM64 NEON auto-vectorization.
        const auto& gk = gaussian_sigma5_kernel();
        double padded_col[kHalfBins + 40];
        for (uint32_t c = 0; c < cols; ++c) {
            const double* src = sc.med_buf.data() + static_cast<size_t>(c) * kHalfBins;
            double* dst = sc.sgram.data() + static_cast<size_t>(c) * kHalfBins;
            for (int i = 0; i < 20; ++i) padded_col[i] = src[19 - i];
            std::memcpy(padded_col + 20, src, kHalfBins * sizeof(double));
            for (int i = 0; i < 20; ++i) padded_col[20 + kHalfBins + i] = src[kHalfBins - 1 - i];
            for (uint32_t f = 0; f < kHalfBins; ++f) {
                const double* p = padded_col + f;
                double acc = 0.0;
                for (int k = 0; k < 41; ++k) acc += p[k] * gk[static_cast<size_t>(k)];
                dst[f] = src[f] - 0.35 * acc;
            }
        }
    }

    // High-pass onset filter along time: lfilter([1, -1], [1, -0.98], s, axis=1)[:-1]
    // Discards Nyquist bin 256 -> 256 rows.
    constexpr uint32_t kRows = kFftSize / 2;  // 256
    sc.filtered.resize(static_cast<size_t>(cols) * kRows);
    for (uint32_t f = 0; f < kRows; ++f) {
        double prev_x = sc.sgram[f];
        double prev_y = prev_x;
        sc.filtered[f] = prev_y;
        for (uint32_t c = 1; c < cols; ++c) {
            const double x = sc.sgram[static_cast<size_t>(c) * kHalfBins + f];
            const double yf = x - prev_x + 0.98 * prev_y;
            sc.filtered[static_cast<size_t>(c) * kRows + f] = yf;
            prev_x = x;
            prev_y = yf;
        }
    }

    const double decay = 1.0 - 0.01 * (density * std::sqrt(static_cast<double>(kHop) / 352.8) / 35.0);
    sc.peak_list.clear();

    if (mode == 0) {
        prune_band(kRows, cols, sc.filtered.data(), decay,
                   sc.threshold, sc.gaussian, sc.peaks, sc.candidates, sc.init_vec);
        for (uint32_t c = 0; c < cols; ++c) {
            const uint8_t* pcol = sc.peaks.data() + static_cast<size_t>(c) * kRows;
            for (uint32_t f = 0; f < kRows; ++f) {
                if (pcol[f]) sc.peak_list.emplace_back(c, f);
            }
        }
    } else {
        // Prior weighting
        for (uint32_t f = 0; f < kRows; ++f) {
            const double hz = static_cast<double>(f) * static_cast<double>(sr) / static_cast<double>(kFftSize);
            const double p1 = (hz - 180.0) / 220.0;
            const double p2 = (3800.0 - hz) / 500.0;
            const double prior = std::clamp(std::min(p1, p2), 0.0, 1.0);
            const double add = 0.65 * prior;
            if (add != 0.0) {
                for (uint32_t c = 0; c < cols; ++c) {
                    sc.filtered[static_cast<size_t>(c) * kRows + f] += add;
                }
            }
        }
        // Stratified 4 bands
        constexpr std::pair<double, double> kBands[4] = {
            {250.0, 750.0}, {750.0, 1500.0}, {1500.0, 2250.0}, {2250.0, 3500.0}
        };
        for (const auto& [low, high] : kBands) {
            const uint32_t first = py_round_u32(low * static_cast<double>(kFftSize) / static_cast<double>(sr));
            const uint32_t last = std::min<uint32_t>(kRows, py_round_u32(high * static_cast<double>(kFftSize) / static_cast<double>(sr)));
            if (last <= first) continue;
            const uint32_t band_rows = last - first;
            sc.band_buf.resize(static_cast<size_t>(cols) * band_rows);
            for (uint32_t c = 0; c < cols; ++c) {
                std::memcpy(sc.band_buf.data() + static_cast<size_t>(c) * band_rows,
                            sc.filtered.data() + static_cast<size_t>(c) * kRows + first,
                            band_rows * sizeof(double));
            }
            prune_band(band_rows, cols, sc.band_buf.data(), decay,
                       sc.threshold, sc.gaussian, sc.peaks, sc.candidates, sc.init_vec);
            for (uint32_t c = 0; c < cols; ++c) {
                const uint8_t* pcol = sc.peaks.data() + static_cast<size_t>(c) * band_rows;
                for (uint32_t f = 0; f < band_rows; ++f) {
                    if (pcol[f]) sc.peak_list.emplace_back(c, f + first);
                }
            }
        }
        std::sort(sc.peak_list.begin(), sc.peak_list.end());
    }

    // Peak pairing + landmark2hash packing
    uint64_t written = 0;
    const size_t n_peaks = sc.peak_list.size();
    for (size_t i = 0; i < n_peaks; ++i) {
        const auto [col, f1] = sc.peak_list[i];
        uint32_t count = 0;
        for (size_t j = i + 1; j < n_peaks && count < kFanout; ++j) {
            const auto [col2, f2] = sc.peak_list[j];
            const uint32_t dt = col2 - col;
            if (dt >= kTargetDt) break;
            const int32_t df = static_cast<int32_t>(f2) - static_cast<int32_t>(f1);
            if (dt >= kMinDt && df > -kTargetDf && df < kTargetDf) {
                if (written >= capacity) return -1;
                const int32_t hash = static_cast<int32_t>(
                    ((f1 & 0xFFu) << 12) |
                    ((static_cast<uint32_t>(df) & 0x3Fu) << 6) |
                    (dt & 0x3Fu));
                out_pairs[2 * written] = static_cast<int32_t>(col);
                out_pairs[2 * written + 1] = hash;
                ++written;
                ++count;
            }
        }
    }
    return static_cast<int64_t>(written);
}

// Compute overlap spectral peaks matching gamesub/overlap.py lines 40-45:
//   spec = abs(stft(y, 512, 256, hann)).T[:, :256]
//   spec = log(maximum(spec.max() * 1e-6, spec) + 1e-10)
//   contrast = spec - uniform_filter1d(spec, 13, axis=1)
//   contrast -= 0.75 * uniform_filter1d(contrast, 21, axis=0)
//   peaks = (spec >= maximum_filter1d(spec, 5, axis=1)) & (contrast > 0.40)
//   peaks = maximum_filter1d(peaks, 3, axis=0)
// Writes (frames, 256) uint8 (0 or 1) to out_peaks. Returns frames, or -1 on error.
int64_t compute_overlap_peaks(const float* y, uint64_t len, uint8_t* out_peaks, uint64_t out_frames_cap) {
    if (len < kFftSize || !y || !out_peaks) return -1;
    const uint32_t frames = static_cast<uint32_t>(1 + len / kHop);
    if (frames > out_frames_cap) return -1;

    constexpr uint32_t kBins = 256;
    const size_t total = static_cast<size_t>(frames) * kBins;
    auto& sc = tls_dsp;
    sc.ov_spec.resize(total);
    sc.ov_contrast.resize(total);
    sc.ov_peaks0.resize(total);

    const auto& fft = fft512();
    double frame_buf[kFftSize];
    double mag_buf[kHalfBins];
    double s_max = 0.0;
    for (uint32_t c = 0; c < frames; ++c) {
        const int64_t base = static_cast<int64_t>(c) * kHop;
        for (uint32_t i = 0; i < kFftSize; ++i) {
            frame_buf[i] = static_cast<double>(sample_reflect(y, static_cast<int64_t>(len), base + i)) * fft.hann[i];
        }
        fft.rfft_mag(frame_buf, mag_buf);
        double* dst = sc.ov_spec.data() + static_cast<size_t>(c) * kBins;
        for (uint32_t f = 0; f < kBins; ++f) {
            const double v = mag_buf[f];
            dst[f] = v;
            if (v > s_max) s_max = v;
        }
    }

    const double floor_val = s_max * 1e-6;
    for (size_t i = 0; i < total; ++i) {
        const double v = sc.ov_spec[i] > floor_val ? sc.ov_spec[i] : floor_val;
        sc.ov_spec[i] = std::log(v + 1e-10);
    }

    // 1) contrast = spec - uniform_filter1d(spec, 13, axis=1) (mode='reflect')
    constexpr double kInv13 = 1.0 / 13.0;
    double pad_f[kBins + 12];
    for (uint32_t c = 0; c < frames; ++c) {
        const double* src = sc.ov_spec.data() + static_cast<size_t>(c) * kBins;
        double* dst = sc.ov_contrast.data() + static_cast<size_t>(c) * kBins;
        for (int i = 0; i < 6; ++i) pad_f[i] = src[5 - i];
        std::memcpy(pad_f + 6, src, kBins * sizeof(double));
        for (int i = 0; i < 6; ++i) pad_f[6 + kBins + i] = src[kBins - 1 - i];
        for (uint32_t f = 0; f < kBins; ++f) {
            const double* p = pad_f + f;
            double acc = 0.0;
            for (int k = 0; k < 13; ++k) acc += p[k];
            dst[f] = src[f] - acc * kInv13;
        }
    }

    // 2) contrast -= 0.75 * uniform_filter1d(contrast, 21, axis=0) (mode='reflect')
    constexpr double kScale21 = 0.75 / 21.0;
    sc.ov_col.resize(static_cast<size_t>(frames) + 20);
    for (uint32_t f = 0; f < kBins; ++f) {
        for (uint32_t c = 0; c < frames; ++c) {
            sc.ov_col[c + 10] = sc.ov_contrast[static_cast<size_t>(c) * kBins + f];
        }
        for (int i = 0; i < 10; ++i) {
            sc.ov_col[i] = sc.ov_col[10 + reflect_ndimage(i - 10, static_cast<int>(frames))];
            sc.ov_col[10 + frames + i] = sc.ov_col[10 + reflect_ndimage(static_cast<int>(frames) + i, static_cast<int>(frames))];
        }
        for (uint32_t c = 0; c < frames; ++c) {
            const double* p = sc.ov_col.data() + c;
            double acc = 0.0;
            for (int k = 0; k < 21; ++k) acc += p[k];
            sc.ov_contrast[static_cast<size_t>(c) * kBins + f] = sc.ov_col[c + 10] - acc * kScale21;
        }
    }

    // 3) peaks0 = (spec >= maximum_filter1d(spec, 5, axis=1)) & (contrast > 0.40)
    double pad_m[kBins + 4];
    for (uint32_t c = 0; c < frames; ++c) {
        const double* src = sc.ov_spec.data() + static_cast<size_t>(c) * kBins;
        const double* con = sc.ov_contrast.data() + static_cast<size_t>(c) * kBins;
        uint8_t* dst = sc.ov_peaks0.data() + static_cast<size_t>(c) * kBins;
        pad_m[0] = src[1];
        pad_m[1] = src[0];
        std::memcpy(pad_m + 2, src, kBins * sizeof(double));
        pad_m[2 + kBins] = src[kBins - 1];
        pad_m[3 + kBins] = src[kBins - 2];
        for (uint32_t f = 0; f < kBins; ++f) {
            double m = pad_m[f];
            if (pad_m[f + 1] > m) m = pad_m[f + 1];
            if (pad_m[f + 2] > m) m = pad_m[f + 2];
            if (pad_m[f + 3] > m) m = pad_m[f + 3];
            if (pad_m[f + 4] > m) m = pad_m[f + 4];
            dst[f] = (src[f] >= m && con[f] > 0.40) ? 1u : 0u;
        }
    }

    // 4) out_peaks = maximum_filter1d(peaks0, 3, axis=0) (mode='reflect')
    for (uint32_t c = 0; c < frames; ++c) {
        const uint32_t c_prev = (c == 0) ? 0 : (c - 1);
        const uint32_t c_next = (c + 1 == frames) ? (frames - 1) : (c + 1);
        const uint8_t* p0 = sc.ov_peaks0.data() + static_cast<size_t>(c_prev) * kBins;
        const uint8_t* p1 = sc.ov_peaks0.data() + static_cast<size_t>(c) * kBins;
        const uint8_t* p2 = sc.ov_peaks0.data() + static_cast<size_t>(c_next) * kBins;
        uint8_t* dst = out_peaks + static_cast<size_t>(c) * kBins;
        for (uint32_t f = 0; f < kBins; ++f) {
            dst[f] = static_cast<uint8_t>(p0[f] | p1[f] | p2[f]);
        }
    }
    return static_cast<int64_t>(frames);
}

// =========================================================================
// High-quality streaming polyphase resampler: 48,000 Hz -> 11,025 Hz.
// Exact rational ratio: up = 147, down = 640 (gcd = 75).
// Uses Kaiser-windowed sinc FIR matching scipy.signal.resample_poly's default
// (beta = 5.0, half_len = 10 * max(up, down) = 6400 -> 12801 taps).
// Each output phase uses only ceil(12801 / 147) = 88 taps!
// =========================================================================

double bessel_i0(double x) {
    // Series expansion, accurate to < 1e-15 for |x| <= 10 (beta = 5.0).
    double sum = 1.0;
    double term = 1.0;
    const double y = 0.25 * x * x;
    for (int k = 1; k < 40; ++k) {
        term *= y / (static_cast<double>(k) * k);
        sum += term;
        if (term < 1e-16 * sum) break;
    }
    return sum;
}

struct Polyphase48kTo11025 {
    static constexpr int kUp = 147;
    static constexpr int kDown = 640;
    static constexpr int kHalfLen = 10 * kDown;  // 6400
    static constexpr int kFilterLen = 2 * kHalfLen + 1;  // 12801
    static constexpr int kTapsPerPhase = (kFilterLen + kUp - 1) / kUp;  // 88

    // phase_taps[p][k] corresponds to h[p + k * kUp], scaled by kUp.
    std::array<std::array<float, kTapsPerPhase>, kUp> taps{};
    // Precompute phase and input offset for each of the 147 outputs in one 640-sample block.
    std::array<int, kUp> out_phase{};
    std::array<int, kUp> out_in_offset{};  // index of newest input sample relative to block start

    Polyphase48kTo11025() {
        std::vector<double> h(kFilterLen);
        const double beta = 5.0;
        const double inv_i0 = 1.0 / bessel_i0(beta);
        const double fc = 1.0 / static_cast<double>(kDown);  // cutoff = 1 / max(up, down)
        double sum = 0.0;
        for (int n = 0; n < kFilterLen; ++n) {
            const double m = static_cast<double>(n - kHalfLen);
            const double sinc_val = (n == kHalfLen) ? 1.0 : std::sin(kPi * fc * m) / (kPi * fc * m);
            const double ratio = m / static_cast<double>(kHalfLen);
            const double win = bessel_i0(beta * std::sqrt(std::max(0.0, 1.0 - ratio * ratio))) * inv_i0;
            h[n] = fc * sinc_val * win;
            sum += h[n];
        }
        const double scale = static_cast<double>(kUp) / sum;
        for (double& v : h) v *= scale;

        for (int p = 0; p < kUp; ++p) {
            for (int k = 0; k < kTapsPerPhase; ++k) {
                const int idx = p + k * kUp;
                taps[p][k] = (idx < kFilterLen) ? static_cast<float>(h[idx]) : 0.0f;
            }
        }

        // Standard polyphase relation:
        // y[m] = sum_k h[m*kDown - k*kUp + kHalfLen] * x[k]
        // Let u = m * kDown + kHalfLen. Write u = q * kUp + p (0 <= p < kUp).
        // Then y[m] = sum_{j=0}^{kTapsPerPhase-1} h[p + j*kUp] * x[q - j].
        for (int m = 0; m < kUp; ++m) {
            const int u = m * kDown + kHalfLen;
            out_in_offset[m] = u / kUp;
            out_phase[m] = u % kUp;
        }
    }
};

const Polyphase48kTo11025& poly48k() {
    static const Polyphase48kTo11025 instance;
    return instance;
}

struct StreamingResampler {
    int channels;
    std::vector<float> buf;  // interleaved input history + pending frames
    int64_t total_in = 0;
    int64_t total_out = 0;
    static constexpr int kHistory = Polyphase48kTo11025::kTapsPerPhase + 16;  // 104 frames > max needed

    explicit StreamingResampler(int ch) : channels(ch) {
        reset();
    }

    void reset() {
        buf.assign(static_cast<size_t>(kHistory) * channels, 0.0f);
        total_in = 0;
        total_out = 0;
    }

    // Push interleaved float32 stereo/mono frames at 48 kHz; write interleaved float32 frames at 11025 Hz.
    // Processes whole 640-frame blocks (each -> 147 output frames) for zero fractional timestamp drift.
    int64_t process(const float* in, uint64_t in_frames, float* out, uint64_t out_cap) {
        const auto& poly = poly48k();
        const size_t old_size = buf.size();
        buf.resize(old_size + static_cast<size_t>(in_frames) * channels);
        if (in_frames) {
            std::memcpy(buf.data() + old_size, in, static_cast<size_t>(in_frames) * channels * sizeof(float));
        }
        total_in += static_cast<int64_t>(in_frames);

        // We need lookahead up to max(out_in_offset) - kHistory?
        // For block starting at base_idx (in buf), output m uses buf[base_idx + out_in_offset[m] - j]
        // where out_in_offset[m] in [43 .. 683] (with kHalfLen=6400 -> 6400/147 = 43.5, + 146*640/147 = 679).
        // Shift output by kHalfLen so group delay is 0 relative to block start - wait:
        // If we anchor base_idx at kHistory - 44 (so min index = base_idx + 43 - 87 = kHistory - 88 >= 0),
        // then max index needed for one 640-frame block is base_idx + 679.
        // Anchor base_idx at kHistory so output y[0] is centered exactly at input x[0] (zero group delay).
        // Minimum access: kHistory + 43 - 87 = kHistory - 44 >= 0.
        // Maximum access for one 640-frame block: kHistory + 679.
        const int64_t avail_frames = static_cast<int64_t>(buf.size() / channels);
        const int64_t min_base = kHistory;
        const int64_t max_offset = poly.out_in_offset[Polyphase48kTo11025::kUp - 1];  // 679
        int64_t blocks = 0;
        if (avail_frames > min_base + max_offset) {
            blocks = (avail_frames - (min_base + max_offset) - 1) / Polyphase48kTo11025::kDown + 1;
        }
        const uint64_t out_frames = static_cast<uint64_t>(blocks) * Polyphase48kTo11025::kUp;
        if (out_frames > out_cap) return -1;

        for (int64_t b = 0; b < blocks; ++b) {
            const int64_t base = min_base + b * Polyphase48kTo11025::kDown;
            float* dst_block = out + static_cast<size_t>(b * Polyphase48kTo11025::kUp) * channels;
            for (int m = 0; m < Polyphase48kTo11025::kUp; ++m) {
                const int p = poly.out_phase[m];
                const int64_t center = base + poly.out_in_offset[m];
                const float* t = poly.taps[p].data();
                if (channels == 2) {
                    float acc0 = 0.0f, acc1 = 0.0f;
                    const float* src = buf.data() + static_cast<size_t>(center) * 2;
                    for (int j = 0; j < Polyphase48kTo11025::kTapsPerPhase; ++j) {
                        const float c = t[j];
                        acc0 += c * src[-2 * j];
                        acc1 += c * src[-2 * j + 1];
                    }
                    dst_block[2 * m] = acc0;
                    dst_block[2 * m + 1] = acc1;
                } else {
                    for (int ch = 0; ch < channels; ++ch) {
                        float acc = 0.0f;
                        const float* src = buf.data() + static_cast<size_t>(center) * channels + ch;
                        for (int j = 0; j < Polyphase48kTo11025::kTapsPerPhase; ++j) {
                            acc += t[j] * src[-j * channels];
                        }
                        dst_block[m * channels + ch] = acc;
                    }
                }
            }
        }

        if (blocks > 0) {
            const size_t consumed_samples = static_cast<size_t>(blocks * Polyphase48kTo11025::kDown) * channels;
            buf.erase(buf.begin(), buf.begin() + static_cast<std::ptrdiff_t>(consumed_samples));
            total_out += static_cast<int64_t>(out_frames);
        }
        return static_cast<int64_t>(out_frames);
    }
};

}  // namespace

GS_EXPORT int64_t gs_extract_hashes(
    const float* pcm, uint64_t length, uint32_t sample_rate,
    double density, uint32_t mode,
    int32_t* out_pairs, uint64_t pair_capacity) noexcept {
    if ((length && !pcm) || (pair_capacity && !out_pairs) || mode > 1 || !sample_rate || density <= 0.0) {
        return -1;
    }
    try {
        return extract_single(pcm, length, sample_rate, density, mode, out_pairs, pair_capacity);
    } catch (...) {
        return -1;
    }
}

GS_EXPORT int64_t gs_overlap_peaks(
    const float* pcm, uint64_t length,
    uint8_t* out_peaks, uint64_t out_frames_cap) noexcept {
    try {
        return compute_overlap_peaks(pcm, length, out_peaks, out_frames_cap);
    } catch (...) {
        return -1;
    }
}

GS_EXPORT int gs_resampler_create(uint32_t channels, void** output) noexcept {
    if (!output || channels == 0 || channels > 8) return 1;
    *output = nullptr;
    try {
        *output = new StreamingResampler(static_cast<int>(channels));
        return 0;
    } catch (...) {
        return 2;
    }
}

GS_EXPORT void gs_resampler_reset(void* handle) noexcept {
    if (handle) static_cast<StreamingResampler*>(handle)->reset();
}

GS_EXPORT int64_t gs_resampler_process(void* handle, const float* in, uint64_t in_frames,
                                       float* out, uint64_t out_cap) noexcept {
    if (!handle || (in_frames && !in) || (out_cap && !out)) return -1;
    try {
        return static_cast<StreamingResampler*>(handle)->process(in, in_frames, out, out_cap);
    } catch (...) {
        return -1;
    }
}

GS_EXPORT void gs_resampler_free(void* handle) noexcept {
    delete static_cast<StreamingResampler*>(handle);
}

GS_EXPORT int gs_madvise_random(const void* ptr, uint64_t bytes) noexcept {
#ifdef _WIN32
    (void)ptr;
    (void)bytes;
    return 0;
#else
    if (!ptr || !bytes) return 0;
    const long page = sysconf(_SC_PAGESIZE);
    if (page <= 0) return -1;
    const auto addr = reinterpret_cast<uintptr_t>(ptr);
    const uintptr_t aligned = addr & ~static_cast<uintptr_t>(page - 1);
    const uint64_t len = bytes + (addr - aligned);
    return madvise(reinterpret_cast<void*>(aligned), static_cast<size_t>(len), MADV_RANDOM);
#endif
}
