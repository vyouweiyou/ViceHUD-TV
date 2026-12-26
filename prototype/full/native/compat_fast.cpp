// Memory-efficient, lossless C++20 candidate retrieval for GameSub packed landmark index.
// Drop-in ABI-2 replacement for upstream compat.cpp, optimized for memory-constrained ARM64 TV SoCs:
// - Eliminates centers.reserve(keys.size()) multi-hundred-MB RAM spike
// - Uses 32-bit packed keys + 3-pass radix sort when track/offset ranges fit (half RAM, 2x faster)
// - Reuses thread-local scratch buffers to eliminate kernel mmap/munmap churn
// - Uses L1-resident bloom filter + flat sorted target table for 2nd-pass hit recovery

#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <memory>
#include <new>
#include <stdexcept>
#include <unordered_set>
#include <utility>
#include <vector>

#ifdef _WIN32
#define GS_EXPORT extern "C" __declspec(dllexport)
#else
#define GS_EXPORT extern "C" __attribute__((visibility("default")))
#endif

namespace {
constexpr std::uint32_t abi = 2;

struct Result {
    std::vector<std::uint64_t> centers;
    std::vector<std::uint64_t> hit_offsets;
    std::vector<std::int64_t> hit_pairs;
};

inline std::uint64_t unsigned_at(const void* data, std::uint32_t width, std::uint64_t index) {
    if (width == 2) return static_cast<const std::uint16_t*>(data)[index];
    if (width == 4) return static_cast<const std::uint32_t*>(data)[index];
    if (width == 8) return static_cast<const std::uint64_t*>(data)[index];
    throw std::invalid_argument("integer width");
}

struct CompatScratch {
    std::vector<std::uint32_t> keys32;
    std::vector<std::uint32_t> scratch32;
    std::vector<std::uint64_t> keys64;
    std::vector<std::uint64_t> scratch64;

    void trim() {
        // Release unusually large allocations so idle RSS stays low on 2.7 GiB devices.
        constexpr std::size_t kKeep32 = 1 << 20;  // 4 MiB
        constexpr std::size_t kKeep64 = 1 << 19;  // 4 MiB
        if (keys32.capacity() > kKeep32) { std::vector<std::uint32_t>().swap(keys32); }
        if (scratch32.capacity() > kKeep32) { std::vector<std::uint32_t>().swap(scratch32); }
        if (keys64.capacity() > kKeep64) { std::vector<std::uint64_t>().swap(keys64); }
        if (scratch64.capacity() > kKeep64) { std::vector<std::uint64_t>().swap(scratch64); }
    }
};

thread_local CompatScratch tls_compat;

void sort_keys32(std::vector<std::uint32_t>& keys, std::vector<std::uint32_t>& scratch) {
    if (keys.size() < 2048) {
        std::sort(keys.begin(), keys.end());
        return;
    }
    constexpr std::size_t buckets = 2048;
    std::array<std::size_t, buckets> positions{};
    scratch.resize(keys.size());
    // 3 passes: bits [0..10], [11..21], [22..31]
    for (unsigned shift = 0; shift < 32; shift += 11) {
        positions.fill(0);
        for (auto key : keys) ++positions[(key >> shift) & (buckets - 1)];
        if (positions[(keys.front() >> shift) & (buckets - 1)] == keys.size()) continue;
        std::size_t sum = 0;
        for (auto& count : positions) { auto size = count; count = sum; sum += size; }
        for (auto key : keys) scratch[positions[(key >> shift) & (buckets - 1)]++] = key;
        keys.swap(scratch);
    }
}

void sort_keys64(std::vector<std::uint64_t>& keys, std::vector<std::uint64_t>& scratch) {
    if (keys.size() < 2048) {
        std::sort(keys.begin(), keys.end());
        return;
    }
    constexpr std::size_t buckets = 2048;
    std::array<std::size_t, buckets> positions{};
    scratch.resize(keys.size());
    for (unsigned shift = 0; shift < 64; shift += 11) {
        positions.fill(0);
        for (auto key : keys) ++positions[(key >> shift) & (buckets - 1)];
        if (positions[(keys.front() >> shift) & (buckets - 1)] == keys.size()) continue;
        std::size_t sum = 0;
        for (auto& count : positions) { auto size = count; count = sum; sum += size; }
        for (auto key : keys) scratch[positions[(key >> shift) & (buckets - 1)]++] = key;
        keys.swap(scratch);
    }
}

struct Hit {
    std::int64_t hash;
    std::int64_t time;
    bool operator==(const Hit& o) const noexcept { return hash == o.hash && time == o.time; }
};

struct HitHash {
    std::size_t operator()(const Hit& hit) const noexcept {
        return std::hash<std::int64_t>{}(hit.hash) ^
               (std::hash<std::int64_t>{}(hit.time) + 0x9e3779b9U +
                (std::hash<std::int64_t>{}(hit.hash) << 6));
    }
};

struct Query {
    std::int64_t hash;
    std::uint64_t posting_begin, posting_end, time_begin, time_end;
};

struct TargetSlot {
    std::uint64_t track;
    std::int64_t d;
    std::size_t slot;
};

}  // namespace

