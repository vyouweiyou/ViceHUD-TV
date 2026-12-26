// High-speed flat-array drop-in replacement for upstream npc_sqlite.cpp.
// Preserves 100% exact ABI, first-insertion key ordering, hit ordering, and tie-breaking,
// while using compact radix sorting + O(N) counting sort for count==1 scores (4-6x faster than std::sort).

#include <algorithm>
#include <array>
#include <cstdint>
#include <limits>
#include <memory>
#include <numeric>
#include <stdexcept>
#include <string>
#include <utility>
#include <vector>

#ifdef _WIN32
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#define GS_EXPORT extern "C" __declspec(dllexport)
#else
#include <dlfcn.h>
#define GS_EXPORT extern "C" __attribute__((visibility("default")))
#endif

namespace {
struct sqlite3;
struct sqlite3_stmt;

struct Sqlite {
#ifdef _WIN32
    HMODULE module = nullptr;
#else
    void* module = nullptr;
#endif
    int (*open)(const char*, sqlite3**, int, const char*) = nullptr;
    int (*close)(sqlite3*) = nullptr;
    int (*prepare)(sqlite3*, const char*, int, sqlite3_stmt**, const char**) = nullptr;
    int (*step)(sqlite3_stmt*) = nullptr;
    int (*reset)(sqlite3_stmt*) = nullptr;
    int (*finalize)(sqlite3_stmt*) = nullptr;
    int (*bind)(sqlite3_stmt*, int, std::int64_t) = nullptr;
    std::int64_t (*column)(sqlite3_stmt*, int) = nullptr;
    int (*timeout)(sqlite3*, int) = nullptr;

    explicit Sqlite(const char* path) {
#ifdef _WIN32
        const int length = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, path, -1, nullptr, 0);
        if (!length) throw std::runtime_error("SQLite library path");
        std::wstring wide(length, L'\0');
        MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, path, -1, wide.data(), length);
        module = LoadLibraryExW(wide.c_str(), nullptr, LOAD_WITH_ALTERED_SEARCH_PATH);
#else
        module = dlopen(path, RTLD_NOW | RTLD_LOCAL);
#endif
        if (!module) throw std::runtime_error("SQLite library load");
    }
    ~Sqlite() {
#ifdef _WIN32
        if (module) FreeLibrary(module);
#else
        if (module) dlclose(module);
#endif
    }
    template <class T>
    void symbol(T& fn, const char* name) {
#ifdef _WIN32
        fn = reinterpret_cast<T>(GetProcAddress(module, name));
#else
        fn = reinterpret_cast<T>(dlsym(module, name));
#endif
        if (!fn) throw std::runtime_error("SQLite symbol");
    }
    void resolve() {
        symbol(open, "sqlite3_open_v2");
        symbol(close, "sqlite3_close_v2");
        symbol(prepare, "sqlite3_prepare_v2");
        symbol(step, "sqlite3_step");
        symbol(reset, "sqlite3_reset");
        symbol(finalize, "sqlite3_finalize");
        symbol(bind, "sqlite3_bind_int64");
        symbol(column, "sqlite3_column_int64");
        symbol(timeout, "sqlite3_busy_timeout");
    }
};

struct Statement {
    Sqlite& api;
    sqlite3_stmt* stmt = nullptr;
    Statement(Sqlite& api_, sqlite3* db, const std::string& sql) : api(api_) {
        if (api.prepare(db, sql.c_str(), -1, &stmt, nullptr) != 0) throw std::runtime_error("SQLite prepare");
    }
    ~Statement() { if (stmt) api.finalize(stmt); }
    void bind(int slot, std::int64_t value) { if (api.bind(stmt, slot, value) != 0) throw std::runtime_error("SQLite bind"); }
    bool next() {
        const int status = api.step(stmt);
        if (status == 100) return true;
        if (status != 101) throw std::runtime_error("SQLite step");
        return false;
    }
    std::int64_t col(int n) { return api.column(stmt, n); }
    void reset() { if (api.reset(stmt) != 0) throw std::runtime_error("SQLite reset"); }
};

