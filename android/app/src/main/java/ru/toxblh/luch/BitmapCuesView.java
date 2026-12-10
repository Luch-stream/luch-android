// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.view.View;

import androidx.annotation.OptIn;
import androidx.media3.common.text.Cue;
import androidx.media3.common.util.UnstableApi;

import java.util.ArrayList;
import java.util.List;

/**
 * Picture subtitles (PGS, DVD's, DVB's) over the video: each cue's bitmap where Media3 places it
 * ({@link PictureSubs#place}). Laid out over the video's own rectangle, as the SurfaceView is.
 */
@OptIn(markerClass = UnstableApi.class)
final class BitmapCuesView extends View {
    private final List<Cue> cues = new ArrayList<>();
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Rect to = new Rect();

    BitmapCuesView(Context c) {
        super(c);
    }

    /** The cues shown now: those with a bitmap (the text ones are the TextView's). */
    void show(List<Cue> all) {
        cues.clear();
        for (Cue c : all) if (c.bitmap != null) cues.add(c);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int pw = getWidth(), ph = getHeight();
        for (Cue c : cues) {
            int[] r = PictureSubs.place(c.position, c.positionAnchor, c.line, c.lineAnchor, c.size, c.bitmapHeight,
                    c.bitmap.getWidth(), c.bitmap.getHeight(), pw, ph);
            to.set(r[0], r[1], r[2], r[3]);
            canvas.drawBitmap(c.bitmap, null, to, paint);
        }
    }
}
