// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * The pages of a PDF as pictures for a TV without Luch (luchd's present.rs {@code Slides}): each made when first asked
 * for, at {@link #W}x{@link #H} with black bars (the page as large as fits, {@link #fit}), and the ones around it made
 * ahead while it is shown (the next two, then the one before), so a turn only waits for the TV; one made at a time; a
 * black picture for blanking. Served through {@link #source}: a TV's first request for a page makes it. Plain Java:
 * the pictures are made by {@link Make} (PdfPages, Android's PdfRenderer, in the app; a fake in the tests).
 */
final class Slides {
    /** luchd's TV_SLIDE: Full HD, what every Chromecast, AirPlay and DLNA TV shows sharp. */
    static final int W = 1920, H = 1080;

    /** Makes the pictures. */
    interface Make {
        /** Page {@code page} (from 0) fitted into a {@code w}x{@code h} JPEG at {@code out}. */
        void page(int page, int w, int h, File out) throws IOException;

        /** A black {@code w}x{@code h} JPEG at {@code out}. */
        void black(int w, int h, File out) throws IOException;
    }

    final int pages, w, h;
    private final File dir;
    private final Make make;
    private final Object busy = new Object();
    private final ExecutorService ahead = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "luch-slides");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean closed;

    Slides(File dir, int w, int h, int pages, Make make) {
        this.dir = dir;
        this.w = w;
        this.h = h;
        this.pages = pages;
        this.make = make;
    }

    /** Where slide {@code n}'s picture is, once made. */
    File path(int n) {
        return new File(dir, "slide-" + (n + 1) + ".jpg");
    }

    File blackPath() {
        return new File(dir, "black.jpg");
    }

    /** Makes slide {@code n} if it is not made yet. */
    void ready(int n) throws IOException {
        if (n < 0 || n >= pages) throw new IOException("slide " + (n + 1) + " of " + pages + ": there is no such");
        made(path(n), () -> make.page(n, w, h, tmp(n)), tmp(n));
    }

    /** Makes the black picture. */
    void black() throws IOException {
        File t = new File(dir, "black.jpg.part");
        made(blackPath(), () -> make.black(w, h, t), t);
    }

    private File tmp(int n) {
        return new File(dir, "slide-" + (n + 1) + ".jpg.part");
    }

    private interface Job {
        void run() throws IOException;
    }

    private void made(File out, Job job, File tmp) throws IOException {
        if (out.isFile()) return;
        synchronized (busy) {
            if (out.isFile()) return;
            if (closed) throw new IOException("the show has ended");
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("no room for the slides");
            job.run();
            if (!tmp.renameTo(out)) throw new IOException("the slide was not made");
        }
    }

    /** Slide {@code n} made, and the ones around it on their way: the next two, then the one before. */
    void readyAndAhead(int n) throws IOException {
        try {
            ready(n);
        } finally {
            for (int k : new int[] {n + 1, n + 2, n - 1}) {
                if (k < 0 || k >= pages || path(k).isFile()) continue;
                try {
                    ahead.execute(() -> {
                        try {
                            ready(k);
                        } catch (IOException ignored) {
                            // made when asked for, or said then
                        }
                    });
                } catch (RejectedExecutionException over) {
                    return;
                }
            }
        }
    }

    /** Slide {@code n} as served: made (and the ones around it ahead) when the TV first asks for it. */
    ShareServer.Source source(int n) {
        return new ShareServer.Source() {
            @Override
            public long length() {
                try {
                    readyAndAhead(n);
                    return path(n).length();
                } catch (IOException e) {
                    return -1;
                }
            }

            @Override
            public InputStream open(long from) throws IOException {
                readyAndAhead(n);
                return skipped(new FileInputStream(path(n)), from);
            }
        };
    }

    /** The black picture as served. */
    ShareServer.Source blackSource() {
        return new ShareServer.Source() {
            @Override
            public long length() {
                try {
                    black();
                    return blackPath().length();
                } catch (IOException e) {
                    return -1;
                }
            }

            @Override
            public InputStream open(long from) throws IOException {
                black();
                return skipped(new FileInputStream(blackPath()), from);
            }
        };
    }

    private static InputStream skipped(InputStream in, long from) throws IOException {
        long left = from;
        while (left > 0) {
            long k = in.skip(left);
            if (k <= 0) {
                in.close();
                return new ByteArrayInputStream(new byte[0]);
            }
            left -= k;
        }
        return in;
    }

    /**
     * Where a {@code pw}x{@code ph} page goes in a {@code w}x{@code h} picture: {x, y, width, height}, as large as fits,
     * in the middle (the bars black).
     */
    static int[] fit(double pw, double ph, int w, int h) {
        if (pw <= 0 || ph <= 0) return new int[] {0, 0, w, h};
        double k = Math.min(w / pw, h / ph);
        int dw = (int) Math.round(pw * k), dh = (int) Math.round(ph * k);
        return new int[] {(w - dw) / 2, (h - dh) / 2, dw, dh};
    }

    /** No more slides; the pictures are deleted after what is being made now. */
    void close() {
        closed = true;
        ahead.shutdownNow();
        new Thread(() -> {
            synchronized (busy) {
                delete(dir);
            }
        }, "luch-slides-gone").start();
    }

    private static void delete(File f) {
        File[] in = f.listFiles();
        if (in != null) for (File c : in) delete(c);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