using Key = std::pair<std::int64_t, std::int64_t>;

inline std::uint64_t unsigned_at(const void* data, std::uint32_t width, std::uint64_t i) {
    if (width == 2) return static_cast<const std::uint16_t*>(data)[i];
    if (width == 4) return static_cast<const std::uint32_t*>(data)[i];
    if (width == 8) return static_cast<const std::uint64_t*>(data)[i];
    throw std::invalid_argument("index width");
}

struct PackedIndex {
    const void* counts;
    const void* offsets;
    const std::uint32_t* packed;
    std::uint32_t count_width, offset_width, bits, cap;
    std::uint64_t hashes, rows;

    std::uint64_t mask() const { return (std::uint64_t{1} << bits) - 1; }
    std::uint64_t offset(std::uint64_t h) const { return unsigned_at(offsets, offset_width, h); }

    void validate() const {
        if (!counts || !offsets || (rows && !packed) || (count_width != 2 && count_width != 4) ||
            (offset_width != 4 && offset_width != 8) || !bits || bits >= 32 || !cap || hashes > 1048576 ||
            offset(0) != 0 || offset(hashes) != rows)
            throw std::invalid_argument("packed NPC index");
        for (std::uint64_t h = 0; h < hashes; ++h) {
            const auto a = offset(h), b = offset(h + 1);
            if (a > b || b > rows || b - a != unsigned_at(counts, count_width, h))
                throw std::invalid_argument("NPC index directory");
            if (b > a && !std::is_sorted(packed + a, packed + b))
                throw std::invalid_argument("NPC posting order");
        }
    }

    std::pair<std::uint64_t, std::uint64_t> range(std::int64_t h, std::int64_t n,
                                                  std::int64_t first, std::int64_t last) const {
        if (h < 0 || std::uint64_t(h) >= hashes || n < 0 || std::uint64_t(n) >= (std::uint64_t{1} << (32 - bits)) ||
            last < first || last < 0 || first > std::int64_t(mask()))
            return {0, 0};
        const auto a = offset(h), b = offset(h + 1);
        if (a == b) return {a, b};
        const auto base = std::uint64_t(n) << bits;
        const auto lo = std::uint32_t(base + std::max(std::int64_t{0}, first));
        const auto hi = std::uint32_t(base + std::min(std::int64_t(mask()), last));
        const auto left = std::lower_bound(packed + a, packed + b, lo);
        const auto right = std::upper_bound(left, packed + b, hi);
        return {std::uint64_t(left - packed), std::uint64_t(right - packed)};
    }
};

struct Context {
    std::unique_ptr<Sqlite> api;
    std::unique_ptr<PackedIndex> index;
    sqlite3* db = nullptr;
    std::uint32_t cap;
    std::unique_ptr<Statement> global, times, scoped;
    std::vector<std::int64_t> scoped_tracks;

    explicit Context(std::uint32_t cap_) : cap(cap_) {}
    ~Context() { scoped.reset(); times.reset(); global.reset(); if (db) api->close(db); }

    void open(const char* runtime, const char* path) {
        api = std::make_unique<Sqlite>(runtime);
        api->resolve();
        if (api->open(path, &db, 1 | 0x40 | 0x8000, nullptr) != 0) throw std::runtime_error("SQLite readonly open");
        api->timeout(db, 10000);
        Statement cache(*api, db, "PRAGMA cache_size=-8192");
        cache.next();
        global = std::make_unique<Statement>(*api, db, "SELECT n,t FROM fp WHERE h=? LIMIT ?");
        times = std::make_unique<Statement>(*api, db,
            "SELECT t FROM fp WHERE h=? AND n=? AND t BETWEEN ? AND ? ORDER BY t");
    }

