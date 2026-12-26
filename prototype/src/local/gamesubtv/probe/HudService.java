package local.gamesubtv.probe;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.input.InputManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Toast;

public final class HudService extends Service {
    private static final String CHANNEL = "gamesubtv-probe";
    private static final String STOP = "local.gamesubtv.probe.STOP";
    private static final int NOTIFICATION_ID = 1;
    private static final long SESSION_MS = 90_000;
    private static final long CUE_MS = 4_000;
    private static final String[][] CUES = {
        {"字幕测试：请切回 HDMI 画面。", "Subtitle test"},
        {"如果在游戏画面上看到这行字，悬浮窗口已覆盖该输入。", ""},
        {"这是一条较长的中文字幕，用于检查换行、黑色描边和画面底部的位置。"
            + "请继续用手柄正常操作。", "Check wrapping and input."},
        {"", ""},
    };

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable nextCue = this::renderCue;
    private WindowManager windows;
    private SubtitleView subtitle;
    private long startTime;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            stopTest();
            return START_NOT_STICKY;
        }
        if (subtitle != null) {
            return START_NOT_STICKY;
        }
        try {
            Notification notification = createNotification();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            if (!Settings.canDrawOverlays(this)) {
                stopTest();
                return START_NOT_STICKY;
            }
            attachSubtitle();
            startTime = SystemClock.elapsedRealtime();
            renderCue();
        } catch (RuntimeException e) {
            Log.w("GameSubTV", "Could not start the overlay test", e);
            Toast.makeText(this, "无法启动字幕测试，请检查系统悬浮窗授权。", Toast.LENGTH_LONG).show();
            stopTest();
        }
        return START_NOT_STICKY;
    }

    private void attachSubtitle() {
        Display display = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        if (display == null) {
            throw new IllegalStateException("Default display is unavailable");
        }
        Context displayContext = createDisplayContext(display);
        int type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        Context overlayContext = Build.VERSION.SDK_INT >= 30
                ? displayContext.createWindowContext(type, null) : displayContext;
        windows = overlayContext.getSystemService(WindowManager.class);
        Rect bounds = displayBounds(display);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                Math.round(bounds.width() * 0.88f), Math.round(bounds.height() * 0.15f), type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        params.y = Math.round(bounds.height() * 0.045f);
        params.setTitle("GameSub-TV 字幕测试");
        if (Build.VERSION.SDK_INT >= 31) {
            InputManager inputs = overlayContext.getSystemService(InputManager.class);
            params.alpha = Math.min(1f, inputs.getMaximumObscuringOpacityForTouch());
        }
        SubtitleView view = new SubtitleView(overlayContext, bounds.height() / 1080f);
        windows.addView(view, params);
        subtitle = view;
    }

    private Rect displayBounds(Display display) {
        if (Build.VERSION.SDK_INT >= 30) {
            return windows.getCurrentWindowMetrics().getBounds();
        }
        DisplayMetrics metrics = new DisplayMetrics();
        display.getRealMetrics(metrics);
        return new Rect(0, 0, metrics.widthPixels, metrics.heightPixels);
    }

    private void renderCue() {
        long elapsed = SystemClock.elapsedRealtime() - startTime;
        if (elapsed >= SESSION_MS || !Settings.canDrawOverlays(this)) {
            stopTest();
            return;
        }
        int index = (int) (elapsed / CUE_MS % CUES.length);
        subtitle.setCue(CUES[index][0], CUES[index][1]);
        handler.postDelayed(nextCue, Math.min(CUE_MS - elapsed % CUE_MS, SESSION_MS - elapsed));
    }

    private Notification createNotification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(
                new NotificationChannel(CHANNEL, "GameSub-TV 字幕测试", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, HudService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, ProbeActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setContentTitle("GameSub-TV 字幕测试")
                .setContentText("测试将在 90 秒后结束")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "停止字幕", stop).build())
                .setOngoing(true)
                .build();
    }

    private void stopTest() {
        clearWindow();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void clearWindow() {
        handler.removeCallbacks(nextCue);
        if (subtitle != null) {
            windows.removeViewImmediate(subtitle);
            subtitle = null;
        }
    }

    @Override public void onDestroy() {
        clearWindow();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
