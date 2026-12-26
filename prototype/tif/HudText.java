// SPDX-License-Identifier: GPL-3.0-only
package local.gamesubtv.probe;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;

import java.util.LinkedHashMap;
import java.util.Map;

final class HudText {
    static final int WHITE = 0xfffafafa;
    static final int SECONDARY = 0xffe5e5e5;
    static final int OUTLINE = 0xff141418;
    private static final int CACHE_LIMIT = 160;

    final Typeface han, hanMedium, latin, latinMedium, italic;
    private final TextPaint measurePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final LinkedHashMap<LineKey, Line> cache = new LinkedHashMap<LineKey, Line>(CACHE_LIMIT, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<LineKey, Line> eldest) {
            return size() > CACHE_LIMIT;
        }
    };

    private static final class LineKey {
        final String value, prefix;
        final int accent, color, maxLines, widthPx, sizeTenth, outlineTenth;
        final Typeface typeface;
        final Layout.Alignment align;
        final int hash;

        LineKey(String value, String prefix, int accent, Typeface typeface, float size, int color,
                float outline, float width, int maxLines, Layout.Alignment align) {
            this.value = value;
            this.prefix = prefix;
            this.accent = accent;
            this.typeface = typeface;
            this.sizeTenth = Math.round(size * 10f);
            this.color = color;
            this.outlineTenth = Math.round(outline * 10f);
            this.widthPx = Math.max(1, (int) width);
            this.maxLines = maxLines;
            this.align = align;
            int h = value.hashCode();
            h = 31 * h + prefix.hashCode();
            h = 31 * h + accent;
            h = 31 * h + System.identityHashCode(typeface);
            h = 31 * h + sizeTenth;
            h = 31 * h + color;
            h = 31 * h + outlineTenth;
            h = 31 * h + widthPx;
            h = 31 * h + maxLines;
            h = 31 * h + align.ordinal();
            this.hash = h;
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof LineKey)) return false;
            LineKey k = (LineKey) o;
            return hash == k.hash && accent == k.accent && color == k.color && maxLines == k.maxLines
                    && widthPx == k.widthPx && sizeTenth == k.sizeTenth && outlineTenth == k.outlineTenth
                    && typeface == k.typeface && align == k.align
                    && value.equals(k.value) && prefix.equals(k.prefix);
        }
    }

    HudText(Context context) {
        han = font(context, "SourceHanSansSC-Regular.otf", Typeface.SANS_SERIF);
        hanMedium = font(context, "SourceHanSansSC-Medium.otf", Typeface.DEFAULT_BOLD);
        latin = font(context, "RobotoCondensed-Regular.ttf", Typeface.SANS_SERIF);
        latinMedium = font(context, "RobotoCondensed-Medium.ttf", Typeface.DEFAULT_BOLD);
        italic = font(context, "RobotoCondensed-Italic.ttf", Typeface.create(Typeface.SANS_SERIF, Typeface.ITALIC));
    }

    private static Typeface font(Context context, String name, Typeface fallback) {
        try {
            return Typeface.createFromAsset(context.getAssets(), "fonts/" + name);
        } catch (RuntimeException unavailable) {
            android.util.Log.w("GameSubHud", "Font unavailable: " + name, unavailable);
            return fallback;
        }
    }

    Typeface forText(String value, boolean medium) {
        return hasHan(value) ? (medium ? hanMedium : han) : (medium ? latinMedium : latin);
    }

    float measure(String text, float size, boolean medium) {
        measurePaint.setTypeface(forText(text, medium));
        measurePaint.setTextSize(size);
        return measurePaint.measureText(text);
    }

    /** Reuse cached StaticLayout across 60fps animation frames (eliminates per-frame text layout jank). */
    Line cachedLine(String value, String prefix, int accent, Typeface typeface, float size, int color,
            float outline, float width, int maxLines, Layout.Alignment align) {
        LineKey key = new LineKey(value, prefix, accent, typeface, size, color, outline, width, maxLines, align);
        Line hit = cache.get(key);
        if (hit != null) return hit;
        Line built = new Line(value, prefix, accent, typeface, size, color, outline, width, maxLines, align);
        cache.put(key, built);
        return built;
    }

    static boolean hasHan(String value) {
        for (int i = 0; i < value.length(); ) {
            int codePoint = value.codePointAt(i);
            if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) {
                return true;
            }
            i += Character.charCount(codePoint);
        }
        return false;
    }

    static final class Line {
        final TextPaint paint;
        final StaticLayout fill;
        final StaticLayout plain;
        final int color;
        final float outline;
        final float measuredWidth;

        Line(String value, String prefix, int accent, Typeface typeface, float size, int color,
                float outline, float width, int maxLines, Layout.Alignment align) {
            this.color = color;
            this.outline = outline;
            paint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG | Paint.LINEAR_TEXT_FLAG);
            paint.setHinting(Paint.HINTING_ON);
            paint.setTypeface(typeface);
            paint.setTextSize(size);
            CharSequence styled = prefix + value;
            plain = layout(styled, paint, width, maxLines, align);
            if (!prefix.isEmpty()) {
                SpannableString spans = new SpannableString(styled);
                spans.setSpan(new ForegroundColorSpan(accent), 0, prefix.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                styled = spans;
            }
            fill = prefix.isEmpty() ? plain : layout(styled, paint, width, maxLines, align);
            float w = 0;
            for (int line = 0; line < fill.getLineCount(); line++) {
                w = Math.max(w, fill.getLineMax(line));
            }
            this.measuredWidth = Math.min(fill.getWidth(), w);
        }

        int height() {
            return fill.getHeight();
        }

        float width() {
            return measuredWidth;
        }

        void draw(Canvas canvas, float x, float y) {
            // Snap to integer 1080p OSD pixels so MediaTek's 1080p->4K hardware scaler
            // does not compound Skia subpixel blur.
            float sx = Math.round(x);
            float sy = Math.round(y);
            canvas.save();
            canvas.translate(sx, sy);
            if (outline > 0) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeWidth(outline + 0.6f);
                paint.setColor(0x88000000);
                canvas.save();
                canvas.translate(0f, 1.2f);
                plain.draw(canvas);
                canvas.restore();
                paint.setColor(OUTLINE);
                paint.setStrokeWidth(outline);
                plain.draw(canvas);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            fill.draw(canvas);
            canvas.restore();
        }
    }

    private static StaticLayout layout(CharSequence value, TextPaint paint, float width,
            int maxLines, Layout.Alignment align) {
        StaticLayout.Builder builder = StaticLayout.Builder.obtain(value, 0, value.length(),
                paint, Math.max(1, (int) width)).setAlignment(align).setIncludePad(false);
        if (maxLines > 0) {
            builder.setMaxLines(maxLines).setEllipsize(TextUtils.TruncateAt.END);
        }
        return builder.build();
    }
}