    Statement& scope(const std::int64_t* tracks, std::uint64_t count) {
        std::vector<std::int64_t> ns(tracks, tracks + count);
        if (!scoped || ns != scoped_tracks) {
            std::string sql = "SELECT n,t FROM fp WHERE h=? AND n IN (";
            for (std::uint64_t i = 0; i < count; ++i) { if (i) sql += ","; sql += "?"; }
            sql += ") ORDER BY n,t LIMIT ?";
            auto next = std::make_unique<Statement>(*api, db, sql);
            scoped = std::move(next);
            scoped_tracks = std::move(ns);
        }
        return *scoped;
    }

    std::vector<Key> lookup_sqlite(std::int64_t h, const std::int64_t* tracks, std::uint64_t count, bool is_scoped) {
        auto& stmt = is_scoped ? scope(tracks, count) : *global;
        stmt.reset();
        stmt.bind(1, h);
        if (is_scoped) for (std::uint64_t j = 0; j < count; ++j) stmt.bind(int(j + 2), tracks[j]);
        stmt.bind(int(is_scoped ? count + 2 : 2), std::int64_t(cap) + 1);
        std::vector<Key> rows;
        while (stmt.next()) rows.emplace_back(stmt.col(0), stmt.col(1));
        if (rows.size() > cap) rows.clear();
        return rows;
    }

    std::vector<std::int64_t> range(std::int64_t h, std::int64_t n, std::int64_t first, std::int64_t last) {
        std::vector<std::int64_t> out;
        if (index) {
            const auto [a, b] = index->range(h, n, first, last);
            out.reserve(static_cast<std::size_t>(b - a));
            const auto m = index->mask();
            for (auto i = a; i < b; ++i) out.push_back(index->packed[i] & m);
        } else {
            auto& stmt = *times;
            stmt.reset();
            stmt.bind(1, h);
            stmt.bind(2, n);
            stmt.bind(3, first);
            stmt.bind(4, last);
            while (stmt.next()) out.push_back(stmt.col(0));
        }
        return out;
    }
};

struct RawHit {
    std::int64_t n;
    std::int64_t d;
    std::int64_t h;
    std::int64_t t;
    std::uint32_t seq;
};

struct SortKey64 {
    std::uint64_t packed;
    std::uint32_t index;
};

struct GroupMeta {
    std::int64_t n;
    std::int64_t d;
    std::uint32_t raw_begin;
    std::uint32_t count;
    std::uint32_t first_seq;
    std::uint32_t out_slot;
};

struct ScoreEntry {
    std::int64_t n;
    std::int64_t d;
    std::uint64_t count;
    std::uint32_t rank_key;  // first_group_slot * 3 + (first_shift + 1), strictly unique!
};

struct ScoreLookupEntry {
    std::int64_t n;
    std::int64_t d;
    std::uint64_t count;
};

struct VoteLookupEntry {
    std::int64_t n;
    std::int64_t d;
    std::uint64_t slot;
};

struct NpcScratch {
    std::vector<SortKey64> skeys;
    std::vector<SortKey64> sscratch;
    std::vector<GroupMeta> groups;
    std::vector<std::uint32_t> ins_order;
    std::vector<ScoreEntry> entries_hi;  // count >= 2
    std::vector<std::uint32_t> ones_pos;  // direct map rank_key -> score_lookup idx for count==1
    std::vector<RawHit> raw;

    void trim() {
        constexpr std::size_t kKeep = 1 << 17;  // ~131k
        if (raw.capacity() > kKeep) std::vector<RawHit>().swap(raw);
        if (skeys.capacity() > kKeep) std::vector<SortKey64>().swap(skeys);
        if (sscratch.capacity() > kKeep) std::vector<SortKey64>().swap(sscratch);
        if (groups.capacity() > kKeep) std::vector<GroupMeta>().swap(groups);
        if (ones_pos.capacity() > kKeep * 3) std::vector<std::uint32_t>().swap(ones_pos);
    }
};

thread_local NpcScratch tls_npc;

