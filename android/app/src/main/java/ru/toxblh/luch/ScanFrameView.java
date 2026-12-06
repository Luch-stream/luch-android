// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.View;

/** The camera's overlay: the picture dimmed around a rounded window for the code, amber corners, a line sweeping it. */
final class ScanFrameView extends View {
    private final Paint scrim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corner = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path hole = new Path();
    private final RectF frame = new RectF();
    private final long t0 = SystemClock.uptimeMillis();

    ScanFrameView(Context c) {
        super(c);
        corner.setStyle(Paint.Style.STROKE);
        corner.setStrokeWidth(Ui.dp(c, 4));
        corner.setStrokeCap(Paint.Cap.ROUND);
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeWidth(Ui.dp(c, 1));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        postInvalidateOnAnimation();
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        float side = Math.min(w, h) * 0.72f, cx = w / 2f, cy = h * 0.46f, r = dp(28);
        frame.set(cx - side / 2, cy - side / 2, cx + side / 2, cy + side / 2);
        hole.reset();
        hole.setFillType(Path.FillType.EVEN_ODD);
        hole.addRect(0, 0, w, h, Path.Direction.CW);
        hole.addRoundRect(frame, r, r, Path.Direction.CW);
        scrim.setColor(0xB3121318);
        canvas.drawPath(hole, scrim);
        edge.setColor((Ui.AMBER & 0xFFFFFF) | (0x44 << 24));
        canvas.drawRoundRect(frame, r, r, edge);
        corner.setColor(Ui.AMBER);
        float len = dp(34), in = dp(2);
        for (int i = 0; i < 4; i++) {
            boolean left = i % 2 == 0, top = i < 2;
            float x = (left ? frame.left - in : frame.right + in), y = (top ? frame.top - in : frame.bottom + in);
            float sx = left ? 1 : -1, sy = top ? 1 : -1;
            Path p = new Path();
            p.moveTo(x + sx * len, y);
            p.lineTo(x + sx * r, y);
            p.quadTo(x, y, x, y + sy * r);
            p.lineTo(x, y + sy * len);
            canvas.drawPath(p, corner);
        }
        float sweep = ((SystemClock.uptimeMillis() - t0) % 2600) / 2600f;
        float ly = frame.top + dp(14) + (frame.height() - dp(28)) * (sweep < 0.5f ? sweep * 2 : (1 - sweep) * 2);
        line.setShader(new LinearGradient(frame.left + dp(18), 0, frame.right - dp(18), 0,
                new int[] {0x00000000, Ui.AMBER, 0x00000000}, new float[] {0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRoundRect(frame.left + dp(18), ly - dp(1.5f), frame.right - dp(18), ly + dp(1.5f), dp(2), dp(2), line);
        postInvalidateOnAnimation();
    }
}
