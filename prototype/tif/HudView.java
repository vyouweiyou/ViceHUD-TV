// SPDX-License-Identifier: GPL-3.0-only
package local.gamesubtv.probe;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Shader;
import android.os.SystemClock;
import android.text.Layout;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class HudView extends View {
    private static final int[] DIALOGUE_SIZES = {24, 27, 32};
    private static final int[] LYRIC_HAN_SIZES = {26, 30, 34};
    private static final int[] LYRIC_LATIN_SIZES = {22, 25, 28};
    private static final int[] LYRIC_SOURCE_SIZES = {17, 20, 23};
    private static final int PINK = 0xfff38dbd;
    private static final int GOLD = 0xfff7e6a5;
    private static final float PAST_LYRIC_SCALE = .60f;
    private static final float NEXT_LYRIC_SCALE = .66f;
    private static final float SIN_38 = (float) Math.sin(38.0 * Math.PI / 180.0);
    private static final float[] EQUALIZER_LEVELS = {.25f, .60f, 1, .70f, .35f, .80f, .45f, .95f, .55f, .30f, .75f, .50f};
    private static final int EQUALIZER_INTERVAL_MS = 180;
    private static final int EQUALIZER_FRAME_MS = 90;
    private static final Layout.Alignment CENTER = Layout.Alignment.ALIGN_CENTER;

    private final HudText fonts;
    private final HudPolice police;
    private final HudLayout layout;
    private final Paint accents = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint veilPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint featherPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float cachedVeilL, cachedVeilT, cachedVeilR, cachedVeilB;
    private String cachedVeilPos = "";
    private JSONObject state = new JSONObject();
    private final List<JSONObject> broadcasts = new ArrayList<>();
    private final List<JSONObject> policeCues = new ArrayList<>();
    private final LinkedHashMap<Integer, JSONObject> lyricRows = new LinkedHashMap<>();
    private JSONObject npc;
    private JSONObject music;
    private boolean songActive;
    private boolean radioActive;

    // Continuous lyrics scroll state matching RadioLyricsOverlay.qml
    private int lyricIndex = -1;
    private int pastContextIndex = -1;
    private boolean hasContext;
    private String track = "";
    private long lyricChangedAt;
    private long trackStartedAt;
    private float scrollFrom = -1f;
    private float scrollTarget = -1f;
    private long scrollStartAt;
    private int scrollDurationMs = 300;
    private float currentCueSpanSec = 0f;

    // Subtle dialogue fade-in state
    private String dialogueSignature = "";
    private long dialogueChangedAt;

    private long equalizerRefreshAt;
    private long policeRefreshAt;
    private static final float[] BRIGHTNESS_SCALES = {1.0f, 0.82f, 0.66f};
    private final Paint dimLayerPaint = new Paint();
    private int cachedBrightnessPreset = -1;
    private final int demoBrightness;
    private final String demoDialoguePosition;
    private final String demoLyricsPosition;
    private final int demoLanguage;
    private final int demoLyricsSize;
    private long demoStart;
    private boolean firstFrame = true;
    private boolean demo = true;
    private final Runnable nextSample = this::sampleDemo;
    private final Runnable refreshEqualizer = this::invalidate;
    private final Runnable refreshPolice = this::invalidate;

    HudView(Context context, HudText fonts, HudLayout layout, int language,
            String dialoguePosition, String lyricsPosition, int lyricsSize) {
        this(context, fonts, layout, language, dialoguePosition, lyricsPosition, lyricsSize, 0);
    }

    HudView(Context context, HudText fonts, HudLayout layout, int language,
            String dialoguePosition, String lyricsPosition, int lyricsSize, int brightness) {
        super(context);
        this.fonts = fonts;
        this.layout = layout;
        this.police = new HudPolice(fonts);
        this.demoLanguage = language;
        this.demoDialoguePosition = dialoguePosition;
        this.demoLyricsPosition = lyricsPosition;
        this.demoLyricsSize = lyricsSize;
        this.demoBrightness = Math.max(0, Math.min(BRIGHTNESS_SCALES.length - 1, brightness));
        this.featherPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (demo) {
            demoStart = SystemClock.uptimeMillis();
            sampleDemo();
        }
    }

    void useLiveInput() {
        demo = false;
        removeCallbacks(nextSample);
    }

    void setLiveInput(JSONObject snapshot) {
        try {
            JSONObject lyrics = snapshot == null ? null : snapshot.optJSONObject("music");
            if (lyrics != null && lyrics.optInt("currentIndex", -1) >= 0 && lyricIndex < 0) {
                android.util.Log.i("GameSubMusic", "live_lyric_visible id=" + lyrics.optString("audioId")
                        + " cue=" + lyrics.optInt("currentIndex"));
            }
            setSnapshot(new JSONObject().put("displayMode", demoLanguage).put("position", demoDialoguePosition)
                    .put("musicPosition", demoLyricsPosition).put("musicSize", demoLyricsSize).put("music", lyrics)
                    .put("caption", snapshot == null ? null : snapshot.optJSONObject("caption"))
                    .put("policeStatus", snapshot == null ? null : snapshot.optJSONObject("policeStatus"))
                    .put("timeSeconds", snapshot == null ? 0 : snapshot.optDouble("timeSeconds", 0)));
        } catch (org.json.JSONException badSnapshot) {
            throw new IllegalStateException(badSnapshot);
        }
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(nextSample);
        removeCallbacks(refreshEqualizer);
        removeCallbacks(refreshPolice);
        equalizerRefreshAt = 0;
        policeRefreshAt = 0;
        super.onDetachedFromWindow();
    }

    private void sampleDemo() {
        long elapsed = SystemClock.uptimeMillis() - demoStart;
        setSnapshot(HudDemo.snapshot((int) (elapsed / 1000), demoLanguage,
                demoDialoguePosition, demoLyricsPosition, demoLyricsSize));
        postDelayed(nextSample, 1000 - elapsed % 1000);
    }

    /** Veyra HUD v1 value snapshot, with actual window geometry provided by Android. */
    void setSnapshot(JSONObject snapshot) {
        long now = SystemClock.uptimeMillis();
        state = snapshot;
        broadcasts.clear();
        policeCues.clear();
        npc = null;
        radioActive = false;
        music = state.optJSONObject("music");
        songActive = music != null && music.optBoolean("visible", true) && !music.optString("audioId").isEmpty();
        JSONObject root = state.optJSONObject("caption");
        if (root != null && root.optBoolean("visible", true)) {
            JSONArray channels = root.optJSONArray("channels");
            if (channels == null || channels.length() == 0) {
                acceptCue(root);
            } else {
                for (int i = 0; i < channels.length(); i++) {
                    acceptCue(channels.optJSONObject(i));
                }
            }
        }
        syncLyricsModel(now);
        invalidate();
    }

    private void syncLyricsModel(long now) {
        String song = songActive ? music.optString("audioId") : "";
        int index = songActive ? music.optInt("currentIndex", -1) : -1;
        int lang = language(state, "musicDisplayMode");
        JSONArray cues = songActive ? music.optJSONArray("cues") : null;

        List<JSONObject> context = new ArrayList<>();
        if (cues != null && index < 0) {
            for (int i = 0; i < cues.length(); i++) {
                JSONObject c = cues.optJSONObject(i);
                if (c != null && !primary(c, lang).isEmpty()) {
                    context.add(c);
                }
            }
        }
        hasContext = index < 0 && !context.isEmpty();
        if (hasContext) {
            JSONObject first = context.get(0);
            double pos = music.optDouble("positionSeconds", Double.NaN);
            pastContextIndex = (context.size() > 1 || (!Double.isNaN(pos) && first.optDouble("endSeconds", 0) <= pos))
                    ? first.optInt("index", -1) : -1;
        } else {
            pastContextIndex = -1;
        }

        float nextTarget = index >= 0 ? index
                : !hasContext ? -1f
                : pastContextIndex >= 0 ? pastContextIndex + 0.5f
                : context.get(0).optInt("index", 0) - 0.5f;

        boolean replace = !song.equals(track) || cues == null || cues.length() == 0 || lyricRows.isEmpty()
                || nextTarget < scrollTarget || (nextTarget - scrollTarget) > 1.05f;
        if (!song.equals(track)) {
            trackStartedAt = now;
        }
        if (replace) {
            lyricRows.clear();
        }
        if (cues != null) {
            // Prune rows outside +-2 of current cue (or outside context list in gaps)
            for (Iterator<Map.Entry<Integer, JSONObject>> it = lyricRows.entrySet().iterator(); it.hasNext(); ) {
                int n = it.next().getKey();
                if (index < 0) {
                    boolean inCtx = false;
                    for (JSONObject c : context) {
                        if (c.optInt("index", Integer.MIN_VALUE) == n) {
                            inCtx = true;
                            break;
                        }
                    }
                    if (!inCtx) it.remove();
                } else if (Math.abs(n - index) > 2) {
                    it.remove();
                }
            }
            List<JSONObject> sourceList = index < 0 ? context : null;
            int count = sourceList != null ? sourceList.size() : cues.length();
            for (int i = 0; i < count; i++) {
                JSONObject c = sourceList != null ? sourceList.get(i) : cues.optJSONObject(i);
                if (c == null) continue;
                int n = c.optInt("index", Integer.MIN_VALUE);
                if (n != Integer.MIN_VALUE) {
                    lyricRows.put(n, c);
                }
            }
        }

        // Compute sideCueSpan matching RadioLyricsOverlay.qml:82-89
        JSONObject cur = index >= 0 ? lyricRows.get(index) : null;
        if (cur != null) {
            double start = cur.optDouble("startSeconds", 0);
            double end = cur.optDouble("endSeconds", start);
            JSONObject next = lyricRows.get(index + 1);
            if (next != null && next.optDouble("startSeconds", 0) > start) {
                end = Math.min(end, next.optDouble("startSeconds", end));
            }
            currentCueSpanSec = (float) Math.max(0.0, end - start);
        } else {
            currentCueSpanSec = 0f;
        }

        boolean side = isSideLyrics();
        if (index != lyricIndex || !song.equals(track)) {
            lyricChangedAt = now;
        }
        if (replace || state.optBoolean("reducedMotion")) {
            scrollFrom = nextTarget;
            scrollTarget = nextTarget;
            scrollStartAt = now;
            scrollDurationMs = 0;
        } else if (Math.abs(nextTarget - scrollTarget) > 0.001f) {
            scrollFrom = displayedScrollIndex(now, side);
            scrollTarget = nextTarget;
            scrollStartAt = now;
            scrollDurationMs = side
                    ? (currentCueSpanSec > 0 ? Math.max(120, Math.round(Math.min(300f, currentCueSpanSec * 420f))) : 300)
                    : 380;
        }
        lyricIndex = index;
        track = song;
    }

    private boolean isSideLyrics() {
        HudLayout.Placement custom = placement("lyrics");
        String position = custom == null ? state.optString("musicPosition", "right") : custom.anchor;
        return "left".equals(position) || "right".equals(position);
    }

    private float displayedScrollIndex(long now, boolean side) {
        if (state.optBoolean("reducedMotion") || scrollDurationMs <= 0
                || Math.abs(scrollTarget - scrollFrom) < 0.0005f) {
            return scrollTarget;
        }
        float t = HudGeometry.clamp((now - scrollStartAt) / (float) scrollDurationMs, 0f, 1f);
        float ease = side
                ? 1f - (float) Math.pow(1f - t, 3)
                : (t < 0.5f ? 4f * t * t * t : 1f - (float) Math.pow(-2f * t + 2f, 3) / 2f);
        return scrollFrom + (scrollTarget - scrollFrom) * ease;
    }

    private void acceptCue(JSONObject cue) {
        if (cue == null || !cue.optBoolean("visible", true) ||
                (cue.optString("original").trim().isEmpty() && cue.optString("translation").trim().isEmpty())) {
            return;
        }
        switch (cue.optString("source", cue.optString("channel"))) {
            case "npc":
                if (state.optBoolean("npcEnabled", true) && npc == null) {
                    npc = cue;
                }
                break;
            case "police":
                if (state.optBoolean("policeEnabled", true)) {
                    policeCues.add(cue);
                }
                break;
            case "music":
                radioActive = true;
                break;
            default:
                radioActive = true;
                if (state.optBoolean("radioEnabled", true)) {
                    broadcasts.add(cue);
                }
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        if (!state.optBoolean("active", true) || getWidth() <= 0 || getHeight() <= 0) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        float scale = Math.min(getWidth() / HudGeometry.WIDTH, getHeight() / HudGeometry.HEIGHT);
        int dimLayer = -1;
        if (demoBrightness > 0) {
            if (cachedBrightnessPreset != demoBrightness) {
                cachedBrightnessPreset = demoBrightness;
                float s = BRIGHTNESS_SCALES[demoBrightness];
                ColorMatrix cm = new ColorMatrix(new float[]{
                        s, 0, 0, 0, 0,
                        0, s, 0, 0, 0,
                        0, 0, s, 0, 0,
                        0, 0, 0, 1, 0
                });
                dimLayerPaint.setColorFilter(new ColorMatrixColorFilter(cm));
            }
            dimLayer = canvas.saveLayer(0, 0, getWidth(), getHeight(), dimLayerPaint);
        }
        canvas.save();
        canvas.translate((getWidth() - HudGeometry.WIDTH * scale) / 2,
                (getHeight() - HudGeometry.HEIGHT * scale) / 2);
        canvas.scale(scale, scale);
        canvas.clipRect(0, 0, HudGeometry.WIDTH, HudGeometry.HEIGHT);
        HudGeometry.Band card = state.optBoolean("policeEnabled", true)
                ? police.drawStatus(canvas, state, policeCues, placement("policeStatus"), now) : null;
        boolean[] dialogueAnim = {false};
        HudGeometry.Band dialogue = drawDialogue(canvas, card, now, dialogueAnim);
        boolean lyricsAnimating = drawLyrics(canvas, card, broadcasts.isEmpty() ? null : dialogue, now);
        boolean policeAnimating = police.drawRadio(canvas, state, policeCues, card, placement("policeRadio"), now);
        canvas.restore();
        if (dimLayer >= 0) {
            canvas.restoreToCount(dimLayer);
        }
        long tickerDelay = police.tickerDelay();
        long tickerAt = tickerDelay == Long.MAX_VALUE ? 0 : now + tickerDelay;
        if (tickerAt != policeRefreshAt) {
            removeCallbacks(refreshPolice);
            policeRefreshAt = tickerAt;
            if (tickerAt != 0) postDelayed(refreshPolice, tickerDelay);
        }
        if (firstFrame) {
            firstFrame = false;
            android.util.Log.i("GameSubHud", "canvas_ready " + getWidth() + "x" + getHeight());
        }
        if (dialogueAnim[0] || lyricsAnimating || police.isStatusAnimating() || policeAnimating) {
            postInvalidateOnAnimation();
        }
    }

    private HudLayout.Placement placement(String module) {
        return layout == null ? null : layout.get(module);
    }

    private HudGeometry.Band drawDialogue(Canvas canvas, HudGeometry.Band card, long now, boolean[] animOut) {
        boolean isNpc = broadcasts.isEmpty();
        if (isNpc && (npc == null || radioActive || songActive)) {
            dialogueSignature = "";
            return null;
        }
        List<JSONObject> cues = isNpc ? java.util.Collections.singletonList(npc) : broadcasts;
        int mode = language(state, isNpc ? "npcDisplayMode" : "radioDisplayMode");
        String preset = state.optString("position", "belowOfficial");
        boolean bilingualLower = (mode == 2 && "belowOfficial".equals(preset));
        HudLayout.Placement custom = placement(isNpc ? "npc" : "dialogue");
        HudGeometry.Band band = custom == null
                ? HudGeometry.dialogue(preset, (float) state.optDouble("bottomInset", 0), bilingualLower)
                : HudGeometry.avoidOfficial(custom.band, mode != 2);
        if (custom == null && "top".equals(preset)) {
            band = HudGeometry.avoidTopCard(band, card);
        }
        if (band.width() < 8 || band.height() < 20) {
            return null;
        }
        StringBuilder full = new StringBuilder();
        StringBuilder source = new StringBuilder();
        String channel = cues.get(0).optString("source");
        for (JSONObject cue : cues) {
            if (!channel.equals(cue.optString("source"))) {
                channel = "";
            }
            append(full, primary(cue, mode));
            append(source, secondary(cue, mode));
        }
        String sig = channel + "|" + full + "|" + source;
        if (!sig.equals(dialogueSignature)) {
            dialogueSignature = sig;
            dialogueChangedAt = now;
        }
        float alpha = 1f;
        float lift = 0f;
        if (!state.optBoolean("reducedMotion")) {
            long age = now - dialogueChangedAt;
            if (age < 120) {
                float p = HudGeometry.clamp(age / 120f, 0f, 1f);
                float e = 1f - (float) Math.pow(1f - p, 3);
                alpha = 0.35f + 0.65f * e;
                lift = 3f * (1f - e);
                animOut[0] = true;
            }
        }
        String prefix = "radio".equals(channel) ? "电台：" : "podcast".equals(channel) ? "播客："
                : isNpc ? "路人：" : "";
        float size = custom == null ? DIALOGUE_SIZES[size(state, "size")] : 27 * custom.scale;
        if (custom == null && bilingualLower && source.length() > 0) {
            size = Math.min(size, 25f);
        }
        HudText.Line main = dialogueLine(full.toString(), prefix, isNpc, size, band.width(), 2, false);
        float secScale = (custom == null && bilingualLower) ? .78f : .8f;
        HudText.Line second = source.length() == 0 ? null
                : dialogueLine(source.toString(), "", isNpc, size * secScale, band.width(), 1, true);
        float gapPx = (custom == null && bilingualLower) ? 2f : 3f;
        float padPx = (custom == null && bilingualLower) ? 4f : 6f;
        float space = band.height() - padPx;
        if (second != null && main.height() + second.height() + gapPx > space) {
            if (custom == null && bilingualLower) {
                float fitSize = Math.max(18f, size * 0.85f);
                main = dialogueLine(full.toString(), prefix, isNpc, fitSize, band.width(), 2, false);
                second = dialogueLine(source.toString(), "", isNpc, fitSize * .78f, band.width(), 1, true);
                if (main.height() + second.height() + gapPx > space) {
                    main = dialogueLine(full.toString(), prefix, isNpc, fitSize, band.width(), 1, false);
                }
                if (main.height() + second.height() + gapPx > space) {
                    second = null;
                }
            } else {
                second = null;
            }
        }
        if (main.height() > space) {
            main = dialogueLine(full.toString(), prefix, isNpc, size, band.width(), 1, false);
        }
        if (main.height() > space) {
            main = dialogueLine(full.toString(), prefix, isNpc, 12, band.width(), 1, false);
        }
        if (main.height() > space) {
            return null;
        }
        float blockHeight = main.height() + (second == null ? 0 : second.height() + gapPx);
        float edgePad = (custom == null && bilingualLower) ? 2f : 3f;
        float y = (custom != null || "top".equals(preset) ? band.top + 3 : band.bottom - blockHeight - edgePad) + lift;
        canvas.save();
        canvas.clipRect(band.left, band.top, band.right, band.bottom);
        int layer = alpha < 0.995f
                ? canvas.saveLayerAlpha(band.left, band.top, band.right, band.bottom, Math.round(255 * alpha)) : -1;
        main.draw(canvas, band.left, y);
        if (second != null) {
            second.draw(canvas, band.left, y + main.height() + gapPx);
        }
        if (layer >= 0) canvas.restoreToCount(layer);
        canvas.restore();
        return band;
    }

    private HudText.Line dialogueLine(String value, String prefix, boolean isNpc, float size,
            float width, int lines, boolean secondary) {
        return fonts.cachedLine(value, prefix, isNpc ? GOLD : PINK,
                secondary ? fonts.forText(value, true) : fonts.hanMedium, size,
                secondary ? HudText.SECONDARY : HudText.WHITE, 2.6f, width, lines, CENTER);
    }

    private static final class MeasuredLyric {
        final int cueNumber;
        final JSONObject cue;
        final String main;
        final String source;
        final boolean current;
        final boolean beforeCenter;
        final float wheelPhase;
        final float frontness;
        final float wheelScale;
        final float fitScale;
        final float radius;
        final HudText.Line primaryLine;
        final HudText.Line sourceLine;
        final float textHeight;
        final boolean readingContinuation;
        final HudText.Line fullMain;
        final HudText.Line fullSource;

        MeasuredLyric(int cueNumber, JSONObject cue, String main, String source,
                boolean current, boolean beforeCenter, float wheelPhase, float frontness,
                float wheelScale, float fitScale, float radius,
                HudText.Line primaryLine, HudText.Line sourceLine, float textHeight,
                boolean readingContinuation, HudText.Line fullMain, HudText.Line fullSource) {
            this.cueNumber = cueNumber;
            this.cue = cue;
            this.main = main;
            this.source = source;
            this.current = current;
            this.beforeCenter = beforeCenter;
            this.wheelPhase = wheelPhase;
            this.frontness = frontness;
            this.wheelScale = wheelScale;
            this.fitScale = fitScale;
            this.radius = radius;
            this.primaryLine = primaryLine;
            this.sourceLine = sourceLine;
            this.textHeight = textHeight;
            this.readingContinuation = readingContinuation;
            this.fullMain = fullMain;
            this.fullSource = fullSource;
        }
    }

    private boolean drawLyrics(Canvas canvas, HudGeometry.Band card,
            HudGeometry.Band speech, long now) {
        if (!songActive || !state.optBoolean("musicEnabled", true)) {
            return false;
        }
        HudLayout.Placement custom = placement("lyrics");
        String position = custom == null ? state.optString("musicPosition", "right") : custom.anchor;
        boolean horizontal = "bottom".equals(position);
        boolean side = "left".equals(position) || "right".equals(position);
        boolean right = "right".equals(position);
        boolean reducedMotion = state.optBoolean("reducedMotion");

        int lang = language(state, "musicDisplayMode");
        int sizePreset = size(state, "musicSize");
        float scale = custom == null ? 1f : custom.scale;
        float fontSize = LYRIC_HAN_SIZES[sizePreset] * scale;
        Layout.Alignment alignment = side ? (right ? Layout.Alignment.ALIGN_OPPOSITE : Layout.Alignment.ALIGN_NORMAL) : CENTER;

        // Pre-measure song metadata header for side mode (exact RadioLyricsOverlay.qml layout)
        HudText.Line titleLine = null;
        HudText.Line artistLine = null;
        float metaHeight = 0f;
        float metaGap = 10f * scale;
        if (side) {
            float headerWidth = custom == null ? 360f : custom.band.width();
            float reserve = 33f * scale;
            titleLine = lyricLine(music.optString("title"), Math.max(1f, headerWidth - reserve),
                    fontSize * .75f, 0xd1e5e5e5, alignment, 2, true, false);
            String artistText = music.optString("artist");
            artistLine = artistText.isEmpty() ? null
                    : lyricLine(artistText, headerWidth, fontSize * .5625f, 0xa6c4c4c8, alignment, 2, false, false);
            metaHeight = titleLine.height() + (artistLine == null ? 0 : artistLine.height() + 3f * scale) + 12f * scale;
        }

        // Compute lyrics viewport rect matching RadioLyricsOverlay.qml:geometry()
        HudGeometry.Band band;
        if (custom != null) {
            band = HudGeometry.avoidOfficial(custom.band, horizontal);
            if (side) {
                band = new HudGeometry.Band(band.left, band.top + metaHeight + metaGap, band.right, band.bottom);
            }
        } else if (horizontal) {
            band = new HudGeometry.Band(1920f * .22f, 1080f * .872f, 1920f * .78f,
                    Math.min(1080f * .95f, 1080f - (float) state.optDouble("bottomInset", 0)));
        } else if (side) {
            float x = right ? 1532f : 28f;
            float y = 368f;
            float contentTop = y - metaHeight - metaGap;
            if (!right && card != null && contentTop < card.bottom && x < card.right && x + 360f > card.left) {
                y = Math.round(Math.max(y, card.bottom + 24f + metaHeight + metaGap));
            }
            float bottom = Math.round(Math.min(HudGeometry.UPPER_LIMIT, y + 302f));
            band = new HudGeometry.Band(x, y, x + 360f, bottom);
        } else {
            band = HudGeometry.avoidTopCard(
                    new HudGeometry.Band(1920f * .34f, 1080f * .06f, 1920f * .66f, 1080f * .22f), card);
        }

        boolean hasLyricsContent = !lyricRows.isEmpty() && (lyricIndex >= 0 || (side && hasContext))
                && band.width() >= 40 && band.height() >= 64
                && (side || speech == null || !band.intersects(speech));
        float metaY = side ? (band.top - metaHeight - metaGap) : 0f;
        boolean metaVisible = side && titleLine != null && (metaY + metaHeight <= HudGeometry.UPPER_LIMIT);
        if (!hasLyricsContent && !metaVisible) {
            return false;
        }

        // Draw feathered contrast veil behind header + lyrics matching RadioLyricsOverlay.qml:485-515
        float veilLeft = side && !right ? 0f : Math.max(0f, band.left - 18f);
        float veilRight = side && right ? HudGeometry.WIDTH : Math.min(HudGeometry.WIDTH, band.right + 18f);
        float veilTop = Math.max(0f, (metaVisible ? metaY : band.top) - 18f);
        float veilBottom = Math.min(HudGeometry.HEIGHT, (hasLyricsContent ? band.bottom : metaY + metaHeight) + 18f);
        drawContrastVeil(canvas, veilLeft, veilTop, veilRight, veilBottom, position);

        if (metaVisible) {
            drawSongHeader(canvas, band.left, metaY, band.width(), titleLine, artistLine, fontSize, scale, right, now);
        }
        if (!hasLyricsContent) {
            return false;
        }

        float scrollPos = displayedScrollIndex(now, side);
        boolean scrollAnimating = !reducedMotion && scrollDurationMs > 0
                && Math.abs(scrollPos - scrollTarget) > 0.001f;
        boolean continuationAnimating = false;

        // Measure all rows in lyricRows at base size
        List<MeasuredLyric> rows = new ArrayList<>(lyricRows.size());
        MeasuredLyric activeRow = null;
        float textW = horizontal ? band.width() * .5f - 12f : band.width() - 6f;
        for (Map.Entry<Integer, JSONObject> entry : lyricRows.entrySet()) {
            int cueNumber = entry.getKey();
            JSONObject cue = entry.getValue();
            String main = primary(cue, lang);
            if (main.isEmpty()) continue;
            boolean current = lyricIndex == cueNumber;
            boolean beforeCenter = hasContext ? (cueNumber == pastContextIndex) : (cueNumber < lyricIndex);
            float wheelPhase = hasContext
                    ? (scrollTarget - scrollPos) + (beforeCenter ? -.65f : .65f)
                    : (cueNumber - scrollPos);
            if (Math.abs(wheelPhase) > 2.05f) continue;

            float frontness = HudGeometry.clamp(1f - Math.abs(wheelPhase), 0f, 1f);
            float wheelScale = 1f - (1f - NEXT_LYRIC_SCALE) * (1f - frontness)
                    - (NEXT_LYRIC_SCALE - PAST_LYRIC_SCALE) * HudGeometry.clamp(-wheelPhase, 0f, 1f);
            String source = (current || side) ? secondary(cue, lang) : "";
            float mainPx = (HudText.hasHan(main) ? LYRIC_HAN_SIZES[sizePreset] : LYRIC_LATIN_SIZES[sizePreset]) * scale;
            float srcPx = (HudText.hasHan(source) ? LYRIC_HAN_SIZES[sizePreset] : LYRIC_SOURCE_SIZES[sizePreset]) * scale;

            // Fit horizontal bilingual pair inside narrow bottom band
            float fontFit = 1f;
            if (horizontal && !source.isEmpty()) {
                float pairH = mainPx * 1.25f + srcPx * 1.25f + 4f;
                fontFit = HudGeometry.clamp((band.height() - 6f) / Math.max(1f, pairH), 0.5f, 1f);
            }

            float rowWidth = horizontal ? Math.max(20f, band.width() * (.25f + .25f * frontness) - 12f) : textW;
            int maxMainLines = (side && current) ? 2 : 1;
            int maxSrcLines = (side && current) ? 2 : 1;

            HudText.Line fullMain = null;
            HudText.Line fullSource = null;
            boolean readingCont = false;
            if (side && current && !reducedMotion && currentCueSpanSec >= 2.4f) {
                fullMain = lyricLine(main, rowWidth, mainPx, HudText.WHITE, alignment, 0, false, false);
                if (!source.isEmpty()) {
                    fullSource = lyricLine(source, rowWidth, srcPx, HudText.SECONDARY, alignment, 0, false, true);
                }
                readingCont = fullMain.fill.getLineCount() > 2
                        || (fullSource != null && fullSource.fill.getLineCount() > 2);
            }

            HudText.Line pLine = lyricLine(main, rowWidth, mainPx * fontFit,
                    current ? HudText.WHITE : HudText.SECONDARY, alignment, maxMainLines, true, false);
            HudText.Line sLine = source.isEmpty() ? null
                    : lyricLine(source, rowWidth, srcPx * fontFit, HudText.SECONDARY, alignment, maxSrcLines, true, true);
            float tH = pLine.height() + (sLine == null ? 0 : sLine.height() + 4f * scale);
            float fitScale = side ? Math.min(wheelScale, Math.max(0f, band.height() - 2f) / (tH + 8f)) : wheelScale;
            float radius = (tH * 0.5f + 4f) * fitScale;
            MeasuredLyric item = new MeasuredLyric(cueNumber, cue, main, source, current, beforeCenter,
                    wheelPhase, frontness, wheelScale, fitScale, radius, pLine, sLine, tH,
                    readingCont, fullMain, fullSource);
            rows.add(item);
            if (current) activeRow = item;
        }

        // Compute centers & draw
        canvas.save();
        canvas.clipRect(band.left, band.top, band.right, band.bottom);
        float sideFocus = band.height() * 0.5f;
        float activeCenter = activeRow != null
                ? Math.min(band.height() - activeRow.radius,
                sideFocus + 56f * scale * HudGeometry.clamp(activeRow.wheelPhase, 0f, 1f))
                : sideFocus;

        // Precompute immediate neighbor centers so |delta| == 2 stacks smoothly behind |delta| == 1
        MeasuredLyric prev1 = null, next1 = null;
        for (MeasuredLyric r : rows) {
            if (r.cueNumber == lyricIndex - 1) prev1 = r;
            if (r.cueNumber == lyricIndex + 1) next1 = r;
        }

        for (MeasuredLyric r : rows) {
            float opacity;
            float centerX = band.left + band.width() * 0.5f;
            float centerY;
            float sx = r.fitScale;
            float sy = r.fitScale;
            float pivotX = side ? (right ? band.right - 3f : band.left + 3f) : centerX;

            if (side) {
                if (r.current) {
                    centerY = band.top + activeCenter;
                    opacity = 0.45f + 0.55f * r.frontness;
                } else if (activeRow != null) {
                    int diff = r.cueNumber - lyricIndex;
                    float localCenter;
                    if (diff == -1) {
                        localCenter = activeCenter - (activeRow.radius + 8f * scale + r.radius);
                    } else if (diff == 1) {
                        localCenter = activeCenter + (activeRow.radius + 8f * scale + r.radius);
                    } else if (diff < -1) {
                        float base = prev1 != null
                                ? (activeCenter - (activeRow.radius + 8f * scale + prev1.radius) - prev1.radius)
                                : (activeCenter - activeRow.radius - 28f * scale);
                        localCenter = base - 8f * scale - r.radius;
                    } else {
                        float base = next1 != null
                                ? (activeCenter + (activeRow.radius + 8f * scale + next1.radius) + next1.radius)
                                : (activeCenter + activeRow.radius + 28f * scale);
                        localCenter = base + 8f * scale + r.radius;
                    }
                    centerY = band.top + localCenter;
                    float edge = r.beforeCenter ? (localCenter - r.radius) : (band.height() - localCenter - r.radius);
                    float mask = HudGeometry.clamp(edge / (14f * scale), 0f, 1f);
                    if (diff == -1) {
                        float outgoing = r.frontness * (0.25f + 0.75f * Math.max(0f, 1f + 2f * r.wheelPhase));
                        opacity = mask * Math.max(activeRow.readingContinuation ? 0f : 0.26f, outgoing);
                    } else if (diff == 1) {
                        opacity = mask * 0.45f * HudGeometry.clamp(2f - r.wheelPhase, 0f, 1f);
                    } else if (diff < -1) {
                        opacity = mask * 0.26f * HudGeometry.clamp(2f + r.wheelPhase, 0f, 1f);
                    } else {
                        opacity = mask * 0.45f * HudGeometry.clamp(2f - r.wheelPhase, 0f, 1f);
                    }
                } else {
                    // Gap / interlude context cues
                    float localCenter = sideFocus + (r.beforeCenter
                            ? -56f * scale * Math.min(1f, Math.abs(r.wheelPhase)) : 28f * scale);
                    centerY = band.top + localCenter;
                    float edge = r.beforeCenter ? (localCenter - r.radius) : (band.height() - localCenter - r.radius);
                    float mask = HudGeometry.clamp(edge / (14f * scale), 0f, 1f);
                    opacity = mask * (r.beforeCenter ? (lyricRows.size() == 1 ? 0.25f : 0f) : 0.45f);
                }
            } else {
                // Top / Bottom orthographic cylinder projection matching RadioLyricsOverlay.qml:328-397
                double angle = HudGeometry.clamp(r.wheelPhase * 38f, -76f, 76f) * Math.PI / 180.0;
                float travel = (float) Math.sin(angle) / SIN_38;
                float compression = reducedMotion ? 1f : (float) Math.cos(angle);
                if (horizontal) {
                    centerX = band.left + band.width() * 0.5f + travel * band.width() * 0.375f;
                    centerY = band.top + band.height() * 0.5f;
                    sx = r.wheelScale * compression;
                    sy = r.wheelScale;
                    pivotX = centerX;
                } else {
                    float rowH = Math.min(band.height() * 0.38f, 64f * scale);
                    float localY = band.height() * 0.5f + travel * rowH;
                    float inkR = Math.min(band.height() * 0.5f, (r.textHeight * 0.5f + 3f) * r.wheelScale * compression + 0.5f);
                    float fittedY = HudGeometry.clamp(localY, inkR, band.height() - inkR);
                    centerY = band.top + fittedY;
                    sx = r.wheelScale;
                    sy = r.wheelScale * compression;
                }
                opacity = (1f - Math.min(1f, Math.abs(r.wheelPhase)) * (r.wheelPhase < 0 ? 0.74f : 0.44f))
                        * HudGeometry.clamp(2f - Math.abs(r.wheelPhase), 0f, 1f)
                        * (hasContext ? 0.75f : 1f);
            }

            if (opacity <= 0.01f) continue;

            canvas.save();
            // When static (not scrolling), rasterize neighbor lines directly at their target
            // font size with scale=1.0 to avoid double bilinear scaling on 1080p->4K upscaling!
            boolean nativeScale = side && !scrollAnimating && !r.current && Math.abs(sx - 1f) > 0.02f;
            HudText.Line drawPrimary = r.primaryLine;
            HudText.Line drawSource = r.sourceLine;
            float drawH = r.textHeight;
            if (nativeScale) {
                float mainTargetPx = Math.max(12f, Math.round(r.primaryLine.paint.getTextSize() * sx));
                drawPrimary = lyricLine(r.main, textW, mainTargetPx, HudText.SECONDARY, alignment, 1, true, false);
                if (r.sourceLine != null && !r.source.isEmpty()) {
                    float srcTargetPx = Math.max(11f, Math.round(r.sourceLine.paint.getTextSize() * sx));
                    drawSource = lyricLine(r.source, textW, srcTargetPx, HudText.SECONDARY, alignment, 1, true, true);
                }
                drawH = drawPrimary.height() + (drawSource == null ? 0 : drawSource.height() + Math.round(3f * scale));
            } else {
                canvas.scale(sx, sy, pivotX, centerY);
            }
            float drawX = Math.round(side ? (band.left + 3f) : (centerX - drawPrimary.fill.getWidth() * 0.5f));
            float drawY = Math.round(centerY - drawH * 0.5f);
            int layer = opacity < 0.995f
                    ? canvas.saveLayerAlpha(drawX - 8, drawY - 8,
                    drawX + drawPrimary.fill.getWidth() + 8, drawY + drawH + 8,
                    Math.round(255 * opacity)) : -1;

            if (r.readingContinuation && r.fullMain != null) {
                float availMs = currentCueSpanSec * 1000f;
                int extraLines = Math.max(0, Math.max(r.fullMain.fill.getLineCount() - 4,
                        r.fullSource != null ? r.fullSource.fill.getLineCount() - 4 : 0));
                float pauseMs = availMs * (extraLines > 0 ? 0.28f : 0.42f);
                float moveMs = Math.min(availMs * 0.52f, 420f + extraLines * 420f);
                float ageMs = now - lyricChangedAt;
                float rawT = HudGeometry.clamp((ageMs - pauseMs) / Math.max(1f, moveMs), 0f, 1f);
                float prog = extraLines > 0 ? rawT
                        : (rawT < 0.5f ? 4f * rawT * rawT * rawT : 1f - (float) Math.pow(-2f * rawT + 2f, 3) / 2f);
                if (ageMs < pauseMs + moveMs) continuationAnimating = true;
                drawReadingBand(canvas, drawPrimary, r.fullMain, drawX, drawY, prog);
                if (drawSource != null && r.fullSource != null) {
                    drawReadingBand(canvas, drawSource, r.fullSource, drawX,
                            drawY + drawPrimary.height() + 4f * scale, prog);
                }
            } else {
                drawPrimary.draw(canvas, drawX, drawY);
                if (drawSource != null) {
                    drawSource.draw(canvas, drawX, drawY + drawPrimary.height() + Math.round(3f * scale));
                }
            }
            if (layer >= 0) canvas.restoreToCount(layer);
            canvas.restore();
        }
        canvas.restore();
        return scrollAnimating || continuationAnimating;
    }

    private void drawReadingBand(Canvas canvas, HudText.Line preview, HudText.Line full,
            float x, float y, float progress) {
        int overflow = Math.max(0, full.height() - preview.height());
        if (overflow <= 0 || progress <= 0f) {
            preview.draw(canvas, x, y);
            return;
        }
        canvas.save();
        canvas.clipRect(x, y, x + preview.fill.getWidth(), y + preview.height());
        full.draw(canvas, x, y - overflow * progress);
        canvas.restore();
    }

    private void drawContrastVeil(Canvas canvas, float left, float top, float right, float bottom, String position) {
        float w = right - left;
        float h = bottom - top;
        if (w <= 2 || h <= 2) return;
        boolean side = "left".equals(position) || "right".equals(position);
        if (left != cachedVeilL || top != cachedVeilT || right != cachedVeilR || bottom != cachedVeilB
                || !position.equals(cachedVeilPos)) {
            cachedVeilL = left; cachedVeilT = top; cachedVeilR = right; cachedVeilB = bottom;
            cachedVeilPos = position;
            int[] colors;
            float[] stops = {0f, 0.35f, 0.65f, 1f};
            if ("left".equals(position)) {
                colors = new int[]{0x3d000000, 0x21000000, 0x0d000000, 0x00000000};
            } else if ("right".equals(position)) {
                colors = new int[]{0x00000000, 0x0d000000, 0x21000000, 0x3d000000};
            } else {
                colors = new int[]{0x00000000, 0x2e000000, 0x2e000000, 0x00000000};
            }
            veilPaint.setShader(new LinearGradient(
                    left, top, side ? right : left, side ? top : bottom,
                    colors, stops, Shader.TileMode.CLAMP));
            float edge = Math.min(0.2f, 24f / Math.max(1f, side ? h : w));
            featherPaint.setShader(new LinearGradient(
                    left, top, side ? left : right, side ? bottom : top,
                    new int[]{0x00ffffff, 0xffffffff, 0xffffffff, 0x00ffffff},
                    new float[]{0f, edge, 1f - edge, 1f}, Shader.TileMode.CLAMP));
        }
        int layer = canvas.saveLayer(left, top, right, bottom, null);
        canvas.drawRect(left, top, right, bottom, veilPaint);
        canvas.drawRect(left, top, right, bottom, featherPaint);
        canvas.restoreToCount(layer);
    }

    private void drawSongHeader(Canvas canvas, float left, float top, float width,
            HudText.Line title, HudText.Line artist, float fontSize, float scale, boolean right, long now) {
        float reserve = 33f * scale;
        title.draw(canvas, left + (right ? reserve : 0), top);
        if (artist != null) {
            artist.draw(canvas, left, top + title.height() + 3f * scale);
        }
        float eqX = right ? left + width - title.width() - reserve : left + title.width() + 12f * scale;
        float eqH = fontSize * .5f;
        float baseline = top + title.fill.getLineBaseline(0) + eqH * .1f;
        boolean reducedMotion = state.optBoolean("reducedMotion");
        long elapsed = Math.max(0, now - trackStartedAt);
        int phase = reducedMotion ? 0 : (int) ((elapsed / EQUALIZER_INTERVAL_MS) % EQUALIZER_LEVELS.length);
        float frac = reducedMotion ? 0f : (elapsed % EQUALIZER_INTERVAL_MS) / (float) EQUALIZER_INTERVAL_MS;
        float smooth = frac * frac * (3f - 2f * frac);
        for (int index = 0; index < 4; index++) {
            int i0 = (phase + index * 3) % EQUALIZER_LEVELS.length;
            int i1 = (phase + 1 + index * 3) % EQUALIZER_LEVELS.length;
            float level = EQUALIZER_LEVELS[i0] + (EQUALIZER_LEVELS[i1] - EQUALIZER_LEVELS[i0]) * smooth;
            float barL = eqX + index * 6f * scale;
            float barT = baseline - eqH * level;
            float barR = barL + 3f * scale;
            accents.setStyle(Paint.Style.FILL);
            accents.setColor(0xb3c4c4c8);
            canvas.drawRect(barL, barT, barR, baseline, accents);
            accents.setStyle(Paint.Style.STROKE);
            accents.setStrokeWidth(.75f * scale);
            accents.setColor(0x6b141418);
            canvas.drawRect(barL, barT, barR, baseline, accents);
            accents.setStyle(Paint.Style.FILL);
        }
        float dividerY = top + title.height() + (artist == null ? 0 : artist.height() + 3f * scale) + 6f * scale;
        float dividerX = right ? left + width - 96f * scale : left;
        accents.setColor(0x2effffff);
        canvas.drawRect(dividerX, dividerY, dividerX + 96f * scale, dividerY + scale, accents);
        if (!reducedMotion) {
            long delay = EQUALIZER_FRAME_MS - (elapsed % EQUALIZER_FRAME_MS);
            if (now + delay != equalizerRefreshAt) {
                removeCallbacks(refreshEqualizer);
                equalizerRefreshAt = now + delay;
                postDelayed(refreshEqualizer, delay);
            }
        }
    }

    private HudText.Line lyricLine(String value, float width, float size, int color,
            Layout.Alignment alignment, int rows, boolean medium, boolean italic) {
        return fonts.cachedLine(value, "", 0,
                italic && !HudText.hasHan(value) ? fonts.italic : fonts.forText(value, medium),
                size, color, 2.4f, width, rows, alignment);
    }

    private static void append(StringBuilder text, String value) {
        if (!value.isEmpty()) {
            if (text.length() != 0) {
                text.append('\n');
            }
            text.append(value);
        }
    }

    static int language(JSONObject state, String key) {
        int value = state.optInt(key, -1);
        return value >= 0 && value <= 2 ? value : size(state, "displayMode", 0);
    }

    private static int size(JSONObject state, String key) {
        return size(state, key, 1);
    }

    private static int size(JSONObject state, String key, int defaultValue) {
        return Math.max(0, Math.min(2, state.optInt(key, defaultValue)));
    }

    static String primary(JSONObject cue, int mode) {
        String original = cue.optString("original").trim();
        String translated = cue.optString("translation").trim();
        return mode == 1 || translated.isEmpty() ? original : translated;
    }

    static String secondary(JSONObject cue, int mode) {
        String origin = cue.optString("original").trim();
        String translation = cue.optString("translation").trim();
        return mode == 2 && !translation.isEmpty() && !origin.equals(translation) ? origin : "";
    }
}
