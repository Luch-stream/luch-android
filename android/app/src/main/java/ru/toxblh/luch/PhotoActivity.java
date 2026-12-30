// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** One photo of a {@link PhotoSession} full screen, on black, fitted; left and right on the remote (or a swipe) go to the next. */
public class PhotoActivity extends Activity {
    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }

    private final BackGuard backGuard = new BackGuard();
    private static final long MAX_BYTES = 80L * 1024 * 1024;
    private static PhotoActivity instance;
    /** The photos for the system's media controls and Assistant ("next", "previous", "stop"). */
    private TvSession tvSession;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private ZoomImage.Base image;
    /** The photo up, zoomed into from the remote or the sender (photo_view, PROTOCOL.md 4a). */
    private ZoomImage zoom;
    /** The photo, the pointer and the ink at the panel's resolution, where it has more pixels than the window. */
    private SharpStill sharp;
    /** An HDR photo on the video layer (PROTOCOL.md 4a), from the first one to the end of the photos. */
    private HdrLayer hdr;
    private FrameLayout root;
    private TextView badge, message;
    /** In the corner while the photo turned to is fetched and opened: the old one stays up meanwhile. */
    private android.widget.LinearLayout loading;
    private TextView loadingText;
    private Runnable loadingLater;
    /** The presenter's pointer and ink over the photo, one layer per photo (PROTOCOL.md 4h). */
    private InkView ink;
    private PhotoSession inked;
    private GestureDetector swipe;
    private int shown = -1;
    private volatile int wanted;

    static void finishFromOutside() {
        PhotoActivity a = instance;
        if (a != null) a.runOnUiThread(a::finish);
    }

    /** The sender turns to another photo of its list ({"t":"photo_index"}, PROTOCOL.md 4a): only the one shown obeys. */
    static void turnTo(MirrorSession.Control control, int index) {
        // On the screen's own thread, where it opens: asked from the connection's, a screen that came up between the
        // look and the turn stayed on the photo before it.
        new Handler(Looper.getMainLooper()).post(() -> {
            PhotoSession s = PhotoSession.current;
            PhotoActivity a = instance;
            if (s == null || s.control != control || index < 0 || index >= s.items.size()) return;
            if (a == null) {
                s.index = index;   // the screen is still coming up (Android 5 holds it for a while): it opens on this one
                return;
            }
            if (index != a.shown || s != a.inked) {
                a.show(index);
                return;
            }
            // Already up: said back all the same, so the sender knows its turn arrived (it tells the remote's turns
            // from its own by what it hears back).
            try {
                s.control.send(new org.json.JSONObject().put("t", "photo_index").put("index", index));
            } catch (org.json.JSONException ignored) {
                // cannot happen
            }
        });
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Ui.theme(this, true);   // over a picture: always dark
        instance = this;
        tvSession = new TvSession(this, this::sessionCommand);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        MirrorActivity.comeUp(this);   // over the TV's sleep, lock screen and screensaver
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        // Only on a screen whose mode has more pixels than the window (SharpStill.make): elsewhere nothing changes.
        sharp = SharpStill.make(this, root, Color.BLACK);
        if (sharp != null) {
            root.addView(sharp, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        image = new ZoomImage.Base(this);
        image.sharpIn(sharp);
        root.addView(image, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        SharpImage detail = new SharpImage(this);
        detail.sharpIn(sharp);
        root.addView(detail, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        zoom = new ZoomImage(image, detail);
        badge = Ui.text(this, "", 16, Ui.TEXT, false);
        badge.setBackground(Ui.round(this, 0xB0121318, 20, 0));
        badge.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        badge.setAlpha(0f);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        bp.bottomMargin = Ui.dp(this, 32);
        root.addView(badge, bp);
        loading = new android.widget.LinearLayout(this);
        loading.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        loading.setGravity(Gravity.CENTER_VERTICAL);
        loading.setBackground(Ui.round(this, 0xB0121318, 20, 0));
        loading.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        android.widget.ProgressBar spin = new android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        loading.addView(spin, new android.widget.LinearLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20)));
        loadingText = Ui.text(this, "", 16, Ui.TEXT, false);
        android.widget.LinearLayout.LayoutParams tp = new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.leftMargin = Ui.dp(this, 10);
        loading.addView(loadingText, tp);
        loading.setVisibility(View.GONE);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        lp.topMargin = Ui.dp(this, 28);
        lp.rightMargin = Ui.dp(this, 32);
        root.addView(loading, lp);
        message = Ui.text(this, "", 20, Ui.MUTED, false);
        root.addView(message, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));
        ink = new InkView(this, out -> InkView.imageFrame(image, ink, out), () -> {
            PhotoSession s = PhotoSession.current;
            return s == null ? null : s.control;
        });
        ink.sharpIn(sharp);
        if (sharp != null) sharp.onScale(() -> zoom.density(sharp.scale()));
        root.addView(ink, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        // Android 15+ lays every window out under the system bars: a show takes the whole screen, the bars hidden (a
        // swipe brings them back for a moment), the camera's side left black.
        Ui.immersive(this, false);
        // Android 13+ calls no onBackPressed for this app (it opts into the new back handling): the sender must still
        // hear "back".
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::onBackPressed);
        }
        swipe = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
                if (a == null || b == null || !zoom.view().fitted() || Math.abs(vx) < 600 || Math.abs(b.getX() - a.getX()) < Ui.dp(PhotoActivity.this, 80)) {
                    return false;
                }
                go(vx < 0 ? 1 : -1);
                return true;
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        ScreenOpener.resumed(this);
        Ui.theme(this, true);
        PhotoSession s = PhotoSession.current;
        if (s == null) {
            finish();
            return;
        }
        ink.toFront();
        show(s.index);
    }

    @Override
    protected void onStop() {
        ScreenOpener.stopped(this);
        super.onStop();
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        PhotoSession s = PhotoSession.current;
        if (s != null) show(s.index);
    }

    @Override
    protected void onDestroy() {
        if (instance == this) instance = null;
        tvSession.release();
        loader.shutdownNow();
        if (hdr != null) hdr.release();
        super.onDestroy();
    }

    /** Back: tell the sender and leave. */
    // Android 12 and older only: from 13 the app opts into OnBackInvokedCallback (registered in onCreate).
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override
    public void onBackPressed() {
        if (!zoom.view().fitted()) {   // Back first leaves the zoom
            look(PhotoView.FIT);
            return;
        }
        if (!backGuard.confirm(this)) return;
        PhotoSession s = PhotoSession.current;
        if (s != null) {
            s.control.send(PhotoSession.stop("back"));
            PhotoSession.current = null;
        }
        finish();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        swipe.onTouchEvent(e);
        return super.dispatchTouchEvent(e);
    }

    @Override
    public boolean onKeyDown(int key, KeyEvent e) {
        // OK zooms in, twice, then back to the whole photo; zoomed, the arrows look around it
        if (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_NUMPAD_ENTER
                || key == KeyEvent.KEYCODE_BUTTON_A) {
            look(zoom.view().next());
            return true;
        }
        if (!zoom.view().fitted()) {
            int dx = key == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : key == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 0;
            int dy = key == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : key == KeyEvent.KEYCODE_DPAD_UP ? -1 : 0;
            if (dx != 0 || dy != 0) {
                int[] size = zoom.size();
                if (size[0] > 0) look(zoom.view().pan(dx / 3.0, dy / 3.0, size[0], size[1], image.getWidth(), image.getHeight()));
                return true;
            }
        }
        if (key == KeyEvent.KEYCODE_DPAD_RIGHT || key == KeyEvent.KEYCODE_PAGE_DOWN || key == KeyEvent.KEYCODE_MEDIA_NEXT) {
            go(1);
            return true;
        }
        if (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_PAGE_UP || key == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
            go(-1);
            return true;
        }
        return super.onKeyDown(key, e);
    }

    /** A command of the system's media controls (TvSession): a turn as the remote's, or stop as Back's. */
    private void sessionCommand(ShowNow n, org.json.JSONObject msg) {
        PhotoSession s = PhotoSession.current;
        if (s == null || isFinishing()) return;
        if ("photo_index".equals(msg.optString("t"))) {
            int to = s.index + (msg.optInt("index", n.index) - n.index);   // one turn from the photo up now
            if (to >= 0 && to < s.items.size()) show(to);
        } else if ("stop".equals(msg.optString("t"))) {
            s.control.send(PhotoSession.stop("back"));
            PhotoSession.current = null;
            finish();
        }
    }

    /** The remote moved the view: drawn, and said to the sender, whose phone follows. */
    private void look(PhotoView v) {
        PhotoView was = zoom.view();
        PhotoView now = zoom.set(v);
        hdrOrMenus();
        PhotoSession s = PhotoSession.current;
        if (s == null || now.same(was)) return;
        try {
            s.control.send(now.message(shown));
        } catch (org.json.JSONException ignored) {
            // cannot happen
        }
    }

    /** The photo screen's zoom, null while it is not up (for the tests). */
    static ZoomImage zoomShown() {
        PhotoActivity a = instance;
        return a == null ? null : a.zoom;
    }

    /** The sender's view of the photo up ({"t":"photo_view"}): only the sender shown is obeyed, and not said back. */
    static void viewFrom(MirrorSession.Control control, org.json.JSONObject msg) {
        PhotoSession s = PhotoSession.current;
        PhotoActivity a = instance;
        if (s == null || a == null || s.control != control) return;
        int index = msg.optInt("index", -1);
        PhotoView v = PhotoView.of(msg);
        a.runOnUiThread(() -> {
            if (index != a.shown || s != a.inked) return;
            a.zoom.set(v);
            a.hdrOrMenus();
        });
    }

    /** The photo up is on the video layer too, in HDR. */
    private boolean hdrUp;

    /** The photo up shows in HDR now (for the tests, on the main thread). */
    static boolean inHdr() {
        PhotoActivity a = instance;
        return a != null && a.hdr != null && a.hdr.isOpen();
    }

    /** The whole photo in HDR where there is one; zoomed in, its original in the menus' layer, sharp but SDR. */
    private void hdrOrMenus() {
        if (hdr == null) return;
        boolean on = hdrUp && zoom.view().fitted();
        if (on == hdr.isOpen()) return;
        if (on) hdr.open();
        // Both surfaces at once would hide the ink, drawn on the lower one: with it gone the ink is the window's
        if (sharp != null) sharp.away(on);
        image.setVisibility(on ? View.INVISIBLE : View.VISIBLE);
        if (!on) hdr.close();
    }

    /** The photo's HDR10 picture, fetched: over the one in the menus' layer as soon as it is decoded. */
    private void showHdr(int index, byte[] au) {
        if (wanted != index || isDestroyed()) return;
        if (hdr == null) {
            hdr = new HdrLayer(this);
            root.addView(hdr, sharp == null ? 0 : 1);
            root.addView(hdr.cover);
        }
        hdr.show(au, () -> {
            if (wanted != index || isDestroyed()) return;
            hdrUp = true;
            hdrOrMenus();
        });
    }

    private void go(int step) {
        PhotoSession s = PhotoSession.current;
        if (s == null) return;
        int to = s.index + step;
        if (to < 0 || to >= s.items.size()) return;
        show(to);
    }

    private void show(int index) {
        PhotoSession s = PhotoSession.current;
        if (s == null) return;
        s.index = index;
        if (s != inked) {
            // A new list from a sender: the ink of the last one goes with it.
            inked = s;
            ink.reset();
            shown = -1;
        }
        ink.setPage(index);
        if (index == shown) return;
        shown = index;
        wanted = index;
        hdrUp = false;
        String name = s.items.get(index).name;
        tvSession.show(ShowNow.photo(index, s.items.size(), name,
                getString(R.string.cast_photo_of, index + 1, s.items.size())));
        // the sender follows, as for a document's page (a phone's notification says which one is up)
        try {
            s.control.send(new org.json.JSONObject().put("t", "photo_index").put("index", index));
        } catch (org.json.JSONException ignored) {
        }
        message.setText("");
        // Said only when it takes a while: a photo from the cache comes up before anyone would read it.
        main.removeCallbacks(loadingLater);
        loadingLater = () -> {
            if (wanted == index && !isDestroyed()) {
                if (loadingText.getText().length() == 0) loadingText.setText(R.string.photo_loading);
                loading.setVisibility(View.VISIBLE);
            }
        };
        loadingText.setText("");
        main.postDelayed(loadingLater, 400);
        if (s.items.size() > 1) {
            badge.setText((index + 1) + " / " + s.items.size());
            badge.animate().cancel();
            badge.setAlpha(1f);
            badge.animate().alpha(0f).setStartDelay(1800).setDuration(500).start();
        }
        final PhotoSession.Item item = s.items.get(index);
        final File original = cached(item);
        final float scale = SharpStill.scaleOf(sharp);
        zoom.density(scale);
        zoom.picture(new ZoomImage.Original() {
            @Override
            public InputStream open() throws java.io.IOException {
                return new java.io.FileInputStream(original);
            }

            @Override
            public int rotation() {
                return PhotoActivity.rotation(original);
            }
        });
        loader.execute(() -> {
            Bitmap bmp = null;
            String why = null;
            try {
                bmp = fetch(item, scale, percent -> main.post(() -> {
                    if (wanted != index) return;
                    loadingText.setText(percent < 0 ? getString(R.string.photo_opening)
                            : getString(R.string.photo_loading) + " · " + percent + "%");
                }));
            } catch (Exception e) {
                why = String.valueOf(e.getMessage());
            }
            final Bitmap result = bmp;
            final String error = why;
            main.post(() -> {
                if (wanted != index || isDestroyed()) return;
                main.removeCallbacks(loadingLater);
                loading.setVisibility(View.GONE);
                hdrOrMenus();   // the last one leaves the video layer
                if (result != null) {
                    image.setAlpha(0f);
                    image.setImageBitmap(result);
                    image.animate().alpha(1f).setDuration(220).start();
                } else {
                    image.setImageDrawable(null);
                    message.setText(getString(R.string.photo_failed) + (error == null ? "" : "\n" + error));
                }
            });
            // the neighbour is downloaded while this one is looked at, unless the person has turned on already: the
            // photo they want would wait behind it; nor once the show has ended (onDestroy stops the loader, which
            // went on to download it for nobody, holding this screen meanwhile; the show ends before onDestroy, so a
            // screen finishing or a show no longer current stops it too). Only downloaded: decoding it here would hold
            // a second full bitmap for nothing, as turning to it decodes it again.
            if (result != null && item.hdr != null && wanted == index && PhotoSession.current == s) {
                try {
                    byte[] au = hdr(item);
                    main.post(() -> showHdr(index, au));
                } catch (Exception e) {
                    android.util.Log.w("LuchPhoto", "no HDR picture of the photo: " + e.getMessage());   // it stays as it is
                }
            }
            if (wanted == index && PhotoSession.current == s && !isFinishing() && !isDestroyed()
                    && !Thread.currentThread().isInterrupted()
                    && index + 1 < s.items.size()) {
                try {
                    PhotoSession.Item next = s.items.get(index + 1);
                    cache(next, null);
                    if (next.hdr != null && wanted == index) hdr(next);
                } catch (Exception ignored) {
                }
            }
        });
    }

    /**
     * A plain HTTP/1.0 GET over a socket. Android's own HTTP stack refuses cleartext, and the link is to a device on this
     * network, so the app does not turn cleartext on for everything just for this.
     */
    /** How far a fetch is: a percent of the file while it comes, -1 once it is being opened. */
    interface Progress {
        void at(int percent);
    }

    private static void download(SenderPath path, String link, File file, Progress progress) throws Exception {
        URL u = new URL(link);
        int port = u.getPort() > 0 ? u.getPort() : 80;
        // An IPv6 link (a host in brackets) through the control connection's interface, from its address (PROTOCOL.md 2).
        try (java.net.Socket sock = SenderPath.connect(path, u.getHost(), port, 4000)) {
            sock.setSoTimeout(10000);
            sock.getOutputStream().write(("GET " + u.getFile() + " HTTP/1.0\r\nHost: " + u.getHost() + ":" + port
                    + "\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            sock.getOutputStream().flush();
            java.io.BufferedInputStream in = new java.io.BufferedInputStream(sock.getInputStream(), 64 * 1024);
            String status = line(in);
            if (status == null || !status.contains(" 200")) throw new java.io.IOException("sender answered: " + status);
            String h;
            long length = -1;
            while ((h = line(in)) != null && !h.isEmpty()) {
                // the body runs to the end of the connection; its length only tells the progress
                if (h.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                    try {
                        length = Long.parseLong(h.substring(15).trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            try (FileOutputStream out = new FileOutputStream(file)) {
                byte[] buf = new byte[64 * 1024];
                long total = 0;
                int n, told = -1;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_BYTES) throw new java.io.IOException("file too large");
                    out.write(buf, 0, n);
                    int percent = length > 0 ? (int) Math.min(99, total * 100 / length) : -2;
                    if (progress != null && percent >= 0 && percent != told) {
                        told = percent;
                        progress.at(percent);
                    }
                }
            }
        } catch (Exception e) {
            file.delete();
            throw e;
        }
    }

    private static String line(InputStream in) throws java.io.IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') return sb.toString();
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 8192) throw new java.io.IOException("header too long");
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** The item's HDR10 picture, by way of the cache. */
    private byte[] hdr(PhotoSession.Item item) throws Exception {
        File file = new File(new File(getCacheDir(), "photos"), Integer.toHexString(item.hdr.hashCode()) + ".hdr");
        if (!file.isFile() || file.length() == 0) {
            PhotoSession s = PhotoSession.current;
            download(s == null ? null : s.path, item.hdr, file, null);
        }
        byte[] b = new byte[(int) file.length()];
        try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(file))) {
            in.readFully(b);
        }
        return b;
    }

    /** Downloads one item into the cache unless it is there; true when it was downloaded now. */
    private boolean cache(PhotoSession.Item item, Progress progress) throws Exception {
        File file = cached(item);
        File dir = file.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new java.io.IOException("no cache");
        if (file.isFile() && file.length() > 0) return false;
        PhotoSession s = PhotoSession.current;
        download(s == null ? null : s.path, item.url, file, progress);
        return true;
    }

    /**
     * Downloads one item (kept in the cache for the next look), decodes it no larger than the screen can use (drawn
     * {@code scale} times the window's pixels, {@link SharpStill}), and turns it upright.
     */
    private Bitmap fetch(PhotoSession.Item item, float scale, Progress progress) throws Exception {
        File file = cached(item);
        long t0 = android.os.SystemClock.elapsedRealtime();
        boolean fetched = cache(item, progress);
        long t1 = android.os.SystemClock.elapsedRealtime();
        if (progress != null) progress.at(-1);
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), o);
        if (o.outWidth <= 0) throw new java.io.IOException("not an image");
        final int fullW = o.outWidth, fullH = o.outHeight;
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int want = Sharpness.photoSide(Math.max(dm.widthPixels, dm.heightPixels), scale);
        // Also no more than a sixth of the app's heap: the photo up and the one fading out are held at once, and a TV's
        // heap can be small (a 12 MP photo is 48 MB whole). From Android 8 bitmaps live outside that heap and nothing
        // enforces the limit; it is kept as a measure, and a still screen at the panel's size is only made with memory
        // enough for it (Sharpness.MIN_TOTAL_MEM).
        long budget = Runtime.getRuntime().maxMemory() / 6;
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= want
                || (long) (o.outWidth / sample) * (o.outHeight / sample) * 4 > budget) {
            sample *= 2;
        }
        Bitmap bmp = null;
        for (int tries = 0; bmp == null && tries < 3; tries++, sample *= 2) {
            o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            try {
                bmp = BitmapFactory.decodeFile(file.getPath(), o);
                if (bmp == null) throw new java.io.IOException("cannot decode");
            } catch (OutOfMemoryError e) {
                System.gc();   // the heap was busier than thought: a coarser picture, not a crash
            }
        }
        if (bmp == null) throw new java.io.IOException("too big for this TV's memory");
        long t2 = android.os.SystemClock.elapsedRealtime();
        int rotate = rotation(file);
        if (rotate != 0) {
            Matrix m = new Matrix();
            m.postRotate(rotate);
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
        }
        // where a slow photo's time goes: the network, the decoder (a HEIC through the platform's), the turn
        android.util.Log.i("LuchPhoto", item.mime + " " + fullW + "x" + fullH + " "
                + file.length() / 1024 + " KB: " + (fetched ? "fetched " + (t1 - t0) + " ms, " : "cached, ")
                + "decoded 1/" + o.inSampleSize + " to " + bmp.getWidth() + "x" + bmp.getHeight() + " in " + (t2 - t1)
                + " ms, turned " + rotate + " in " + (android.os.SystemClock.elapsedRealtime() - t2) + " ms");
        return bmp;
    }

    /** Where an item is kept once downloaded: the zoom reads the original from there. */
    private File cached(PhotoSession.Item item) {
        return new File(new File(getCacheDir(), "photos"), Integer.toHexString(item.url.hashCode()) + ".img");
    }

    /** How far the file is turned to stand upright, by its EXIF orientation. */
    static int rotation(File file) {
        try {
            int ori = new android.media.ExifInterface(file.getPath()).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1);
            return ori == 6 ? 90 : ori == 3 ? 180 : ori == 8 ? 270 : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    @Override
    public void onWindowFocusChanged(boolean has) {
        super.onWindowFocusChanged(has);
        if (has) Ui.immersive(this, false);   // the bars a swipe brought back go again
    }
}
