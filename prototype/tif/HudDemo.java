package local.gamesubtv.probe;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Synthetic tracks and speech, shaped like the Veyra HUD v1 snapshots. */
final class HudDemo {
    private static final String[][] LYRICS = {
        {"沿着岸边，夜色慢慢落下", "Along the shore the night comes down"},
        {"窗外的灯，一盏一盏亮起", "The lights go on, one by one"},
        {"如果风停了，就听潮水说话", "If the wind falls still, hear the tide"},
        {"我们继续向前，直到天亮。当远处的灯照亮山谷，记得把没说完的故事留给回程。",
            "We keep going until the morning. When the distant lights reach the valley, save that unfinished story for the way home."},
        {"远处的路标映着月光", "The signs ahead reflect the moon"},
        {"回程的歌还在耳边", "I still hear our song on the way home"}
    };

    static JSONObject snapshot(int seconds, int language, String dialoguePosition, String lyricsPosition,
            int lyricsSize) {
        int phase = seconds % 36;
        JSONArray channels = new JSONArray();
        if (phase < 4 || phase >= 32) {
            channels.put(cue("npc", "等一下，我就在路口。这边的车很多，过马路先看一下两边。",
                    "Wait, I'm at the junction. Look both ways before crossing.", "npc", ""));
        } else if (phase < 8 || (phase >= 16 && phase < 20)) {
            channels.put(phase < 8
                    ? cue("radio", "现在播报沿海公路的路况。北向车道仍可通行。",
                        "A traffic update for the coast road. Northbound lanes are open.", "radio", "")
                    : cue("podcast", "插播结束后，节目将继续播放当前歌曲。",
                        "The current song will resume after this announcement.", "podcast", ""));
        }
        JSONObject music = null;
        if (phase >= 8 && phase < 32) {
            int index = (phase - 8) / 4;
            JSONArray lines = new JSONArray();
            for (int i = Math.max(0, index - 1); i <= Math.min(LYRICS.length - 1, index + 1); i++) {
                lines.put(object("index", i, "translation", LYRICS[i][0], "original", LYRICS[i][1],
                        "startSeconds", i * 4, "endSeconds", (i + 1) * 4));
            }
            music = object("visible", true, "audioId", "demo-track", "title", "海岸公路",
                    "artist", "GameSub-TV 演示", "currentIndex", index, "cues", lines);
        }

        JSONObject police = null;
        if (phase >= 12 && phase < 32) {
            int dispatchTime = seconds - phase % 5;
            if (phase < 30) {
                String id = "police-" + dispatchTime;
                if (phase < 20) {
                    channels.put(cue("police", "各单位注意，最后报告的位置在海滨大道北段。",
                            "Attention, last report was on North Coast Drive.", id, "dispatcher"));
                } else if (phase < 25) {
                    channels.put(cue("police", "地面单位正在向东移动，请继续报告车辆去向。",
                            "Ground units heading east. Report the vehicle heading.", id, "officer"));
                } else {
                    channels.put(cue("police", "空中单位已到场，正在沿大道搜索。",
                            "Air support on scene and searching the boulevard.", id, "air_dispatch"));
                }
            }
            police = object("visual", object("state", phase < 20 ? "lost" : "regained", "updatedAt", dispatchTime),
                    "search", object("state", "active", "updatedAt", seconds - 5),
                    "location", object("place", "海滨大道北段", "updatedAt", seconds - 4),
                    "mobility", object("mode", "car", "description", "青绿色四门轿车", "updatedAt", seconds - 6),
                    "threat", object("label", "确认持械", "updatedAt", seconds - 8),
                    "deployments", new JSONArray().put(object("unit", "空中单位", "stage", "on_scene"))
                            .put(object("unit", "路障", "stage", "deploying")));
            if (phase >= 20) {
                JSONObject first = object("subjectId", "suspect_a", "description", "确认体型", "updatedAt", seconds - 7);
                JSONObject second = object("subjectId", "suspect_b", "known", true, "updatedAt", seconds - 8);
                JSONObject jacket = object("type", "夹克", "description", "蓝色夹克", "colorKey", "blue", "updatedAt", seconds - 7);
                JSONObject outfit = object("type", "工装连体服", "description", "工装连体服", "colorKey", "khaki", "updatedAt", seconds - 6);
                police = object("visual", police.optJSONObject("visual"), "search", police.optJSONObject("search"),
                        "location", police.optJSONObject("location"), "mobility", police.optJSONObject("mobility"),
                        "threat", police.optJSONObject("threat"), "deployments", police.optJSONArray("deployments"),
                        "appearances", new JSONArray().put(first).put(second),
                        "clothing", new JSONArray().put(object("subjectId", "suspect_a", "parts", object("top", jacket)))
                                .put(object("subjectId", "suspect_b", "parts", object("fullBody", outfit))));
            }
        }
        return object("active", true, "displayMode", language, "position", dialoguePosition,
                "musicPosition", lyricsPosition, "musicSize", lyricsSize,
                "caption", object("visible", true, "channels", channels),
                "music", music, "policeStatus", police, "timeSeconds", seconds);
    }

    private static JSONObject cue(String source, String translation, String original, String id, String role) {
        return object("visible", true, "source", source, "translation", translation, "original", original,
                "audioId", id, "presentationId", id, "speakerRole", role);
    }

    private static JSONObject object(Object... fields) {
        JSONObject json = new JSONObject();
        try {
            for (int i = 0; i < fields.length; i += 2) {
                json.put((String) fields[i], fields[i + 1]);
            }
        } catch (JSONException invalidDemo) {
            throw new IllegalArgumentException(invalidDemo);
        }
        return json;
    }

    private HudDemo() {}
}
