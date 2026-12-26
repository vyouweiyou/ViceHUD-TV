// SPDX-License-Identifier: GPL-3.0-only
package local.gamesubtv.probe;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.tv.TvContract;
import android.media.tv.TvInputInfo;
import android.media.tv.TvInputManager;
import android.media.tv.TvView;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

public final class TvViewActivity extends Activity {
    private static final String TAG = "GameSubTvView";
    private static final long TEST_DURATION_MS = 60_000;
    private static final long AUDIO_TEST_MS = 180_000;
    private static final int IMPORT_LAYOUT = 40;
    private static final int REQUEST_HDMI_AUDIO = 41;

    private static final int ENGINE_AUTO = 0;
    private static final int ENGINE_PC = 1;
    private static final int ENGINE_LOCAL = 2;
    private static final String[] ENGINE_LABELS = {"自动 · 优先 PC", "仅 PC 协同", "仅本地独立"};
    private static final String[] ENGINE_HINTS = {
            "优先连 PC 满血识别 · 离线自动切本地",
            "局域网/USB 串流至 PC · 满血零丢窗",
            "显示器本地运行四库 · 无需开电脑"
    };

    private static final String[] LANGUAGES = {"中文优先", "原文", "双语"};
    private static final String[] DIALOGUE_POSITIONS = {"belowOfficial", "aboveOfficial", "top"};
    private static final String[] DIALOGUE_LABELS = {"原生字幕下方", "原生字幕上方", "画面顶部"};
    private static final String[] LYRICS_POSITIONS = {"right", "left", "top", "bottom"};
    private static final String[] LYRICS_LABELS = {"右侧", "左侧", "顶部", "底部"};
    private static final String[] SIZE_LABELS = {"小", "中", "大"};
    private static final String[] BRIGHTNESS_LABELS = {"标准", "柔和", "暗夜"};

    private static final int COL_BG_TOP = 0xff090d16;
    private static final int COL_BG_MID = 0xff101728;
    private static final int COL_BG_BOT = 0xff080a10;
    private static final int COL_CARD = 0xff141c2e;
    private static final int COL_CARD_FOCUS = 0xff1b2842;
    private static final int COL_PILL = 0xff182136;
    private static final int COL_PILL_FOCUS = 0xff223354;
    private static final int COL_BORDER = 0xff283552;
    private static final int COL_CYAN = 0xff5de2ff;
    private static final int COL_CORAL = 0xffff4d73;
    private static final int COL_GREEN = 0xff46e59a;
    private static final int COL_TEXT = 0xfff5f7fb;
    private static final int COL_MUTED = 0xff9aa5bd;

    private enum Session { NORMAL, HUD_WITH_SOUND, AUDIO_CHECK, LIVE_MUSIC, PASSTHROUGH_ONLY }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable timeout = () -> {
        Log.i(TAG, "test_timeout");
        showInputs();
    };
    private final AtomicReference<PcOffloadSession.ServerEndpoint> discoveredPc = new AtomicReference<>();
    private final List<String> hdmiInputIds = new ArrayList<>();