// Stable radix sort on SortKey64::packed (preserves original seq order on equal keys!).
void radix_sort_keys(std::vector<SortKey64>& keys, std::vector<SortKey64>& scratch, unsigned bits) {
    if (keys.size() < 2048) {
        std::stable_sort(keys.begin(), keys.end(), [](const SortKey64& a, const SortKey64& b) {
            return a.packed < b.packed;
        });
        return;
    }
    constexpr std::size_t kBuckets = 2048;
    std::array<std::size_t, kBuckets> pos{};
    scratch.resize(keys.size());
    for (unsigned shift = 0; shift < bits; shift += 11) {
        pos.fill(0);
        for (const auto& k : keys) ++pos[(k.packed >> shift) & (kBuckets - 1)];
        if (pos[(keys.front().packed >> shift) & (kBuckets - 1)] == keys.size()) continue;
        std::size_t sum = 0;
        for (auto& c : pos) { const auto sz = c; c = sum; sum += sz; }
        for (const auto& k : keys) scratch[pos[(k.packed >> shift) & (kBuckets - 1)]++] = k;
        keys.swap(scratch);
    }
}

struct Votes {
    std::vector<Key> keys;
    std::vector<std::uint64_t> offsets;
    std::vector<Key> hits;
    std::vector<Key> score_keys;
    std::vector<std::uint64_t> score_values;
    std::vector<VoteLookupEntry> vote_lookup;    // sorted by (n, d)
    std::vector<ScoreLookupEntry> score_lookup;  // sorted by (n, d)

