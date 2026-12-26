// SPDX-License-Identifier: GPL-3.0-only
package local.gamesubtv.probe;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.Layout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Two-column appearance and clothing projection from Veyra's PoliceChannelOverlay.qml. */
final class HudPoliceAppearance {
    private static final String[] SEPARATES = {"headgear", "top", "bottom"};
    private static final String[] OUTFIT = {"headgear", "fullBody"};
    private static final String[] RANK = {"suspect_a", "suspect_b", "suspect_single", "jason_duval", "lucia_caminos"};
    private static final String[] PAINT_NAMES = {"black", "dark grey", "grey", "light grey", "white", "silver",
            "dark silver", "blue", "dark blue", "light blue", "green", "bright green", "red", "dark red", "bright red",
            "orange", "dark orange", "bright orange", "yellow", "bright yellow", "gold", "brown", "beige", "pink", "purple",
            "khaki", "heather grey"};
    private static final int[] PAINT_COLORS = {0xffa6aab2, 0xffa9adb5, 0xffbdc1c8, 0xffd9dce1, 0xfffafafa, 0xffd2d6de,
            0xffb2b9c6, 0xff83b9ff, 0xff8ca7ea, 0xff9fd9f5, 0xff90d595, 0xffa3eb8b, 0xfff28b86, 0xffd69594, 0xffff9e8f,
            0xfff2ad71, 0xffdca478, 0xffffc078, 0xffe8d17a, 0xfffae78c, 0xffdfc384, 0xffc8a68a, 0xffded0b5, 0xfff0a2c5,
            0xffc6a7eb, 0xffc8b887, 0xffbdc1c8};

    private static final class Subject {
        final String id;
        final JSONObject appearance;
        List<JSONObject> garments = new ArrayList<>();

        Subject(JSONObject data, boolean hasAppearance) {
            id = data.optString("subjectId", "unattributed");
            appearance = hasAppearance ? data : null;
        }

        String description() {
            if (appearance == null) return "";
            String description = appearance.optString("description").trim();
            if (!description.isEmpty()) return description;
            String marking = appearance.optString("marking").trim();
            if (!marking.isEmpty()) return marking;
            return appearance.optBoolean("known") || appearance.optBoolean("identityConfirmed") ? "特征已记录" : "";
        }

        String name() {
            if (appearance != null && appearance.optBoolean("identityConfirmed")) {
                String name = appearance.optString("name").trim();
                if ("杰森·杜瓦尔".equals(name)) return "杰森";
                if ("露西娅·卡米诺斯".equals(name)) return "露西娅";
                if (!name.isEmpty()) return name;
            }
            switch (id) {
                case "suspect_a": return "嫌犯 A";
                case "suspect_b": return "嫌犯 B";
                case "suspect_single": return "嫌犯";
                default: return "嫌疑人";
            }
        }
    }

    private final List<Subject> subjects = new ArrayList<>();
    private final double seconds;
    private int garmentRows;
    private boolean hasPlainDescription;

    HudPoliceAppearance(JSONObject status, double seconds) {
        this.seconds = seconds;
        JSONArray appearances = status.optJSONArray("appearances");
        if (appearances != null) {
            for (int i = 0; i < appearances.length(); i++) addAppearance(appearances.optJSONObject(i));
        }
        JSONObject legacy = status.optJSONObject("appearance");
        if (subjects.size() < 2 && legacy != null
                && find(legacy.optString("subjectId", "unattributed")) == null) {
            addAppearance(legacy);
        }
        JSONArray clothing = status.optJSONArray("clothing");
        if (clothing != null) {
            for (int i = 0; i < clothing.length(); i++) addClothing(clothing.optJSONObject(i));
        }
        subjects.sort(Comparator.comparingInt(subject -> rank(subject.id)));
        if (subjects.size() > 2) subjects.subList(2, subjects.size()).clear();
        for (Subject subject : subjects) {
            garmentRows = Math.max(garmentRows, subject.garments.size());
            // Matches PoliceChannelOverlay.qml:2323 — plain description shows only when garment rows are absent.
            if (subject.garments.isEmpty() && !subject.description().isEmpty()) {
                hasPlainDescription = true;
            }
        }
    }

    private void addAppearance(JSONObject fact) {
        if (!reported(fact, seconds)) return;
        Subject subject = new Subject(fact, true);
        if (!"suspect_c".equals(subject.id) && !subject.description().isEmpty()) subjects.add(subject);
    }

    private void addClothing(JSONObject data) {
        if (data == null || "suspect_c".equals(data.optString("subjectId"))) return;
        JSONObject parts = data.optJSONObject("parts");
        if (parts == null) return;
        JSONObject outfit = parts.optJSONObject("fullBody");
        JSONObject top = parts.optJSONObject("top"), bottom = parts.optJSONObject("bottom");
        boolean useOutfit = reported(outfit, seconds)
                && !newer(top, outfit) && !newer(bottom, outfit);
        List<JSONObject> garments = new ArrayList<>();
        for (String key : useOutfit ? OUTFIT : SEPARATES) {
            JSONObject part = parts.optJSONObject(key);
            if (reported(part, seconds) && !part.optString("description").isEmpty()) garments.add(part);
        }
        if (garments.isEmpty()) return;
        Subject subject = find(data.optString("subjectId", "unattributed"));
        if (subject == null || unlinked(subject, data)) {
            subject = new Subject(data, false);
            subjects.add(subject);
        }
        subject.garments = garments;
    }

