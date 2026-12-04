package app.opportunitydesk;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;

final class DeskIcon extends Drawable {
    enum Glyph { SPARK, CORE, TODAY, SAVED, GOALS, CHECK_IN, SETTINGS, MIC, WEEK, CLOCK, SCAN }

    private final Glyph glyph;
    private final int size;
    private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);

    DeskIcon(Glyph glyph, int size, int color) {
        this.glyph = glyph;
        this.size = size;
        pen.setColor(color);
        pen.setStyle(Paint.Style.STROKE);
        pen.setStrokeWidth(1.65f);
        pen.setStrokeCap(Paint.Cap.ROUND);
        pen.setStrokeJoin(Paint.Join.ROUND);
    }

    @Override public void draw(Canvas canvas) {
        canvas.save();
        var bounds = getBounds();
        canvas.translate(bounds.left, bounds.top);
        canvas.scale(bounds.width() / 24f, bounds.height() / 24f);
        switch (glyph) {
            case CORE -> {
                canvas.drawArc(2, 2, 22, 22, 16, 148, false, pen);
                canvas.drawArc(2, 2, 22, 22, 196, 148, false, pen);
                path(canvas, 12, 5, 18, 9, 18, 15, 12, 19, 6, 15, 6, 9, 12, 5);
                path(canvas, 12, 8, 15, 12, 12, 16, 9, 12, 12, 8);
            }
            case SPARK -> {
                path(canvas, 11, 3, 13.5f, 9.5f, 20, 12, 13.5f, 14.5f, 11, 21, 8.5f, 14.5f, 2, 12, 8.5f, 9.5f, 11, 3);
                path(canvas, 19, 3, 19, 8);
                path(canvas, 16.5f, 5.5f, 21.5f, 5.5f);
            }
            case TODAY, WEEK -> {
                canvas.drawRoundRect(3.5f, 5, 20.5f, 21, 3, 3, pen);
                path(canvas, 3.5f, 10, 20.5f, 10);
                path(canvas, 8, 3, 8, 7);
                path(canvas, 16, 3, 16, 7);
                if (glyph == Glyph.TODAY) path(canvas, 8.5f, 15.3f, 11, 17.8f, 15.7f, 13.7f);
                else path(canvas, 7.5f, 15.5f, 16.5f, 15.5f);
            }
            case SAVED -> path(canvas, 6, 3.5f, 18, 3.5f, 18, 20.5f, 12, 16.5f, 6, 20.5f, 6, 3.5f);
            case GOALS -> {
                canvas.drawCircle(12, 12, 8.5f, pen);
                canvas.drawCircle(12, 12, 4.5f, pen);
                canvas.drawCircle(12, 12, 0.7f, pen);
            }
            case CHECK_IN -> {
                canvas.drawCircle(12, 12, 8.5f, pen);
                canvas.drawArc(8, 8, 16, 16, 35, 110, false, pen);
                path(canvas, 9, 10, 9, 10.5f);
                path(canvas, 15, 10, 15, 10.5f);
            }
            case SETTINGS -> {
                path(canvas, 4, 7, 9, 7);
                path(canvas, 13, 7, 20, 7);
                canvas.drawCircle(11, 7, 2, pen);
                path(canvas, 4, 17, 13, 17);
                path(canvas, 17, 17, 20, 17);
                canvas.drawCircle(15, 17, 2, pen);
            }
            case MIC -> {
                canvas.drawRoundRect(8.5f, 3, 15.5f, 15, 3.5f, 3.5f, pen);
                canvas.drawArc(5, 6, 19, 18, 0, 180, false, pen);
                path(canvas, 12, 18, 12, 21, 8.5f, 21, 15.5f, 21);
            }
            case CLOCK -> {
                canvas.drawCircle(12, 12, 8.5f, pen);
                path(canvas, 12, 7, 12, 12, 15.5f, 14);
            }
            case SCAN -> {
                path(canvas, 3, 8, 3, 3, 8, 3);
                path(canvas, 16, 3, 21, 3, 21, 8);
                path(canvas, 3, 16, 3, 21, 8, 21);
                path(canvas, 16, 21, 21, 21, 21, 16);
                path(canvas, 7, 9, 17, 9);
                path(canvas, 7, 12, 17, 12);
                path(canvas, 7, 15, 13, 15);
            }
        }
        canvas.restore();
    }

    private void path(Canvas canvas, float... points) {
        var path = new Path();
        path.moveTo(points[0], points[1]);
        for (int i = 2; i < points.length; i += 2) path.lineTo(points[i], points[i + 1]);
        canvas.drawPath(path, pen);
    }

    @Override public int getIntrinsicWidth() { return size; }
    @Override public int getIntrinsicHeight() { return size; }
    @Override public void setAlpha(int alpha) { pen.setAlpha(alpha); invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter filter) { pen.setColorFilter(filter); invalidateSelf(); }
    @SuppressWarnings("deprecation")
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