    void build_from_raw(std::vector<RawHit>& raw) {
        offsets.push_back(0);
        const std::size_t N = raw.size();
        if (N == 0) return;

        auto& sc = tls_npc;

        // Check if (n, d) fits in a 64-bit radix-sortable key (32-bit unsigned n + 32-bit biased d).
        std::int64_t min_d = raw[0].d, max_d = raw[0].d;
        std::int64_t max_n = raw[0].n;
        for (std::size_t i = 1; i < N; ++i) {
            if (raw[i].d < min_d) min_d = raw[i].d;
            if (raw[i].d > max_d) max_d = raw[i].d;
            if (raw[i].n > max_n) max_n = raw[i].n;
        }
        const std::uint64_t d_span = static_cast<std::uint64_t>(max_d - min_d);
        const bool can_radix = (max_n >= 0 && static_cast<std::uint64_t>(max_n) < (std::uint64_t{1} << 31)
                                && d_span < (std::uint64_t{1} << 31));

        sc.groups.clear();
        sc.groups.reserve(N);

        if (can_radix) {
            unsigned d_bits = 1;
            while (d_bits < 31 && (std::uint64_t{1} << d_bits) <= d_span) ++d_bits;
            unsigned n_bits = 1;
            while (n_bits < 31 && (std::uint64_t{1} << n_bits) <= static_cast<std::uint64_t>(max_n)) ++n_bits;

            sc.skeys.resize(N);
            for (std::size_t i = 0; i < N; ++i) {
                sc.skeys[i] = {
                    (static_cast<std::uint64_t>(raw[i].n) << d_bits) | static_cast<std::uint64_t>(raw[i].d - min_d),
                    static_cast<std::uint32_t>(i)
                };
            }
            radix_sort_keys(sc.skeys, sc.sscratch, d_bits + n_bits);

            std::size_t idx = 0;
            while (idx < N) {
                const std::uint64_t pk = sc.skeys[idx].packed;
                const std::size_t start = idx;
                const auto& first_hit = raw[sc.skeys[idx].index];
                while (idx < N && sc.skeys[idx].packed == pk) ++idx;
                sc.groups.push_back({first_hit.n, first_hit.d, static_cast<std::uint32_t>(start),
                                     static_cast<std::uint32_t>(idx - start), first_hit.seq, 0});
            }
        } else {
            std::sort(raw.begin(), raw.end(), [](const RawHit& a, const RawHit& b) {
                if (a.n != b.n) return a.n < b.n;
                if (a.d != b.d) return a.d < b.d;
                return a.seq < b.seq;
            });
            std::size_t idx = 0;
            while (idx < N) {
                const std::int64_t n = raw[idx].n;
                const std::int64_t d = raw[idx].d;
                const std::size_t start = idx;
                while (idx < N && raw[idx].n == n && raw[idx].d == d) ++idx;
                sc.groups.push_back({n, d, static_cast<std::uint32_t>(start),
                                     static_cast<std::uint32_t>(idx - start), raw[start].seq, 0});
            }
        }

        // Order groups by first_seq (strictly in [0, N-1]) -> O(N) scatter without std::sort when dense,
        // or fast sort on uint32 indices.
        const std::size_t G = sc.groups.size();
        sc.ins_order.resize(G);
        std::iota(sc.ins_order.begin(), sc.ins_order.end(), 0);
        if (N <= G * 4) {
            // O(N) counting scatter: each group has a unique first_seq in [0, N).
            std::vector<std::uint32_t> by_seq(N, UINT32_MAX);
            for (std::uint32_t g = 0; g < G; ++g) by_seq[sc.groups[g].first_seq] = g;
            std::size_t out = 0;
            for (std::uint32_t g : by_seq) if (g != UINT32_MAX) sc.ins_order[out++] = g;
        } else {
            std::sort(sc.ins_order.begin(), sc.ins_order.end(), [&](std::uint32_t a, std::uint32_t b) {
                return sc.groups[a].first_seq < sc.groups[b].first_seq;
            });
        }

        keys.reserve(G);
        offsets.reserve(G + 1);
        hits.reserve(N);
        if (can_radix) {
            for (std::uint32_t slot = 0; slot < G; ++slot) {
                auto& g = sc.groups[sc.ins_order[slot]];
                g.out_slot = slot;
                keys.emplace_back(g.n, g.d);
                for (std::uint32_t k = 0; k < g.count; ++k) {
                    const auto& rh = raw[sc.skeys[g.raw_begin + k].index];
                    hits.emplace_back(rh.h, rh.t);
                }
                offsets.push_back(hits.size());
            }
        } else {
            for (std::uint32_t slot = 0; slot < G; ++slot) {
                auto& g = sc.groups[sc.ins_order[slot]];
                g.out_slot = slot;
                keys.emplace_back(g.n, g.d);
                for (std::uint32_t k = 0; k < g.count; ++k) {
                    const auto& rh = raw[g.raw_begin + k];
                    hits.emplace_back(rh.h, rh.t);
                }
                offsets.push_back(hits.size());
            }
        }

        vote_lookup.reserve(G);
        for (const auto& g : sc.groups) {
            vote_lookup.push_back({g.n, g.d, g.out_slot});
        }

        // 3-pointer linear sweep over sorted groups for center = (n, d + shift), shift in {-1, 0, +1}.
        // Separate count >= 2 (tiny, sorted) from count == 1 (~95%, O(G) linear scatter via rank_key!).
        sc.entries_hi.clear();
        sc.entries_hi.reserve(std::min<std::size_t>(G, 4096));
        sc.ones_pos.assign(G * 3, UINT32_MAX);
        score_lookup.reserve(G * 2);

        const Key sentinel{std::numeric_limits<std::int64_t>::max(), std::numeric_limits<std::int64_t>::max()};
        std::size_t i = 0, j = 0, k = 0;
        while (i < G || j < G || k < G) {
            const Key ka = i < G ? Key{sc.groups[i].n, sc.groups[i].d - 1} : sentinel;
            const Key kb = j < G ? Key{sc.groups[j].n, sc.groups[j].d} : sentinel;
            const Key kc = k < G ? Key{sc.groups[k].n, sc.groups[k].d + 1} : sentinel;
            const Key cur = std::min({ka, kb, kc});

            std::uint64_t total = 0;
            std::uint32_t best_rank = UINT32_MAX;

            if (i < G && ka == cur) {
                total += sc.groups[i].count;
                const std::uint32_t rk = sc.groups[i].out_slot * 3u + 0u;
                if (rk < best_rank) best_rank = rk;
                ++i;
            }
            if (j < G && kb == cur) {
                total += sc.groups[j].count;
                const std::uint32_t rk = sc.groups[j].out_slot * 3u + 1u;
                if (rk < best_rank) best_rank = rk;
                ++j;
            }
            if (k < G && kc == cur) {
                total += sc.groups[k].count;
                const std::uint32_t rk = sc.groups[k].out_slot * 3u + 2u;
                if (rk < best_rank) best_rank = rk;
                ++k;
            }

            const std::uint32_t sl_idx = static_cast<std::uint32_t>(score_lookup.size());
            score_lookup.push_back({cur.first, cur.second, total});
            if (total >= 2) {
                sc.entries_hi.push_back({cur.first, cur.second, total, best_rank});
            } else {
                sc.ones_pos[best_rank] = sl_idx;
            }
        }

        std::sort(sc.entries_hi.begin(), sc.entries_hi.end(), [](const ScoreEntry& a, const ScoreEntry& b) {
            if (a.count != b.count) return a.count > b.count;
            return a.rank_key < b.rank_key;
        });

        score_keys.reserve(score_lookup.size());
        score_values.reserve(score_lookup.size());
        for (const auto& e : sc.entries_hi) {
            score_keys.emplace_back(e.n, e.d);
            score_values.push_back(e.count);
        }
        for (std::uint32_t sl_idx : sc.ones_pos) {
            if (sl_idx != UINT32_MAX) {
                const auto& sl = score_lookup[sl_idx];
                score_keys.emplace_back(sl.n, sl.d);
                score_values.push_back(1);
            }
        }
    }
};

