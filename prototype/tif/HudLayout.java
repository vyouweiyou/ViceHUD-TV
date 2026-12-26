// SPDX-License-Identifier: GPL-3.0-only
package local.gamesubtv.probe;

import org.json.JSONException;
import org.json.JSONObject;

/** Reads the version 1 JSON emitted by Veyra's offline layout editor. */
final class HudLayout {
    private static final String[] MODULES = {"dialogue", "npc", "lyrics", "policeStatus", "policeRadio"};
    private static final int[] WIDTHS = {840, 840, 396, 300, 500};
    private static final int[] HEIGHTS = {128, 128, 420, 568, 324};
    static final int MAX_BYTES = 16 * 1024;

    static final class Placement {
        final HudGeometry.Band band;
        final float scale;
        final String anchor;

        Placement(HudGeometry.Band band, float scale, String anchor) {
            this.band = band;
            this.scale = scale;
            this.anchor = anchor;
        }
    }

    private final Placement[] placements = new Placement[MODULES.length];

    HudLayout(String text) throws JSONException {
        JSONObject root = new JSONObject(text);
        if (!(root.opt("version") instanceof Number) || root.getDouble("version") != 1) {
            throw new JSONException("HUD layout version must be 1");
        }
        JSONObject modules = root.getJSONObject("modules");
        for (int i = 0; i < MODULES.length; i++) {
            JSONObject node = modules.getJSONObject(MODULES[i]);
            float x = number(node, "x");
            float y = number(node, "y");
            float scale = HudGeometry.clamp(number(node, "scale"), .5f, 2);
            float w = WIDTHS[i];
            float h = HEIGHTS[i];
            String anchor = "";
            if (i == 2) {
                anchor = y >= .60f && x >= .10f && x <= .65f ? "bottom"
                        : x + w * scale / 3840 >= .5f ? "right" : "left";
                if ("bottom".equals(anchor)) {
                    w = 840;
                    h = 96;
                }
            }
            float requestedWidth = node.has("width") ? number(node, "width") : 1;
            if (i < 2) {
                float max = Math.min(1.5f, .05f * (float) Math.floor(1920 / (w * scale * .05f)));
                w *= HudGeometry.clamp(Math.round(requestedWidth * 20) / 20f, .5f, max);
            }
            w *= scale;
            h *= scale;
            float left = HudGeometry.clamp(x * 1920, 0, 1920 - w);
            float top = HudGeometry.clamp(y * 1080, 0, 1080 - h);
            placements[i] = new Placement(new HudGeometry.Band(left, top, left + w, top + h), scale, anchor);
        }
    }

    Placement get(String name) {
        for (int i = 0; i < MODULES.length; i++) {
            if (MODULES[i].equals(name)) {
                return placements[i];
            }
        }
        throw new IllegalArgumentException("Unknown HUD module: " + name);
    }

    private static float number(JSONObject node, String key) throws JSONException {
        Object value = node.get(key);
        if (!(value instanceof Number) || !Float.isFinite(((Number) value).floatValue())) {
            throw new JSONException("Invalid layout field: " + key);
        }
        return ((Number) value).floatValue();
    }
}
