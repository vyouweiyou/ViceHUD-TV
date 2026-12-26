package local.gamesubtv.probe;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.Iterator;

/** Applies the reviewed, context-free portion of Veyra's police status projection. */
final class VeyraPoliceHud implements AutoCloseable {
    private final SQLiteDatabase projection;
    private JSONObject state = new JSONObject();
    private String lastId = "";
    private double lastOnset = -1;

    VeyraPoliceHud(File root, String revision) throws IOException {
        projection = VeyraResourceCheck.open(root, "police/hud-projection.sqlite");
        try {
            if (!revision.equals(VeyraResourceCheck.audioRevision(projection))) {
                throw new IOException("警情 HUD 数据与警频库版本不匹配");
            }
        } catch (IOException | RuntimeException error) {
            projection.close();
            throw error;
        }
    }

    void accept(String audioId, double onset, double now) throws JSONException {
        if (lastId.equals(audioId) && Math.abs(lastOnset - onset) < 1) return;
        lastId = audioId;
        lastOnset = onset;
        try (Cursor row = projection.rawQuery("SELECT status,reset FROM projection WHERE audio_id=?", new String[]{audioId})) {
            if (!row.moveToFirst()) return;
            JSONObject delta = new JSONObject(row.getString(0));
            JSONObject action = delta.optJSONObject("action");
            boolean clear = row.getInt(1) != 0 || action != null && "inactive".equals(action.optString("state"));
            JSONObject next = clear ? new JSONObject() : new JSONObject(state.toString());
            stamp(delta, now);
            for (Iterator<String> keys = delta.keys(); keys.hasNext();) {
                String key = keys.next();
                Object value = delta.get(key);
                if (value instanceof JSONArray) {
                    String identity = "deployments".equals(key) ? "unit" : "subjectId";
                    value = merge(next.optJSONArray(key), (JSONArray) value, identity, "clothing".equals(key));
                }
                next.put(key, value);
            }
            state = next;
        }
    }

    JSONObject snapshot() {
        return state.length() == 0 ? null : state;
    }

    private static void stamp(Object value, double now) throws JSONException {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            for (Iterator<String> keys = object.keys(); keys.hasNext();) {
                String key = keys.next();
                Object item = object.get(key);
                if (key.endsWith("At") && item instanceof Number && ((Number) item).doubleValue() == 0) {
                    object.put(key, now);
                } else {
                    stamp(item, now);
                }
            }
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.length(); i++) stamp(array.get(i), now);
        }
    }

    private static JSONArray merge(JSONArray prior, JSONArray incoming, String key, boolean clothing) throws JSONException {
        if (prior == null) return incoming;
        JSONArray result = new JSONArray();
        for (int i = 0; i < prior.length(); i++) {
            JSONObject old = prior.optJSONObject(i);
            if (old == null) continue;
            boolean superseded = false;
            for (int j = 0; j < incoming.length(); j++) {
                JSONObject update = incoming.optJSONObject(j);
                if (update != null && old.optString(key).equals(update.optString(key))) {
                    superseded = true;
                    break;
                }
            }
            if (!superseded) result.put(old);
        }
        for (int i = 0; i < incoming.length(); i++) {
            JSONObject update = incoming.optJSONObject(i);
            if (update == null) continue;
            if (clothing) {
                JSONObject additions = update.optJSONObject("parts");
                for (int j = 0; additions != null && j < prior.length(); j++) {
                    JSONObject old = prior.optJSONObject(j);
                    if (old == null || !old.optString(key).equals(update.optString(key))) continue;
                    JSONObject parts = old.optJSONObject("parts");
                    if (parts == null) break;
                    for (Iterator<String> keys = additions.keys(); keys.hasNext();) {
                        String part = keys.next();
                        parts.put(part, additions.get(part));
                    }
                    update.put("parts", parts);
                    break;
                }
            }
            result.put(update);
        }
        return result;
    }

    @Override public void close() {
        projection.close();
    }
}