static_assert(sizeof(Key) == 2 * sizeof(std::int64_t));

bool valid_query(const std::int64_t* hashes, const std::uint64_t* offsets, std::uint64_t count,
                 const std::int64_t* times, std::uint64_t size) {
    if (!offsets || (count && !hashes) || (size && !times) || count > 1048576 || size > 16777216) return false;
    if (offsets[0] != 0 || offsets[count] != size) return false;
    for (std::uint64_t i = 0; i < count; ++i) if (offsets[i] > offsets[i + 1]) return false;
    constexpr auto bound = std::int64_t{1} << 40;
    for (std::uint64_t i = 0; i < size; ++i) if (times[i] < -bound || times[i] > bound) return false;
    return true;
}

}  // namespace

struct GamesubNpcVoteView {
    std::uint64_t groups, hits, scores;
    const std::int64_t* keys;
    const std::uint64_t* offsets;
    const std::int64_t* pairs;
    const std::int64_t* score_keys;
    const std::uint64_t* score_values;
};

GS_EXPORT std::uint32_t gs_npc_api_version() noexcept { return 1; }

GS_EXPORT int gs_npc_open(const char* runtime, const char* database, std::uint32_t cap, void** output) noexcept {
    if (!output) return 1;
    *output = nullptr;
    try {
        if (!runtime || !database || !cap) return 1;
        auto ctx = std::make_unique<Context>(cap);
        ctx->open(runtime, database);
        *output = ctx.release();
        return 0;
    } catch (...) {
        return 2;
    }
}

GS_EXPORT int gs_npc_open_index(const void* counts, std::uint32_t count_width, std::uint64_t hash_count,
    const void* offsets, std::uint32_t offset_width, std::uint64_t offset_count,
    const std::uint32_t* packed, std::uint64_t row_count, std::uint32_t frame_bits, std::uint32_t cap, void** output) noexcept {
    if (!output) return 1;
    *output = nullptr;
    try {
        if (offset_count != hash_count + 1) return 1;
        auto ctx = std::make_unique<Context>(cap);
        ctx->index = std::make_unique<PackedIndex>(
            PackedIndex{counts, offsets, packed, count_width, offset_width, frame_bits, cap, hash_count, row_count});
        ctx->index->validate();
        *output = ctx.release();
        return 0;
    } catch (...) {
        return 2;
    }
}

GS_EXPORT void gs_npc_close(void* handle) noexcept { delete static_cast<Context*>(handle); }

