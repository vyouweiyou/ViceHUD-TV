// SPDX-License-Identifier: GPL-3.0-only
package local.gamesubtv.probe;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;

/** Android Canvas translation of Veyra's PoliceChannelOverlay.qml HudCanvas glyphs. */
final class HudPoliceIcons {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    void speaker(Canvas canvas, float x, float y, String role, int ink) {
        canvas.save();
        canvas.translate(x, y);
        stroke(ink, 1.2f);
        switch (role) {
            case "dispatcher":
                canvas.drawArc(2, 1.5f, 10, 9.5f, 180, 180, false, paint);
                canvas.drawRect(1.5f, 5.5f, 3, 9, paint);
                canvas.drawRect(9, 5.5f, 10.5f, 9, paint);
                polyline(canvas, false, 9.5f, 9, 7.5f, 10.5f, 5.5f, 10.5f);
                break;
            case "officer":
                canvas.drawRect(3, 4.5f, 9, 10.5f, paint);
                canvas.drawLine(4, 4.5f, 4, 1.5f, paint);
                canvas.drawLine(5, 6.5f, 7, 6.5f, paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawRect(5, 8.5f, 7, 9.5f, paint);
                break;
            case "air_dispatch":
                canvas.drawLine(1.5f, 3, 10.5f, 3, paint);
                canvas.drawLine(6, 1.5f, 6, 9, paint);
                polyline(canvas, false, 2, 10.5f, 6, 8.5f, 10, 10.5f);
                break;
            case "air_unit":
                paint.setStyle(Paint.Style.FILL);
                polyline(canvas, true, 6f, 1f, 7.1f, 4.2f, 10.9f, 7.4f, 10.9f, 8.6f, 7f, 7.1f,
                        7f, 9.3f, 8.4f, 10.6f, 8.4f, 11.1f, 6f, 10.5f, 3.6f, 11.1f, 3.6f, 10.6f,
                        5f, 9.3f, 5f, 7.1f, 1.1f, 8.6f, 1.1f, 7.4f, 4.9f, 4.2f);
                break;
            case "military":
                polyline(canvas, true, 1.8f, 2.4f, 10.2f, 2.4f, 10.2f, 6.3f, 6f, 10.6f, 1.8f, 6.3f);
                polyline(canvas, false, 3.8f, 6.6f, 6f, 4.5f, 8.2f, 6.6f);
                break;
            default:
                paint.setStyle(Paint.Style.FILL);
                canvas.drawRect(2, 6, 3.5f, 11, paint);
                canvas.drawRect(5, 1, 6.5f, 11, paint);
                canvas.drawRect(8, 4, 9.5f, 11, paint);
                break;
        }
        canvas.restore();
    }

    void visual(Canvas canvas, float x, float y, String visual, int ink) {
        canvas.save();
        canvas.translate(x, y);
        stroke(ink, 1.75f);
        switch (visual) {
            case "reported":
                canvas.drawRect(2, 3, 16, 15, paint);
                canvas.drawLine(5, 6, 13, 6, paint);
                canvas.drawLine(5, 10, 11, 10, paint);
                break;
            case "visual":
            case "regained":
            case "lost":
                boolean lost = "lost".equals(visual);
                paint.setAlpha(lost ? 184 : 255);
                float edge = lost ? 2 : 1.5f;
                float curve = lost ? 3 : 2.2f;
                path.rewind();
                path.moveTo(edge, 9);
                path.quadTo(9, curve, 18 - edge, 9);
                path.quadTo(9, 18 - curve, edge, 9);
                canvas.drawPath(path, paint);
                if (lost) {
                    canvas.drawCircle(9, 9, 2.3f, paint);
                    paint.setAlpha(255);
                    paint.setStrokeWidth(2);
                    canvas.drawLine(2.5f, 15.5f, 15.5f, 2.5f, paint);
                } else {
                    dot(canvas, 9, 9, 3.1f);
                    if ("regained".equals(visual)) {
                        stroke(ink, 1.15f);
                        canvas.drawCircle(9, 9, 5.4f, paint);
                    }
                }
                break;
            case "searching":
                canvas.drawArc(2.8f, 2.8f, 15.2f, 15.2f, -135, 216, false, paint);
                paint.setAlpha(115);
                canvas.drawArc(2.8f, 2.8f, 15.2f, 15.2f, 117, 81, false, paint);
                paint.setAlpha(255);
                dot(canvas, 9, 9, 2);
                break;
            case "suspected":
                polyline(canvas, true, 9, 2, 16, 9, 9, 16, 2, 9);
                dot(canvas, 9, 9, 1.8f);
                break;
            default:
                paint.setStrokeWidth(2.2f);
                canvas.drawLine(3, 9, 15, 9, paint);
                break;
        }
        canvas.restore();
    }

