// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * The show's media session on the TV: what plays, for Google TV's "Now playing", the system's media controls and
 * Google Assistant ("pause", "next", "rewind 30 seconds"), and the remote's media keys when the show's screen does
 * not take them itself (it is in the background, or the key comes from the system). One per show screen, made in
 * its onCreate and released in its onDestroy; {@link ShowNow} says what it shows and what each command becomes, the
 * screen runs that message as the remote's own.
 *
 * <p>Android's own {@code android.media.session.MediaSession} for every kind, the video too: a Media3 session would
 * drive ExoPlayer directly, past {@link MediaActivity#command} (which tells the sender who changed what), and would
 * still need the same mapping for episodes, photos, pages and the sender's player; this needs no new library.
 */
final class TvSession {
    /** Runs a command's message (ShowNow.message) as the remote would, on the main thread. */
    interface Act {
        void act(ShowNow now, JSONObject message);
    }

    private static final int ART_MAX = 512;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final MediaSession session;
    private final Act act;
    private ShowNow now;
    private String artUrl = "";
    private Bitmap art;
    private boolean released;
    /** The sessions up now, for the tests: the last one made. */
    static volatile TvSession last;
    /**
     * The one active session: one show at a time, so a screen left behind by the next show (photos, then a video
     * from the same sender, the photos' screen not yet gone) does not stay in the system's list as playing too. The
     * show that changed last is in front. Main thread only.
     */
    private static TvSession front;

    TvSession(Activity a, Act act) {
        this.act = act;
        session = new MediaSession(a, "Luch");
        //noinspection deprecation: both are needed up to Android 7.1, and are always on later
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        // The "Now playing" card opens the show's screen again (all are singleTask: onNewIntent, not a second one).
        Intent open = new Intent(a, a.getClass()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        session.setSessionActivity(PendingIntent.getActivity(a, a.getClass().getName().hashCode(), open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        session.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                run(ShowNow.Cmd.PLAY, 0);
            }

            @Override
            public void onPause() {
                run(ShowNow.Cmd.PAUSE, 0);
            }

            @Override
            public void onSeekTo(long pos) {
                run(ShowNow.Cmd.SEEK, pos);
            }

            @Override
            public void onFastForward() {
                run(ShowNow.Cmd.FORWARD, 0);
            }

            @Override
            public void onRewind() {
                run(ShowNow.Cmd.BACK, 0);
            }

            @Override
            public void onSkipToNext() {
                run(ShowNow.Cmd.NEXT, 0);
            }

            @Override
            public void onSkipToPrevious() {
                run(ShowNow.Cmd.PREV, 0);
            }

            @Override
            public void onStop() {
                run(ShowNow.Cmd.STOP, 0);
            }

            /**
             * Play/pause as a toggle: the framework would pick play or pause by the state, and a mirror whose sender
             * says nothing is always "playing" there, so its player could only be paused.
             */
            @Override
            public boolean onMediaButtonEvent(Intent key) {
                android.view.KeyEvent e = key.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (e != null && (e.getKeyCode() == android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                        || e.getKeyCode() == android.view.KeyEvent.KEYCODE_HEADSETHOOK)) {
                    if (e.getAction() == android.view.KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                        run(ShowNow.Cmd.TOGGLE, 0);
                    }
                    return true;
                }
                return super.onMediaButtonEvent(key);
            }
        }, main);
        last = this;
    }

    private void run(ShowNow.Cmd cmd, long pos) {
        ShowNow n = now;
        JSONObject m = n == null ? null : n.message(cmd, pos);
        Log.i(LuchService.TAG, "media session: " + cmd + (m == null ? " (not taken)" : " -> " + m.optString("t")));
        if (m != null) act.act(n, m);
    }

    /** The show now; from any thread. Nothing changes when the system would show the same. */
    void show(ShowNow n) {
        main.post(() -> {
            if (released || n == null) return;
            if (front != this) {   // the show that changed last is in front, even when nothing else changed
                if (front != null && !front.released) front.session.setActive(false);
                front = this;
                if (n.same(now)) session.setActive(true);
            }
            if (n.same(now)) return;
            boolean newArt = !n.art.equals(artUrl);
            boolean newText = now == null || !n.title.equals(now.title) || !n.subtitle.equals(now.subtitle)
                    || n.durMs != now.durMs;
            now = n;
            if (newArt) {
                artUrl = n.art;
                art = null;
                if (!n.art.isEmpty()) loadArt(n.art);
            }
            if (newArt || newText) metadata();   // the picture is not sent again with every position
            session.setPlaybackState(new PlaybackState.Builder()
                    .setActions(n.actions)
                    .setState(n.state, n.posMs, n.speed, SystemClock.elapsedRealtime())
                    .build());
            if (!session.isActive()) session.setActive(true);
        });
    }

    private void metadata() {
        ShowNow n = now;
        MediaMetadata.Builder b = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, n.title)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, n.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, n.subtitle)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, n.subtitle)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, n.durMs);
        if (art != null) b.putBitmap(MediaMetadata.METADATA_KEY_ART, art);
        session.setMetadata(b.build());
    }

    /** The picture, at most {@link #ART_MAX} pixels a side; the link was checked for its sender (MediaLink.check). */
    private void loadArt(String url) {
        new Thread(() -> {
            // a mirror's cover is the sender's link: a link-local IPv6 one through its control connection
            // (PROTOCOL.md 2); a video's poster went through its own already
            MirrorSession m = MirrorSession.current;
            final Bitmap result = fetchPicture(SenderPath.fetchUrl(m == null ? null : SenderPath.of(m.control), url), ART_MAX);
            main.post(() -> {
                if (released || !url.equals(artUrl) || result == null) return;
                art = result;
                metadata();
            });
        }, "luch-session-art").start();
    }

    /**
     * A picture from {@code url} (checked for its sender already: MediaLink.check), at most {@code max} pixels a side,
     * or null. Blocks: off the main thread only.
     */
    static Bitmap fetchPicture(String url, int max) {
        Bitmap b = null;
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(4000);
            c.setReadTimeout(6000);
            c.setInstanceFollowRedirects(false);   // a redirect could lead past the link's check
            byte[] bytes;
            try (InputStream in = c.getInputStream()) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                for (int r; (r = in.read(buf)) > 0; ) {
                    out.write(buf, 0, r);
                    if (out.size() > 8 << 20) throw new java.io.IOException("picture over 8 MB");
                }
                bytes = out.toByteArray();
            } finally {
                c.disconnect();
            }
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
            int sample = 1;
            while (Math.max(o.outWidth, o.outHeight) / sample > max * 2) sample *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            b = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
            if (b != null && Math.max(b.getWidth(), b.getHeight()) > max) {
                float k = max / (float) Math.max(b.getWidth(), b.getHeight());
                b = Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * k)),
                        Math.max(1, Math.round(b.getHeight() * k)), true);
            }
        } catch (Exception | OutOfMemoryError e) {
            Log.i(LuchService.TAG, "no picture (" + e.getClass().getSimpleName() + ")");
        }
        return b;
    }

    void release() {
        main.post(() -> {
            if (released) return;
            released = true;
            session.setActive(false);
            session.release();
            if (last == this) last = null;
            if (front == this) front = null;
        });
    }

    /** For the tests: what the system's controller sees. */
    MediaSession.Token token() {
        return session.getSessionToken();
    }
}