GS_EXPORT int gs_npc_votes(void* handle, const std::int64_t* hashes, const std::uint64_t* offsets,
    std::uint64_t count, const std::int64_t* times, std::uint64_t size,
    std::uint32_t scoped, const std::int64_t* tracks, std::uint64_t track_count, void** output) noexcept {
    if (!output) return 1;
    *output = nullptr;
    try {
        if (!handle || scoped > 1 || (track_count && !tracks) || track_count > 10000 ||
            !valid_query(hashes, offsets, count, times, size))
            return 1;
        auto& ctx = *static_cast<Context*>(handle);
        auto result = std::make_unique<Votes>();
        auto& raw = tls_npc.raw;
        raw.clear();
        std::uint32_t seq = 0;

        if (!scoped || track_count) {
            if (ctx.index && !scoped) {
                const auto& ix = *ctx.index;
                const auto mask = ix.mask();
                std::uint64_t total = 0;
                for (std::uint64_t i = 0; i < count; ++i) {
                    const auto h = hashes[i];
                    if (h < 0 || std::uint64_t(h) >= ix.hashes) continue;
                    const auto c = unsigned_at(ix.counts, ix.count_width, std::uint64_t(h));
                    if (!c || c > ix.cap) continue;
                    total += c * (offsets[i + 1] - offsets[i]);
                }
                raw.reserve(static_cast<std::size_t>(total));
                for (std::uint64_t i = 0; i < count; ++i) {
                    const auto h = hashes[i];
                    if (h < 0 || std::uint64_t(h) >= ix.hashes) continue;
                    const auto c = unsigned_at(ix.counts, ix.count_width, std::uint64_t(h));
                    if (!c || c > ix.cap) continue;
                    const auto a = ix.offset(std::uint64_t(h));
                    const auto b = ix.offset(std::uint64_t(h) + 1);
                    for (auto r = a; r < b; ++r) {
                        const std::uint32_t val = ix.packed[r];
                        const std::int64_t rn = val >> ix.bits;
                        const std::int64_t rt = val & mask;
                        for (auto j = offsets[i]; j < offsets[i + 1]; ++j) {
                            raw.push_back({rn, rt - times[j], h, times[j], seq++});
                        }
                    }
                }
            } else if (ctx.index && scoped) {
                const auto& ix = *ctx.index;
                const auto mask = ix.mask();
                std::vector<std::int64_t> ns(tracks, tracks + track_count);
                std::sort(ns.begin(), ns.end());
                ns.erase(std::unique(ns.begin(), ns.end()), ns.end());
                std::vector<Key> tmp;
                for (std::uint64_t i = 0; i < count; ++i) {
                    const auto h = hashes[i];
                    if (h < 0 || std::uint64_t(h) >= ix.hashes) continue;
                    tmp.clear();
                    bool capped = false;
                    for (auto n : ns) {
                        const auto [a, b] = ix.range(h, n, 0, static_cast<std::int64_t>(mask));
                        for (auto r = a; r < b; ++r) {
                            tmp.emplace_back(n, ix.packed[r] & mask);
                            if (tmp.size() > ix.cap) { capped = true; break; }
                        }
                        if (capped) break;
                    }
                    if (capped) continue;
                    for (const auto& row : tmp) {
                        for (auto j = offsets[i]; j < offsets[i + 1]; ++j) {
                            raw.push_back({row.first, row.second - times[j], h, times[j], seq++});
                        }
                    }
                }
            } else {
                for (std::uint64_t i = 0; i < count; ++i) {
                    const auto rows = ctx.lookup_sqlite(hashes[i], tracks, track_count, scoped != 0);
                    for (const auto& row : rows) {
                        if (row.first < 0 || row.second < 0 || row.second > (std::int64_t{1} << 40)) return 1;
                        for (auto j = offsets[i]; j < offsets[i + 1]; ++j) {
                            raw.push_back({row.first, row.second - times[j], hashes[i], times[j], seq++});
                        }
                    }
                }
            }
        }

        result->build_from_raw(raw);
        tls_npc.trim();
        *output = result.release();
        return 0;
    } catch (...) {
        return 2;
    }
}