    void location(Canvas canvas, float x, float y, int ink) {
        canvas.save();
        canvas.translate(x, y);
        stroke(ink, 1.35f);
        path.rewind();
        path.addArc(3.7f, 2.2f, 10.3f, 8.8f, 180, 180);
        path.lineTo(7, 12.2f);
        path.lineTo(3.7f, 5.5f);
        canvas.drawPath(path, paint);
        dot(canvas, 7, 5.5f, 1.15f);
        canvas.restore();
    }

    void appearance(Canvas canvas, float x, float y, int ink) {
        canvas.save();
        canvas.translate(x + 2, y);
        stroke(ink, 1.2f);
        path.rewind();
        path.moveTo(4, 2);
        path.lineTo(1, 5);
        path.lineTo(3, 7);
        path.lineTo(4, 6);
        path.lineTo(4, 12);
        path.lineTo(10, 12);
        path.lineTo(10, 6);
        path.lineTo(11, 7);
        path.lineTo(13, 5);
        path.lineTo(10, 2);
        path.quadTo(7, 5, 4, 2);
        canvas.drawPath(path, paint);
        canvas.restore();
    }

    void mobility(Canvas canvas, float x, float y, String mode, int ink) {
        canvas.save();
        canvas.translate(x, y);
        stroke(ink, 1.35f);
        switch (mode) {
            case "foot":
                polyline(canvas, false, 7, 5.4f, 6.2f, 9.5f, 4.2f, 12.6f);
                canvas.drawLine(6.5f, 9.2f, 9.5f, 12.6f, paint);
                canvas.drawLine(4.5f, 7.2f, 9.5f, 7.6f, paint);
                dot(canvas, 7, 3.2f, 1.8f);
                break;
            case "boat":
                polyline(canvas, true, 2, 9.5f, 12, 9.5f, 10.4f, 12, 3.6f, 12);
                polyline(canvas, false, 5, 9.5f, 6.5f, 5.5f, 9.5f, 9.5f);
                break;
            case "aircraft":
                polyline(canvas, true, 7, 1.3f, 8.1f, 5.1f, 12.3f, 8.5f, 8.1f, 7.5f,
                        7.9f, 10.4f, 9.2f, 12, 7, 11.4f, 4.8f, 12, 6.1f, 10.4f, 5.9f, 7.5f,
                        1.7f, 8.5f, 5.9f, 5.1f);
                break;
            default:
                polyline(canvas, true, 2, 9.5f, 2, 7.2f, 4.2f, 4.4f, 9.8f, 4.4f, 12, 7.2f, 12, 9.5f);
                dot(canvas, 4.3f, 10.6f, 1.3f);
                dot(canvas, 9.7f, 10.6f, 1.3f);
                break;
        }
        canvas.restore();
    }

    private void stroke(int ink, float width) {
        paint.setColor(ink);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(width);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }

    private void dot(Canvas canvas, float x, float y, float radius) {
        paint.setStyle(Paint.Style.FILL);
        canvas.drawCircle(x, y, radius, paint);
    }

    private void polyline(Canvas canvas, boolean closed, float... xy) {
        path.rewind();
        path.moveTo(xy[0], xy[1]);
        for (int i = 2; i < xy.length; i += 2) {
            path.lineTo(xy[i], xy[i + 1]);
        }
        if (closed) {
            path.close();
        }
        canvas.drawPath(path, paint);
    }
}
