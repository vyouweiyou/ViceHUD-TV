// SPDX-License-Identifier: GPL-3.0-only
package local.gamesubtv.probe;

import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.text.Layout;
import android.text.TextPaint;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** GTA 6 / Vice City tactical glass adaptation of Veyra's PoliceChannelOverlay.qml. */
final class HudPolice {
    private static final float CARD_WIDTH = 282f;
    private static final float CHAMFER = 11f;
    private static final int RED = 0xffed2939;
    private static final int ALERT_RED = 0xffeb5757;
    private static final int VICE_CYAN = 0xff62e6ff;
    private static final int VICE_CORAL = 0xffff4769;
    private static final int VICE_BLUE = 0xff5fa8ff;
    private static final int MUTED = 0xffb5b9c0;
    private static final int SUB = 0xffc8ccd4;
    private static final int PRIMARY = 0xffffffff;
    private static final int GREY = 0xff999999;
    private static final DashPathEffect DASHED = new DashPathEffect(new float[]{6, 4}, 0);

    private static final double STATUS_IDLE_TIMEOUT_SEC = 30.0;
    private static final double FACT_EXPIRE_SEC = 45.0;
    private static final double DEPLOYMENT_DURATION_SEC = 20.0;
    private static final double DEPLOYMENT_CAPTION_TAIL_SEC = 5.0;
    private static final double SUPPORT_NOTICE_DURATION_SEC = 2.0;

    private static final int SIDE_ENTER_MS = 340;
    private static final int SIDE_EXIT_MS = 280;
    private static final int HEIGHT_MORPH_MS = 220;
    private static final int RADIO_ENTER_MS = 210;
    private static final int RADIO_EXIT_MS = 180;
    private static final float[] WANTED_PULSE_LEVELS = {1.0f, 0.5f, 0.0f, 0.5f};

    private static final Set<String> SUPPORT_UNITS = new HashSet<>(Arrays.asList(
            "空中单位", "特警", "战术单位", "国安局", "军方", "坦克", "路障", "警犬", "水上单位", "海岸警卫队"));
    private static final Set<String> DEPLOYMENT_ROLES = new HashSet<>(Arrays.asList(
            "unit_destination", "police_destination", "deployment_destination", "support_destination",
            "search_area", "police_search_area", "roadblock_site", "business_lockdown_area",
            "unit_area", "police_operating_area", "police_road_closure", "police_breach_target",
            "unit_search_area", "unit_response_area", "police_watch_area", "police_response_site",
            "perimeter_area", "road_closure", "roadblock_location", "police_operation",
            "verification_area", "unit_position", "unit_location", "police_position"));
    private static final Set<String> KNOWN_ROLES = new HashSet<>(Arrays.asList(
            "reported", "observed", "last_seen", "last_sighting", "last_reported",
            "possible_sighting", "possible_vicinity", "recorded_sighting", "last_reported_vicinity",
            "nearby", "last_seen_generic_site", "possible_presence", "outside", "beyond",
            "suspect_at_large_area", "camera_sighting", "entered_area", "reported_inside",
            "caller_reported", "alarm_site", "relative_position", "possible_location",
            "incident", "incident_site", "last_reported_incident_site", "possible_incident_site"));
    private static final String[] TIMESTAMP_KEYS = {
            "visual", "search", "wantedStyle", "threat", "mobility", "displayLocation",
            "location", "knownLocation", "deploymentLocation", "action", "intelligenceUpdate"
    };

    private static final class CueSlot {
        JSONObject cue;
        String key;
        long appearedAt;
        long changedAt;
        long retiredAt;
        boolean retiring;
        String lastSignature = "";
    }

    private static final class LocationDisplay {
        final JSONObject fact;
        final String kind;

        LocationDisplay(JSONObject fact, String kind) {
            this.fact = fact;
            this.kind = kind;
        }
    }

    private final HudText fonts;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path chamferPath = new Path();
    private final HudPoliceIcons icons = new HudPoliceIcons();

    private JSONObject appearanceSnapshot;
    private double appearanceSeconds = Double.NaN;
    private HudPoliceAppearance appearance;

    // Status card SidePresence + damped height
    private boolean statusActive;
    private float statusProgressFrom;
    private float statusProgressTarget;
    private long statusAnimStart;
    private int statusAnimDuration;
    private JSONObject retainedStatus;
    private double retainedTime;
    private float cardHeightFrom;
    private float cardHeightTarget;
    private long cardHeightStart;

    // Per-fact change highlight (FactMotion) & arrival pulse
    private final Map<String, String> factRevisions = new HashMap<>();
    private final Map<String, Long> factChangedAt = new HashMap<>();
    private final Map<String, Long> arrivalGlowAt = new HashMap<>();

    // Deployment holds (20s min + 5s matching caption tail)
    private final Map<String, Double> deploymentHoldUntil = new HashMap<>();
    private final Map<String, Long> noticeSeenAt = new HashMap<>();

    // Independent per-cue animation slots
    private final LinkedHashMap<String, CueSlot> cueSlots = new LinkedHashMap<>();

    private boolean statusAnimating;
    private boolean tickerVisible;
    private long tickerDelay = Long.MAX_VALUE;

    HudPolice(HudText fonts) {
        this.fonts = fonts;
    }

