// SPDX-License-Identifier: GPL-3.0-only
package local.gamesubtv.probe;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads the original Veyra packed32 postings with no conversion or index copy. */
final class VeyraSongIndex {
    private static final int HASHES = 1 << 20;
    private static final int HASH_MASK = HASHES - 1;
    static final double FRAME_SECONDS = VeyraLandmarks.HOP / (double) VeyraLandmarks.RATE;
    private static final Pattern SHAPE = Pattern.compile("'shape'\\s*:\\s*\\((\\d+),\\s*\\)");
    private final ByteBuffer counts, offsets, packed;
    private final int rows, frameBits, frameMask, cap;
    private final boolean wide;
    private final int maximumTrack;

    interface TrackLength {
        double seconds(int track);
    }

    static final class Match {
        final int track, offset, votes, runner;

        Match(int track, int offset, int votes, int runner) {
            this.track = track;
            this.offset = offset;
            this.votes = votes;
            this.runner = runner;
        }

        double position(double windowSeconds) {
            return offset * FRAME_SECONDS + windowSeconds;
        }
    }

    VeyraSongIndex(File index, File catalog, JSONObject meta) throws Exception {
        if (!"packed32".equals(meta.getString("storage")) || !"stock".equals(meta.getString("query_analyzer"))
                || !"[1,11025,70,512,256]".equals(meta.getString("signature").replace(" ", ""))
                || !"metadata_sha256".equals(meta.getString("binding"))
                || catalog.length() != meta.getLong("metadata_bytes")
                || !sha256(catalog).equals(meta.getString("metadata_sha256"))) {
            throw new IOException("Veyra 指纹索引与音轨库不匹配");
        }
        frameBits = meta.getInt("frame_bits");
        cap = meta.getInt("cap");
        rows = meta.getInt("stored_rows");
        maximumTrack = meta.getInt("maximum_track");
        if (frameBits < 1 || frameBits > 24 || cap < 1 || cap > 1024 || rows < 1
                || maximumTrack < 1 || maximumTrack > 2_000_000) {
            throw new IOException("Veyra 索引参数无效");
        }
        frameMask = (1 << frameBits) - 1;
        String prefix = index.getName().substring(0, index.getName().length() - "index.json".length());
        File folder = index.getParentFile();
        wide = "police_unified".equals(meta.optString("resource_id"));
        counts = mapNpy(new File(folder, prefix + "counts.npy"), wide ? "<u4" : "<u2", HASHES, wide ? 4 : 2);
        offsets = mapNpy(new File(folder, prefix + "offsets.npy"), wide ? "<u8" : "<u4", HASHES + 1, wide ? 8 : 4);
        packed = mapNpy(new File(folder, prefix + "packed.npy"), "<u4", rows, 4);
        if (offset(0) != 0 || offset(HASHES) != rows) {
            throw new IOException("Veyra 索引偏移表无效");
        }
    }

    private long offset(int hash) {
        return wide ? offsets.getLong(hash * 8) : Integer.toUnsignedLong(offsets.getInt(hash * 4));
    }

