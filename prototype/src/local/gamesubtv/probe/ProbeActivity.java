package local.gamesubtv.probe;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class ProbeActivity extends Activity {
    private TextView status;
    private Button grant;
    private Button start;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER);
        panel.setPadding(dp(24), dp(24), dp(24), dp(24));

        TextView title = new TextView(this);
        title.setText("GameSub-TV 字幕测试");
        title.setTextSize(24);
        panel.addView(title);

        status = new TextView(this);
        status.setGravity(Gravity.CENTER);
        status.setTextSize(16);
        status.setPadding(0, dp(12), 0, dp(12));
        panel.addView(status);
        grant = addButton(panel, "打开悬浮窗设置", this::openOverlaySettings);
        start = addButton(panel, "开始 90 秒测试", this::startHud);
        addButton(panel, "停止字幕", this::stopHud);
        setContentView(panel);
    }

    @Override protected void onResume() {
        super.onResume();
        boolean allowed = Settings.canDrawOverlays(this);
        start.setEnabled(allowed);
        if (allowed && grant.hasFocus()) {
            start.requestFocus();
        } else if (!allowed) {
            grant.requestFocus();
        }
        status.setText(allowed
                ? "悬浮窗已授权。开始后用显示器遥控器切回 PS5 的 HDMI 输入。"
                : "请在系统设置中允许此应用显示在其他应用上层。");
    }

    private void openOverlaySettings() {
        Intent settings = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
        settings.setData(Uri.fromParts("package", getPackageName(), null));
        try {
            startActivity(settings);
        } catch (ActivityNotFoundException | SecurityException e) {
            status.setText("无法打开悬浮窗设置。请在系统的应用特殊访问权限中检查。");
        }
    }

    private void startHud() {
        if (!Settings.canDrawOverlays(this)) {
            start.setEnabled(false);
            status.setText("悬浮窗权限已关闭。请重新授权。");
            grant.requestFocus();
            return;
        }
        try {
            startForegroundService(new Intent(this, HudService.class));
            status.setText("测试请求已发出。看到字幕后切回 HDMI。");
        } catch (IllegalStateException | SecurityException e) {
            status.setText("系统拒绝启动测试服务。");
        }
    }

    private void stopHud() {
        stopService(new Intent(this, HudService.class));
        status.setText("字幕测试已停止。");
    }

    private Button addButton(LinearLayout panel, String label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(view -> action.run());
        panel.addView(button, new LinearLayout.LayoutParams(dp(260), dp(56)));
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
