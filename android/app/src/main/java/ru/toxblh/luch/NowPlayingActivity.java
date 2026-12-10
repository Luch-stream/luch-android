// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * The screen of a sound-only session (PROTOCOL.md 4d): the sender's cover, title, artist and progress, dimmed after
 * a while. OK plays or pauses on the sender, left/right go to the previous/next track, the media keys go through, Back
 * ends the session.
 */
public class NowPlayingActivity extends Activity {
    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }

    private final BackGuard backGuard = new BackGuard();
    private static final long DIM_MS = 15_000;
    private static volatile NowPlayingActivity instance;
    /** The sound for the system's media controls and Assistant: the sender's player (PROTOCOL.md 4d), stop. */
    private TvSession tvSession;

    private final Handler main = new Handler(Looper.getMainLooper());
    private ImageView art;
    private TextView title, artist, info;
    private MediaActivity.Bar bar;
    private LinearLayout box;
    private LinearLayout text;
    /** What the camera's cutout and the gesture bar take of each edge. */
    private android.graphics.Rect clear = new android.graphics.Rect();
    /** Previous, play/pause and next on a touch screen (a phone, a tablet): a TV has its remote. Null on a TV. */
    private LinearLayout keys;
    private android.widget.ImageButton previous, playPause, next;
    private String shownArt;
    private long receivedAt;
    private final Runnable dim = () -> box.animate().alpha(0.25f).setDuration(1500).start();
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            progress();
            main.postDelayed(this, 1000);
        }
    };

    static void refresh() {
        NowPlayingActivity a = instance;
        if (a != null) a.runOnUiThread(a::update);
    }

    static void sessionEnded() {
        NowPlayingActivity a = instance;
        if (a != null) a.runOnUiThread(a::finish);
    }

    static boolean isShown() {
        return instance != null;
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Ui.theme(this, true);   // over a picture: always dark
        instance = this;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        MirrorActivity.comeUp(this);   // over the TV's sleep, lock screen and screensaver
        // all of its commands are the sender's player's (ShowNow): Back ends the sound
        tvSession = new TvSession(this, (n, msg) -> {
            if ("media_key".equals(msg.optString("t"))) Remote.sendKey(msg.optString("key"));
        });
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.BG);
        box = new LinearLayout(this);
        int pad = Ui.dp(this, 48);
        box.setPadding(pad, pad, pad, pad);
        art = new ImageView(this);
        art.setScaleType(ImageView.ScaleType.CENTER_CROP);
        art.setBackground(Ui.round(this, Ui.CARD_HIGH, 24, 0));
        art.setClipToOutline(true);
        box.addView(art);
        text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        title = Ui.text(this, "", 34, Ui.TEXT, true);
        artist = Ui.text(this, "", 22, Ui.MUTED, false);
        info = Ui.text(this, "", 16, Ui.AMBER, false);
        bar = new MediaActivity.Bar(this);
        text.addView(title);
        text.addView(artist);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 18));
        bp.topMargin = Ui.dp(this, 24);
        text.addView(bar, bp);
        text.addView(info);
        if (!Ui.isTv(this)) {
            keys = new LinearLayout(this);
            keys.setOrientation(LinearLayout.HORIZONTAL);
            keys.setGravity(Gravity.CENTER_VERTICAL);
            previous = key(R.drawable.ic_previous, "previous", 56, R.string.media_previous);
            playPause = key(R.drawable.ic_play, "play_pause", 72, R.string.media_play_pause);
            next = key(R.drawable.ic_next, "next", 56, R.string.media_next);
            LinearLayout.LayoutParams kp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            kp.topMargin = Ui.dp(this, 28);
            text.addView(keys, kp);
        }
        box.addView(text);
        root.addView(box, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        setContentView(root);
        // The whole screen, the camera's side too: a cover and words, no picture to lose at an edge. They keep clear of
        // the cutout and the gesture bar.
        Ui.immersive(this, true);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            clear = Ui.keepClear(in);
            arrange(getResources().getConfiguration());
            return in;
        });
        arrange(getResources().getConfiguration());
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::back);
        }
        if (MirrorSession.current == null) {
            finish();
            return;
        }
        update();
        main.post(tick);
    }

    /** A round key that sends `media` to the computer's player, as the remote's media keys do (PROTOCOL.md 4d). */
    private android.widget.ImageButton key(int icon, String media, int sizeDp, int label) {
        android.widget.ImageButton b = new android.widget.ImageButton(this);
        b.setImageResource(icon);
        b.setContentDescription(getString(label));
        b.setBackground(Ui.round(this, media.equals("play_pause") ? Ui.AMBER : Ui.CARD_HIGH, sizeDp / 2, 0));
        b.setColorFilter(media.equals("play_pause") ? 0xFF1A1A1A : 0xFFFFFFFF);
        b.setScaleType(ImageView.ScaleType.CENTER);
        // For the finger only: focused, OK on a remote or a keyboard clicked the first key (previous) and right moved
        // the focus instead of skipping; the keys go to onKeyDown as on a TV (a projector may say it is no TV).
        b.setFocusable(false);
        b.setOnClickListener(v -> {
            Remote.sendKey(media);
            wake();
        });
        int size = Ui.dp(this, sizeDp);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(size, size);
        p.setMargins(Ui.dp(this, 14), 0, Ui.dp(this, 14), 0);
        keys.addView(b, p);
        return b;
    }

    @Override
    public void onWindowFocusChanged(boolean has) {
        super.onWindowFocusChanged(has);
        if (has) Ui.immersive(this, true);   // the bars a swipe brought back go again
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        arrange(c);
    }

    /**
     * On its side (a TV, a phone turned) the cover is left of the words; upright (a phone held as a phone) the cover
     * is on top and the words under it, centred: side by side they had a column a letter wide.
     */
    private void arrange(android.content.res.Configuration c) {
        boolean upright = c.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT;
        int pad = Ui.dp(this, upright ? 32 : 48);
        int screen = Ui.dp(this, Math.max(1, upright ? c.screenWidthDp : c.screenHeightDp));
        int side = Math.min(Ui.dp(this, 280), screen - 2 * pad);
        box.setOrientation(upright ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        box.setGravity(upright ? Gravity.CENTER : Gravity.CENTER_VERTICAL);
        box.setPadding(pad + clear.left, pad + clear.top, pad + clear.right, pad + clear.bottom);
        art.setLayoutParams(new LinearLayout.LayoutParams(side, side));
        text.setPadding(upright ? 0 : Ui.dp(this, 40), upright ? Ui.dp(this, 32) : 0, 0, 0);
        text.setGravity(upright ? Gravity.CENTER_HORIZONTAL : Gravity.START);
        text.setLayoutParams(upright
                ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                : new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (keys != null) keys.setGravity(upright ? Gravity.CENTER : Gravity.START | Gravity.CENTER_VERTICAL);
        if (keys != null) {
            LinearLayout.LayoutParams kp = (LinearLayout.LayoutParams) keys.getLayoutParams();
            kp.gravity = upright ? Gravity.CENTER_HORIZONTAL : Gravity.START;
            keys.setLayoutParams(kp);
        }
        for (TextView v : new TextView[] {title, artist, info}) {
            v.setGravity(upright ? Gravity.CENTER_HORIZONTAL : Gravity.START);
        }
    }

    private void update() {
        JSONObject n = Remote.nowPlaying;
        receivedAt = android.os.SystemClock.uptimeMillis();
        String t = n == null ? "" : n.optString("title");
        title.setText(t.isEmpty() ? getString(R.string.now_playing_sound) : t);
        String who = n == null ? "" : n.optString("artist");
        String album = n == null ? "" : n.optString("album");
        artist.setText(album.isEmpty() ? who : who.isEmpty() ? album : who + " · " + album);
        String app = n == null ? "" : n.optString("app");
        String state = n == null ? "" : n.optString("state");
        info.setText(("paused".equals(state) ? getString(R.string.media_paused) + (app.isEmpty() ? "" : "  ·  ") : "") + app);
        String a = n == null ? "" : n.optString("art");
        if (!a.equals(shownArt)) {
            shownArt = a;
            // The old cover stays until the new one is in: a sender that gives the same cover a new link must not
            // make it blink.
            if (a.isEmpty()) art.setImageBitmap(null);
            else loadArt(a);
        }
        if (keys != null) {
            // What the player there can do (`can`); a sender that does not say gets all three.
            org.json.JSONArray can = n == null ? null : n.optJSONArray("can");
            java.util.List<String> able = new java.util.ArrayList<>();
            for (int i = 0; can != null && i < can.length(); i++) able.add(can.optString(i));
            enable(previous, can == null || able.contains("previous"));
            enable(next, can == null || able.contains("next"));
            enable(playPause, can == null || able.contains("play_pause"));
            playPause.setImageResource("playing".equals(state) ? R.drawable.ic_pause : R.drawable.ic_play);
        }
        progress();
        wake();
        tvSession.show(ShowNow.remote(true, n, getString(R.string.now_playing_sound)));
    }

    private static void enable(android.view.View v, boolean on) {
        v.setEnabled(on);
        v.setAlpha(on ? 1f : 0.35f);
    }

    private void progress() {
        JSONObject n = Remote.nowPlaying;
        double dur = n == null ? 0 : n.optDouble("dur", 0);
        double pos = n == null ? 0 : n.optDouble("pos", 0);
        if (n != null && "playing".equals(n.optString("state"))) {
            pos += (android.os.SystemClock.uptimeMillis() - receivedAt) / 1000.0;
        }
        bar.setVisibility(dur > 0 ? android.view.View.VISIBLE : android.view.View.INVISIBLE);
        if (dur > 0) bar.set((float) (Math.min(pos, dur) / dur));
    }

    private void loadArt(String url) {
        new Thread(() -> {
            Bitmap b = null;
            try {
                // the mirror's sender serves it: a link-local IPv6 link through its control connection (PROTOCOL.md 2)
                MirrorSession m = MirrorSession.current;
                String at = SenderPath.fetchUrl(m == null ? null : SenderPath.of(m.control), url);
                HttpURLConnection c = (HttpURLConnection) new URL(at).openConnection();
                c.setConnectTimeout(4000);
                c.setReadTimeout(6000);
                try (InputStream in = c.getInputStream()) {
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inSampleSize = 1;
                    b = BitmapFactory.decodeStream(in, null, o);
                } finally {
                    c.disconnect();
                }
            } catch (Exception ignored) {
                // no cover: the grey square stays
            }
            final Bitmap result = b;
            runOnUiThread(() -> {
                if (url.equals(shownArt) && !isDestroyed()) art.setImageBitmap(result);
            });
        }, "luch-art").start();
    }

    private void wake() {
        box.animate().cancel();
        box.setAlpha(1f);
        main.removeCallbacks(dim);
        main.postDelayed(dim, DIM_MS);
    }

    @Override
    public boolean onKeyDown(int key, KeyEvent e) {
        String k = Remote.mediaKey(key);
        if (k == null) {
            if (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER) k = "play_pause";
            else if (key == KeyEvent.KEYCODE_DPAD_LEFT) k = "previous";
            else if (key == KeyEvent.KEYCODE_DPAD_RIGHT) k = "next";
        }
        if (k != null) {
            if (e.getRepeatCount() == 0) Remote.sendKey(k);
            wake();
            return true;
        }
        wake();
        return super.onKeyDown(key, e);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getAction() == MotionEvent.ACTION_UP) Remote.sendKey("play_pause");
        wake();
        return true;
    }

    // Android 12 and older only: from 13 the app opts into OnBackInvokedCallback (registered in onCreate).

    @android.annotation.SuppressLint("GestureBackNavigation")

    @Override
    public void onBackPressed() {
        back();
    }

    private void back() {
        if (!backGuard.confirm(this)) return;
        MirrorSession s = MirrorSession.current;
        if (s != null) s.stopByReceiver(MirrorSession.BY_BACK);
        finish();
    }

    @Override
    protected void onResume() {
        super.onResume();
        ScreenOpener.resumed(this);
    }

    @Override
    protected void onStop() {
        ScreenOpener.stopped(this);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (instance == this) instance = null;
        tvSession.release();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
