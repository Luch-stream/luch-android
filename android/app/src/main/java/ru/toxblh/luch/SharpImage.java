// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.graphics.Canvas;
import android.widget.ImageView;

/**
 * An ImageView whose picture a {@link SharpStill} may draw at the panel's resolution instead: it then draws nothing in
 * the window and tells the still screen when it changed. Without one, a plain ImageView.
 */
class SharpImage extends ImageView implements SharpStill.Layer {
    private SharpStill sharp;

    SharpImage(Context c) {
        super(c);
    }

    /** Drawn by {@code s} whenever it is on; null (no still screen here): a plain ImageView. */
    void sharpIn(SharpStill s) {
        sharp = s;
        if (s != null) s.add(this);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (sharp != null && sharp.on()) {
            sharp.changed();
            return;
        }
        super.onDraw(c);
    }

    // The picture alone (the matrix and the drawable), without the view's background or children that draw() adds.
    @android.annotation.SuppressLint("WrongCall")
    @Override
    public void drawSharp(Canvas c) {
        super.onDraw(c);
    }
}