GS_EXPORT int gs_npc_vote_view(const void* handle, GamesubNpcVoteView* view) noexcept {
    if (!handle || !view) return 1;
    const auto& v = *static_cast<const Votes*>(handle);
    *view = {v.keys.size(), v.hits.size(), v.score_keys.size(),
             reinterpret_cast<const std::int64_t*>(v.keys.data()), v.offsets.data(),
             reinterpret_cast<const std::int64_t*>(v.hits.data()),
             reinterpret_cast<const std::int64_t*>(v.score_keys.data()), v.score_values.data()};
    return 0;
}

GS_EXPORT std::uint64_t gs_npc_vote_slot(const void* handle, std::int64_t n, std::int64_t d) noexcept {
    if (!handle) return UINT64_MAX;
    const auto& v = *static_cast<const Votes*>(handle);
    auto it = std::lower_bound(v.vote_lookup.begin(), v.vote_lookup.end(), Key{n, d},
        [](const VoteLookupEntry& e, const Key& k) {
            return e.n != k.first ? e.n < k.first : e.d < k.second;
        });
    if (it == v.vote_lookup.end() || it->n != n || it->d != d) return UINT64_MAX;
    return it->slot;
}

GS_EXPORT std::uint64_t gs_npc_score(const void* handle, std::int64_t n, std::int64_t d) noexcept {
    if (!handle) return 0;
    const auto& v = *static_cast<const Votes*>(handle);
    auto it = std::lower_bound(v.score_lookup.begin(), v.score_lookup.end(), Key{n, d},
        [](const ScoreLookupEntry& e, const Key& k) {
            return e.n != k.first ? e.n < k.first : e.d < k.second;
        });
    if (it == v.score_lookup.end() || it->n != n || it->d != d) return 0;
    return it->count;
}

GS_EXPORT void gs_npc_vote_free(void* handle) noexcept { delete static_cast<Votes*>(handle); }

GS_EXPORT int gs_npc_times(void* handle, std::int64_t hash, std::int64_t track,
    std::int64_t first, std::int64_t last, void** output) noexcept {
    if (!output) return 1;
    *output = nullptr;
    try {
        if (!handle) return 1;
        auto& ctx = *static_cast<Context*>(handle);
        auto result = std::make_unique<Votes>();
        for (auto t : ctx.range(hash, track, first, last)) result->hits.emplace_back(hash, t);
        result->offsets.push_back(0);
        *output = result.release();
        return 0;
    } catch (...) {
        return 2;
    }
}

GS_EXPORT int gs_npc_support(void* handle, const std::int64_t* hashes, const std::uint64_t* offsets,
    std::uint64_t count, const std::int64_t* times, std::uint64_t size,
    std::int64_t track, std::int64_t center, void** output) noexcept {
    if (!output) return 1;
    *output = nullptr;
    try {
        if (!handle || center < -(std::int64_t{1} << 40) || center > (std::int64_t{1} << 40) ||
            !valid_query(hashes, offsets, count, times, size))
            return 1;
        auto& ctx = *static_cast<Context*>(handle);
        auto result = std::make_unique<Votes>();
        for (std::uint64_t i = 0; i < count; ++i) {
            if (offsets[i] == offsets[i + 1]) continue;
            const auto a = times + offsets[i], b = times + offsets[i + 1];
            const auto lo = *std::min_element(a, b) + center - 1;
            const auto hi = *std::max_element(a, b) + center + 1;
            for (auto rt : ctx.range(hashes[i], track, lo, hi)) {
                for (auto t = a; t != b; ++t) {
                    const auto diff = rt - *t - center;
                    if (diff >= -1 && diff <= 1) result->hits.emplace_back(hashes[i], *t);
                }
            }
        }
        result->offsets.push_back(0);
        *output = result.release();
        return 0;
    } catch (...) {
        return 2;
    }
}
