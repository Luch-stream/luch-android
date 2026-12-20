// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * A PDF's pages drawn on the phone for a TV without Luch ({@link Slides.Make}): Android's own PdfRenderer (5.0+), each
 * page white on the black picture as large as fits ({@link Slides#fit}), a JPEG at quality 90 (sharp text, a size a
 * TV fetches in a moment). One page open at a time: PdfRenderer allows no more.
 */
final class PdfPages implements Slides.Make {
    private final ParcelFileDescriptor fd;
    private final PdfRenderer pdf;

    /** {@code file}: a copy of the PDF on this phone (PdfRenderer needs a file it can seek in). */
    PdfPages(File file) throws IOException {
        fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        try {
            pdf = new PdfRenderer(fd);
        } catch (IOException | RuntimeException bad) {
            fd.close();
            throw bad instanceof IOException ? (IOException) bad
                    : new IOException("the PDF does not open here: " + bad.getMessage(), bad);
        }
    }

    int count() {
        synchronized (pdf) {
            return pdf.getPageCount();
        }
    }

    @Override
    public void page(int n, int w, int h, File out) throws IOException {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        try {
            Canvas c = new Canvas(b);
            c.drawColor(Color.BLACK);
            synchronized (pdf) {
                try (PdfRenderer.Page p = pdf.openPage(n)) {
                    int[] r = Slides.fit(p.getWidth(), p.getHeight(), w, h);
                    android.graphics.Paint white = new android.graphics.Paint();
                    white.setColor(Color.WHITE);
                    c.drawRect(r[0], r[1], r[0] + r[2], r[1] + r[3], white);
                    Matrix m = new Matrix();
                    m.setScale(r[2] / (float) p.getWidth(), r[3] / (float) p.getHeight());
                    m.postTranslate(r[0], r[1]);
                    p.render(b, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                } catch (RuntimeException bad) {
                    throw new IOException("page " + (n + 1) + " does not draw: " + bad.getMessage(), bad);
                }
            }
            write(b, out);
        } finally {
            b.recycle();
        }
    }

    @Override
    public void black(int w, int h, File out) throws IOException {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        try {
            b.eraseColor(Color.BLACK);
            write(b, out);
        } finally {
            b.recycle();
        }
    }

    private static void write(Bitmap b, File out) throws IOException {
        try (FileOutputStream o = new FileOutputStream(out)) {
            if (!b.compress(Bitmap.CompressFormat.JPEG, 90, o)) throw new IOException("the page did not become a JPEG");
        }
    }

    void close() {
        synchronized (pdf) {
            pdf.close();
        }
        try {
            fd.close();
        } catch (IOException ignored) {
            // closed
        }
    }
}