    private boolean unlinked(Subject subject, JSONObject clothing) {
        if (!"unattributed".equals(subject.id)) return false;
        long named = subjects.stream().filter(item -> item.appearance != null && !"unattributed".equals(item.id)).count();
        String report = clothing.optString("reportId");
        return named >= 2 && (subject.appearance == null || report.isEmpty()
                || !report.equals(subject.appearance.optString("reportId")));
    }

    private boolean newer(JSONObject part, JSONObject outfit) {
        return reported(part, seconds) && part.optDouble("updatedAt") > outfit.optDouble("updatedAt");
    }

    private Subject find(String id) {
        for (Subject subject : subjects) if (subject.id.equals(id)) return subject;
        return null;
    }

    private static int rank(String id) {
        for (int i = 0; i < RANK.length; i++) if (RANK[i].equals(id)) return i;
        return RANK.length;
    }

    boolean isEmpty() {
        return subjects.isEmpty();
    }

    /** Height of the people grid below the appearance/threat header row. */
    float bodyHeight() {
        if (subjects.isEmpty()) return 0;
        int detailRows = garmentRows > 0 ? garmentRows : (hasPlainDescription ? 1 : 0);
        return 19 + 18 * detailRows;
    }

    void drawBody(Canvas canvas, float y, float cardWidth, HudText fonts, Paint paint) {
        if (subjects.isEmpty()) return;
        float pad = 14f;
        float inner = cardWidth - pad * 2f;
        boolean two = subjects.size() == 2;
        float gap = 16f;
        float colWidth = two ? (inner - gap) * 0.5f : inner;
        float bodyH = bodyHeight();
        if (two) {
            // Vertical center divider between two suspects (policePersonDivider in QML)
            paint.setColor(0x24ffffff);
            float midX = pad + colWidth + gap * 0.5f;
            canvas.drawRect(midX - 0.5f, y + 2, midX + 0.5f, y + bodyH - 2, paint);
        }
        for (int i = 0; i < subjects.size(); i++) {
            Subject subject = subjects.get(i);
            float x = pad + i * (colWidth + gap);
            JSONObject fact = subject.appearance;
            boolean dyed = fact != null && (fact.optBoolean("dyeMarked") || fact.optString("marking").contains("染料"));
            int titleInk = dyed ? dyeTitleInk(fact, seconds) : 0xffc4c4c4;
            centered(canvas, fonts, subject.name(), x, y, colWidth, 11.5f, titleInk);
            float row = y + 17;
            if (subject.garments.isEmpty()) {
                String desc = subject.description();
                if (!desc.isEmpty()) {
                    centered(canvas, fonts, desc, x, row, colWidth, 13.5f,
                            factInk(age(fact, seconds), 0xffffffff));
                }
            } else {
                for (JSONObject part : subject.garments) {
                    String text = part.optString("type", part.optString("description"));
                    centered(canvas, fonts, text, x, row, colWidth, 13.5f,
                            factInk(age(part, seconds), color(part.optString("colorKey"))));
                    row += 18;
                }
            }
        }
    }

    private static void centered(Canvas canvas, HudText fonts, String text, float x, float y,
            float width, float size, int ink) {
        if (text.isEmpty()) return;
        fonts.cachedLine(text, "", 0, fonts.forText(text, true), size, ink, 0,
                width, 1, Layout.Alignment.ALIGN_CENTER).draw(canvas, x, y);
    }

    static boolean reported(JSONObject fact, double now) {
        return age(fact, now) >= 0;
    }

    static double age(JSONObject fact, double now) {
        return fact == null ? -1 : now - fact.optDouble("updatedAt", Double.POSITIVE_INFINITY);
    }

    static int factInk(double age, int ink) {
        double level = 1 - 79 / 255.0 * HudGeometry.clamp((float) ((age - 3) / 42), 0, 1);
        int red = (int) Math.round(((ink >> 16) & 255) * level);
        int green = (int) Math.round(((ink >> 8) & 255) * level);
        int blue = (int) Math.round((ink & 255) * level);
        return 0xff000000 | (red << 16) | (green << 8) | blue;
    }

    static int color(String key) {
        if (key == null || key.isEmpty()) return 0xffffffff;
        for (int i = 0; i < PAINT_NAMES.length; i++) if (PAINT_NAMES[i].equals(key)) return PAINT_COLORS[i];
        return 0xffffffff;
    }

    private static int dyeTitleInk(JSONObject fact, double now) {
        double updatedAt = fact.has("markingUpdatedAt") && !fact.isNull("markingUpdatedAt")
                ? fact.optDouble("markingUpdatedAt", fact.optDouble("updatedAt", now))
                : fact.optDouble("updatedAt", now);
        double age = Math.max(0.0, now - updatedAt);
        double level = 0.88 + 0.12 * Math.exp(-age / 45.0);
        int r = (int) Math.round(255.0 * level);
        int g = (int) Math.round(79.0 * level);
        int b = (int) Math.round(216.0 * level);
        return 0xff000000 | (r << 16) | (g << 8) | b;
    }
}