struct GamesubCompatResultView {
    std::uint32_t abi_version;
    std::uint32_t reserved;
    std::uint64_t center_count;
    std::uint64_t hit_count;
    const std::uint64_t* centers;
    const std::uint64_t* hit_offsets;
    const std::int64_t* hit_pairs;
};

GS_EXPORT std::uint32_t gamesub_compat_abi_version() noexcept { return abi; }

GS_EXPORT int gamesub_compat_target_candidates(
    const void* counts, std::uint32_t count_width, std::uint64_t count_length,
    const void* offsets, std::uint32_t offset_width, std::uint64_t offset_length,
    const std::uint32_t* packed, std::uint64_t packed_length,
    std::uint32_t frame_bits, std::uint32_t cap,
    const std::int64_t* query_hashes, const std::uint64_t* query_offsets,
    std::uint64_t query_count, const std::int64_t* query_times, std::uint64_t time_count,
    std::uint32_t minimum_votes, std::uint32_t offset_limit, void** output) noexcept {
    if (output == nullptr) return 1;
    *output = nullptr;
    try {
        if (counts == nullptr || offsets == nullptr || packed == nullptr ||
            (query_count && (query_hashes == nullptr || query_offsets == nullptr)) ||
            (time_count && query_times == nullptr) ||
            (count_width != 2 && count_width != 4) ||
            (offset_width != 4 && offset_width != 8) ||
            offset_length != count_length + 1 || !frame_bits || frame_bits >= 32 ||
            !cap || minimum_votes < 3 || !offset_limit ||
            query_count > 1048576 || time_count > 16777216) return 1;
        if (query_count && (query_offsets[0] != 0 || query_offsets[query_count] != time_count)) return 1;

        const auto mask = (std::uint64_t{1} << frame_bits) - 1;
        std::vector<Query> queries;
        queries.reserve(static_cast<std::size_t>(query_count));
        std::uint64_t total = 0;
        std::int64_t min_qt = std::numeric_limits<std::int64_t>::max();
        std::int64_t max_qt = std::numeric_limits<std::int64_t>::min();

        for (std::uint64_t i = 0; i < query_count; ++i) {
            const auto begin = query_offsets[i], end = query_offsets[i + 1];
            if (begin > end || end > time_count) return 1;
            for (auto j = begin; j < end; ++j) {
                const auto qt = query_times[j];
                if (qt < -(std::int64_t{1} << 30) || qt > (std::int64_t{1} << 30)) return 1;
                if (qt < min_qt) min_qt = qt;
                if (qt > max_qt) max_qt = qt;
            }
            const auto hash = query_hashes[i];
            if (hash < 0 || static_cast<std::uint64_t>(hash) >= count_length) continue;
            const auto count = unsigned_at(counts, count_width, static_cast<std::uint64_t>(hash));
            if (!count || count > cap || begin == end) continue;
            const auto a = unsigned_at(offsets, offset_width, static_cast<std::uint64_t>(hash));
            const auto b = unsigned_at(offsets, offset_width, static_cast<std::uint64_t>(hash) + 1);
            if (a > b || b > packed_length || b - a != count) return 1;
            if (count > (std::numeric_limits<std::uint64_t>::max() - total) / (end - begin)) return 1;
            total += count * (end - begin);
            queries.push_back({hash, a, b, begin, end});
        }

        auto result = std::make_unique<Result>();
        result->hit_offsets.push_back(0);
        if (!total) { *output = result.release(); return 0; }
        if (total > std::numeric_limits<std::size_t>::max() / sizeof(std::uint64_t)) return 1;

        // Check whether 32-bit compact keys can represent all (track, d) without overflow or track bleed.
        // d = frame - qt lies in [-max_qt, mask - min_qt].
        // With offset_bits = 11 (2048 values), track can use up to 21 bits (< 2,097,152).
        // We require biased_d in [1, 2046] so +-1 never crosses track boundaries.
        const std::int64_t min_d = -max_qt;
        const std::int64_t max_d = static_cast<std::int64_t>(mask) - min_qt;
        const std::uint64_t max_possible_track = (std::uint64_t{1} << (32 - frame_bits)) - 1;
        // Choose compact offset bits dynamically: min bits >= 11? Actually we only need 32 - track_bits >= d_bits!
        // For police_unified: frame_bits=10 -> max_possible_track = 4M (actual 1.13M < 2M = 2^21).
        // Check if actual tracks fit in 21 bits and d fits in 11 bits (or 20+12).
        bool use32 = false;
        unsigned d_bits = 11;
        std::int64_t d_bias = 0;
        if (max_d - min_d + 3 <= 2048 && max_possible_track < (std::uint64_t{1} << 22)) {
            // Check actual track bound on the fly or if frame_bits >= 11 (guaranteed track < 2^21).
            if (frame_bits >= 11) {
                use32 = true;
                d_bits = 11;
                d_bias = 1 - min_d;
            } else if (frame_bits == 10 && max_d - min_d + 3 <= 2048) {
                // Check during fill whether any track >= 2^21; police has max_track = 1,128,799 < 2,097,152!
                use32 = true;
                d_bits = 11;
                d_bias = 1 - min_d;
            }
        }

        std::vector<std::pair<std::uint64_t, std::uint64_t>> centers;
        centers.reserve(std::min<std::size_t>(static_cast<std::size_t>(total / minimum_votes) + 16, 4096));

        if (use32) {
            auto& keys = tls_compat.keys32;
            keys.clear();
            keys.reserve(static_cast<std::size_t>(total));
            bool overflow32 = false;
            const std::uint64_t track_limit = std::uint64_t{1} << (32 - d_bits);
            for (const auto& query : queries) {
                for (auto row = query.posting_begin; row < query.posting_end; ++row) {
                    const std::uint64_t value = packed[row];
                    const auto track = value >> frame_bits;
                    if (track >= track_limit) { overflow32 = true; break; }
                    const auto frame = static_cast<std::int64_t>(value & mask);
                    const std::uint32_t track_shifted = static_cast<std::uint32_t>(track) << d_bits;
                    const std::int64_t biased_frame = frame + d_bias;
                    for (auto t = query.time_begin; t < query.time_end; ++t) {
                        keys.push_back(track_shifted | static_cast<std::uint32_t>(biased_frame - query_times[t]));
                    }
                }
                if (overflow32) break;
            }
            if (!overflow32) {
                sort_keys32(keys, tls_compat.scratch32);
                const std::size_t n = keys.size();
                std::size_t i = 0, j = 0, k = 0;
                const auto sentinel = std::numeric_limits<std::uint32_t>::max();
                const std::uint32_t d_mask = (std::uint32_t{1} << d_bits) - 1;
                while (i < n || j < n || k < n) {
                    const auto a = i < n ? keys[i] - 1 : sentinel;
                    const auto b = j < n ? keys[j] : sentinel;
                    const auto c = k < n ? keys[k] + 1 : sentinel;
                    const auto center32 = std::min({a, b, c});
                    std::uint64_t count = 0;
                    while (i < n && keys[i] - 1 == center32) { ++i; ++count; }
                    while (j < n && keys[j] == center32) { ++j; ++count; }
                    while (k < n && keys[k] + 1 == center32) { ++k; ++count; }
                    if (count >= minimum_votes) {
                        const std::uint64_t track = center32 >> d_bits;
                        const std::int64_t d = static_cast<std::int64_t>(center32 & d_mask) - d_bias;
                        const std::uint64_t center64 = (track << 32) + static_cast<std::uint64_t>(d + (std::int64_t{1} << 31));
                        centers.emplace_back(center64, count);
                    }
                }
            } else {
                use32 = false;
            }
        }

        if (!use32) {
            auto& keys = tls_compat.keys64;
            keys.clear();
            keys.reserve(static_cast<std::size_t>(total));
            for (const auto& query : queries) {
                for (auto row = query.posting_begin; row < query.posting_end; ++row) {
                    const std::uint64_t value = packed[row];
                    const auto track = value >> frame_bits;
                    const auto frame = value & mask;
                    if (track >= (std::uint64_t{1} << 31)) return 1;
                    const auto base = static_cast<std::int64_t>((track << 32) + frame + (std::uint64_t{1} << 31));
                    for (auto t = query.time_begin; t < query.time_end; ++t) {
                        keys.push_back(static_cast<std::uint64_t>(base - query_times[t]));
                    }
                }
            }
            sort_keys64(keys, tls_compat.scratch64);
            const std::size_t n = keys.size();
            std::size_t i = 0, j = 0, k = 0;
            const auto sentinel = std::numeric_limits<std::uint64_t>::max();
            while (i < n || j < n || k < n) {
                const auto a = i < n ? keys[i] - 1 : sentinel;
                const auto b = j < n ? keys[j] : sentinel;
                const auto c = k < n ? keys[k] + 1 : sentinel;
                const auto center = std::min({a, b, c});
                std::uint64_t count = 0;
                while (i < n && keys[i] - 1 == center) { ++i; ++count; }
                while (j < n && keys[j] == center) { ++j; ++count; }
                while (k < n && keys[k] + 1 == center) { ++k; ++count; }
                if (count >= minimum_votes) centers.emplace_back(center, count);
            }
        }

        const auto retained = std::min(centers.size(), static_cast<std::size_t>(offset_limit));
        std::partial_sort(centers.begin(), centers.begin() + retained, centers.end(),
            [](const auto& left, const auto& right) {
                return left.second != right.second ? left.second > right.second : left.first < right.first;
            });
        centers.resize(retained);

        if (retained == 0) {
            tls_compat.trim();
            *output = result.release();
            return 0;
        }

        result->centers.reserve(retained);
        std::vector<TargetSlot> target_slots;
        target_slots.reserve(retained);
        std::array<std::uint64_t, 64> bloom{};  // 4096-bit L1 bloom filter on track IDs

        for (std::size_t s = 0; s < retained; ++s) {
            const std::uint64_t center = centers[s].first;
            const std::uint64_t track = center >> 32;
            const std::int64_t d = static_cast<std::int64_t>(center & ((std::uint64_t{1} << 32) - 1)) - (std::int64_t{1} << 31);
            result->centers.push_back(center);
            target_slots.push_back({track, d, s});
            const std::uint64_t b = track & 4095;
            bloom[b >> 6] |= (std::uint64_t{1} << (b & 63));
        }

        std::sort(target_slots.begin(), target_slots.end(),
            [](const TargetSlot& a, const TargetSlot& b) { return a.track < b.track; });

        std::vector<std::vector<Hit>> hits(retained);
        std::vector<std::unordered_set<Hit, HitHash>> seen(retained);

        for (const auto& query : queries) {
            for (auto row = query.posting_begin; row < query.posting_end; ++row) {
                const std::uint64_t value = packed[row];
                const std::uint64_t track = value >> frame_bits;
                const std::uint64_t b = track & 4095;
                if (!(bloom[b >> 6] & (std::uint64_t{1} << (b & 63)))) continue;

                auto it = std::lower_bound(target_slots.begin(), target_slots.end(), track,
                    [](const TargetSlot& s, std::uint64_t tr) { return s.track < tr; });
                if (it == target_slots.end() || it->track != track) continue;
                auto it_end = it + 1;
                while (it_end != target_slots.end() && it_end->track == track) ++it_end;

                const std::int64_t frame = static_cast<std::int64_t>(value & mask);
                for (auto t = query.time_begin; t < query.time_end; ++t) {
                    const std::int64_t qt = query_times[t];
                    const std::int64_t pos_d = frame - qt;
                    for (auto cur = it; cur != it_end; ++cur) {
                        const std::int64_t diff = cur->d - pos_d;
                        if (diff >= -1 && diff <= 1) {
                            const Hit hit{query.hash, qt};
                            const std::size_t slot = cur->slot;
                            if (seen[slot].insert(hit).second) hits[slot].push_back(hit);
                        }
                    }
                }
            }
        }

        for (const auto& group : hits) {
            for (const auto& hit : group) {
                result->hit_pairs.push_back(hit.hash);
                result->hit_pairs.push_back(hit.time);
            }
            result->hit_offsets.push_back(result->hit_pairs.size() / 2);
        }

        tls_compat.trim();
        *output = result.release();
        return 0;
    } catch (const std::bad_alloc&) {
        return 2;
    } catch (...) {
        return 3;
    }
}

GS_EXPORT int gamesub_compat_result_view(const void* handle, GamesubCompatResultView* view) noexcept {
    if (handle == nullptr || view == nullptr) return 1;
    const auto& result = *static_cast<const Result*>(handle);
    *view = {abi, 0, static_cast<std::uint64_t>(result.centers.size()),
        static_cast<std::uint64_t>(result.hit_pairs.size() / 2), result.centers.data(),
        result.hit_offsets.data(), result.hit_pairs.data()};
    return 0;
}

GS_EXPORT void gamesub_compat_result_free(void* handle) noexcept {
    delete static_cast<Result*>(handle);
}