    HudGeometry.Band drawStatus(Canvas canvas, JSONObject state, List<JSONObject> cues,
            HudLayout.Placement placement, long now) {
        statusAnimating = false;
        tickerDelay = Long.MAX_VALUE;
        boolean reducedMotion = state.optBoolean("reducedMotion");
        JSONObject incomingStatus = state.optJSONObject("policeStatus");
        double seconds = state.optDouble("timeSeconds", 0);
        if (incomingStatus == null || incomingStatus.length() == 0
                || state.optInt("policeDisplayMode", 1) == 0) {
            resetStatusState();
            return null;
        }
        updateDeploymentHolds(incomingStatus, cues, seconds);
        boolean incomingVisible = inputStatusVisible(incomingStatus, seconds);
        if (incomingVisible) {
            retainedStatus = incomingStatus;
            retainedTime = seconds;
        }

        float currentProgress = sideProgress(statusProgressFrom, statusProgressTarget,
                statusAnimStart, statusAnimDuration, now, reducedMotion);
        if (incomingVisible != statusActive) {
            statusActive = incomingVisible;
            if (reducedMotion) {
                statusProgressFrom = incomingVisible ? 1f : 0f;
                statusProgressTarget = statusProgressFrom;
                statusAnimDuration = 0;
                currentProgress = statusProgressTarget;
            } else {
                statusProgressFrom = currentProgress;
                statusProgressTarget = incomingVisible ? 1f : 0f;
                statusAnimStart = now;
                statusAnimDuration = incomingVisible ? SIDE_ENTER_MS : SIDE_EXIT_MS;
            }
        }
        if (Math.abs(currentProgress - statusProgressTarget) > 0.001f) {
            statusAnimating = true;
        }
        if (currentProgress <= 0.001f) {
            if (!statusActive) {
                retainedStatus = null;
                factRevisions.clear();
                factChangedAt.clear();
                arrivalGlowAt.clear();
                cardHeightTarget = 0;
            }
            return null;
        }

        JSONObject status = statusActive ? incomingStatus : retainedStatus;
        if (status == null) return null;
        double displayTime = statusActive ? seconds : retainedTime;
        if (status != appearanceSnapshot || Math.abs(displayTime - appearanceSeconds) >= 0.25) {
            appearanceSnapshot = status;
            appearanceSeconds = displayTime;
            appearance = new HudPoliceAppearance(status, displayTime);
        }

        JSONObject visual = reportedObj(status, "visual", displayTime);
        JSONObject search = reportedObj(status, "search", displayTime);
        JSONObject action = reportedObj(status, "action", displayTime);
        JSONObject style = reportedObj(status, "wantedStyle", displayTime);
        String visualState = visual == null ? "" : visual.optString("state");
        if ("confirmed".equals(visualState)) visualState = "visual";
        boolean mergeSearch = visual != null && search != null
                && "active".equals(search.optString("state")) && "lost".equals(visualState);
        boolean standDown = action != null
                ? "inactive".equals(action.optString("state"))
                : (search != null && "standdown".equals(search.optString("state")));

        JSONObject mobility = standDown ? null : reportedMobility(status, displayTime);
        LocationDisplay location = standDown ? null : locationForDisplay(status, displayTime);
        JSONObject threat = standDown ? null : reportedThreat(status, displayTime);
        boolean showAppearance = !standDown && (!appearance.isEmpty() || threat != null);

        JSONObject supportNotice = statusActive ? activeSupportNotice(status, displayTime) : null;
        String noticeUnit = supportNotice == null ? "" : supportNotice.optString("unit");
        List<JSONObject> settledDeployments = standDown
                ? Collections.emptyList()
                : settledDeployments(status, displayTime, noticeUnit);
        int supportRows = settledDeployments.isEmpty() ? 0 : (settledDeployments.size() + 1) / 2;

        // Compact height computation (no wasted rows or bulky "支援状态" title)
        float targetHeight = 40f; // Header
        boolean hasBody = mobility != null || location != null || showAppearance || supportRows > 0;
        if (hasBody) targetHeight += 7f; // Top divider spacing
        if (mobility != null) targetHeight += 23f;
        if (location != null) targetHeight += 23f;
        if (showAppearance) {
            if (mobility != null || location != null) targetHeight += 6f;
            targetHeight += 24f + appearance.bodyHeight();
        }
        if (supportRows > 0) {
            if (mobility != null || location != null || showAppearance) targetHeight += 8f;
            targetHeight += supportRows * 24f + (supportRows - 1) * 5f + 4f;
        }
        targetHeight += 6f; // Bottom breathing room
        float height = morphHeight(targetHeight, now, reducedMotion);

        String preset = state.optString("policeStatusPosition", state.optString("policePosition", "topLeft"));
        boolean right = "bottomRight".equals(preset);
        float scale = placement == null ? 1f : placement.scale;
        float x = placement == null ? (right ? 1920f - 32f - CARD_WIDTH : 32f) : placement.band.left;
        float y = placement == null ? (right ? 972f - height : 140f) : placement.band.top;
        HudGeometry.Band occupied = HudGeometry.avoidOfficial(
                new HudGeometry.Band(x, y, x + CARD_WIDTH * scale, y + height * scale), right);
        if (occupied.height() < 34 || occupied.width() <= 0) return null;

        String wanted = action != null && !action.optString("state").isEmpty() ? action.optString("state")
                : style != null && !style.optString("state").isEmpty() ? style.optString("state")
                : "lost".equals(visualState) ? "visual_lost"
                : ("visual".equals(visualState) || "regained".equals(visualState)) ? "pursuit"
                : ("reported".equals(visualState) || "suspected".equals(visualState)) ? "reported"
                : "responding";
        boolean heat = "heat_known".equals(wanted) || "heat_unknown".equals(wanted);
        int rimTone = heat ? VICE_CORAL
                : ("pursuit".equals(wanted) || "reported".equals(wanted)) ? PRIMARY : GREY;
        int railAccent = heat ? VICE_CORAL
                : "pursuit".equals(wanted) ? VICE_CYAN
                : "reported".equals(wanted) ? PRIMARY : GREY;
        if ("inactive".equals(wanted)) {
            rimTone = 0xff454a54;
            railAccent = 0xff5a606c;
        } else if ("visual_lost".equals(wanted) && !reducedMotion && statusActive) {
            int step = (int) ((now / 250L) % WANTED_PULSE_LEVELS.length);
            float pulse = WANTED_PULSE_LEVELS[step];
            int ch = Math.round(153 + 102 * pulse);
            rimTone = 0xff000000 | (ch << 16) | (ch << 8) | ch;
            // Subtle GTA police blue/red rail alternation during search
            railAccent = ((now / 500L) % 2L == 0L) ? VICE_BLUE : VICE_CORAL;
            tickerDelay = Math.min(tickerDelay, 250L - (now % 250L));
        }

        float visW = revealWidth(CARD_WIDTH, currentProgress);
        float visH = revealHeight(height, currentProgress);
        float revealX = right ? CARD_WIDTH - visW : 0f;
        float revealY = (height - visH) * 0.5f;

        canvas.save();
        canvas.clipRect(occupied.left, occupied.top, occupied.right, occupied.bottom);
        canvas.translate(x, occupied.top);
        canvas.scale(scale, scale);

        // Tactical chamfered glass frame (GTA 6 Leonida dispatch silhouette)
        buildChamferPath(chamferPath, revealX, revealY, revealX + visW, revealY + visH,
                Math.min(CHAMFER, Math.min(visW, visH) * 0.25f));
        canvas.save();
        canvas.clipPath(chamferPath);

        // Translucent dark glass gradient
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(new LinearGradient(revealX, revealY, revealX + visW, revealY + visH,
                0xc20c0f17, 0xa0090c12, Shader.TileMode.CLAMP));
        canvas.drawPath(chamferPath, paint);
        paint.setShader(null);

        // Top ambient neon tint wash
        int washTop = heat ? 0x36ff2e54
                : "pursuit".equals(wanted) ? 0x1e62e6ff
                : "visual_lost".equals(wanted) ? tint(railAccent, 0.14f) : 0x0effffff;
        paint.setShader(new LinearGradient(0, revealY, 0, revealY + 40f,
                washTop, 0x00000000, Shader.TileMode.CLAMP));
        canvas.drawRect(revealX, revealY, revealX + visW, revealY + 40f, paint);
        paint.setShader(null);

        // Crisp left/right tactical status accent bar
        float railX = right ? (revealX + visW - 3f) : revealX;
        paint.setColor(tint(railAccent, 0.88f));
        canvas.drawRect(railX, revealY + 8f, railX + 3f, revealY + Math.max(10f, visH - 8f), paint);

        if (currentProgress > 0.36f) {
            // --- ROW 1: Header (icon + centered headline + right freshness clock) ---
            String visualGlyph = heat ? "reported"
                    : visualState.isEmpty() && search != null && "active".equals(search.optString("state"))
                    ? "searching" : visualState;
            if (!"inactive".equals(wanted)) {
                icons.visual(canvas, 14, 11, visualGlyph, rimTone);
            }
            String rawHeading = action == null ? "" : action.optString("label");
            String heading = polishHeading(rawHeading);
            if (heading.isEmpty()) {
                heading = heat ? "通缉警戒 · " + ("heat_known".equals(wanted) ? "特征已知" : "特征未知")
                        : visualLabel(visualState, visual, search, wanted, mergeSearch);
            }
            double headerUpdatedAt = headerUpdatedAt(action, style, visual, heat);
            String headerStamp = headerUpdatedAt >= 0 ? formatAge(displayTime - headerUpdatedAt) : "";
            float headSize = mergeSearch ? 13.5f : 16f;
            float headTop = mergeSearch ? 11f : 9f;
            float headWidth = headerStamp.isEmpty() ? (CARD_WIDTH - 64f) : (CARD_WIDTH - 92f);
            line(heading, headWidth, headSize, standDown ? SUB : PRIMARY, true, 1,
                    Layout.Alignment.ALIGN_CENTER).draw(canvas, 38f, headTop);
            if (!headerStamp.isEmpty()) {
                text(canvas, headerStamp, CARD_WIDTH - 56f, 12f, 44f, 11f,
                        ageInk(displayTime - headerUpdatedAt), false, 1, Layout.Alignment.ALIGN_OPPOSITE);
            }

            float rowY = 38f;
            if (hasBody) {
                drawHairlineDivider(canvas, rowY, CARD_WIDTH);
                rowY += 7f;
            }

            // --- ROW 2A: Mobility / Vehicle (matches QML order: mobility before location!) ---
            if (mobility != null) {
                double age = HudPoliceAppearance.age(mobility, displayTime);
                String val = mobilityText(mobility);
                String rev = val + ":" + mobility.optString("colorKey") + ":" + mobility.optDouble("updatedAt", 0);
                float[] motion = factMotion("mobility", rev, now, reducedMotion);
                if (motion[2] > 0.005f) {
                    roundRect(canvas, 10, rowY - 1, CARD_WIDTH - 10, rowY + 20, 3, tint(PRIMARY, motion[2]));
                }
                float drawY = rowY + motion[0];
                boolean isMove = "foot".equals(mobility.optString("mode")) || isAirborne(mobility);
                text(canvas, isMove ? "行踪" : "载具", 14, drawY + 2, 48, 11.5f,
                        applyAlpha(MUTED, motion[1]), true, 1, Layout.Alignment.ALIGN_CENTER);
                String modeKey = isAirborne(mobility) ? "aircraft" : mobility.optString("mode", "car");
                icons.mobility(canvas, 65, drawY + 3, modeKey, applyAlpha(SUB, motion[1]));
                int mobColor = HudPoliceAppearance.factInk(age, HudPoliceAppearance.color(mobility.optString("colorKey")));
                text(canvas, val, 84, drawY + 1, CARD_WIDTH - 98f, 13.5f,
                        applyAlpha(mobColor, motion[1]), true, 1, Layout.Alignment.ALIGN_CENTER);
                rowY += 23f;
            }

            // --- ROW 2B: Location (Last Seen / Spotted / Deployment Point, with long-name marquee!) ---
            if (location != null) {
                double age = HudPoliceAppearance.age(location.fact, displayTime);
                String place = location.fact.optString("place").trim();
                boolean isDep = "deployment".equals(location.kind);
                String label = isDep ? "部署位置" : ("lost".equals(visualState) ? "最后位置" : "目击位置");
                boolean sensor = "cctv".equals(location.fact.optString("source"))
                        || "tracker".equals(location.fact.optString("source"));
                int locAccent = (sensor && age <= FACT_EXPIRE_SEC) ? PRIMARY
                        : ("lost".equals(visualState) ? SUB : MUTED);
                String rev = label + ":" + place + ":" + location.fact.optDouble("updatedAt", 0);
                float[] motion = factMotion("location", rev, now, reducedMotion);
                if (motion[2] > 0.005f) {
                    roundRect(canvas, 10, rowY - 1, CARD_WIDTH - 10, rowY + 20, 3, tint(PRIMARY, motion[2]));
                }
                float drawY = rowY + motion[0];
                text(canvas, label, 12, drawY + 2, 54, 11.5f,
                        applyAlpha(locAccent, motion[1]), true, 1, Layout.Alignment.ALIGN_CENTER);
                icons.location(canvas, 67, drawY + 3, applyAlpha(locAccent, motion[1]));
                float valW = CARD_WIDTH - 98f;
                int valColor = applyAlpha(HudPoliceAppearance.factInk(age, PRIMARY), motion[1]);
                HudText.Line placeLine = line(place, valW, 13.5f, valColor, true, 1, Layout.Alignment.ALIGN_CENTER);
                long locAgeMs = Math.max(0L, now - factChangedAt.getOrDefault("location", now - 2000L));
                drawTicker(canvas, place, placeLine, 84, drawY + 1, valW, locAgeMs, reducedMotion, place.length(), 28.0);
                rowY += 23f;
            }

            // --- ROW 3: Appearance Section + Right-Docked Red Threat Capsule (policeThreatChip) ---
            if (showAppearance) {
                if (mobility != null || location != null) {
                    drawHairlineDivider(canvas, rowY + 1, CARD_WIDTH);
                    rowY += 6f;
                }
                icons.appearance(canvas, 14, rowY + 4, MUTED);
                float threatW = 0f;
                if (threat != null) {
                    String tText = polishThreat(threat.optString("label").trim());
                    boolean confirmed = "confirmed".equals(threat.optString("certainty"));
                    double tAge = HudPoliceAppearance.age(threat, displayTime);
                    HudText.Line tLine = line(tText, 120f, 11.5f,
                            HudPoliceAppearance.factInk(tAge, PRIMARY), true, 1, Layout.Alignment.ALIGN_CENTER);
                    threatW = Math.min(126f, tLine.width() + 14f);
                    float tx = CARD_WIDTH - 14f - threatW;
                    float ty = rowY + 1f;
                    int fill = confirmed ? tint(RED, 0.24f) : 0x14ffffff;
                    int stroke = confirmed ? RED : tint(rimTone, 0.62f);
                    roundRect(canvas, tx, ty, tx + threatW, ty + 19f, 3f, fill);
                    strokeRect(canvas, tx + 0.5f, ty + 0.5f, tx + threatW - 0.5f, ty + 18.5f, 3f, stroke, 1f, false);
                    tLine.draw(canvas, tx + (threatW - tLine.fill.getWidth()) * 0.5f, ty + (19f - tLine.height()) * 0.5f);
                }
                float headingX = threat != null ? 35f : 34f;
                float headingW = threat != null ? (CARD_WIDTH - 14f - threatW - 6f - headingX) : (CARD_WIDTH - 68f);
                Layout.Alignment headAlign = threat != null ? Layout.Alignment.ALIGN_NORMAL : Layout.Alignment.ALIGN_CENTER;
                line("通缉特征", headingW, 11.5f, MUTED, true, 1, headAlign).draw(canvas, headingX, rowY + 3f);
                rowY += 24f;
                if (!appearance.isEmpty()) {
                    appearance.drawBody(canvas, rowY, CARD_WIDTH, fonts, paint);
                    rowY += appearance.bodyHeight();
                }
            }

            // --- ROW 4: 2-Column Support Unit Chips (NO "支援状态" title; RED for roadblock/on_scene!) ---
            if (!settledDeployments.isEmpty()) {
                if (mobility != null || location != null || showAppearance) {
                    drawHairlineDivider(canvas, rowY + 2, CARD_WIDTH);
                    rowY += 8f;
                }
                int count = settledDeployments.size();
                int cols = Math.min(2, count);
                float gap = 6f;
                float innerW = CARD_WIDTH - 28f;
                float chipW = (innerW - (cols - 1) * gap) / cols;
                float chipH = 22f;
                for (int i = 0; i < count; i++) {
                    JSONObject unit = settledDeployments.get(i);
                    String label = stageLabel(unit);
                    if (label.isEmpty()) continue;
                    String phase = supportPhase(unit.optString("stage"), unit.optString("unit"), unit.optString("direction"));
                    boolean urgent = "on_scene".equals(phase);
                    boolean incoming = "incoming".equals(phase) || "deploying".equals(phase);
                    boolean inactive = "unavailable".equals(phase) || "withdrawn".equals(phase)
                            || "leaving".equals(phase) || "outbound_order".equals(phase);
                    double uAge = HudPoliceAppearance.age(unit, displayTime);
                    boolean fresh = uAge >= 0 && uAge <= FACT_EXPIRE_SEC;

                    float cx = 14f + (i % cols) * (chipW + gap);
                    float cy = rowY + (i / cols) * (chipH + 5f);

                    int chipFill = urgent ? tint(RED, fresh ? 0.22f : 0.11f)
                            : incoming ? 0x12ffffff : 0x0cffffff;
                    int chipStroke = urgent ? tint(ALERT_RED, fresh ? 0.92f : 0.52f)
                            : incoming ? tint(PRIMARY, fresh ? 0.36f : 0.20f) : tint(rimTone, 0.45f);
                    roundRect(canvas, cx, cy, cx + chipW, cy + chipH, 3f, chipFill);
                    strokeRect(canvas, cx + 0.5f, cy + 0.5f, cx + chipW - 0.5f, cy + chipH - 0.5f,
                            3f, chipStroke, 1f, false);

                    // Arrival glow pulse when unit/roadblock enters on_scene
                    if (urgent && !reducedMotion && statusActive) {
                        String glowKey = unit.optString("unit") + ":on_scene:" + unit.optDouble("updatedAt", 0);
                        Long glowStart = arrivalGlowAt.get(glowKey);
                        if (glowStart == null) {
                            glowStart = now;
                            arrivalGlowAt.put(glowKey, now);
                        }
                        long gDt = now - glowStart;
                        if (gDt < 260) {
                            statusAnimating = true;
                            float g = 1f - HudGeometry.clamp(gDt / 260f, 0f, 1f);
                            roundRect(canvas, cx, cy, cx + chipW, cy + chipH, 3f, tint(ALERT_RED, 0.14f * g));
                            strokeRect(canvas, cx + 0.5f, cy + 0.5f, cx + chipW - 0.5f, cy + chipH - 0.5f,
                                    3f, tint(VICE_CORAL, 0.55f * g), 1.5f, false);
                        }
                    }

                    String glyph = stageGlyph(phase);
                    int glyphInk = urgent ? ALERT_RED : incoming ? VICE_CYAN : inactive ? MUTED : SUB;
                    int textInk = HudPoliceAppearance.factInk(uAge, PRIMARY);
                    HudText.Line gLine = line(glyph, 14f, 11.5f, glyphInk, true, 1, Layout.Alignment.ALIGN_CENTER);
                    HudText.Line lLine = line(label, Math.max(10f, chipW - 24f), 11.5f, textInk, true, 1,
                            Layout.Alignment.ALIGN_NORMAL);
                    float contentW = 14f + 4f + lLine.width();
                    float startX = cx + Math.max(5f, (chipW - contentW) * 0.5f);
                    gLine.draw(canvas, startX, cy + (chipH - gLine.height()) * 0.5f);
                    lLine.draw(canvas, startX + 18f, cy + (chipH - lLine.height()) * 0.5f);
                }
            }
        }
        canvas.restore(); // unclip chamferPath

        // Outer tactical chamfered rim stroke
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.6f);
        paint.setColor(tint(rimTone, heat ? 0.85f : 0.62f));
        paint.setPathEffect(("reported".equals(wanted) || "heat_unknown".equals(wanted)) ? DASHED : null);
        canvas.drawPath(chamferPath, paint);
        paint.setPathEffect(null);
        paint.setStyle(Paint.Style.FILL);

