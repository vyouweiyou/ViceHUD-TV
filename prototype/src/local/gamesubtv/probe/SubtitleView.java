package local.gamesubtv.probe;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.View;

final class SubtitleView extends View {
    private final TextPaint primaryPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint secondaryPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final float scale;
    private String primary = "";
    private String secondary = "";
    private StaticLayout primaryLayout;
    private StaticLayout secondaryLayout;

    SubtitleView(Context context, float scale) {
        super(context);
        this.scale = scale;
        primaryPaint.setTextSize(32 * scale);
        secondaryPaint.setTextSize(24 * scale);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void setCue(String primary, String secondary) {
        this.primary = primary;
        this.secondary = secondary;
        setVisibility(primary.isEmpty() ? INVISIBLE : VISIBLE);
        layoutText(getWidth());
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        layoutText(width);
    }

    private void layoutText(int width) {
        int textWidth = Math.max(0, width - Math.round(12 * scale));
        primaryLayout = makeLayout(primary, primaryPaint, textWidth, 3);
        secondaryLayout = makeLayout(secondary, secondaryPaint, textWidth, 2);
        invalidate();
    }

    private StaticLayout makeLayout(String text, TextPaint paint, int width, int maxLines) {
        if (text.isEmpty() || width == 0) {
            return null;
        }
        return StaticLayout.Builder.obtain(text, 0, text.length(), paint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setMaxLines(maxLines)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build();
    }

    @Override protected void onDraw(Canvas canvas) {
        if (primaryLayout == null) {
            return;
        }
        int secondaryHeight = secondaryLayout == null ? 0 : secondaryLayout.getHeight();
        float top = Math.max(2 * scale,
                getHeight() - primaryLayout.getHeight() - secondaryHeight - 4 * scale);
        canvas.save();
        canvas.translate((getWidth() - primaryLayout.getWidth()) / 2f, top);
        drawOutlined(canvas, primaryLayout, primaryPaint, 0xfffafafa);
        if (secondaryLayout != null) {
            canvas.translate(0, primaryLayout.getHeight());
            drawOutlined(canvas, secondaryLayout, secondaryPaint, 0xffe5e5e5);
        }
        canvas.restore();
    }

    private void drawOutlined(Canvas canvas, StaticLayout layout, TextPaint paint, int color) {
        paint.setColor(0xff141418);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(4 * scale);
        layout.draw(canvas);
        paint.setColor(color);
        paint.setStyle(Paint.Style.FILL);
        layout.draw(canvas);
    }
}
