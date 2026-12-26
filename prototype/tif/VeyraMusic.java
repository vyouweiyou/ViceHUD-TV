// SPDX-License-Identifier: GPL-3.0-only
package local.gamesubtv.probe;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;
import android.util.LruCache;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Compact Veyra resource with a confirmed playhead and read-only subtitles. */
final class VeyraMusic implements AutoCloseable {
    private static final String TAG = "GameSubMusic";
    private static final int INPUT_RATE = 48000;
    static final int WINDOW_SAMPLES = 6 * INPUT_RATE * 2;
    private final VeyraSongIndex index;
    private final SQLiteDatabase catalog, subtitles, metadata;
    private final VeyraPoliceHud policeHud;
    private final LruCache<Integer, Double> durations = new LruCache<>(256);
    private final String resourceId;
    private final boolean police;
    private VeyraSongIndex.Match pending;
    private double pendingPosition;
    private long pendingAt;
    private int track = -1;
    private long confirmedAt;
    private double anchor;
    private String audioId, title, artist, source, speakerRole;
    private final List<Cue> cues = new ArrayList<>();

    private static final class Cue {
        final double start, end;
        final String original, translation, speaker;

        Cue(Cursor row) {
            start = row.getDouble(0); end = row.getDouble(1);
            original = value(row, 2); translation = value(row, 3);
            speaker = value(row, 4);
        }
    }

    VeyraMusic(File resourceRoot) throws Exception {
        this(resourceRoot, "music");
    }

    VeyraMusic(File resourceRoot, String resourceId) throws Exception {
        this.resourceId = resourceId;
        police = "police_unified".equals(resourceId);
        JSONObject manifest = VeyraResourceCheck.readJson(VeyraResourceCheck.file(resourceRoot, "resources.json"));
        if (manifest.getInt("version") != 1) throw new IOException("不支持的 Veyra 清单版本");
        JSONArray resources = manifest.getJSONArray("resources");
        JSONObject music = null;
        for (int i = 0; i < resources.length(); i++) {
            JSONObject resource = resources.getJSONObject(i);
            if (resourceId.equals(resource.optString("id")) && resource.optBoolean("enabled", true)) {
                music = resource;
                break;
            }
        }
        if (music == null) throw new IOException("缺少 Veyra 资源 " + resourceId);
        File indexFile = VeyraResourceCheck.file(resourceRoot, music.getString("index"));
        String database = music.getString("database");
        index = new VeyraSongIndex(indexFile, VeyraResourceCheck.file(resourceRoot, database),
                VeyraResourceCheck.readJson(indexFile));
        catalog = VeyraResourceCheck.open(resourceRoot, database);
        SQLiteDatabase text = null;
        SQLiteDatabase reports = null;
        VeyraPoliceHud hud = null;
        try {
            text = VeyraResourceCheck.open(resourceRoot, music.getJSONObject("subtitles").getString("zh-Hans"));
            if (!VeyraResourceCheck.audioRevision(catalog).equals(VeyraResourceCheck.audioRevision(text))) {
                throw new IOException("歌曲库与简中歌词版本不匹配");
            }
            if (police) {
                reports = VeyraResourceCheck.open(resourceRoot, music.getString("police_metadata"));
                try {
                    hud = new VeyraPoliceHud(resourceRoot, VeyraResourceCheck.audioRevision(catalog));
                } catch (IOException | RuntimeException missing) {
                    Log.w(TAG, "police_hud_projection_unavailable", missing);
                }
            }
        } catch (Exception error) {
            if (reports != null) reports.close();
            if (hud != null) hud.close();
            if (text != null) text.close();
            catalog.close();
            throw error;
        }
        subtitles = text;
        metadata = reports;
        policeHud = hud;
    }

    VeyraSongIndex.Match match(short[] stereo) throws IOException {
        if (stereo.length < 2.35 * INPUT_RATE * 2 || silent(stereo)) return null;
        float[] pcm = VeyraLandmarks.resampleStereo(stereo);
        return index.find(VeyraLandmarks.query(pcm), pcm.length / (double) VeyraLandmarks.RATE, this::trackDuration);
    }

    JSONObject observe(short[] stereo, long frames) throws Exception {
        double duration = stereo.length / (2.0 * INPUT_RATE);
        return observe(match(stereo), duration, frames);
    }

    JSONObject observe(Set<Integer> query, double duration, long frames) throws Exception {
        return observe(query.isEmpty() ? null : index.find(query, duration, this::trackDuration), duration, frames);
    }

    private JSONObject observe(VeyraSongIndex.Match result, double duration, long frames) throws Exception {
        if (result == null) {
            pending = null;
            if (frames - confirmedAt > .8 * INPUT_RATE) track = -1;
            return snapshot(frames);
        }
        double position = result.position(duration);
        if (track == result.track && Math.abs(position - positionAt(frames)) < .65) {
            confirm(result, frames, position);
        } else if (pending != null && pending.track == result.track && frames > pendingAt
                && Math.abs(position - pendingPosition
                    - (frames - pendingAt) / (double) INPUT_RATE) < .24) {
            confirm(result, frames, position);
        } else if (frames - confirmedAt > .8 * INPUT_RATE) {
            track = -1;
        }
        pending = result;
        pendingPosition = position;
        pendingAt = frames;
        return snapshot(frames);
    }