    Match find(Set<Integer> query, double duration, TrackLength lengths) throws IOException {
        Map<Long, List<Integer>> hits = new HashMap<>();
        for (int pair : query) {
            int hash = pair & HASH_MASK;
            if ((wide ? Integer.toUnsignedLong(counts.getInt(hash * 4)) : Short.toUnsignedInt(counts.getShort(hash * 2))) > cap) continue;
            long from = offset(hash), to = offset(hash + 1);
            if (from < 0 || to < from || to > rows || to - from > cap) {
                throw new IOException("Veyra 索引桶损坏");
            }
            for (int i = (int) from; i < to; i++) {
                int value = packed.getInt(i * 4);
                int track = value >>> frameBits;
                int offset = (value & frameMask) - (pair >>> 20);
                hits.computeIfAbsent(key(track, offset), ignored -> new ArrayList<>()).add(pair);
            }
        }
        Map<Long, Integer> upper = new HashMap<>();
        for (Map.Entry<Long, List<Integer>> group : hits.entrySet()) {
            long center = group.getKey();
            for (long nearby = center - 1; nearby <= center + 1; nearby++) {
                upper.merge(nearby, group.getValue().size(), Integer::sum);
            }
        }
        List<Map.Entry<Long, Integer>> ranked = new ArrayList<>(upper.entrySet());
        ranked.removeIf(group -> group.getValue() < 4);
        ranked.sort(Comparator.<Map.Entry<Long, Integer>>comparingInt(Map.Entry::getValue).reversed()
                .thenComparingLong(Map.Entry::getKey));
        List<Match> candidates = new ArrayList<>();
        Set<Integer> hashes = new HashSet<>(), endpoints = new HashSet<>();
        for (Map.Entry<Long, Integer> group : ranked) {
            long center = group.getKey();
            int track = (int) (center >>> 32), offset = (int) center + Integer.MIN_VALUE;
            double position = offset * FRAME_SECONDS + duration;
            if (track > maximumTrack || position < 0) continue;
            if (candidates.size() >= 2 && group.getValue() <= candidates.get(1).votes) break;
            if (candidates.stream().anyMatch(other -> other.track == track && Math.abs(other.offset - offset) <= 4)) continue;
            hashes.clear();
            endpoints.clear();
            int first = Integer.MAX_VALUE, last = 0;
            for (long lag = center - 1; lag <= center + 1; lag++) {
                List<Integer> adjacent = hits.get(lag);
                if (adjacent == null) continue;
                for (int pair : adjacent) {
                    int frame = pair >>> 20;
                    int end = frame + (pair & 63);
                    first = Math.min(first, frame);
                    last = Math.max(last, frame);
                    if (end * FRAME_SECONDS >= duration - .6) endpoints.add(end);
                    hashes.add(pair & HASH_MASK);
                }
            }
            if ((last - first) * FRAME_SECONDS >= .22 && endpoints.size() >= 2) {
                double length = lengths.seconds(track);
                if (length <= 0 || position > length + .12) continue;
                candidates.add(new Match(track, offset, hashes.size(), 0));
                candidates.sort(Comparator.comparingInt((Match match) -> match.votes).reversed());
                if (candidates.size() > 2) candidates.remove(2);
            }
        }
        if (candidates.isEmpty()) return null;
        Match best = candidates.get(0);
        int runner = candidates.size() > 1 ? candidates.get(1).votes : 0;
        return best.votes >= 9 && best.votes >= 1.55 * Math.max(1, runner)
                ? new Match(best.track, best.offset, best.votes, runner) : null;
    }

    private static long key(int track, int offset) {
        return ((long) track << 32) | Integer.toUnsignedLong(offset - Integer.MIN_VALUE);
    }

    private static ByteBuffer mapNpy(File path, String type, int expected, int itemBytes) throws IOException {
        try (FileInputStream input = new FileInputStream(path); FileChannel channel = input.getChannel()) {
            if (channel.size() < 10 || channel.size() > Integer.MAX_VALUE) throw new IOException("NPY 长度无效");
            ByteBuffer file = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size()).order(ByteOrder.LITTLE_ENDIAN);
            if (Byte.toUnsignedInt(file.get()) != 0x93) throw new IOException("NPY 文件头无效");
            byte[] magic = new byte[5];
            file.get(magic);
            if (!"NUMPY".equals(new String(magic, StandardCharsets.US_ASCII))) throw new IOException("NPY 文件头无效");
            int version = Byte.toUnsignedInt(file.get());
            file.get();
            if (version != 1 && version != 2) throw new IOException("不支持的 NPY 版本");
            int size = version == 1 ? Short.toUnsignedInt(file.getShort()) : file.getInt();
            if (size < 1 || size > 8192 || size > file.remaining()) throw new IOException("NPY 文件头长度无效");
            byte[] header = new byte[size];
            file.get(header);
            String layout = new String(header, StandardCharsets.US_ASCII);
            Matcher shape = SHAPE.matcher(layout);
            if (!layout.contains("'descr': '" + type + "'") || !layout.contains("'fortran_order': False")
                    || !shape.find() || !Integer.toString(expected).equals(shape.group(1))
                    || file.remaining() != (long) expected * itemBytes) throw new IOException("NPY 数据布局不匹配");
            return file.slice().order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    private static String sha256(File file) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] block = new byte[64 * 1024];
            for (int read; (read = input.read(block)) != -1;) sha.update(block, 0, read);
        }
        StringBuilder result = new StringBuilder(64);
        for (byte value : sha.digest()) {
            result.append(Character.forDigit((value >>> 4) & 15, 16));
            result.append(Character.forDigit(value & 15, 16));
        }
        return result.toString();
    }
}
