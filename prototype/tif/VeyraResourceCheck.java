package local.gamesubtv.probe;

import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

final class VeyraResourceCheck {
    private static final String TAG = "GameSubVeyra";

    static String inspect(File root) throws Exception {
        JSONObject manifest = readJson(file(root, "resources.json"));
        if (manifest.getInt("version") != 1) {
            throw new IOException("不支持的 Veyra 资源清单版本");
        }
        JSONArray resources = manifest.getJSONArray("resources");
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < resources.length(); i++) {
            JSONObject resource = resources.getJSONObject(i);
            String id = resource.getString("id");
            JSONObject index = readJson(file(root, resource.getString("index")));
            JSONObject subtitles = resource.getJSONObject("subtitles");
            long tracks;
            long cues;
            try (SQLiteDatabase audio = open(root, resource.getString("database"));
                 SQLiteDatabase text = open(root, subtitles.getString("zh-Hans"))) {
                String audioRevision = audioRevision(audio);
                if (audioRevision.isEmpty() || !audioRevision.equals(audioRevision(text))) {
                    throw new IOException(id + " 的音频库与简中字幕版本不匹配");
                }
                tracks = DatabaseUtils.queryNumEntries(audio, "tracks");
                cues = DatabaseUtils.queryNumEntries(text, "subtitle_cue");
                if (tracks == 0 || cues == 0) {
                    throw new IOException(id + " 数据库为空");
                }
            }
            Log.i(TAG, "resource_ready id=" + id + " revision=" + resource.getString("revision")
                    + " tracks=" + tracks + " zh_hans_cues=" + cues
                    + " index_storage=" + index.optString("storage"));
            if (result.length() > 0) {
                result.append('\n');
            }
            result.append(id).append(" · ").append(tracks).append(" 音轨 / ").append(cues).append(" 条字幕");
        }
        if (result.length() == 0) {
            throw new IOException("Veyra 清单没有资源");
        }
        return result.toString();
    }

    static File file(File root, String relative) throws IOException {
        File candidate = new File(root, relative).getCanonicalFile();
        if (!candidate.getPath().startsWith(root.getCanonicalPath() + File.separator)
                || !candidate.isFile()) {
            throw new IOException("缺少 Veyra 文件 " + relative);
        }
        return candidate;
    }

    static JSONObject readJson(File file) throws Exception {
        if (file.length() > 128 * 1024) {
            throw new IOException("Veyra 清单超出大小限制");
        }
        return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    }

    static SQLiteDatabase open(File root, String relative) throws IOException {
        return SQLiteDatabase.openDatabase(file(root, relative).getPath(), null,
                SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
    }

    static String audioRevision(SQLiteDatabase database) {
        return DatabaseUtils.stringForQuery(database,
                "SELECT value FROM meta WHERE key = ?", new String[]{"audio_revision"});
    }
}