    private TvView player;
    private String activeInputId;
    private Session activeSession;
    private String subtitleInputId;
    private boolean autoResumeOnStart;
    private TextView status;
    private TextView pcBadgeView;
    private PopupWindow subtitlePopup;
    private AudioFocusRequest audioRequest;
    private boolean audioTestStarted;
    private boolean restoreInputMute;
    private int engineMode;
    private int language;
    private int dialoguePosition;
    private int lyricsPosition;
    private int lyricsSize;
    private boolean mediaStereoFilter = true;
    private int subtitleBrightness;
    private HudText fonts;
    private HudLayout customLayout;
    private File layoutInbox;
    private String importMessage = "";
    private String pendingAudioInput;
    private Session pendingAudioSession;
    private AudioDeviceInfo capturePort;
    private boolean pcmStarted;
    private Thread pcmThread;
    private HudView activeHud;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        engineMode = getPreferences(MODE_PRIVATE).getInt("hud-engine-mode", ENGINE_AUTO);
        language = getPreferences(MODE_PRIVATE).getInt("hud-language", 0);
        dialoguePosition = getPreferences(MODE_PRIVATE).getInt("hud-dialogue-position", 0);
        lyricsPosition = getPreferences(MODE_PRIVATE).getInt("hud-lyrics-position", 0);
        lyricsSize = getPreferences(MODE_PRIVATE).getInt("hud-lyrics-size", 0);
        mediaStereoFilter = getPreferences(MODE_PRIVATE).getBoolean("hud-media-stereo-filter", true);
        subtitleBrightness = getPreferences(MODE_PRIVATE).getInt("hud-subtitle-brightness", 0);
        File externalFiles = getExternalFilesDir(null);
        if (externalFiles != null) {
            layoutInbox = new File(externalFiles, "hud-layout.json");
        }
        String savedLayout = getPreferences(MODE_PRIVATE).getString("hud-layout", null);
        if (savedLayout != null) {
            try {
                customLayout = new HudLayout(savedLayout);
            } catch (JSONException invalid) {
                importMessage = "已保存的自定义布局无效，已恢复默认布局。";
            }
        }
        showInputs();
    }

    @Override protected void onStart() {
        super.onStart();
        if (autoResumeOnStart && player == null && activeInputId != null && activeSession != null) {
            autoResumeOnStart = false;
            String targetInput = activeInputId;
            Session targetSession = activeSession;
            Log.i(TAG, "auto_resume input=" + targetInput + " session=" + targetSession);
            handler.post(() -> {
                if (!isFinishing() && !isDestroyed() && player == null) {
                    if (targetSession == Session.LIVE_MUSIC) {
                        chooseAudioInput(targetInput, Session.LIVE_MUSIC);
                    } else {
                        tune(targetInput, targetSession);
                    }
                }
            });
        }
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (player != null && (activeSession == Session.LIVE_MUSIC || activeSession == Session.PASSTHROUGH_ONLY)) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                event.startTracking();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_MENU && event.getRepeatCount() == 0) {
                openTvPictureMenu();
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    private void openTvPictureMenu() {
        try {
            // Exact service used by Xiaomi ExternalSourceActivity on short-press MENU:
            // opens MonitorMainView (full settings menu in normal mode / game bar in game mode).
            Intent svc = new Intent("com.xiaomi.mitv.settings.DISPLAY_SCREEN_SETTINGS");
            svc.setClassName("com.xiaomi.mitv.settings", "com.xiaomi.mitv.settings.TvSettingService");
            startService(svc);
            Log.i(TAG, "tv_monitor_menu_service_started");
        } catch (Exception e) {
            Log.w(TAG, "tv_monitor_menu_service_failed", e);
            try {
                Intent popup = new Intent("com.xiaomi.mitv.settings.DISPLAY_SETTINGS_POPUP");
                popup.setPackage("com.xiaomi.mitv.settings");
                sendBroadcast(popup);
            } catch (Exception ignored) {
            }
        }
    }

    @Override public boolean onKeyLongPress(int keyCode, KeyEvent event) {
        if (player != null && (activeSession == Session.LIVE_MUSIC || activeSession == Session.PASSTHROUGH_ONLY)) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                quickSwitchHdmi();
                return true;
            }
        }
        return super.onKeyLongPress(keyCode, event);
    }

    private void quickSwitchHdmi() {
        if (hdmiInputIds.size() < 2 || activeInputId == null) return;
        int idx = hdmiInputIds.indexOf(activeInputId);
        String nextId = hdmiInputIds.get((idx + 1) % hdmiInputIds.size());
        String nextName = portLabel(nextId);
        boolean restoreSubtitles = nextId.equals(subtitleInputId);
        Session nextSession = restoreSubtitles ? Session.LIVE_MUSIC : Session.PASSTHROUGH_ONLY;
        String hint = restoreSubtitles
                ? "已切回 " + nextName + " · 自动恢复实时字幕"
                : "已临时切至 " + nextName + "（纯直通）· 长按 OK 切回 " + portLabel(subtitleInputId);
        Toast.makeText(this, hint, Toast.LENGTH_SHORT).show();
        if (nextSession == Session.LIVE_MUSIC) {
            chooseAudioInput(nextId, Session.LIVE_MUSIC);
        } else {
            tune(nextId, Session.PASSTHROUGH_ONLY);
        }
    }

    private static String portLabel(String inputId) {
        if (inputId == null) return "HDMI";
        String port = inputId.substring(inputId.lastIndexOf('/') + 1);
        return "HW6".equals(port) ? "HDMI 2" : "HW5".equals(port) ? "HDMI 1" : port;
    }

    @Override public void onBackPressed() {
        if (player != null) {
            autoResumeOnStart = false;
            activeInputId = null;
            activeSession = null;
            showInputs();
        } else {
            super.onBackPressed();
        }
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private void showInputs() {
        releaseSession();
        HdmiPcmCheck.findInput(getSystemService(AudioManager.class));

        FrameLayout outer = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{COL_BG_TOP, COL_BG_MID, COL_BG_BOT});
        outer.setBackground(bg);

        // Top Vice City neon accent hairline (Cyan -> Coral)
        View topRibbon = new View(this);
        topRibbon.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{COL_CYAN, 0xff9b6bff, COL_CORAL}));
        outer.addView(topRibbon, new FrameLayout.LayoutParams(-1, dp(3), Gravity.TOP));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);

        if (fonts == null) fonts = new HudText(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        // 960x540 dp on 1080p@320dpi TVs: MATCH_PARENT with 44dp safe overscan padding prevents any edge clipping.
        root.setPadding(dp(44), dp(18), dp(44), dp(16));
        root.setClipChildren(false);
        root.setClipToPadding(false);

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setClipChildren(false);
        container.setClipToPadding(false);
        LinearLayout.LayoutParams containerLp = new LinearLayout.LayoutParams(-1, -2);
        root.addView(container, containerLp);

        // --- 1. Header Bar: Brand + Version + Live PC Node Status ---
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setClipChildren(false);

        LinearLayout brandRow = new LinearLayout(this);
        brandRow.setOrientation(LinearLayout.HORIZONTAL);
        brandRow.setGravity(Gravity.CENTER_VERTICAL);

        ImageView iconView = new ImageView(this);
        iconView.setImageResource(local.gamesubtv.tifprobe.R.drawable.app_icon);
        iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(42), dp(42));
        iconLp.rightMargin = dp(12);
        brandRow.addView(iconView, iconLp);

        LinearLayout brandCol = new LinearLayout(this);
        brandCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView brand = new TextView(this);
        brand.setText("ViceHUD");
        brand.setTextSize(26);
        brand.setTextColor(COL_TEXT);
        brand.setTypeface(fonts.latinMedium, Typeface.BOLD);
        brand.setLetterSpacing(0.03f);
        titleRow.addView(brand);

        TextView ver = new TextView(this);
        ver.setText("v0.8.0");
        ver.setTextSize(11);
        ver.setTextColor(COL_CYAN);
        ver.setTypeface(fonts.latinMedium);
        ver.setPadding(dp(8), dp(2), dp(8), dp(2));
        ver.setBackground(roundBox(0x1f5de2ff, 0x665de2ff, 10, 1));
        LinearLayout.LayoutParams verLp = new LinearLayout.LayoutParams(-2, -2);
        verLp.leftMargin = dp(10);
        titleRow.addView(ver, verLp);
        brandCol.addView(titleRow);

        TextView sub = new TextView(this);
        sub.setText("HDMI 实时双语字幕 · 警务战术 HUD · PC / 本地双模算力");
        sub.setTextSize(12);
        sub.setTextColor(COL_MUTED);
        sub.setTypeface(fonts.hanMedium);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(-2, -2);
        subLp.topMargin = dp(3);
        brandCol.addView(sub, subLp);
        brandRow.addView(brandCol);
        header.addView(brandRow, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView pcBadge = makePill("○ 探测 PC 算力中…", true);
        pcBadge.setOnClickListener(v -> probePcServerAsync());
        pcBadgeView = pcBadge;
        header.addView(pcBadge, new LinearLayout.LayoutParams(-2, -2));
        container.addView(header, marginBottom(dp(14)));

        // --- 2. Primary HDMI Input Hero Cards ---
        TextView inputHeading = sectionLabel("选择信号源");
        container.addView(inputHeading, marginBottom(dp(6)));

        LinearLayout heroRow = new LinearLayout(this);
        heroRow.setOrientation(LinearLayout.HORIZONTAL);
        heroRow.setGravity(Gravity.CENTER_VERTICAL);
        heroRow.setClipChildren(false);
        heroRow.setClipToPadding(false);

        LinearLayout diagnostics = new LinearLayout(this);
        diagnostics.setOrientation(LinearLayout.HORIZONTAL);
        diagnostics.setGravity(Gravity.CENTER_VERTICAL);
        diagnostics.setVisibility(View.GONE);

        TvInputManager manager = getSystemService(TvInputManager.class);
        List<TvInputInfo> inputs = manager.getTvInputList();
        hdmiInputIds.clear();
        int count = 0;
        View firstFocus = null;
        for (TvInputInfo input : inputs) {
            if (input.getType() != TvInputInfo.TYPE_HDMI || !input.isPassthroughInput()) {
                continue;
            }
            count++;
            String inputId = input.getId();
            hdmiInputIds.add(inputId);
            String port = inputId.substring(inputId.lastIndexOf('/') + 1);
            String inputName = "HW6".equals(port) ? "HDMI 2" : "HW5".equals(port) ? "HDMI 1"
                    : String.valueOf(input.loadLabel(this));
            int inputState = manager.getInputState(inputId);
            Log.i(TAG, "hdmi_input id=" + inputId + " state=" + inputState);

            LinearLayout card = buildHeroCard(inputName, inputState == TvInputManager.INPUT_STATE_CONNECTED);
            card.setOnClickListener(v -> {
                subtitleInputId = inputId;
                chooseAudioInput(inputId, Session.LIVE_MUSIC);
            });
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (count > 1) cardLp.leftMargin = dp(16);
            heroRow.addView(card, cardLp);
            if (firstFocus == null) firstFocus = card;

            if (inputId.endsWith("/HW5") || inputId.endsWith("/HW6")) {
                TextView pcmBtn = makePill(inputName + " 音频诊断", false);
                pcmBtn.setOnClickListener(v -> chooseAudioInput(inputId, Session.AUDIO_CHECK));
                addRowItem(diagnostics, pcmBtn, diagnostics.getChildCount() > 0);
            }
            if (inputId.endsWith("/HW6")) {
                TextView demoBtn = makePill("HDMI 2 演示（3 分钟）", false);
                demoBtn.setOnClickListener(v -> tune(inputId, Session.HUD_WITH_SOUND));
                addRowItem(diagnostics, demoBtn, diagnostics.getChildCount() > 0);
            }
        }
        if (count == 0) {
            TextView empty = new TextView(this);
            empty.setText("当前系统未公开 HDMI 直通输入接口");
            empty.setTextColor(COL_CORAL);
            empty.setTextSize(15);
            heroRow.addView(empty);
        }
        container.addView(heroRow, marginBottom(dp(14)));

        // --- 3. Settings Glass Panel ---
        TextView settingsHeading = sectionLabel("算力与显示设置");
        container.addView(settingsHeading, marginBottom(dp(6)));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(16), dp(12), dp(16), dp(12));
        panel.setBackground(roundBox(0xcc111726, COL_BORDER, 14, 1));

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        TextView engineBtn = makePill("算力 · " + ENGINE_LABELS[engineMode], false);
        engineBtn.setOnClickListener(v -> {
            engineMode = (engineMode + 1) % ENGINE_LABELS.length;
            getPreferences(MODE_PRIVATE).edit().putInt("hud-engine-mode", engineMode).apply();
            showInputs();
        });
        addRowItem(row1, engineBtn, false);

        TextView langBtn = makePill("语言 · " + LANGUAGES[language], false);
        TextView dialogueBtn = makePill(dialogueButtonLabel(), false);
        langBtn.setOnClickListener(v -> {
            language = (language + 1) % LANGUAGES.length;
            langBtn.setText("语言 · " + LANGUAGES[language]);
            dialogueBtn.setText(dialogueButtonLabel());
            getPreferences(MODE_PRIVATE).edit().putInt("hud-language", language).apply();
        });
        addRowItem(row1, langBtn, true);

        dialogueBtn.setEnabled(customLayout == null);
        dialogueBtn.setAlpha(customLayout == null ? 1f : 0.45f);
        dialogueBtn.setOnClickListener(v -> {
            dialoguePosition = (dialoguePosition + 1) % DIALOGUE_LABELS.length;
            dialogueBtn.setText(dialogueButtonLabel());
            getPreferences(MODE_PRIVATE).edit().putInt("hud-dialogue-position", dialoguePosition).apply();
        });
        addRowItem(row1, dialogueBtn, true);

        TextView stereoBtn = makePill("车外过滤 · " + (mediaStereoFilter ? "开" : "关"), false);
        stereoBtn.setOnClickListener(v -> {
            mediaStereoFilter = !mediaStereoFilter;
            stereoBtn.setText("车外过滤 · " + (mediaStereoFilter ? "开" : "关"));
            getPreferences(MODE_PRIVATE).edit().putBoolean("hud-media-stereo-filter", mediaStereoFilter).apply();
        });
        addRowItem(row1, stereoBtn, true);
        panel.addView(row1, marginBottom(dp(8)));

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        TextView lyricsBtn = makePill("歌词 · " + LYRICS_LABELS[lyricsPosition], false);
        lyricsBtn.setEnabled(customLayout == null);
        lyricsBtn.setAlpha(customLayout == null ? 1f : 0.45f);
        lyricsBtn.setOnClickListener(v -> {
            lyricsPosition = (lyricsPosition + 1) % LYRICS_LABELS.length;
            lyricsBtn.setText("歌词 · " + LYRICS_LABELS[lyricsPosition]);
            getPreferences(MODE_PRIVATE).edit().putInt("hud-lyrics-position", lyricsPosition).apply();
        });
        addRowItem(row2, lyricsBtn, false);

        TextView sizeBtn = makePill("歌词字号 · " + SIZE_LABELS[lyricsSize], false);
        sizeBtn.setOnClickListener(v -> {
            lyricsSize = (lyricsSize + 1) % SIZE_LABELS.length;
            sizeBtn.setText("歌词字号 · " + SIZE_LABELS[lyricsSize]);
            getPreferences(MODE_PRIVATE).edit().putInt("hud-lyrics-size", lyricsSize).apply();
        });
        addRowItem(row2, sizeBtn, true);

        TextView brightBtn = makePill("字幕亮度 · " + BRIGHTNESS_LABELS[subtitleBrightness], false);
        brightBtn.setOnClickListener(v -> {
            subtitleBrightness = (subtitleBrightness + 1) % BRIGHTNESS_LABELS.length;
            brightBtn.setText("字幕亮度 · " + BRIGHTNESS_LABELS[subtitleBrightness]);
            getPreferences(MODE_PRIVATE).edit().putInt("hud-subtitle-brightness", subtitleBrightness).apply();
        });
        addRowItem(row2, brightBtn, true);

        TextView layoutBtn = makePill(customLayout != null ? "恢复默认布局" : "导入 Veyra 布局", false);
        layoutBtn.setOnClickListener(v -> {
            if (customLayout != null) {
                getPreferences(MODE_PRIVATE).edit().remove("hud-layout").apply();
                customLayout = null;
                importMessage = "已恢复默认预设布局。";
                showInputs();
            } else {
                pickLayout();
            }
        });
        addRowItem(row2, layoutBtn, true);
        panel.addView(row2);

        if (!importMessage.isEmpty()) {
            TextView msg = new TextView(this);
            msg.setText(importMessage);
            msg.setTextColor(COL_CYAN);
            msg.setTextSize(12);
            LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(-2, -2);
            msgLp.topMargin = dp(10);
            panel.addView(msg, msgLp);
        }
        container.addView(panel, marginBottom(dp(12)));

        // --- 4. Collapsible Tools / Diagnostics Footer ---
        if (layoutInbox != null) {
            TextView checkDbBtn = makePill("检查本地四库", false);
            checkDbBtn.setOnClickListener(v -> checkVeyraData(checkDbBtn));
            addRowItem(diagnostics, checkDbBtn, diagnostics.getChildCount() > 0);

            TextView readLayoutBtn = makePill("读取目录布局", false);
            readLayoutBtn.setOnClickListener(v -> importInbox());
            addRowItem(diagnostics, readLayoutBtn, diagnostics.getChildCount() > 0);
        }

        LinearLayout footerRow = new LinearLayout(this);
        footerRow.setOrientation(LinearLayout.HORIZONTAL);
        footerRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView toolsToggle = makePill("诊断与工具 ▾", false);
        toolsToggle.setOnClickListener(v -> {
            boolean show = diagnostics.getVisibility() != View.VISIBLE;
            diagnostics.setVisibility(show ? View.VISIBLE : View.GONE);
            toolsToggle.setText(show ? "收起诊断工具 ▴" : "诊断与工具 ▾");
        });
        footerRow.addView(toolsToggle);

        TextView exitBtn = makePill("退出 ViceHUD", false);
        exitBtn.setTextColor(0xffff8a9e);
        exitBtn.setOnClickListener(v -> {
            autoResumeOnStart = false;
            finish();
        });
        addRowItem(footerRow, exitBtn, true);

        TextView footerHint = new TextView(this);
        footerHint.setText("观看中长按 OK 键秒切 HDMI 1/2 · 短按菜单键呼出显示器画质设置 · 返回键回菜单");
        footerHint.setTextColor(0xff6b758c);
        footerHint.setTextSize(11.5f);
        footerHint.setTypeface(fonts.han);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(-2, -2);
        hintLp.leftMargin = dp(14);
        footerRow.addView(footerHint, hintLp);
        container.addView(footerRow, marginBottom(dp(10)));
        container.addView(diagnostics);

        Log.i(TAG, "hdmi_input_count=" + count);
        scroll.addView(root);
        outer.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        setContentView(outer);
        if (firstFocus != null) firstFocus.requestFocus();
        probePcServerAsync();
    }

    private String dialogueButtonLabel() {
        return "对白 · " + DIALOGUE_LABELS[dialoguePosition];
    }

    private LinearLayout buildHeroCard(String portLabel, boolean connected) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(13), dp(18), dp(13));
        card.setFocusable(true);
        card.setClickable(true);
        card.setBackground(focusableDrawable(COL_CARD, COL_CARD_FOCUS, COL_BORDER, COL_CYAN, 14, 1.5f, 2.5f));
        attachFocusScale(card);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView portTag = new TextView(this);
        portTag.setText(portLabel);
        portTag.setTextSize(20);
        portTag.setTextColor(COL_TEXT);
        portTag.setTypeface(fonts.latinMedium, Typeface.BOLD);
        topRow.addView(portTag, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView sig = new TextView(this);
        sig.setText(connected ? "● 已接入" : "○ 待机");
        sig.setTextSize(11);
        sig.setTextColor(connected ? COL_GREEN : COL_MUTED);
        sig.setTypeface(fonts.hanMedium);
        sig.setPadding(dp(9), dp(2), dp(9), dp(2));
        sig.setBackground(roundBox(connected ? 0x1a46e59a : 0x14ffffff, connected ? 0x5546e59a : 0x26ffffff, 10, 1));
        topRow.addView(sig);
        card.addView(topRow, marginBottom(dp(7)));

        TextView cta = new TextView(this);
        cta.setText("进入实时字幕");
        cta.setTextSize(16);
        cta.setTextColor(COL_CYAN);
        cta.setTypeface(fonts.hanMedium);
        cta.setIncludeFontPadding(false);
        card.addView(cta, marginBottom(dp(4)));

        TextView desc = new TextView(this);
        desc.setText(ENGINE_HINTS[engineMode]);
        desc.setTextSize(11.5f);
        desc.setTextColor(COL_MUTED);
        desc.setTypeface(fonts.han);
        desc.setIncludeFontPadding(false);
        card.addView(desc);
        return card;
    }

    private TextView sectionLabel(String label) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(11.5f);
        tv.setTextColor(COL_MUTED);
        tv.setTypeface(fonts.hanMedium);
        tv.setLetterSpacing(0.08f);
        tv.setIncludeFontPadding(false);
        return tv;
    }

    private TextView makePill(String text, boolean accent) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12.5f);
        tv.setTextColor(COL_TEXT);
        tv.setTypeface(fonts.hanMedium);
        tv.setIncludeFontPadding(false);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(14), dp(10), dp(14), dp(10));
        tv.setFocusable(true);
        tv.setClickable(true);
        tv.setBackground(focusableDrawable(
                accent ? 0xff162336 : COL_PILL,
                COL_PILL_FOCUS,
                accent ? 0x555de2ff : COL_BORDER,
                COL_CYAN, 10, 1f, 2f));
        attachFocusScale(tv);
        return tv;
    }

    private void addRowItem(LinearLayout row, View child, boolean withGap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        if (withGap) lp.leftMargin = dp(10);
        row.addView(child, lp);
    }

    private LinearLayout.LayoutParams marginBottom(int px) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = px;
        return lp;
    }

    private GradientDrawable roundBox(int fill, int stroke, float radiusDp, float strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) d.setStroke(Math.max(1, dp(strokeDp)), stroke);
        return d;
    }

    private StateListDrawable focusableDrawable(int fill, int fillFocus, int stroke, int strokeFocus,
            float radiusDp, float strokeDp, float focusStrokeDp) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, roundBox(fillFocus, strokeFocus, radiusDp, focusStrokeDp));
        states.addState(new int[]{android.R.attr.state_pressed}, roundBox(fillFocus, strokeFocus, radiusDp, focusStrokeDp));
        states.addState(new int[]{}, roundBox(fill, stroke, radiusDp, strokeDp));
        return states;
    }

    private void attachFocusScale(View view) {
        view.setOnFocusChangeListener((v, hasFocus) -> v.animate()
                .scaleX(hasFocus ? 1.02f : 1f)
                .scaleY(hasFocus ? 1.02f : 1f)
                .setDuration(110)
                .start());
    }

    private void probePcServerAsync() {
        TextView badge = pcBadgeView;
        if (badge != null) {
            badge.setText("○ 正在探测 PC 算力节点…");
            badge.setTextColor(COL_MUTED);
        }
        new Thread(() -> {
            String lastHost = getPreferences(MODE_PRIVATE).getString("last-pc-host", "");
            PcOffloadSession.ServerEndpoint ep = PcOffloadSession.discover(900, lastHost);
            discoveredPc.set(ep);
            if (ep != null && !"127.0.0.1".equals(ep.host)) {
                getPreferences(MODE_PRIVATE).edit().putString("last-pc-host", ep.host).apply();
            }
            handler.post(() -> {
                if (pcBadgeView != badge || badge == null) return;
                if (ep != null) {
                    badge.setText("● PC 算力在线 · " + ep.displayLabel());
                    badge.setTextColor(COL_GREEN);
                } else {
                    badge.setText("○ 未检测到 PC 节点 · 点此重扫");
                    badge.setTextColor(COL_MUTED);
                }
            });
        }, "GameSub PC Discover").start();
    }

    private void checkVeyraData(TextView button) {
        File root = new File(layoutInbox.getParentFile(), "veyra/GameSub");
        button.setEnabled(false);
        new Thread(() -> {
            String message;
            try {
                message = VeyraResourceCheck.inspect(root);
            } catch (Exception error) {
                Log.w(TAG, "veyra_resource_check_failed", error);
                message = "本地音频库检查失败\n" + error.getMessage();
            }
            String result = message;
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed() && button.isAttachedToWindow()) {
                    button.setEnabled(true);
                    new android.app.AlertDialog.Builder(this)
                            .setTitle("本地 Veyra 四库检查")
                            .setMessage(result)
                            .setPositiveButton("关闭", null)
                            .show();
                }
            });
        }, "VeyraResourceCheck").start();
    }

    private void pickLayout() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try {
            startActivityForResult(picker, IMPORT_LAYOUT);
        } catch (ActivityNotFoundException unavailable) {
            importInbox();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != IMPORT_LAYOUT || resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        try (InputStream stream = getContentResolver().openInputStream(data.getData())) {
            importLayout(stream);
        } catch (IOException | JSONException | SecurityException invalid) {
            importMessage = "无法导入此布局，请选择 Veyra 导出的版本 1 JSON。";
        }
        showInputs();
    }

    private void importInbox() {
        if (layoutInbox == null || !layoutInbox.isFile()) {
            importMessage = "未找到测试目录中的 hud-layout.json。";
        } else {
            try (InputStream stream = new FileInputStream(layoutInbox)) {
                importLayout(stream);
            } catch (IOException | JSONException invalid) {
                importMessage = "测试目录中的布局无效，继续使用当前布局。";
            }
        }
        showInputs();
    }

    private void importLayout(InputStream stream) throws IOException, JSONException {
        if (stream == null) throw new IOException("No layout data");
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[1024];
        int n;
        while ((n = stream.read(chunk)) != -1) {
            if (buffer.size() + n > HudLayout.MAX_BYTES) throw new IOException("Layout exceeds 16 KiB");
            buffer.write(chunk, 0, n);
        }
        String text = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        customLayout = new HudLayout(text);
        getPreferences(MODE_PRIVATE).edit().putString("hud-layout", text).apply();
        importMessage = "已启用自定义布局，原生字幕保护区仍然生效。";
    }

    private void chooseAudioInput(String inputId, Session session) {
        if (HdmiPcmCheck.findInput(getSystemService(AudioManager.class)) == null) {
            Toast.makeText(this, "系统未公开 HDMI 音频采集端口。", Toast.LENGTH_LONG).show();
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingAudioInput = inputId;
            pendingAudioSession = session;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_HDMI_AUDIO);
        } else {
            tune(inputId, session);
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQUEST_HDMI_AUDIO) return;
        String input = pendingAudioInput;
        Session session = pendingAudioSession;
        pendingAudioInput = null;
        pendingAudioSession = null;
        if (input != null && session != null && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            tune(input, session);
        }
    }

    private void tune(String inputId, Session session) {
        releaseSession();
        activeInputId = inputId;
        activeSession = session;
        if (session == Session.LIVE_MUSIC) {
            subtitleInputId = inputId;
        }
        if (session == Session.AUDIO_CHECK || session == Session.LIVE_MUSIC) {
            capturePort = HdmiPcmCheck.findInput(getSystemService(AudioManager.class));
            if (capturePort == null) return;
        }
        FrameLayout screen = new FrameLayout(this);
        screen.setBackgroundColor(Color.BLACK);
        TvView view = new TvView(this);
        player = view;
        screen.addView(view, new FrameLayout.LayoutParams(-1, -1));

        status = new TextView(this);
        status.setPadding(dp(20), dp(14), dp(20), dp(14));
        status.setTextSize(16);
        status.setTextColor(COL_TEXT);
        status.setBackground(roundBox(0xcc0d121e, 0x555de2ff, 10, 1));
        FrameLayout.LayoutParams stLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        stLp.topMargin = dp(24);
        screen.addView(status, stLp);
        view.setCallback(new TvView.TvInputCallback() {
            @Override public void onVideoAvailable(String id) {
                if (player == view) {
                    Log.i(TAG, "video_available id=" + id);
                    status.setVisibility(View.INVISIBLE);
                    if (session != Session.PASSTHROUGH_ONLY) {
                        showSubtitles(screen, session == Session.LIVE_MUSIC);
                    }
                    if (session != Session.NORMAL && !audioTestStarted) {
                        testInputUnmute(session == Session.AUDIO_CHECK ? 22_000
                                : (session == Session.LIVE_MUSIC || session == Session.PASSTHROUGH_ONLY) ? 0
                                : AUDIO_TEST_MS);
                    }
                    if ((session == Session.AUDIO_CHECK || session == Session.LIVE_MUSIC) && !pcmStarted) {
                        pcmStarted = true;
                        handler.postDelayed(() -> {
                            if (player == view && capturePort != null && pcmStarted) {
                                if (session == Session.LIVE_MUSIC && activeHud != null) {
                                    startLiveMusic(capturePort, activeHud);
                                } else if (session == Session.AUDIO_CHECK) {
                                    startPcmCheck(capturePort);
                                }
                            }
                        }, 600);
                    }
                }
            }

            @Override public void onVideoUnavailable(String id, int reason) {
                if (player == view) {
                    if (session == Session.LIVE_MUSIC) stopPcm();
                    showStatus("暂未收到 HDMI 信号，按返回键回到主菜单。");
                    Log.i(TAG, "video_unavailable id=" + id + " reason=" + reason);
                }
            }

            @Override public void onConnectionFailed(String id) {
                if (player == view) {
                    if (session == Session.LIVE_MUSIC) stopPcm();
                    showStatus("未能建立 HDMI 直通会话，按返回键回到主菜单。");
                    Log.i(TAG, "connection_failed id=" + id);
                }
            }

            @Override public void onDisconnected(String id) {
                if (player == view) {
                    if (session == Session.LIVE_MUSIC) stopPcm();
                    showStatus("HDMI 会话已断开，按返回键回到主菜单。");
                    Log.i(TAG, "disconnected id=" + id);
                }
            }
        });
        setContentView(screen);
        showStatus("正在接入 HDMI 画面，按返回键可随时退回主菜单。");
        handler.postDelayed(timeout, TEST_DURATION_MS);
        try {
            requestAudioFocus(view);
            Log.i(TAG, "tune_requested id=" + inputId);
            view.tune(inputId, TvContract.buildChannelUriForPassthroughInput(inputId));
        } catch (SecurityException | IllegalArgumentException e) {
            abandonAudioFocus();
            showStatus("系统拒绝打开 HDMI 直通，按返回键回到主菜单。");
            Log.w(TAG, "tune_rejected id=" + inputId, e);
        }
    }

    private void showStatus(String message) {
        dismissSubtitles();
        status.setText(message);
        status.setVisibility(View.VISIBLE);
    }

    private void showSubtitles(View parent, boolean live) {
        if (subtitlePopup != null) return;
        int width = parent.getWidth();
        int height = parent.getHeight();
        if (width == 0 || height == 0) {
            showStatus("字幕窗口尚未就绪，请返回重试。");
            Log.w(TAG, "subtitle_parent_not_laid_out");
            return;
        }
        if (fonts == null) fonts = new HudText(this);
        HudView caption = new HudView(this, fonts, customLayout, language,
                DIALOGUE_POSITIONS[dialoguePosition], LYRICS_POSITIONS[lyricsPosition], lyricsSize, subtitleBrightness);
        if (live) caption.useLiveInput();
        PopupWindow popup = new PopupWindow(caption, width, height, false);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setTouchable(false);
        popup.setAnimationStyle(0);
        try {
            popup.showAtLocation(parent, Gravity.CENTER, 0, 0);
            activeHud = caption;
            subtitlePopup = popup;
            Log.i(TAG, "hud_popup_requested " + width + "x" + height
                    + (customLayout == null ? " preset" : " imported_layout"));
        } catch (WindowManager.BadTokenException e) {
            showStatus("无法打开字幕层，请返回重试。");
            Log.w(TAG, "subtitle_popup_rejected", e);
        }
    }

    private void dismissSubtitles() {
        activeHud = null;
        if (subtitlePopup != null) {
            subtitlePopup.dismiss();
            subtitlePopup = null;
        }
    }

    private void requestAudioFocus(TvView view) {
        AudioAttributes attributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        audioRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener(change -> {
                    if (player == view && audioRequest != null) {
                        float relativeVolume = change > 0 ? 1f
                                : change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ? 0.2f : 0f;
                        view.setStreamVolume(relativeVolume);
                        Log.i(TAG, "audio_focus_change=" + change);
                    }
                }, handler)
                .build();
        int result = getSystemService(AudioManager.class).requestAudioFocus(audioRequest);
        view.setStreamVolume(result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ? 1f : 0f);
        Log.i(TAG, "audio_focus_request=" + result);
    }

    private void abandonAudioFocus() {
        if (audioRequest != null) {
            getSystemService(AudioManager.class).abandonAudioFocusRequest(audioRequest);
            audioRequest = null;
        }
    }

    private void testInputUnmute(long duration) {
        audioTestStarted = true;
        AudioManager audio = getSystemService(AudioManager.class);
        handler.removeCallbacks(timeout);
        if (duration > 0) handler.postDelayed(timeout, duration);
        try {
            String previous = audio.getParameters("TV-Mute");
            Log.i(TAG, "input_mute_readback="
                    + ("TV-Mute=0".equals(previous) ? "unmuted"
                    : "TV-Mute=1".equals(previous) ? "muted" : "unavailable"));
            if ("TV-Mute=0".equals(previous)) return;
            audio.setParameters("TV-Mute=0");
            restoreInputMute = true;
            Log.i(TAG, "input_unmute_requested");
        } catch (RuntimeException | LinkageError e) {
            Log.w(TAG, "input_unmute_rejected", e);
        }
    }

    private void restoreInputAudio() {
        if (!restoreInputMute) return;
        restoreInputMute = false;
        try {
            getSystemService(AudioManager.class).setParameters("TV-Mute=1");
            Log.i(TAG, "input_mute_restore_requested");
        } catch (RuntimeException | LinkageError e) {
            Log.w(TAG, "input_mute_restore_rejected", e);
        }
    }

    private void startPcmCheck(AudioDeviceInfo input) {
        pcmThread = new Thread(() -> {
            String result = HdmiPcmCheck.measure(input);
            Thread completed = Thread.currentThread();
            handler.post(() -> {
                if (pcmThread == completed) {
                    pcmThread = null;
                    Log.i(TAG, "hdmi_pcm_check " + result);
                    Toast.makeText(this, result, Toast.LENGTH_LONG).show();
                }
            });
        }, "GameSub HDMI input check");
        pcmThread.start();
    }

    private void startLiveMusic(AudioDeviceInfo input, HudView hud) {
        File external = getExternalFilesDir(null);
        if (external == null) {
            Toast.makeText(this, "本地资源目录不可用", Toast.LENGTH_LONG).show();
            return;
        }
        File root = new File(external, "veyra/GameSub");
        int mode = engineMode;
        boolean filterStereo = mediaStereoFilter;
        Consumer<JSONObject> snapshot = update -> handler.post(() -> {
            if (activeHud == hud) hud.setLiveInput(update);
        });
        Consumer<String> status = message -> handler.post(() -> {
            if (activeHud == hud) Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        });
        pcmThread = new Thread(() -> runLiveBackend(mode, filterStereo, root, input, snapshot, status), "GameSub Veyra session");
        pcmThread.start();
    }

    private void runLiveBackend(int mode, boolean filterStereo, File root, AudioDeviceInfo input, Consumer<JSONObject> snapshot,
            Consumer<String> status) {
        if (mode != ENGINE_LOCAL) {
            PcOffloadSession.ServerEndpoint server = discoveredPc.get();
            if (server == null) {
                status.accept("正在查找局域网 PC 算力服务…");
                String lastHost = getPreferences(MODE_PRIVATE).getString("last-pc-host", "");
                server = PcOffloadSession.discover(1000, lastHost);
                discoveredPc.set(server);
                if (server != null && !"127.0.0.1".equals(server.host)) {
                    getPreferences(MODE_PRIVATE).edit().putString("last-pc-host", server.host).apply();
                }
            }
            if (server != null) {
                boolean ran = PcOffloadSession.run(server, input, snapshot, status, filterStereo);
                if (ran || Thread.currentThread().isInterrupted()) {
                    return;
                }
                discoveredPc.set(null);
            }
            if (mode == ENGINE_PC) {
                status.accept("未连上 PC 算力服务，请先在电脑运行 start_server.bat");
                return;
            }
            status.accept("未检测到 PC 服务，自动切换本地引擎…");
        }
        try {
            Bundle features = getPackageManager().getApplicationInfo(getPackageName(), PackageManager.GET_META_DATA).metaData;
            if (features != null && features.getBoolean("local.gamesubtv.upstream")) {
                Class<?> worker = Class.forName("local.gamesubtv.probe.VeyraUpstreamSession");
                worker.getMethod("run", Context.class, File.class, AudioDeviceInfo.class, Consumer.class, Consumer.class, boolean.class)
                        .invoke(null, getApplicationContext(), root, input, snapshot, status, filterStereo);
                return;
            }
            new VeyraLiveSession(snapshot).run(root, input, status);
        } catch (ReflectiveOperationException | PackageManager.NameNotFoundException | LinkageError error) {
            Log.e(TAG, "recognition_backend_unavailable", error);
            status.accept("本地识别引擎无法启动");
        }
    }

    private void stopPcm() {
        if (pcmThread != null) {
            pcmThread.interrupt();
            pcmThread = null;
        }
        pcmStarted = false;
    }

    private void releaseSession() {
        handler.removeCallbacks(timeout);
        dismissSubtitles();
        stopPcm();
        capturePort = null;
        restoreInputAudio();
        audioTestStarted = false;
        if (player != null) {
            TvView view = player;
            player = null;
            view.setCallback(null);
            view.reset();
            Log.i(TAG, "session_released");
        }
        abandonAudioFocus();
    }

    @Override public void finish() {
        releaseSession();
        super.finish();
    }

    @Override protected void onStop() {
        boolean shouldResume = player != null
                && (activeSession == Session.LIVE_MUSIC || activeSession == Session.PASSTHROUGH_ONLY)
                && !isFinishing();
        releaseSession();
        if (shouldResume) {
            // Keep activity alive so returning from system HDMI Source auto-resumes subtitles immediately!
            autoResumeOnStart = true;
        }
        super.onStop();
    }
}