    static boolean silent(short[] stereo) {
        long squares = 0;
        for (int i = Math.max(0, stereo.length - 2 * INPUT_RATE); i < stereo.length; i++) {
            squares += (long) stereo[i] * stereo[i];
        }
        return squares < Math.min(stereo.length, 2 * INPUT_RATE) * 12.0;
    }

    private double trackDuration(int trackNumber) {
        Double cached = durations.get(trackNumber);
        if (cached != null) return cached;
        try (Cursor row = catalog.rawQuery("SELECT duration FROM tracks WHERE n=?", new String[]{String.valueOf(trackNumber)})) {
            double duration = row.moveToFirst() ? row.getDouble(0) : 0;
            durations.put(trackNumber, duration);
            return duration;
        }
    }

    private void confirm(VeyraSongIndex.Match result, long frames, double position) throws JSONException {
        if (track != result.track) {
            loadTrack(result.track);
            Log.i(TAG, "locked id=" + audioId + " position=" + position + " votes=" + result.votes
                    + " resource=" + resourceId);
            track = result.track;
        }
        anchor = position;
        confirmedAt = frames;
        if (policeHud != null) {
            double now = frames / (double) INPUT_RATE;
            policeHud.accept(audioId, now - position, now);
        }
    }

    private void loadTrack(int number) throws JSONException {
        try (Cursor row = catalog.rawQuery("SELECT id,title,info FROM tracks WHERE n=?", new String[]{String.valueOf(number)})) {
            if (!row.moveToFirst()) throw new IllegalStateException("Unknown matched track");
            audioId = value(row, 0);
            title = value(row, 1);
            artist = "";
            source = police ? "police" : resourceId;
            speakerRole = "";
            String info = value(row, 2);
            if (!info.isEmpty()) {
                JSONObject meta = new JSONObject(info);
                title = meta.optString("display_title", meta.optString("title", title));
                artist = meta.optString("artist");
                JSONArray categories = meta.optJSONArray("categories");
                for (int i = 0; "radio".equals(source) && categories != null && i < categories.length(); i++) {
                    if ("podcast".equals(categories.optString(i))) source = "podcast";
                }
            }
        }
        String subtitleId = audioId;
        if (police) {
            try (Cursor ref = catalog.rawQuery("SELECT source_asset_id,canonical_source_id FROM reference_sources WHERE n=?",
                    new String[]{String.valueOf(number)})) {
                if (ref.moveToFirst()) {
                    String asset = value(ref, 0);
                    audioId = value(ref, 1);
                    subtitleId = asset;
                    try (Cursor preferred = subtitles.rawQuery("SELECT source_asset_id FROM subtitle_sources WHERE canonical_source_id=?",
                            new String[]{audioId})) {
                        if (preferred.moveToFirst()) subtitleId = value(preferred, 0);
                    }
                    speakerRole = policeRole(asset);
                }
            }
        }
        cues.clear();
        try (Cursor rows = subtitles.rawQuery("SELECT a,b,src,zh,speaker FROM subtitle_cue WHERE audio_id=? ORDER BY a,b",
                new String[]{subtitleId})) {
            while (rows.moveToNext()) cues.add(new Cue(rows));
        }
    }

    private String policeRole(String asset) throws JSONException {
        try (Cursor row = metadata.rawQuery("SELECT metadata_json FROM audio_metadata WHERE asset_id=?", new String[]{asset})) {
            if (!row.moveToFirst()) return "";
            switch (new JSONObject(value(row, 0)).optString("category")) {
                case "dispatch_central": return "dispatcher";
                case "dispatch_heli": return "air_dispatch";
                case "police_radio": return "officer";
                default: return "";
            }
        }
    }

    private double positionAt(long frames) {
        return anchor + (frames - confirmedAt) / (double) INPUT_RATE;
    }

    private JSONObject snapshot(long frames) throws JSONException {
        if (track < 0) return null;
        double position = positionAt(frames);
        int next = 0;
        while (next < cues.size() && cues.get(next).start <= position) next++;
        int current = next > 0 && position < cues.get(next - 1).end ? next - 1 : -1;
        if (!"music".equals(resourceId)) {
            if (current < 0) return null;
            Cue cue = cues.get(current);
            return new JSONObject().put("audioId", audioId).put("source", source)
                    .put("presentationId", audioId + ":" + current)
                    .put("speakerRole", police ? speakerRole : cue.speaker)
                    .put("original", cue.original).put("translation", cue.translation);
        }
        JSONArray lines = new JSONArray();
        int center = current < 0 ? next : current;
        int stop = current < 0 ? center + 1 : center + 2;
        for (int i = Math.max(0, center - 1); i < Math.min(cues.size(), stop); i++) {
            Cue cue = cues.get(i);
            if (current < 0 && i < next && next >= cues.size()) continue;
            lines.put(new JSONObject().put("index", i).put("original", cue.original)
                    .put("translation", cue.translation).put("startSeconds", cue.start).put("endSeconds", cue.end));
        }
        return new JSONObject().put("audioId", audioId).put("title", title).put("artist", artist)
                .put("currentIndex", current).put("cues", lines);
    }

    private static String value(Cursor row, int column) {
        return row.isNull(column) ? "" : row.getString(column);
    }

    JSONObject policeStatus() {
        return policeHud == null ? null : policeHud.snapshot();
    }

    @Override public void close() {
        if (policeHud != null) policeHud.close();
        if (metadata != null) metadata.close();
        subtitles.close();
        catalog.close();
    }
}