        canvas.restore();

        HudGeometry.Band totalOccupied = occupied;

        // --- Transient 2-Second Support Notice Banner (policeMajorEvent) ---
        if (supportNotice != null && statusActive) {
            float bannerH = 32f;
            float bannerY = right ? occupied.top - (bannerH + 7f) * scale : occupied.bottom + 7f * scale;
            HudGeometry.Band bannerBand = HudGeometry.avoidOfficial(
                    new HudGeometry.Band(x, bannerY, x + CARD_WIDTH * scale, bannerY + bannerH * scale), right);
            if (bannerBand.height() >= bannerH * scale - 2f) {
                double noticeAge = Math.max(0.0, displayTime - supportNotice.optDouble("updatedAt", displayTime));
                float remain = HudGeometry.clamp((float) (1.0 - noticeAge / SUPPORT_NOTICE_DURATION_SEC), 0f, 1f);
                String nKey = supportNotice.optString("unit") + ":" + supportNotice.optDouble("updatedAt", 0);
                Long seenAt = noticeSeenAt.get(nKey);
                if (seenAt == null) {
                    seenAt = now;
                    noticeSeenAt.put(nKey, now);
                }
                float bProg = reducedMotion ? 1f : HudGeometry.clamp((now - seenAt) / 220f, 0f, 1f);
                float bw = revealWidth(CARD_WIDTH, bProg);
                float bh = revealHeight(bannerH, bProg);
                float bx = right ? CARD_WIDTH - bw : 0f;
                float by = (bannerH - bh) * 0.5f;
                String phase = supportPhase(supportNotice.optString("stage"),
                        supportNotice.optString("unit"), supportNotice.optString("direction"));
                boolean urgent = "on_scene".equals(phase);
                boolean roadblock = "路障".equals(supportNotice.optString("unit"));

                canvas.save();
                canvas.translate(x, bannerBand.top);
                canvas.scale(scale, scale);
                buildChamferPath(chamferPath, bx, by, bx + bw, by + bh, Math.min(7f, Math.min(bw, bh) * 0.25f));
                canvas.save();
                canvas.clipPath(chamferPath);
                paint.setColor(urgent ? 0xd4220a10 : 0xc40e121a);
                canvas.drawPath(chamferPath, paint);
                if (bProg > 0.36f) {
                    String glyph = stageGlyph(phase);
                    String nLabel = stageLabel(supportNotice);
                    String tag = roadblock ? "路障" : "支援";
                    text(canvas, glyph, 10, 7, 16, 13.5f, urgent ? ALERT_RED : VICE_CYAN, true, 1,
                            Layout.Alignment.ALIGN_CENTER);
                    text(canvas, nLabel, 30, 7, CARD_WIDTH - 76f, 13.5f, PRIMARY, true, 1,
                            Layout.Alignment.ALIGN_CENTER);
                    text(canvas, tag, CARD_WIDTH - 44f, 9, 32f, 11f, urgent ? ALERT_RED : SUB, true, 1,
                            Layout.Alignment.ALIGN_OPPOSITE);
                }
                paint.setColor(urgent ? tint(VICE_CORAL, 0.92f) : tint(VICE_CYAN, 0.85f));
                canvas.drawRect(0, bannerH - 2f, CARD_WIDTH * remain, bannerH, paint);
                canvas.restore();
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.2f);
                paint.setColor(urgent ? tint(ALERT_RED, 0.88f) : tint(rimTone, 0.62f));
                canvas.drawPath(chamferPath, paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.restore();

                statusAnimating = true;
                totalOccupied = new HudGeometry.Band(
                        Math.min(occupied.left, bannerBand.left),
                        Math.min(occupied.top, bannerBand.top),
                        Math.max(occupied.right, bannerBand.right),
                        Math.max(occupied.bottom, bannerBand.bottom));
            }
        }
        return totalOccupied;
    }

    boolean isStatusAnimating() {
        return statusAnimating;
    }

    boolean drawRadio(Canvas canvas, JSONObject state, List<JSONObject> cues,
            HudGeometry.Band card, HudLayout.Placement placement, long now) {
        boolean reducedMotion = state.optBoolean("reducedMotion");
        boolean animating = false;
        tickerVisible = false;

        Set<String> activeKeys = new HashSet<>();
        List<String> order = new ArrayList<>();
        int mode = HudView.language(state, "policeLanguageMode");
        for (int i = 0; i < Math.min(3, cues.size()); i++) {
            JSONObject cue = cues.get(i);
            String primaryText = HudView.primary(cue, mode).replace('\r', ' ').replace('\n', ' ').trim();
            if (primaryText.isEmpty()) continue;
            String key = cue.optString("presentationId");
            if (key.isEmpty()) key = cue.optString("audioId");
            if (key.isEmpty()) key = primaryText;
            if (!activeKeys.add(key)) continue;
            order.add(key);
            CueSlot slot = cueSlots.get(key);
            String role = normalizeSpeakerRole(cue.optString("speakerRole"));
            String sig = primaryText + "|" + HudView.secondary(cue, mode) + "|" + role + "|" + cue.optBoolean("provisional");
            if (slot == null) {
                slot = new CueSlot();
                slot.key = key;
                slot.appearedAt = now;
                slot.changedAt = now;
                slot.lastSignature = sig;
                cueSlots.put(key, slot);
            } else {
                if (slot.retiring) {
                    slot.retiring = false;
                    slot.appearedAt = now;
                }
                if (!sig.equals(slot.lastSignature)) {
                    slot.changedAt = now;
                    slot.lastSignature = sig;
                }
            }
            slot.cue = cue;
        }
        for (Iterator<Map.Entry<String, CueSlot>> it = cueSlots.entrySet().iterator(); it.hasNext(); ) {
            CueSlot slot = it.next().getValue();
            if (!activeKeys.contains(slot.key)) {
                if (reducedMotion) {
                    it.remove();
                } else {
                    if (!slot.retiring) {
                        slot.retiring = true;
                        slot.retiredAt = now;
                    }
                    if (now - slot.retiredAt >= RADIO_EXIT_MS) {
                        it.remove();
                    } else {
                        order.add(slot.key);
                    }
                }
            }
        }
        if (order.isEmpty()) return false;

        String preset = state.optString("policeRadioPosition", state.optString("policePosition", "topLeft"));
        boolean bottom = "bottomRight".equals(preset) || "aboveMinimap".equals(preset);
        float scale = placement == null ? 1f : placement.scale;
        float maxWidth = placement == null ? 500f : Math.max(CARD_WIDTH, placement.band.width() / Math.max(0.1f, scale));
        float minWidth = CARD_WIDTH;
        boolean topLeft = "topLeft".equals(preset);
        boolean mirror = "belowWanted".equals(preset) || "bottomRight".equals(preset);
        float anchorRight = placement == null ? 1920f - 32f : placement.band.right;
        float anchorLeft = placement == null ? 32f : placement.band.left;

        float y = placement != null ? placement.band.top : "belowWanted".equals(preset) ? 204f :
                bottom ? ("aboveMinimap".equals(preset) ? 868f : 972f)
                        : topLeft && card != null ? card.bottom + 9f : 140f;
        if (placement == null && "bottomRight".equals(preset) && card != null && card.left > 1200) {
            y = card.top - 9f;
        }

        for (String key : order) {
            CueSlot slot = cueSlots.get(key);
            if (slot == null || slot.cue == null) continue;
            JSONObject cue = slot.cue;
            String role = normalizeSpeakerRole(cue.optString("speakerRole"));
            String label = speakerRoleLabel(role);
            int ink = speakerRoleInk(role);
            boolean provisional = cue.optBoolean("provisional");
            String primary = HudView.primary(cue, mode).replace('\r', ' ').replace('\n', ' ').trim();
            String secondary = HudView.secondary(cue, mode).replace('\r', ' ').replace('\n', ' ').trim();
            if (primary.isEmpty()) continue;

            float primaryTextW = measureSingleLine(primary, 16, true);
            float secondaryTextW = secondary.isEmpty() ? 0 : measureSingleLine(secondary, 14, true);
            float width = HudGeometry.clamp((float) Math.ceil(Math.max(primaryTextW, secondaryTextW) + 116),
                    minWidth, maxWidth);
            float x = mirror ? (anchorRight - width * scale) : anchorLeft;

            float bodyWidth = width - 24 - 68 - 9;
            Layout.Alignment alignment = mirror ? Layout.Alignment.ALIGN_OPPOSITE : Layout.Alignment.ALIGN_CENTER;
            HudText.Line body = line(primary, bodyWidth, 16, provisional ? 0xffaaaaaa : PRIMARY, true, 1, alignment);
            HudText.Line original = secondary.isEmpty() ? null : line(secondary, bodyWidth, 14, SUB, true, 1, alignment);
            float textHeight = body.height() + (original == null ? 0 : original.height() + 3);
            float height = Math.max(34, Math.max(textHeight, provisional ? 36 : 20) + 14);
            float top = bottom && placement == null ? y - height * scale : y;

            if (placement == null && topLeft && top + height * scale > HudGeometry.UPPER_LIMIT
                    && top < HudGeometry.LOWER_LIMIT) {
                top = Math.max(140f, HudGeometry.UPPER_LIMIT - height * scale - 6f);
            }

            float progress;
            if (reducedMotion) {
                progress = slot.retiring ? 0f : 1f;
            } else if (slot.retiring) {
                progress = 1f - HudGeometry.clamp((now - slot.retiredAt) / (float) RADIO_EXIT_MS, 0f, 1f);
                animating = true;
            } else {
                progress = HudGeometry.clamp((now - slot.appearedAt) / (float) RADIO_ENTER_MS, 0f, 1f);
                if (progress < 1f) animating = true;
            }
            if (progress <= 0.001f) continue;

            long pulseAge = reducedMotion ? 700L : Math.max(0L, now - slot.changedAt);
            float pulse = Math.max(0f, 1f - pulseAge / 450f);
            if (pulse > 0f) animating = true;

            float visW = revealWidth(width, progress);
            float visH = revealHeight(height, progress);
            float revealX = mirror ? width - visW : 0f;
            float revealY = (height - visH) * 0.5f;
            float contentAlpha = HudGeometry.clamp((progress - 0.30f) / 0.70f, 0f, 1f);

            canvas.save();
            canvas.translate(x, top);
            canvas.scale(scale, scale);
            buildChamferPath(chamferPath, revealX, revealY, revealX + visW, revealY + visH,
                    Math.min(7f, Math.min(visW, visH) * 0.25f));
            canvas.save();
            canvas.clipPath(chamferPath);

            paint.setStyle(Paint.Style.FILL);
            paint.setShader(new LinearGradient(revealX, revealY, revealX + visW, revealY + visH,
                    0xbc0d1018, 0x9c090b10, Shader.TileMode.CLAMP));
            canvas.drawPath(chamferPath, paint);
            paint.setShader(null);

            float railX = mirror ? (revealX + visW - 3f) : revealX;
            paint.setColor(tint(provisional ? GREY : ink, .76f + .24f * pulse));
            canvas.drawRect(railX, revealY + 2f, railX + 3f, revealY + visH - 2f, paint);

            if (contentAlpha > 0.01f) {
                int layer = contentAlpha < 0.995f
                        ? canvas.saveLayerAlpha(0, 0, width, height, Math.round(255 * contentAlpha)) : -1;
                HudText.Line tag = line(label, 52, 11, provisional ? MUTED : ink, true, 1);
                float tagWidth = tag.width() + 24;
                float tagX = (mirror ? width - 80 : 12) + (68 - tagWidth) * .5f;
                float tagY = (height - (provisional ? 34 : 20)) * .5f;
                roundRect(canvas, tagX, tagY, tagX + tagWidth, tagY + 20, 2,
                        tint(ink, provisional ? .04f : .08f + .11f * pulse));
                strokeRect(canvas, tagX + .5f, tagY + .5f, tagX + tagWidth - .5f, tagY + 19.5f,
                        2, tint(ink, .32f + .35f * pulse), 1, false);
                icons.speaker(canvas, tagX + 4, tagY + 4, role, tint(ink, .80f + .20f * pulse));
                tag.draw(canvas, tagX + 20, tagY + (20 - tag.height()) / 2f);
                if (provisional) {
                    line("识别中", 68, 11, MUTED, false, 1, Layout.Alignment.ALIGN_CENTER)
                            .draw(canvas, mirror ? width - 80 : 12, tagY + 22);
                }
                float bodyX = mirror ? 12 : 89;
                float bodyY = (height - textHeight) / 2f;
                long tickerAge = Math.max(0L, now - slot.changedAt);
                if (provisional && (!cue.optString("stableText").isEmpty() || !cue.optString("provisionalText").isEmpty())) {
                    String stable = cue.optString("stableText").replace('\r', ' ').replace('\n', ' ');
                    String draft = cue.optString("provisionalText").replace('\r', ' ').replace('\n', ' ');
                    HudText.Line styled = fonts.cachedLine(draft, stable, PRIMARY,
                            fonts.forText(stable + draft, true), 16, 0xffaaaaaa, 0, bodyWidth, 1, alignment);
                    drawTicker(canvas, stable + draft, styled, bodyX, bodyY, bodyWidth, tickerAge,
                            reducedMotion, (stable + draft).length(), 42.0);
                } else {
                    drawTicker(canvas, primary, body, bodyX, bodyY, bodyWidth, tickerAge,
                            reducedMotion, primary.length(), 42.0);
                }
                if (original != null) {
                    drawTicker(canvas, secondary, original, bodyX, bodyY + body.height() + 3,
                            bodyWidth, tickerAge, reducedMotion, primary.length(), 42.0);
                }
                if (layer >= 0) canvas.restoreToCount(layer);
            }
            canvas.restore();

            // Subtle glass rim
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(0x28ffffff);
            canvas.drawPath(chamferPath, paint);
            paint.setStyle(Paint.Style.FILL);

            canvas.restore();
            float step = (visH + 6f * Math.min(1f, progress / 0.36f)) * scale;
            y += (bottom && placement == null ? -1 : 1) * step;
        }
        return animating || tickerVisible;
    }

    long tickerDelay() {
        return tickerDelay;
    }

    private float[] factMotion(String key, String revision, long now, boolean reducedMotion) {
        if (reducedMotion || !statusActive) return new float[]{0f, 1f, 0f};
        String prev = factRevisions.put(key, revision);
        if (prev != null && !prev.equals(revision)) {
            factChangedAt.put(key, now);
        }
        Long changed = factChangedAt.get(key);
        if (changed == null) return new float[]{0f, 1f, 0f};
        long dt = now - changed;
        if (dt >= 700L) return new float[]{0f, 1f, 0f};
        statusAnimating = true;
        float p120 = HudGeometry.clamp(dt / 120f, 0f, 1f);
        float e120 = 1f - (float) Math.pow(1f - p120, 3);
        float p700 = HudGeometry.clamp(dt / 700f, 0f, 1f);
        float e700 = 1f - (float) Math.pow(1f - p700, 3);
        return new float[]{2f * (1f - e120), 0.45f + 0.55f * e120, 0.13f * (1f - e700)};
    }

    private static void buildChamferPath(Path out, float l, float t, float r, float b, float cut) {
        out.reset();
        float c = Math.max(0f, Math.min(cut, Math.min((r - l) * 0.4f, (b - t) * 0.4f)));
        float cr = Math.min(5f, c * 0.6f);
        // Top-left subtle corner, top-right diagonal chamfer, bottom-right subtle corner, bottom-left diagonal chamfer
        out.moveTo(l + cr, t);
        out.lineTo(r - c, t);
        out.lineTo(r, t + c);
        out.lineTo(r, b - cr);
        out.quadTo(r, b, r - cr, b);
        out.lineTo(l + c, b);
        out.lineTo(l, b - c);
        out.lineTo(l, t + cr);
        out.quadTo(l, t, l + cr, t);
        out.close();
    }

    private void drawHairlineDivider(Canvas canvas, float y, float width) {
        paint.setShader(new LinearGradient(12f, y, width - 12f, y,
                new int[]{0x00ffffff, 0x2cffffff, 0x2cffffff, 0x00ffffff},
                new float[]{0f, 0.18f, 0.82f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRect(12f, y, width - 12f, y + 1f, paint);
        paint.setShader(null);
    }

    private void resetStatusState() {
        statusActive = false;
        statusProgressFrom = 0;
        statusProgressTarget = 0;
        statusAnimDuration = 0;
        retainedStatus = null;
        cardHeightTarget = 0;
        cardHeightFrom = 0;
        factRevisions.clear();
        factChangedAt.clear();
        arrivalGlowAt.clear();
        deploymentHoldUntil.clear();
        noticeSeenAt.clear();
    }

    private float morphHeight(float target, long now, boolean reducedMotion) {
        if (reducedMotion || cardHeightTarget <= 0f) {
            cardHeightFrom = target;
            cardHeightTarget = target;
            return target;
        }
        float current = eased(cardHeightFrom, cardHeightTarget, cardHeightStart, HEIGHT_MORPH_MS, now);
        if (Math.abs(target - cardHeightTarget) > 0.5f) {
            cardHeightFrom = current;
            cardHeightTarget = target;
            cardHeightStart = now;
        }
        if (Math.abs(current - cardHeightTarget) > 0.5f) {
            statusAnimating = true;
            return current;
        }
        return cardHeightTarget;
    }

    private void updateDeploymentHolds(JSONObject status, List<JSONObject> cues, double seconds) {
        Set<String> activeAudioIds = new HashSet<>();
        if (cues != null) {
            for (JSONObject cue : cues) {
                if (cue != null && cue.optBoolean("visible", true) && !cue.optBoolean("provisional")) {
                    String aid = cue.optString("audioId");
                    if (!aid.isEmpty()) activeAudioIds.add(aid);
                }
            }
        }
        Map<String, Double> next = new HashMap<>();
        JSONArray deployments = status.optJSONArray("deployments");
        if (deployments != null) {
            for (int i = 0; i < deployments.length(); i++) {
                JSONObject item = deployments.optJSONObject(i);
                if (item == null || item.isNull("updatedAt")) continue;
                double updatedAt = item.optDouble("updatedAt", Double.NaN);
                if (Double.isNaN(updatedAt)) continue;
                String key = item.optString("unit") + ":" + updatedAt;
                Double prev = deploymentHoldUntil.get(key);
                double until = Math.max(updatedAt + DEPLOYMENT_DURATION_SEC, prev == null ? 0.0 : prev);
                String assetId = item.optString("assetId");
                if (!assetId.isEmpty() && activeAudioIds.contains(assetId)) {
                    until = Math.max(until, seconds + DEPLOYMENT_CAPTION_TAIL_SEC);
                }
                if (until >= seconds) next.put(key, until);
            }
        }
        deploymentHoldUntil.clear();
        deploymentHoldUntil.putAll(next);
    }

    private List<JSONObject> settledDeployments(JSONObject status, double seconds, String excludeNoticeUnit) {
        JSONArray deployments = status.optJSONArray("deployments");
        if (deployments == null || deployments.length() == 0) return Collections.emptyList();
        List<JSONObject> out = new ArrayList<>();
        for (int i = 0; i < deployments.length(); i++) {
            JSONObject item = deployments.optJSONObject(i);
            if (!isVisibleSupportUnit(item)) continue;
            String stage = item.optString("stage");
            if (stage.isEmpty() || "reported".equals(stage)) continue;
            if (!HudPoliceAppearance.reported(item, seconds)) continue;
            // While a fresh unit is showcased in the 2s banner, don't duplicate it inside the card!
            double age = HudPoliceAppearance.age(item, seconds);
            if (!excludeNoticeUnit.isEmpty() && excludeNoticeUnit.equals(item.optString("unit"))
                    && age < SUPPORT_NOTICE_DURATION_SEC) {
                continue;
            }
            double updatedAt = item.optDouble("updatedAt", Double.NaN);
            String key = item.optString("unit") + ":" + updatedAt;
            Double held = deploymentHoldUntil.get(key);
            double until = Math.max(updatedAt + DEPLOYMENT_DURATION_SEC, held == null ? 0.0 : held);
            if (seconds <= until) out.add(item);
        }
        out.sort((a, b) -> Integer.compare(supportUnitOrder(a.optString("unit")), supportUnitOrder(b.optString("unit"))));
        return out;
    }

    private JSONObject activeSupportNotice(JSONObject status, double seconds) {
        JSONObject freshest = null;
        double freshestAt = -1;
        for (String arrKey : new String[]{"deployments", "deploymentPlans"}) {
            JSONArray arr = status.optJSONArray(arrKey);
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    freshest = pickFreshNotice(freshest, freshestAt, item, seconds);
                    if (freshest == item) freshestAt = item.optDouble("updatedAt", -1);
                }
            }
        }
        JSONObject notice = status.optJSONObject("deploymentNotice");
        if (notice != null) {
            freshest = pickFreshNotice(freshest, freshestAt, notice, seconds);
        }
        if (freshest == null && !noticeSeenAt.isEmpty()) noticeSeenAt.clear();
        return freshest;
    }

    private static JSONObject pickFreshNotice(JSONObject current, double currentAt, JSONObject candidate, double seconds) {
        if (!isVisibleSupportUnit(candidate)) return current;
        String stage = candidate.optString("stage");
        if (stage.isEmpty() || "reported".equals(stage)) return current;
        double age = HudPoliceAppearance.age(candidate, seconds);
        if (age >= 0 && age < SUPPORT_NOTICE_DURATION_SEC) {
            double updatedAt = candidate.optDouble("updatedAt", -1);
            if (current == null || updatedAt >= currentAt) return candidate;
        }
        return current;
    }

    private boolean inputStatusVisible(JSONObject status, double seconds) {
        double latest = latestStatusUpdate(status, seconds);
        if (latest < 0 || seconds - latest >= STATUS_IDLE_TIMEOUT_SEC) return false;
        JSONObject visual = reportedObj(status, "visual", seconds);
        if (visual != null && !visual.optString("state").isEmpty()) return true;
        JSONObject search = reportedObj(status, "search", seconds);
        if (search != null && !search.optString("state").isEmpty()) return true;
        if (reportedObj(status, "wantedStyle", seconds) != null) return true;
        if (reportedThreat(status, seconds) != null) return true;
        if (reportedMobility(status, seconds) != null) return true;
        if (locationForDisplay(status, seconds) != null) return true;
        if (hasReportedAppearanceOrClothing(status, seconds)) return true;
        return !settledDeployments(status, seconds, "").isEmpty();
    }

    private static JSONObject reportedMobility(JSONObject status, double seconds) {
        JSONObject mob = reportedObj(status, "mobility", seconds);
        if (mob == null) return null;
        return (!mob.optString("description").isEmpty() || !mob.optString("mode").isEmpty()
                || !mob.optString("model").isEmpty() || !mob.optString("vehicleClass").isEmpty()) ? mob : null;
    }

    private static JSONObject reportedThreat(JSONObject status, double seconds) {
        JSONObject threat = reportedObj(status, "threat", seconds);
        return (threat != null && !threat.optString("label").trim().isEmpty()) ? threat : null;
    }

    private static boolean hasReportedAppearanceOrClothing(JSONObject status, double seconds) {
        JSONArray appearances = status.optJSONArray("appearances");
        if (appearances != null) {
            for (int i = 0; i < appearances.length(); i++) {
                if (isReportedPerson(appearances.optJSONObject(i), seconds)) return true;
            }
        }
        if (isReportedPerson(status.optJSONObject("appearance"), seconds)) return true;
        JSONArray clothing = status.optJSONArray("clothing");
        if (clothing != null) {
            for (int i = 0; i < clothing.length(); i++) {
                JSONObject p = clothing.optJSONObject(i);
                if (p == null || "suspect_c".equals(p.optString("subjectId"))) continue;
                JSONObject parts = p.optJSONObject("parts");
                if (parts == null) continue;
                for (String k : new String[]{"headgear", "top", "bottom", "fullBody"}) {
                    JSONObject part = parts.optJSONObject(k);
                    if (HudPoliceAppearance.reported(part, seconds) && !part.optString("description").isEmpty()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isReportedPerson(JSONObject p, double seconds) {
        if (p == null || "suspect_c".equals(p.optString("subjectId"))) return false;
        if (!HudPoliceAppearance.reported(p, seconds)) return false;
        return !p.optString("description").isEmpty() || !p.optString("marking").isEmpty()
                || p.optBoolean("known") || p.optBoolean("identityConfirmed");
    }

    private static double latestStatusUpdate(JSONObject status, double seconds) {
        double latest = -1;
        for (String key : TIMESTAMP_KEYS) {
            latest = includeTimestamp(latest, status.optJSONObject(key), seconds);
        }
        JSONArray appearances = status.optJSONArray("appearances");
        if (appearances != null) {
            for (int i = 0; i < appearances.length(); i++) {
                JSONObject p = appearances.optJSONObject(i);
                if (p != null && !"suspect_c".equals(p.optString("subjectId"))) {
                    latest = includeTimestamp(latest, p, seconds);
                }
            }
        }
        JSONObject legacy = status.optJSONObject("appearance");
        if (legacy != null && !"suspect_c".equals(legacy.optString("subjectId"))) {
            latest = includeTimestamp(latest, legacy, seconds);
        }
        JSONArray clothing = status.optJSONArray("clothing");
        if (clothing != null) {
            for (int i = 0; i < clothing.length(); i++) {
                JSONObject p = clothing.optJSONObject(i);
                if (p == null || "suspect_c".equals(p.optString("subjectId"))) continue;
                JSONObject parts = p.optJSONObject("parts");
                if (parts == null) continue;
                for (String k : new String[]{"headgear", "top", "bottom", "fullBody"}) {
                    latest = includeTimestamp(latest, parts.optJSONObject(k), seconds);
                }
            }
        }
        for (String arrKey : new String[]{"deployments", "deploymentPlans"}) {
            JSONArray arr = status.optJSONArray(arrKey);
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (isVisibleSupportUnit(item) && !"reported".equals(item.optString("stage"))) {
                        latest = includeTimestamp(latest, item, seconds);
                    }
                }
            }
        }
        return latest;
    }

    private static double includeTimestamp(double latest, JSONObject fact, double seconds) {
        if (fact == null) return latest;
        for (Iterator<String> keys = fact.keys(); keys.hasNext(); ) {
            String key = keys.next();
            if (!"updatedAt".equals(key) && !key.endsWith("UpdatedAt")) continue;
            if (fact.isNull(key)) continue;
            double stamp = fact.optDouble(key, Double.NaN);
            if (!Double.isNaN(stamp) && stamp >= 0 && stamp <= seconds) {
                latest = Math.max(latest, stamp);
            }
        }
        return latest;
    }

    private static LocationDisplay locationForDisplay(JSONObject status, double seconds) {
        if (status == null) return null;
        JSONObject fact = status.optJSONObject("displayLocation");
        if (fact == null) fact = status.optJSONObject("location");
        if (fact == null || fact.optString("place").trim().isEmpty()
                || !HudPoliceAppearance.reported(fact, seconds)) {
            JSONObject point = status.optJSONObject("deploymentLocation");
            if (point != null && HudPoliceAppearance.reported(point, seconds)
                    && !point.optString("place").trim().isEmpty()) {
                return new LocationDisplay(point, "deployment");
            }
            return null;
        }
        String role = fact.optString("role", "reported");
        boolean deployment = "deployment".equals(fact.optString("kind")) || DEPLOYMENT_ROLES.contains(role);
        if (!deployment && !"known".equals(fact.optString("kind")) && !KNOWN_ROLES.contains(role)) {
            return null;
        }
        JSONObject visual = status.optJSONObject("visual");
        JSONObject style = status.optJSONObject("wantedStyle");
        String styleState = style == null ? "" : style.optString("state");
        boolean suppressedByStyle = "heat_known".equals(styleState) || "heat_unknown".equals(styleState)
                || "inactive".equals(styleState);
        if (!deployment && visual != null
                && ("visual".equals(visual.optString("state")) || "regained".equals(visual.optString("state")))
                && !"historical".equals(visual.optString("timeScope"))
                && HudPoliceAppearance.reported(visual, seconds)
                && !suppressedByStyle) {
            JSONObject point = status.optJSONObject("deploymentLocation");
            return point != null && HudPoliceAppearance.reported(point, seconds)
                    && !point.optString("place").trim().isEmpty()
                    ? new LocationDisplay(point, "deployment") : null;
        }
        return new LocationDisplay(fact, deployment ? "deployment" : "known");
    }

    private static JSONObject reportedObj(JSONObject status, String key, double seconds) {
        JSONObject obj = status.optJSONObject(key);
        return HudPoliceAppearance.reported(obj, seconds) ? obj : null;
    }

    private static double headerUpdatedAt(JSONObject action, JSONObject style, JSONObject visual, boolean heat) {
        if (action != null && !action.isNull("updatedAt")) return action.optDouble("updatedAt", -1);
        if (style != null && (heat || visual == null) && !style.isNull("updatedAt")) return style.optDouble("updatedAt", -1);
        if (visual != null && !visual.isNull("updatedAt")) return visual.optDouble("updatedAt", -1);
        return -1;
    }

    private static boolean isVisibleSupportUnit(JSONObject item) {
        return item != null && SUPPORT_UNITS.contains(item.optString("unit"));
    }

    private static int supportUnitOrder(String unit) {
        if ("空中单位".equals(unit)) return 0;
        if ("战术单位".equals(unit) || "特警".equals(unit) || "国安局".equals(unit)) return 1;
        if ("路障".equals(unit)) return 3;
        return 2;
    }

    private static String supportPhase(String stage, String unit, String direction) {
        if ("outbound".equals(direction) && !"withdrawn".equals(stage) && !"unavailable".equals(stage)) {
            return "outbound_order";
        }
        if ("路障".equals(unit) && ("deploying".equals(stage) || "on_scene".equals(stage))) {
            return "on_scene";
        }
        switch (stage) {
            case "requested": case "ordered": case "authorized": case "dispatched": case "expected":
                return "路障".equals(unit) ? "pending" : "incoming";
            case "deploying": return "路障".equals(unit) ? "on_scene" : "incoming";
            case "en_route": case "arriving": return "incoming";
            case "withdrawing": case "returning": return "leaving";
            case "refueling": case "unavailable": return "unavailable";
            default: return stage;
        }
    }

    private static String stageGlyph(String phase) {
        switch (phase) {
            case "pending": return "◷";
            case "incoming": return "→";
            case "on_scene": return "▲";
            case "leaving": case "outbound_order": return "↶";
            case "withdrawn": case "unavailable": return "⊘";
            case "deploying": return "»";
            default: return "·";
        }
    }

    private static String stageLabel(JSONObject item) {
        String unit = item.optString("unit", "支援");
        String unitName = "空中单位".equals(unit) ? "空中支援" : unit;
        if (item.optBoolean("additional") && item.optBoolean("noticeOnly")) {
            return "增援请求 · " + unitName;
        }
        String phase = supportPhase(item.optString("stage"), unit, item.optString("direction"));
        if ("路障".equals(unit)) {
            if ("pending".equals(phase)) return "部署路障";
            if ("on_scene".equals(phase)) return "前方路障";
        }
        switch (phase) {
            case "outbound_order": case "leaving": return unitName + ("空中单位".equals(unit) ? "返航" : "撤离中");
            case "pending": return "等待" + unitName;
            case "incoming": return unitName + "在途";
            case "on_scene": return unitName + "就位";
            case "withdrawn": return unitName + "已撤离";
            case "unavailable": return unitName + "不可用";
            case "deploying": return unitName + "部署中";
            case "reported": return "";
            default: return item.optString("label", unitName);
        }
    }

    private static boolean isAirborne(JSONObject fact) {
        return fact != null && ("airborne".equals(fact.optString("mode"))
                || "airborne".equals(fact.optString("reportedMode")));
    }

    private static String mobilityText(JSONObject fact) {
        String description = fact.optString("description").trim();
        if (!description.isEmpty()) return polishMobility(description);
        String model = fact.optString("model").trim();
        if (!model.isEmpty()) return polishMobility(model);
        String vehicleClass = fact.optString("vehicleClass").trim();
        if (!vehicleClass.isEmpty()) return polishMobility(vehicleClass);
        if (isAirborne(fact)) return "飞行载具";
        if ("foot".equals(fact.optString("mode"))) return "徒步";
        return "未知载具";
    }

    private static String polishHeading(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        switch (raw.trim()) {
            case "目视追捕": return "锁定目标";
            case "重新目视": return "重新锁定";
            case "失去目视": return "目标丢失";
            case "失去目视 · 搜寻中": return "目标丢失 · 搜寻中";
            case "接到报案": return "收到报案";
            case "疑似发现": return "疑似目击";
            case "各单位撤回": return "警力撤离";
            case "搜索通报": return "正在搜寻";
            case "正在响应": return "警力出动";
            case "未激活": return "解除警戒";
            case "区域警戒 · 特征已知": return "通缉警戒 · 特征已知";
            case "区域警戒 · 特征未知": return "通缉警戒 · 特征未知";
            default:
                return raw.replace("失去目视", "目标丢失")
                        .replace("目视追捕", "锁定目标")
                        .replace("重新目视", "重新锁定")
                        .replace("区域警戒", "通缉警戒")
                        .replace("接到报案", "收到报案")
                        .replace("疑似发现", "疑似目击")
                        .replace("各单位撤回", "警力撤离")
                        .replace("正在响应", "警力出动");
        }
    }

    private static String polishMobility(String raw) {
        return raw.replace("空中移动", "飞行载具")
                .replace("未知车辆", "未知载具")
                .replace("航空器", "飞行载具");
    }

    private static String polishThreat(String raw) {
        switch (raw) {
            case "可能携带武器": return "疑似持械";
            case "武装嫌犯": return "持有武器";
            case "重武装嫌犯": return "重型武装";
            default: return raw;
        }
    }

    private static float sideProgress(float from, float target, long startMs, int durMs, long now, boolean reducedMotion) {
        if (reducedMotion || durMs <= 0) return target;
        float t = HudGeometry.clamp((now - startMs) / (float) durMs, 0f, 1f);
        return from + (target - from) * t;
    }

    private static float eased(float from, float target, long startMs, int durMs, long now) {
        float t = HudGeometry.clamp((now - startMs) / (float) durMs, 0f, 1f);
        float ease = 1f - (float) Math.pow(1f - t, 3);
        return from + (target - from) * ease;
    }

    private static float revealHeight(float fullHeight, float progress) {
        float seed = Math.min(2f, fullHeight);
        float t = HudGeometry.clamp((progress - 0.14f) / 0.22f, 0f, 1f);
        return seed + (fullHeight - seed) * (1f - (float) Math.pow(1f - t, 3));
    }

    private static float revealWidth(float fullWidth, float progress) {
        float seed = Math.min(2f, fullWidth);
        float t = HudGeometry.clamp((progress - 0.36f) / 0.64f, 0f, 1f);
        float ease = t < 0.5f ? 4f * t * t * t : 1f - (float) Math.pow(-2f * t + 2f, 3) / 2f;
        return seed + (fullWidth - seed) * ease;
    }

    private float measureSingleLine(String text, float size, boolean medium) {
        return fonts.measure(text, size, medium);
    }

    private void drawTicker(Canvas canvas, String text, HudText.Line style, float x, float y, float width,
            long age, boolean reducedMotion, int primaryLength, double minPxPerSec) {
        float fullWidth = (float) Math.ceil(style.paint.measureText(text));
        if (fullWidth <= width) {
            style.draw(canvas, x, y);
            return;
        }
        float drawWidth = fullWidth;
        float offset = 0;
        if (reducedMotion) {
            text = tickerPage(text, style.paint, width, age);
            drawWidth = width;
        } else {
            float overflow = fullWidth - width;
            double readSeconds = Math.min(60, Math.max(4, 2.5 + primaryLength / 4.0));
            double speed = Math.max(minPxPerSec, overflow / Math.max(1, readSeconds - 3.2));
            long travel = (long) Math.ceil(1000 * overflow / speed);
            long cycle = age % (1200 + travel + 1800);
            offset = overflow * HudGeometry.clamp((cycle - 1200) / (float) travel, 0, 1);
            if (cycle < 1200) {
                tickerDelay = Math.min(tickerDelay, 1200 - cycle);
            } else if (cycle < 1200 + travel) {
                tickerVisible = true;
            } else {
                tickerDelay = Math.min(tickerDelay, 1200 + travel + 1800 - cycle);
            }
        }
        canvas.save();
        canvas.clipRect(x, y, x + width, y + style.height());
        fonts.cachedLine(text, "", 0, style.paint.getTypeface(), style.paint.getTextSize(), style.color,
                0, drawWidth, 1, Layout.Alignment.ALIGN_NORMAL).draw(canvas, x - offset, y);
        canvas.restore();
    }

    private String tickerPage(String text, TextPaint paint, float width, long age) {
        List<String> pages = new ArrayList<>();
        long cycle = 0;
        for (int start = 0; start < text.length(); ) {
            int count = paint.breakText(text, start, text.length(), true, width, null);
            int end = Math.max(start + Character.charCount(text.codePointAt(start)), start + count);
            if (end < text.length() && Character.isLowSurrogate(text.charAt(end))
                    && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            String page = text.substring(start, end);
            pages.add(page);
            cycle += Math.max(2000, page.length() * 200L + 800);
            start = end;
        }
        long cursor = age % cycle;
        for (String page : pages) {
            cursor -= Math.max(2000, page.length() * 200L + 800);
            if (cursor < 0) {
                tickerDelay = Math.min(tickerDelay, -cursor);
                return page;
            }
        }
        return pages.get(0);
    }

    private HudText.Line line(String value, float width, float size, int ink, boolean medium, int rows) {
        return line(value, width, size, ink, medium, rows, Layout.Alignment.ALIGN_NORMAL);
    }

    private HudText.Line line(String value, float width, float size, int ink, boolean medium, int rows,
            Layout.Alignment alignment) {
        return fonts.cachedLine(value, "", 0, fonts.forText(value, medium), size, ink, 0,
                width, rows, alignment);
    }

    private void text(Canvas canvas, String value, float x, float y,
            float width, float size, int ink, boolean medium, int rows, Layout.Alignment alignment) {
        line(value, width, size, ink, medium, rows, alignment).draw(canvas, x, y);
    }

    private void roundRect(Canvas canvas, float x, float y, float right, float bottom, float radius, int color) {
        paint.setColor(color);
        canvas.drawRoundRect(x, y, right, bottom, radius, radius, paint);
    }

    private void strokeRect(Canvas canvas, float x, float y, float right, float bottom,
            float radius, int ink, float width, boolean dashed) {
        paint.setColor(ink);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(width);
        paint.setPathEffect(dashed ? DASHED : null);
        canvas.drawRoundRect(x, y, right, bottom, radius, radius, paint);
        paint.setPathEffect(null);
        paint.setStyle(Paint.Style.FILL);
    }

    private static int tint(int color, float alpha) {
        return (Math.round(HudGeometry.clamp(alpha, 0f, 1f) * 255) << 24) | (color & 0xffffff);
    }

    private static int applyAlpha(int color, float factor) {
        int a = Math.round(((color >>> 24) & 0xff) * HudGeometry.clamp(factor, 0f, 1f));
        return (a << 24) | (color & 0xffffff);
    }

    private static String formatAge(double age) {
        if (age < 0) return "";
        int s = (int) Math.floor(age);
        if (s < 1) return "刚刚";
        if (s >= 60) return (s / 60) + "分钟前";
        return s + "秒前";
    }

    private static int ageInk(double age) {
        if (age < 0) return MUTED;
        if (age <= 3) return PRIMARY;
        int grey = 255 - (int) Math.round(102 * HudGeometry.clamp((float) ((age - 3) / 27), 0, 1));
        return 0xff000000 | grey * 0x010101;
    }

    private static String normalizeSpeakerRole(String raw) {
        if (raw == null) return "";
        String role = raw.trim().toLowerCase();
        switch (role) {
            case "dispatcher":
            case "dispatch":
            case "central_dispatch":
            case "中央调度":
                return "dispatcher";
            case "officer":
            case "警员":
                return "officer";
            case "air_dispatch":
            case "military":
            case "air_unit":
                return role;
            default:
                return "";
        }
    }

    private static String speakerRoleLabel(String role) {
        switch (role) {
            case "dispatcher": return "调度中心";
            case "officer": return "警员";
            case "air_dispatch": return "空中支援";
            case "military": return "军方";
            case "air_unit": return "空中单位";
            default: return "警频";
        }
    }

    private static int speakerRoleInk(String role) {
        switch (role) {
            case "dispatcher": return 0xfff0e2bc;
            case "officer": return 0xff8bb8ec;
            case "air_dispatch": return 0xff6ee0e8;
            case "military": return 0xffafc49b;
            case "air_unit": return 0xff96cedb;
            default: return 0xffbec4ca;
        }
    }

    private static String visualLabel(String state, JSONObject visual, JSONObject search, String wanted, boolean mergeSearch) {
        switch (state) {
            case "visual": return "锁定目标";
            case "regained": return "重新锁定";
            case "lost": return mergeSearch ? "目标丢失 · 搜寻中" : "目标丢失";
            case "reported": return "收到报案";
            case "suspected": return "疑似目击";
            default:
                if (visual != null && !visual.optString("detail").isEmpty()) return visual.optString("detail");
                if (search != null) return "standdown".equals(search.optString("state")) ? "警力撤离" : "正在搜寻";
                return "inactive".equals(wanted) ? "解除警戒" : "警力出动";
        }
    }
}
