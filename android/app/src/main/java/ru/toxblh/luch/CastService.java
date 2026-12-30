// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * "Show on TV": what another app shared goes to a receiver the way a computer casts it (SharePlan): photos, a video or
 * a sound, a PDF, a link, YouTube. The files stay where they are and are served from here (ShareServer) while the
 * receiver shows them, over this phone's control connection to it (Link: paired over TLS, so the TV asks only once).
 * A notification says what is on which TV, and turns photos and pages or pauses a video. One show at a time.
 */
public class CastService extends Service {
    private static final String TAG = "Luch";
    private static final String CHANNEL = "cast";
    private static final int NOTIFICATION = 4;
    private static final String ACTION_STOP = "ru.toxblh.luch.CAST_STOP", ACTION_NEXT = "ru.toxblh.luch.CAST_NEXT",
            ACTION_PREV = "ru.toxblh.luch.CAST_PREV", ACTION_TOGGLE = "ru.toxblh.luch.CAST_TOGGLE",
            ACTION_BLANK = "ru.toxblh.luch.CAST_BLANK";
    private static volatile Session current;

    /** What the share screen shows until the TV shows the thing; called on the main thread. */
    interface Progress {
        void status(String text);

        /** Null: it is on the TV. Else why not; {@code forgettable}: the TV's pairing could be forgotten and tried again. */
        void done(String error, boolean forgettable);
    }

    static volatile Progress progress;

    /**
     * The gallery's extras on a share to ShareActivity and on to here: the photo up first, a video sent paused, and
     * each file's type and name (the gallery knows them; asking each file's app again would take a while for 200).
     */
    static final String EXTRA_INDEX = "ru.toxblh.luch.extra.INDEX", EXTRA_PAUSED = "ru.toxblh.luch.extra.PAUSED",
            EXTRA_TYPES = "ru.toxblh.luch.extra.TYPES", EXTRA_NAMES = "ru.toxblh.luch.extra.NAMES",
            EXTRA_TO = "ru.toxblh.luch.extra.TO";

    /** What the gallery and the share screen watch: the show began, turned, played, ended. On the main thread. */
    interface Watcher {
        void changed();
    }

    private static final List<Watcher> WATCHERS = new java.util.concurrent.CopyOnWriteArrayList<>();

    static void watch(Watcher w) {
        WATCHERS.add(w);
    }

    static void unwatch(Watcher w) {
        WATCHERS.remove(w);
    }

    /** What is on the TV now, as the gallery shows it. */
    static final class Now {
        final String tv, receiverId;
        /** It is on the TV (else still connecting, pairing, or asking); {@code loading}: the next thing is on its way. */
        final boolean showing, loading;
        final SharePlan.Kind kind;
        /** The file up on the TV: the photo there, or the video; null once a video of the gallery's has played to its end. */
        final Uri up;
        /** Whether the last turn came from the TV (its remote), not from this phone. */
        final boolean turnedOnTv;
        /** How many turns the TV (or the notification) made in this show: the gallery follows each new one once. */
        final int tvTurns;
        final boolean paused, playing;
        /** A video's position (s) at {@code atMs} (SystemClock.elapsedRealtime), its length (0: unknown) and rate. */
        final double pos, dur, rate;
        final long atMs;
        /** A video's sound tracks and subtitles, the chosen ones, and the size it plays at on the TV. */
        final MediaTracks tracks;
        /** Photos turn by themselves (the phone turns the TV every {@link #SLIDE_MS}). */
        final boolean slideshow;
        /** How far into the photo up the TV looks (photo_view); {@code tvViews}: how many times the TV moved it. */
        final PhotoView view;
        final int tvViews;
        /** A document's page up (from 0), its pages (0: not counted yet), and whether the TV is black instead. */
        final int page, pages;
        final boolean blanked;
        /** What it waits for (the TV's Allow, the pairing code), null when nothing. */
        final String status;
        /**
         * The show keeps the TV's levels current (TvLevels need not ask): it goes by Luch's receiver, or to a TV
         * without Luch whose way tells them; not a show by another way beside a Luch receiver.
         */
        final boolean keepsLevels;

        private Now(Session s) {
            tv = s.to.name;
            status = s.status;
            receiverId = s.to.id;
            keepsLevels = !s.isOther || OtherTvs.isOther(s.to.id);
            showing = s.showing;
            loading = s.awaiting > 0;
            SharePlan plan = s.plan;
            kind = plan == null ? null : plan.kind;
            Uri u = null;
            List<Uri> uris = s.uris;
            if (plan != null && !plan.things.isEmpty()) {
                int i = plan.kind == SharePlan.Kind.PHOTOS ? Math.max(0, Math.min(s.index, plan.things.size() - 1)) : 0;
                SharePlan.Thing t = plan.things.get(i);
                if (!t.isLink() && t.index < uris.size()) u = uris.get(t.index);
            }
            up = s.playedOut ? null : u;
            turnedOnTv = s.turnedOnTv;
            tvTurns = s.tvTurns;
            paused = s.paused;
            playing = "playing".equals(s.mediaState);
            pos = s.pos;
            dur = s.dur;
            rate = s.rate;
            atMs = s.posAt;
            tracks = s.tracks;
            slideshow = s.slideshow;
            view = s.view;
            tvViews = s.tvViews;
            page = s.index;
            pages = s.count;
            blanked = s.blanked;
        }

        /** Whether a document can turn {@code step} pages from here (the phone's Back and Next on the show's card). */
        boolean canTurn(int step) {
            return canTurn(kind, showing, page, pages, step);
        }

        static boolean canTurn(SharePlan.Kind kind, boolean showing, int page, int pages, int step) {
            if (kind != SharePlan.Kind.DOC || !showing || step == 0) return false;
            int to = page + step;
            return to >= 0 && (pages <= 0 || to < pages);
        }

        /** Where a video is now, moved on by the time since the TV said. */
        double position() {
            if (!playing) return pos;
            double p = pos + rate * (android.os.SystemClock.elapsedRealtime() - atMs) / 1000.0;
            return dur > 0 ? Math.min(dur, p) : p;
        }
    }

    /** The show going on, or null. */
    static Now now() {
        Session s = current;
        return s == null || s.ended ? null : new Now(s);
    }

    static void start(Context context, Luch.Receiver to, List<Uri> uris, String text) {
        start(context, to, uris, text, null);
    }

    /**
     * The ways to each TV a show was started for other than Luch's own (a TV without Luch: its ways; a Luch receiver:
     * its TV's ways beside Luch), and the way picked by hand for it, taken when it starts: the look that found them may
     * stop (and forget them) before the service runs. Which of them the show takes is known once its plan is
     * (OtherTvs.forShow).
     */
    private static final java.util.Map<String, Ways.Choice> CHOSEN = new java.util.concurrent.ConcurrentHashMap<>();

    /** As above; {@code from}: the share's intent, whose gallery extras (if any) go along. */
    static void start(Context context, Luch.Receiver to, List<Uri> uris, String text, Intent from) {
        CHOSEN.put(to.id, new Ways.Choice(OtherTvs.waysTo(to, Luch.receivers()), picked(context, to.id)));
        Intent i = new Intent(context, CastService.class).putExtra("id", to.id).putExtra("name", to.name)
                .putExtra("addr", to.address).putStringArrayListExtra("addrs", new ArrayList<>(to.addresses))
                .putExtra("port", to.port).putExtra("tls", to.tlsPort)
                .putExtra(Intent.EXTRA_TEXT, text);
        if (from != null && from.getStringArrayExtra(EXTRA_TYPES) != null) {
            i.putExtra(EXTRA_INDEX, from.getIntExtra(EXTRA_INDEX, 0)).putExtra(EXTRA_PAUSED, from.getBooleanExtra(EXTRA_PAUSED, false))
                    .putExtra(EXTRA_TYPES, from.getStringArrayExtra(EXTRA_TYPES)).putExtra(EXTRA_NAMES, from.getStringArrayExtra(EXTRA_NAMES));
        }
        if (!uris.isEmpty()) {
            ClipData clip = ClipData.newRawUri("shared", uris.get(0));
            for (int k = 1; k < uris.size(); k++) clip.addItem(new ClipData.Item(uris.get(k)));
            i.setClipData(clip);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);   // the share gave this app the files; the service gets them too
        }
        Compat.startForegroundService(context, i);
    }

    /** The way picked by hand for TV {@code id} in "Other ways…" (StatusActivity), or null for the automatic one. */
    static String picked(Context context, String id) {
        return context.getSharedPreferences("luch", MODE_PRIVATE).getString("way_" + id, null);
    }

    /** The share screen gave up waiting (Cancel), or the gallery's Stop. */
    static void cancel() {
        Session s = current;
        if (s != null) s.stop();
    }

    /**
     * The kind of what this phone shows through this service, for "Move to" (Handover.moves, PROTOCOL.md 4p):
     * "media" while a video plays or is paused on {@code receiverId}, else null (nothing, still starting, ended or
     * failed, photos and documents, or a move already under way).
     */
    static String movable(String receiverId) {
        Session s = current;
        if (s == null || s.ended || !s.showing || s.movingTo != null || s.plan == null) return null;
        if (s.plan.kind != SharePlan.Kind.MEDIA || !s.to.id.equals(receiverId)) return null;
        String st = s.mediaState;
        return "ended".equals(st) || "error".equals(st) ? null : "media";
    }

    /**
     * "Move to ▸ {@code to}" (PROTOCOL.md 4p): the video goes to {@code to} at the place, speed and tracks it has on
     * the TV it plays on, the new TV first; the old one is stopped once the new one plays, and the person reads how it
     * went. False when there is nothing to move ({@link #movable}) or the way to {@code to} is gone.
     */
    static boolean move(Context context, Luch.Receiver to) {
        Session s = current;
        if (s == null || movable(s.to.id) == null || s.to.id.equals(to.id)) return false;
        // a video: the way picked by hand when it plays one, else the best (Luch's own on a Luch receiver)
        OtherTv other = OtherTvs.forShow(to, OtherTvs.waysTo(to, Luch.receivers()), picked(context, to.id), "media");
        if (other == null && OtherTvs.isOther(to.id)) return false;
        // what plays now, as the gallery last changed it: the new TV gets the same thing
        List<Uri> uris;
        List<SharePlan.Shared> shared;
        int startIndex;
        synchronized (s) {
            if (s.lastState == null) return false;
            uris = s.uris;
            shared = s.shared;
            startIndex = s.startIndex;
        }
        Session next = new Session(s.service, to, uris, s.text);
        next.other = other;
        next.isOther = other != null;
        next.shared = shared;
        next.startIndex = startIndex;
        next.movedFrom = s;
        next.move = new ShowMove(s.to.name, to.name, new ShowMove.Actions() {
            @Override
            public void stopOld() {
                // the new show is the one this service shows from now; the old one ends without words
                current = next;
                s.movingTo = null;
                s.stop();
                next.notifyState();
            }

            @Override
            public void stopNew() {
                TvLink l = next.link;
                if (l == null) return;
                try {
                    l.send(new JSONObject().put("t", "stop"));
                } catch (IOException | JSONException ignored) {
                    // gone already
                }
            }

            @Override
            public void say(String text) {
                next.say(MoveWords.local(next.service, text, to.name, s.to.name));
            }
        });
        s.movingTo = next;
        s.status = s.service.getString(R.string.move_moving, to.name);   // "Moving to …" until the move is over
        s.notifyState();
        new Thread(next::run, "luch-move").start();
        return true;
    }

    /**
     * The gallery's share: {@code uris} with their types and names, the one at {@code index} up first ({@code
     * paused}: a video waits for Play), for ShareActivity, which picks the TV as for any share.
     */
    static Intent share(Context c, List<Uri> uris, List<SharePlan.Shared> shared, int index, boolean paused) {
        String[] types = new String[shared.size()], names = new String[shared.size()];
        for (int i = 0; i < types.length; i++) {
            types[i] = shared.get(i).mime;
            names[i] = shared.get(i).name;
        }
        ClipData clip = ClipData.newRawUri("gallery", uris.get(0));
        for (int k = 1; k < uris.size(); k++) clip.addItem(new ClipData.Item(uris.get(k)));
        Intent i = new Intent(c, ShareActivity.class).setAction(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, new ArrayList<>(uris))
                .putExtra(EXTRA_INDEX, index).putExtra(EXTRA_PAUSED, paused)
                .putExtra(EXTRA_TYPES, types).putExtra(EXTRA_NAMES, names)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.setClipData(clip);
        return i;
    }

    /** What was shared, from the gallery's extras when it says (and for every file), else asked of each file's app. */
    static List<SharePlan.Shared> describe(Context c, List<Uri> uris, Intent intent) {
        String[] types = intent == null ? null : intent.getStringArrayExtra(EXTRA_TYPES);
        String[] names = intent == null ? null : intent.getStringArrayExtra(EXTRA_NAMES);
        if (types == null || names == null || types.length != uris.size() || names.length != uris.size()) {
            return describe(c, uris);
        }
        List<SharePlan.Shared> out = new ArrayList<>();
        for (int i = 0; i < types.length; i++) out.add(new SharePlan.Shared(types[i], names[i]));
        return out;
    }

    /**
     * The gallery's next thing on the show going on (any TV it is on, connecting or showing): the TV is given it over
     * the same connection, so nothing is asked again. False when nothing is being shown: ShareActivity starts a show.
     */
    static boolean replace(List<Uri> uris, List<SharePlan.Shared> shared, int index, boolean paused) {
        Session s = current;
        if (s == null || s.ended) return false;
        s.replace(new ArrayList<>(uris), new ArrayList<>(shared), index, paused);
        return true;
    }

    /** The show card's Back (-1) and Next (+1) of a document: the same as the notification's. */
    static void page(int step) {
        Session s = current;
        if (s != null && !s.ended && step != 0) s.button(step > 0 ? ACTION_NEXT : ACTION_PREV);
    }

    /** The show card's black screen of a document, on and off. */
    static void blank() {
        Session s = current;
        if (s != null && !s.ended) s.button(ACTION_BLANK);
    }

    /** The gallery turned to photo {@code index} of the list on the TV. */
    static void turn(int index) {
        Session s = current;
        if (s != null) s.turn(index);
    }

    /**
     * The gallery's video buttons: "play", "pause", "toggle", "seek" to {@code value} s, "skip" by {@code value} s,
     * "rate" to {@code value}.
     */
    static void media(String what, double value) {
        Session s = current;
        if (s != null) s.media(what, value, null);
    }

    /** The gallery's choice of a sound track ("audio") or subtitles ("sub", null {@code id}: off). */
    static void track(String what, String id) {
        Session s = current;
        if (s != null) s.media(what, 0, id);
    }

    /** The gallery's pinch on the photo up: the TV looks there too (photo_view, PROTOCOL.md 4a). */
    static void view(PhotoView v) {
        Session s = current;
        if (s != null) s.view(v);
    }

    /** How long each photo stays up in a slideshow. */
    static final long SLIDE_MS = 5000;

    /**
     * The text for a receiver's refusal or stop before the show came up (its {@code code}, its stop's reason): a
     * string with the TV's name, or 0 for the generic "could not show it: <code>".
     */
    static int failureText(String code) {
        switch (code) {
            case "busy":
                return R.string.cast_busy;
            case "screen_not_shown":
                return R.string.cast_screen_never;
            case "replaced":
                return R.string.cast_replaced;
            case "airplay_locked":
                return R.string.cast_airplay_locked;
            case "airplay_wrong_code":
                return R.string.cast_airplay_wrong_code;
            case "airplay_code_gone":
                return R.string.cast_airplay_code_gone;
            default:
                return 0;
        }
    }

    /** The photos on the TV turn by themselves, one every {@link #SLIDE_MS}, round to the first after the last. */
    static void slideshow(boolean on) {
        Session s = current;
        if (s != null) s.slideshow(on);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Session s = current;
        String action = intent == null ? ACTION_STOP : intent.getAction();
        if (action != null) {
            if (s == null) {
                stopSelf();
            } else if (ACTION_STOP.equals(action)) {
                s.stop();
            } else {
                s.button(action);
            }
            return START_NOT_STICKY;
        }
        List<String> addrs = intent.getStringArrayListExtra("addrs");
        if (addrs == null || addrs.isEmpty()) addrs = java.util.Collections.singletonList(intent.getStringExtra("addr"));
        Luch.Receiver to = new Luch.Receiver(intent.getStringExtra("id"), intent.getStringExtra("name"), "",
                addrs, intent.getIntExtra("port", Luch.PORT), "", intent.getIntExtra("tls", 0));
        List<Uri> uris = new ArrayList<>();
        ClipData clip = intent.getClipData();
        for (int i = 0; clip != null && i < clip.getItemCount(); i++) {
            if (clip.getItemAt(i).getUri() != null) uris.add(clip.getItemAt(i).getUri());
        }
        if (s != null) s.stop();
        Session next = new Session(this, to, uris, intent.getStringExtra(Intent.EXTRA_TEXT));
        next.choice = CHOSEN.remove(to.id);
        next.isOther = OtherTvs.isOther(to.id);
        if (intent.getStringArrayExtra(EXTRA_TYPES) != null) {
            next.shared = describe(this, uris, intent);
            next.startIndex = intent.getIntExtra(EXTRA_INDEX, 0);
            next.startPaused = intent.getBooleanExtra(EXTRA_PAUSED, false);
        }
        current = next;
        next.notifyState();
        new Thread(next::run, "luch-cast").start();
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** Why {@code tv} shows nothing, in words. */
    static String problem(Context c, SharePlan.Problem p, String tv) {
        switch (p) {
            case NO_LINK: return c.getString(R.string.cast_no_link);
            case WEB_PAGE: return c.getString(R.string.cast_web_page);
            case NO_MODE: return c.getString(R.string.cast_no_mode, tv);
            case NO_YOUTUBE: return c.getString(R.string.cast_no_youtube, tv);
            default: return c.getString(R.string.cast_unsupported);
        }
    }

    /** A shared file's type and name, as the app it came from tells them. */
    static SharePlan.Shared describe(Context c, Uri uri) {
        String name = "";
        try (Cursor q = c.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (q != null && q.moveToFirst() && q.getString(0) != null) name = q.getString(0);
        } catch (RuntimeException ignored) {
            // some apps' providers answer no queries
        }
        if (name.isEmpty()) name = uri.getLastPathSegment() == null ? "" : uri.getLastPathSegment();
        return new SharePlan.Shared(c.getContentResolver().getType(uri), name);
    }

    /** What was shared, as files. */
    static List<SharePlan.Shared> describe(Context c, List<Uri> uris) {
        List<SharePlan.Shared> out = new ArrayList<>();
        for (Uri u : uris) out.add(describe(c, u));
        return out;
    }

    /** A conversion's playlists and pieces on the share server. */
    private static ShareServer.Tree tree(ConvertJob j) {
        return new ShareServer.Tree() {
            @Override
            public byte[] get(String path) throws IOException {
                return j.serve(path);
            }

            @Override
            public String type(String path) {
                if (path.endsWith(".vtt")) return "text/vtt; charset=utf-8";
                if (path.endsWith(".mks")) return "video/x-matroska";
                return path.endsWith(".m3u8") ? Convert.HLS : "video/mp4";
            }
        };
    }

    /** A shared file, served from where the share left it: a seek opens it again from that byte. */
    static ShareServer.Source file(Context c, Uri uri) {
        long length = -1;
        try (AssetFileDescriptor afd = c.getContentResolver().openAssetFileDescriptor(uri, "r")) {
            if (afd != null) length = afd.getLength();
        } catch (IOException | RuntimeException ignored) {
            // asked again when fetched
        }
        if (length < 0) {
            try (Cursor q = c.getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
                if (q != null && q.moveToFirst() && !q.isNull(0)) length = q.getLong(0);
            } catch (RuntimeException ignored) {
                // unknown then: sent whole, without seeking
            }
        }
        final long size = length;
        return new ShareServer.Source() {
            @Override
            public long length() {
                return size;
            }

            @Override
            public InputStream open(long from) throws IOException {
                InputStream in = c.getContentResolver().openInputStream(uri);
                if (in == null) throw new IOException("cannot open " + uri);
                for (long left = from; left > 0; ) {
                    long n = in.skip(left);   // a file's stream seeks
                    if (n <= 0) {
                        if (in.read() < 0) break;
                        n = 1;
                    }
                    left -= n;
                }
                return in;
            }
        };
    }

    /**
     * Fitted photos made one after another, off the show's thread: each session's in the order of their distance from
     * the photo shown, cancelled when it ends, its folder deleted after.
     */
    private static final java.util.concurrent.ExecutorService FITTING =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "luch-photo-fit");
                t.setDaemon(true);
                return t;
            });

    /** The JPEGs made for one session live in a folder of its own, deleted when it ends; older ones at a start. */
    static File fitDir(Context c) {
        File root = new File(c.getCacheDir(), "share-jpeg");
        long now = System.currentTimeMillis();
        File[] old = root.listFiles();
        for (int i = 0; old != null && i < old.length; i++) {
            if (now - old[i].lastModified() > 6 * 3600_000L) deleteTree(old[i]);   // a session that died with the app
        }
        return new File(root, Long.toHexString(System.nanoTime()) + "-" + Integer.toHexString(System.identityHashCode(root)));
    }

    static void deleteTree(File f) {
        File[] in = f.listFiles();
        for (int i = 0; in != null && i < in.length; i++) deleteTree(in[i]);
        f.delete();
    }

    /** Told why a photo could not be made to fit (it then goes as it is). */
    interface NotFitted {
        void why(String kind);
    }

    /** Makes {@code src}'s JPEG; anything that goes wrong is said when the TV asks for it, never a crash here. */
    private static void make(ShareServer.Source src) {
        try {
            src.open(0).close();
        } catch (Throwable e) {
            // the TV's request tries again and says why
        }
    }

    /** As the {@code jpeg} with a folder and a NotFitted, in a folder of its own (tests). */
    static ShareServer.Source jpeg(Context c, Uri uri, boolean fit) {
        return jpeg(c, uri, fit, fitDir(c), null);
    }

    /**
     * A photo as a JPEG made here when first asked, in {@code dir} (the session's: a link shared again, or a photo
     * edited in place, is never an old picture): for a Luch receiver that does not read it (a HEIC or an AVIF,
     * PROTOCOL.md 4a) at its full size unless that is more than a quarter of this phone's heap; for a DLNA or AirPlay
     * TV ({@code fit}) every photo, within PhotoFit's 3840x2160, sRGB, without an Ultra HDR gain map, baseline. Upright:
     * ImageDecoder turns it by its EXIF; before Android 9 (fitted only) BitmapFactory and PhotoFit.exifTurn. A fitted
     * one that cannot be made goes as the original when that is a JPEG, {@code notFitted} told the kind of failure.
     */
    static ShareServer.Source jpeg(Context c, Uri uri, boolean fit, File dir,
                                   NotFitted notFitted) {
        File out = new File(dir, Integer.toHexString(uri.toString().hashCode()) + (fit ? "-fit" : "") + ".jpg");
        return new ShareServer.Source() {
            private volatile ShareServer.Source original;

            @Override
            public long length() {
                ShareServer.Source o = original;
                if (o != null) return o.length();
                if (fit && !out.isFile()) {
                    try {
                        open(0).close();   // the TV's first request waits for it: then it has a length
                    } catch (IOException e) {
                        return -1;
                    }
                    o = original;
                    if (o != null) return o.length();
                }
                return out.isFile() ? out.length() : -1;
            }

            @Override
            public InputStream open(long from) throws IOException {
                ShareServer.Source o = original;
                if (o != null) return o.open(from);
                synchronized (this) {
                    o = original;
                    if (o != null) return o.open(from);
                    if (!out.isFile() || out.length() == 0) {
                        try {
                            convert(c, uri, out, fit);
                        } catch (IOException | RuntimeException | OutOfMemoryError e) {
                            if (!fit || !"image/jpeg".equals(ImageTypes.normal(c.getContentResolver().getType(uri)))) {
                                throw e instanceof IOException ? (IOException) e : new IOException(e.getClass().getSimpleName());
                            }
                            // its kind only: a message may hold the file's path or name
                            String why = e.getClass().getSimpleName();
                            Log.w(TAG, "photo not made to fit, sent as it is: " + why);
                            if (notFitted != null) notFitted.why(why);
                            original = o = file(c, uri);
                            return o.open(from);
                        }
                    }
                }
                InputStream in = new java.io.FileInputStream(out);
                if (from > 0 && in.skip(from) < from) throw new IOException("short");
                return in;
            }
        };
    }

    private static void convert(Context c, Uri uri, File out, boolean fit) throws IOException {
        if (android.os.Build.VERSION.SDK_INT < 28 && !fit) throw new IOException("no ImageDecoder");
        File dir = out.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("no cache");
        long t0 = SystemClock.elapsedRealtime();
        android.graphics.Bitmap b;
        int[] was = new int[2];
        try {
            b = android.os.Build.VERSION.SDK_INT >= 28 ? decode(c, uri, fit, was) : decodeOld(c, uri, was);
        } catch (OutOfMemoryError e) {
            throw new IOException("too big to convert");
        }
        if (b == null) throw new IOException("cannot decode");
        File part = File.createTempFile(out.getName(), ".part", dir);
        try (java.io.OutputStream o = new java.io.FileOutputStream(part)) {
            // Android 14 writes a bitmap with a gain map as an Ultra HDR JPEG: the TV gets a plain one
            if (android.os.Build.VERSION.SDK_INT >= 34 && b.hasGainmap()) b.setGainmap(null);
            if (!b.compress(android.graphics.Bitmap.CompressFormat.JPEG, fit ? PhotoFit.QUALITY : 92, o)) {
                throw new IOException("not encoded");
            }
        } finally {
            if (fit) {
                Log.i(TAG, "photo made to fit: " + was[0] + "x" + was[1] + " → "
                        + b.getWidth() + "x" + b.getHeight() + ", " + part.length() / 1024 + " KB in "
                        + (SystemClock.elapsedRealtime() - t0) + " ms");
            }
            b.recycle();
        }
        if (!part.renameTo(out)) {
            part.delete();
            if (!out.isFile()) throw new IOException("cannot keep the JPEG");
        }
    }

    @android.annotation.TargetApi(28)
    private static android.graphics.Bitmap decode(Context c, Uri uri, boolean fit, int[] was) throws IOException {
        long budget = Runtime.getRuntime().maxMemory() / 4;
        return android.graphics.ImageDecoder.decodeBitmap(
                android.graphics.ImageDecoder.createSource(c.getContentResolver(), uri),
                (d, info, src) -> {
                    int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                    was[0] = w;
                    was[1] = h;
                    if (fit) {
                        int[] to = PhotoFit.size(w, h);
                        d.setTargetSize(to[0], to[1]);
                        d.setTargetColorSpace(android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB));
                    } else {
                        int sample = 1;
                        while ((long) (w / sample) * (h / sample) * 4 > budget) sample *= 2;
                        d.setTargetSampleSize(sample);
                    }
                    d.setAllocator(android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE);   // compress reads its pixels
                });
    }

    /** Before Android 9: BitmapFactory sampled down, scaled to fit and turned by the EXIF read here. */
    private static android.graphics.Bitmap decodeOld(Context c, Uri uri, int[] was) throws IOException {
        android.content.ContentResolver cr = c.getContentResolver();
        android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = cr.openInputStream(uri)) {
            android.graphics.BitmapFactory.decodeStream(in, null, o);
        }
        if (o.outWidth <= 0 || o.outHeight <= 0) throw new IOException("cannot decode");
        was[0] = o.outWidth;
        was[1] = o.outHeight;
        int turn;
        try (InputStream in = cr.openInputStream(uri)) {
            turn = in == null ? 0 : PhotoFit.exifTurn(new java.io.BufferedInputStream(in));
        }
        int[] to = PhotoFit.size(o.outWidth, o.outHeight);
        try {
            return inStrips(cr, uri, o.outWidth, o.outHeight, to, turn);
        } catch (IOException | RuntimeException e) {
            // a decoder that takes no regions of this one (an old one and a progressive JPEG): sampled whole
            Log.i(TAG, "photo made to fit whole: " + e.getClass().getSimpleName());
        }
        android.graphics.BitmapFactory.Options d = new android.graphics.BitmapFactory.Options();
        d.inSampleSize = PhotoFit.sample(o.outWidth, o.outHeight, to[0], to[1]);
        // never more than an eighth of the heap for the picture as decoded: a smaller JPEG, not an OutOfMemoryError
        long budget = Runtime.getRuntime().maxMemory() / 8;
        while ((long) (o.outWidth / d.inSampleSize) * (o.outHeight / d.inSampleSize) * 4 > budget) d.inSampleSize *= 2;
        android.graphics.Bitmap b;
        try (InputStream in = cr.openInputStream(uri)) {
            b = android.graphics.BitmapFactory.decodeStream(in, null, d);
        }
        if (b == null) return null;
        float scale = Math.min(1f, Math.min((float) to[0] / b.getWidth(), (float) to[1] / b.getHeight()));
        android.graphics.Matrix m = new android.graphics.Matrix();
        if (scale < 1f) m.postScale(scale, scale);
        if (turn != 0) m.postRotate(turn);
        if (m.isIdentity()) return b;
        android.graphics.Bitmap r = android.graphics.Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
        if (r != b) b.recycle();
        return r;
    }

    /** Rows of the original decoded at a time: a strip of a 50 MP photo is a few MB, never the whole of it. */
    static final int STRIP = 256;

    /**
     * The picture made {@code to} its size and turned upright, read a strip at a time (BitmapRegionDecoder) and drawn
     * scaled and turned into the one bitmap kept: the memory is the result's and a strip's, never the original's.
     */
    private static android.graphics.Bitmap inStrips(android.content.ContentResolver cr, Uri uri, int w, int h, int[] to,
                                                    int turn) throws IOException {
        android.graphics.BitmapRegionDecoder rd;
        try (InputStream in = cr.openInputStream(uri)) {
            if (in == null) throw new IOException("cannot open");
            rd = android.graphics.BitmapRegionDecoder.newInstance(in, false);
        }
        if (rd == null) throw new IOException("no region decoder");
        boolean sideways = turn == 90 || turn == 270;
        android.graphics.Bitmap out = android.graphics.Bitmap.createBitmap(sideways ? to[1] : to[0],
                sideways ? to[0] : to[1], android.graphics.Bitmap.Config.ARGB_8888);
        try {
            android.graphics.Canvas cv = new android.graphics.Canvas(out);
            if (turn == 90) cv.translate(to[1], 0);
            else if (turn == 180) cv.translate(to[0], to[1]);
            else if (turn == 270) cv.translate(0, to[0]);
            if (turn != 0) cv.rotate(turn);
            android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG);
            android.graphics.BitmapFactory.Options d = new android.graphics.BitmapFactory.Options();
            d.inSampleSize = PhotoFit.sample(w, h, to[0], to[1]);
            float sx = (float) to[0] / w, sy = (float) to[1] / h;
            for (int y = 0; y < h; y += STRIP) {
                int y2 = Math.min(h, y + STRIP);
                android.graphics.Bitmap strip = rd.decodeRegion(new android.graphics.Rect(0, y, w, y2), d);
                if (strip == null) throw new IOException("a strip not decoded");
                // edges on whole pixels of the result: no seam of half-covered rows between strips
                cv.drawBitmap(strip, null, new android.graphics.Rect(0, Math.round(y * sy), to[0], Math.round(y2 * sy)),
                        paint);
                strip.recycle();
            }
            return out;
        } catch (OutOfMemoryError e) {
            out.recycle();
            throw new IOException("too big");
        } catch (IOException | RuntimeException e) {
            out.recycle();
            throw e;
        } finally {
            rd.recycle();
        }
    }

    /** A picture or a PDF behind a link, relayed: the receiver fetches those from the sender only (PROTOCOL.md 4a). */
    private static ShareServer.Source relay(String url) {
        return new ShareServer.Source() {
            @Override
            public long length() {
                return -1;
            }

            @Override
            public InputStream open(long from) throws IOException {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(15000);
                return c.getInputStream();
            }
        };
    }

    /** The Content-Type a link's server says, null when it says nothing (or cannot be reached from here). */
    private static String typeOf(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("HEAD");
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setInstanceFollowRedirects(true);
            return c.getResponseCode() < 400 ? c.getContentType() : null;
        } catch (IOException | RuntimeException e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static final class Session implements Link.Ui {
        private final CastService service;
        private final Luch.Receiver to;
        private volatile List<Uri> uris;
        private final String text;
        private final Handler main = new Handler(Looper.getMainLooper());
        private volatile TvLink link;
        /**
         * The way the show takes other than Luch's, spoken to by OtherLink: a TV without Luch's (null when it was lost
         * before the show began), or the way picked by hand beside a Luch receiver; null for Luch's own.
         */
        volatile OtherTv other;

        /** A show by AirPlay: its failures may be a pairing step's (PairWords). */
        boolean airPlay() {
            OtherTv o = other;
            return o != null && OtherTv.AIRPLAY.equals(o.way);
        }

        /** The link is up (hello done): a failure after it is the show's, never a pairing step's. */
        private volatile boolean linked;

        /** A failure's words as an AirPlay pairing step's (PairWords), or null: none, or it is no pairing's. */
        private PairWords pairWords(String words) {
            return airPlay() && !linked ? PairWords.of(words) : null;
        }
        /** Whether the show goes by {@link #other}: a TV without Luch, or a way picked beside Luch that does it. */
        volatile boolean isOther;
        /** The ways taken when the show was started, from which the plan picks {@link #other} (null: a move's). */
        Ways.Choice choice;
        private ShareServer server;
        private volatile boolean ended, showing;
        private volatile SharePlan plan;
        private JSONObject shown, welcome;
        /** The photo or page up now, and how many there are (0: not counted). */
        private volatile int index, count;
        private volatile boolean paused;
        private volatile String status;
        /** An older receiver turns photos only by a new list, and stops the old one on this connection meanwhile. */
        private boolean oldPhotos, replacing;
        /** The gallery's: each file's type and name (null: asked of its app), the photo up first, a video paused. */
        List<SharePlan.Shared> shared;
        int startIndex;
        boolean startPaused;
        /**
         * The gallery's next things sent on this connection and not answered yet: until the answer, a stop "replaced"
         * on it is the receiver ending the last thing to show the next.
         */
        private volatile int awaiting;
        /** What the gallery asked for before the first thing was on the TV: sent once it is. */
        private Runnable queued;
        /** A turn of the gallery's before the first thing was on the TV (-1: none): made once it is, after {@code queued}. */
        private int queuedTurn = -1;
        /** Each file's link on the share server: a file sent again in the next list keeps it. */
        private final java.util.Map<String, String> served = new java.util.HashMap<>();
        /** This session's JPEGs (CastService.fitDir) and the ones still to make, cancelled at its end. */
        private File fitDir;
        private final List<java.util.concurrent.Future<?>> fits = new ArrayList<>();
        /** The photo up on the TV: the turns this phone sent, said back, told from the remote's. */
        private final PhotoTurns turns = new PhotoTurns(0);
        private volatile boolean turnedOnTv;
        private volatile int tvTurns;
        /** A video's state from its last media_state. */
        private volatile String mediaState = "";
        /** The gallery's video played to its end: nothing is on the TV, the show waits for the gallery's next thing. */
        private volatile boolean playedOut;
        private volatile double pos, dur, rate = 1;
        private volatile long posAt;
        private volatile MediaTracks tracks = MediaTracks.NONE;
        /**
         * The video's last media_state and when it was heard (SystemClock.elapsedRealtime); before any, what was sent
         * (its start, rate and paused, from when it was sent): where a move to another TV takes it from (4p).
         */
        private JSONObject lastState;
        private long lastStateAt;
        /** A move of this show to another TV under way: the show to that TV, until the move is over. */
        private volatile Session movingTo;
        /** A show moved here from {@code movedFrom}: the move, and what this TV is asked to start (4p). */
        private ShowMove move;
        private Handover.Plan movePlan;
        /** The video converted here for this TV (4b), and whether it was sent again converted after a cannot_decode. */
        private volatile ConvertJob conv;
        private volatile boolean convertedRetry;
        /** Counts the media sent: a conversion finished for one replaced since is dropped. */
        private volatile int mediaGen;
        private Session movedFrom;
        private volatile boolean slideshow;
        private volatile PhotoView view = PhotoView.FIT, wantView;
        private volatile int tvViews;
        /** The receiver answered photo_view unknown (older than zoom): the phone stops asking. */
        private volatile boolean noZoom;
        private boolean viewQueued;
        private final Runnable slide = this::slideOn;
        private final Runnable nothingMore = this::stop;
        /** One thread sends the gallery's turns, in order. */
        private final java.util.concurrent.ExecutorService sends = java.util.concurrent.Executors.newSingleThreadExecutor();
        /**
         * The show for the media notification, the lock screen and the system's media controls (CastNow); made on the
         * main thread, active while the TV shows the thing. Its VolumeProvider is the TV's volume (PROTOCOL.md 4e),
         * once the TV told a level: the phone's volume keys then turn the TV's.
         */
        private final android.media.session.MediaSession media;
        private ShowNow mediaNow;
        private android.media.VolumeProvider volumeKeys;
        /** The TV's volume as last heard (welcome, volume lines), -1 before; read and written on the main thread. */
        private int volumeLevel = -1;
        private boolean volumeMuted;
        /** The volume asked and not sent yet (level -1: none), held: this; and the thread that sends it. */
        private int volumeWantedLevel = -1, volumeWantedSteps;
        private Boolean volumeWantedMuted;
        private boolean volumeQueued;
        private final java.util.concurrent.ExecutorService volumes = java.util.concurrent.Executors.newSingleThreadExecutor();
        private static final String STOP_ACTION = "stop", MOVE_ACTION = "move", BLANK_ACTION = "blank";
        /** A presentation's screen is black on the TV (PROTOCOL.md 4h; a TV without Luch: a black picture). */
        private volatile boolean blanked;
        /** A PDF's pages made into pictures here for a TV without Luch (luchd's Slides), and what draws them. */
        private volatile Slides slides;
        private volatile PdfPages pdfPages;

        Session(CastService service, Luch.Receiver to, List<Uri> uris, String text) {
            this.service = service;
            this.to = to;
            this.uris = uris;
            this.text = text;
            status = service.getString(R.string.cast_connecting, to.name);
            media = new android.media.session.MediaSession(service, "Luch cast");
            //noinspection deprecation: needed up to Android 7.1, always on later
            media.setFlags(android.media.session.MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                    | android.media.session.MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
            media.setSessionActivity(PendingIntent.getActivity(service, 0,
                    new Intent(service, StatusActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
            media.setCallback(new android.media.session.MediaSession.Callback() {
                @Override
                public void onPlay() {
                    command(ShowNow.Cmd.PLAY, 0);
                }

                @Override
                public void onPause() {
                    command(ShowNow.Cmd.PAUSE, 0);
                }

                @Override
                public void onSeekTo(long pos) {
                    command(ShowNow.Cmd.SEEK, pos);
                }

                @Override
                public void onFastForward() {
                    command(ShowNow.Cmd.FORWARD, 0);
                }

                @Override
                public void onRewind() {
                    command(ShowNow.Cmd.BACK, 0);
                }

                @Override
                public void onSkipToNext() {
                    command(ShowNow.Cmd.NEXT, 0);
                }

                @Override
                public void onSkipToPrevious() {
                    command(ShowNow.Cmd.PREV, 0);
                }

                @Override
                public void onStop() {
                    command(ShowNow.Cmd.STOP, 0);
                }

                /** "Stop sending": Android 13+ draws a media notification's buttons from the session, not its actions. */
                @Override
                public void onCustomAction(String action, android.os.Bundle extras) {
                    if (STOP_ACTION.equals(action)) stop();
                    if (BLANK_ACTION.equals(action)) button(ACTION_BLANK);
                    if (MOVE_ACTION.equals(action)) {
                        service.startActivity(new Intent(service, StatusActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                | Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(StatusActivity.EXTRA_MOVE, to.id));
                    }
                }
            }, main);
        }

        /** A command of the notification, the lock screen or the system's controls (on the main thread). */
        private void command(ShowNow.Cmd cmd, long pos) {
            ShowNow n = mediaNow;
            JSONObject m = n == null || !showing || ended ? null : n.message(cmd, pos);
            if (m == null) return;
            switch (m.optString("t")) {
                case "media_cmd": {
                    String what = m.optString("do");
                    media(what, "seek".equals(what) ? m.optDouble("pos") : "skip".equals(what) ? m.optDouble("by") : 0, null);
                    break;
                }
                case "photo_index":
                case "doc_page": {
                    int to = m.optInt("photo_index".equals(m.optString("t")) ? "index" : "page");
                    button(to > n.index ? ACTION_NEXT : ACTION_PREV);
                    break;
                }
                case "stop":
                    stop();
                    break;
                default:
                    break;
            }
        }

        /** The TV's volume heard ({@code volume} line or the welcome's); from any thread. */
        private void heardVolume(JSONObject v) {
            if (v == null) return;
            double level = v.optDouble("level", Double.NaN);
            Object muted = v.opt("muted");
            main.post(() -> {
                if (!Double.isNaN(level)) volumeLevel = (int) Math.max(0, Math.min(100, Math.round(level)));
                if (muted instanceof Boolean) volumeMuted = (Boolean) muted;
                if (ended || volumeLevel < 0) return;
                if (volumeKeys == null) {
                    volumeKeys = new android.media.VolumeProvider(android.media.VolumeProvider.VOLUME_CONTROL_ABSOLUTE,
                            100, volumeLevel) {
                        @Override
                        public void onSetVolumeTo(int volume) {
                            setCurrentVolume(volume);
                            sendVolume(CastNow.volumeTo(volume));
                        }

                        @Override
                        public void onAdjustVolume(int direction) {
                            sendVolume(CastNow.volumeKey(direction, volumeMuted));
                        }
                    };
                    media.setPlaybackToRemote(volumeKeys);
                } else {
                    volumeKeys.setCurrentVolume(volumeLevel);
                }
            });
        }

        /**
         * On a thread of its own, so the gallery's turns never wait behind a Cast or DLNA TV's answer. A dragged bar
         * asks many levels: only the last goes. Key presses add up (each step is sent) and a mute is kept apart.
         */
        private void sendVolume(JSONObject m) {
            if (m == null) return;
            synchronized (this) {
                if (m.has("level")) volumeWantedLevel = m.optInt("level");
                if (m.has("step")) volumeWantedSteps += Integer.signum(m.optInt("step"));
                if (m.has("muted")) volumeWantedMuted = m.optBoolean("muted");
                if (volumeQueued) return;
                volumeQueued = true;
            }
            try {
                volumes.execute(this::sendVolumes);
            } catch (java.util.concurrent.RejectedExecutionException over) {
                // the show has ended
            }
        }

        /** What was asked since the last send: the mute, the level, then each step. On {@link #volumes}. */
        private void sendVolumes() {
            Boolean muted;
            int level, steps;
            synchronized (this) {
                muted = volumeWantedMuted;
                level = volumeWantedLevel;
                steps = volumeWantedSteps;
                volumeWantedMuted = null;
                volumeWantedLevel = -1;
                volumeWantedSteps = 0;
                volumeQueued = false;
            }
            try {
                if (link == null || ended) return;
                if (muted != null) link.send(new JSONObject().put("t", "volume").put("muted", muted));
                if (level >= 0) link.send(new JSONObject().put("t", "volume").put("level", level));
                for (int i = 0; i < Math.abs(steps) && !ended; i++) {
                    link.send(new JSONObject().put("t", "volume").put("step", Integer.signum(steps)));
                }
            } catch (IOException | JSONException e) {
                Log.i(TAG, "cast volume: " + e);
            }
        }

        /** The media session says what is up now (on the main thread). */
        private void mediaSessionNow() {
            SharePlan p = plan;
            if (!showing || p == null || p.things.isEmpty() || ended) {
                if (media.isActive()) media.setActive(false);
                return;
            }
            int i = p.kind == SharePlan.Kind.PHOTOS ? Math.max(0, Math.min(index, p.things.size() - 1)) : 0;
            String name = p.things.get(i).name;
            String position = p.kind == SharePlan.Kind.DOC
                    ? (count > 0 ? service.getString(R.string.cast_page_of, index + 1, count)
                            : service.getString(R.string.cast_page, index + 1))
                    : service.getString(R.string.cast_photo_of, index + 1, Math.max(1, count));
            boolean moving = "playing".equals(mediaState) && !paused;
            double at = moving ? pos + rate * (SystemClock.elapsedRealtime() - posAt) / 1000.0 : pos;
            if (dur > 0) at = Math.min(at, dur);
            ShowNow n = CastNow.show(p.kind, index, count, mediaState, paused, at, dur, rate, name, position,
                    service.getString(R.string.cast_notification, to.name));
            mediaNow = n;
            media.setMetadata(new android.media.MediaMetadata.Builder()
                    .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, n.title)
                    .putString(android.media.MediaMetadata.METADATA_KEY_DISPLAY_TITLE, n.title)
                    .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, n.subtitle)
                    .putString(android.media.MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, n.subtitle)
                    .putLong(android.media.MediaMetadata.METADATA_KEY_DURATION, n.durMs)
                    .build());
            android.media.session.PlaybackState.Builder state = new android.media.session.PlaybackState.Builder()
                    .setActions(n.actions)
                    .setState(n.state, n.posMs, n.speed, SystemClock.elapsedRealtime())
                    .addCustomAction(new android.media.session.PlaybackState.CustomAction.Builder(STOP_ACTION,
                            service.getString(R.string.action_stop_send), R.drawable.ic_stop).build());
            if (p.kind == SharePlan.Kind.DOC) {
                state.addCustomAction(new android.media.session.PlaybackState.CustomAction.Builder(BLANK_ACTION,
                        service.getString(blanked ? R.string.cast_unblank : R.string.cast_blank),
                        blanked ? R.drawable.ic_badge_mirror : R.drawable.ic_stop).build());
            }
            // "Move to ▸" (4p): Android 13+ draws the media notification's buttons from these, not its actions
            if (movable(to.id) != null) {
                state.addCustomAction(new android.media.session.PlaybackState.CustomAction.Builder(MOVE_ACTION,
                        service.getString(R.string.move_to), R.drawable.ic_cast).build());
            }
            media.setPlaybackState(state.build());
            if (!media.isActive()) media.setActive(true);
        }

        void run() {
            try {
                plan = SharePlan.of(shared != null ? shared : describe(service, uris), text).at(startIndex, startPaused);
                if (plan.needsType()) plan = plan.refine(typeOf(plan.things.get(0).url));
                if (plan.kind == SharePlan.Kind.NOTHING || plan.kind == SharePlan.Kind.MIRROR) {
                    fail(problem(plan.problem), false);
                    return;
                }
                if (choice != null) {
                    // which way: the one picked by hand when it does this, else the best that does (Ways.forShow)
                    // (the gallery turns from photos to videos on one connection: a way that does both)
                    String need = shared != null ? "photo+media" : plan.kind == SharePlan.Kind.YOUTUBE ? "apps" : plan.mode();
                    other = OtherTvs.forShow(to, choice.ways, choice.picked, need);
                    isOther = OtherTvs.isOther(to.id) || other != null;
                    // By another way the Luch receiver is never told to make room: this phone's own mirror to it ends
                    // first, as a show by Luch replaces it on the TV.
                    Sender.Session mirror = Sender.current;
                    if (other != null && !OtherTvs.isOther(to.id) && mirror != null && !mirror.ended
                            && to.id.equals(mirror.to.id)) {
                        Sender.stop();
                    }
                }
                if (isOther && other == null) {
                    fail(service.getString(R.string.cast_other_gone, to.name), false);
                    return;
                }
                if (isOther) {
                    OtherDiscovery.lan(service);
                    AirPlayPlay.ourName = Luch.name(service);   // how an AirPlay TV names this phone
                }
                link = isOther ? OtherLink.open(other) : Link.open(service, to);
                if (link instanceof OtherLink) ((OtherLink) link).diag(diag(), 10_000);
                if (ended) return;
                String mode = plan.mode();
                // the gallery may go from photos to a video on this connection: it says it wants both
                // "show": the TVs page hears what this TV shows while this phone shows on it (4o)
                welcome = link.hello(mode == null ? Link.helloFrom(service, "show")
                        : shared != null ? Link.helloFrom(service, "photo", "media", "show")
                        : Link.helloFrom(service, mode, "show"),
                        to.id, Link.pins(service), this);
                linked = true;
                heardVolume(welcome.optJSONObject("volume"));
                SharePlan.Problem p = plan.check(welcome);
                if (p != SharePlan.Problem.NONE) {
                    fail(problem(p), false);
                    return;
                }
                plan = plan.forReceiver(welcome, ImageProbe.types(service));
                // which way, to what, with what: a black screen on the TV is otherwise a silent log (no names, no links)
                Log.i(TAG, "show: " + plan.kind + " x" + plan.things.size() + " to "
                        + (isOther ? other.way + " (" + other.model + ")" : "a Luch receiver (" + welcome.optString("model") + ")")
                        + (plan.kind == SharePlan.Kind.PHOTOS ? ", " + photoKinds(plan) : ""));
                if (move != null) {
                    // the plan from where the old TV is now, not from the tap (4p); only a video moves
                    if (plan.kind != SharePlan.Kind.MEDIA) {
                        fail(null, false);
                        return;
                    }
                    movePlan = movedFrom.planForMove(isOther ? other.way : "luch");
                    plan = plan.moved(movePlan.start, movePlan.rate, movePlan.paused);
                }
                JSONObject msg = hdr(plan, plan.message(links()));
                // a TV without Luch is shown a PDF as its pages made into pictures here (luchd's album/deck)
                if (isOther && plan.kind == SharePlan.Kind.DOC) msg = slides(msg);
                shown = converted(plan, uris, msg, null, move != null);
                index = plan.index;
                turns.reset(index, SystemClock.uptimeMillis());   // the receiver says which photo is up once it shows it
                paused = plan.paused;
                if (plan.kind == SharePlan.Kind.MEDIA) {
                    synchronized (this) {
                        // before any media_state: loading at its start, no time gone by (4p)
                        lastState = new JSONObject().put("t", "media_state").put("state", paused ? "paused" : "loading")
                                .put("pos", plan.start).put("rate", plan.rate);
                        lastStateAt = SystemClock.elapsedRealtime();
                    }
                }
                JSONObject ready;
                if (move != null) {
                    // moved here: the new TV first, the old one stopped by the move once this one plays (4p)
                    JSONObject st = move.media(link, shown, movePlan, this::heard, this,
                            (sent, codec, at) -> convertedAfter(sent, codec, at, true));
                    if (st == null) {
                        movedAway();
                        end();
                        return;
                    }
                    ready = new JSONObject();
                } else {
                    try {
                        ready = link.request(shown, plan.readyType(), this);
                    } catch (Link.Failure f) {
                        // a TV that cannot decode it gets it once more, converted (4b)
                        JSONObject again = f.cannotDecode() == null ? null : convertedAfter(shown, f.cannotDecode(), -1, false);
                        if (again == null) throw f;
                        ready = link.request(again, plan.readyType(), this);
                    }
                }
                count = plan.kind == SharePlan.Kind.PHOTOS ? plan.things.size() : ready.optInt("pages", 0);
                status = null;
                Runnable next;
                int turnTo;
                // what the gallery asked for meanwhile goes out in the order it was asked: the next list, then a turn
                synchronized (this) {
                    showing = true;
                    next = queued;
                    queued = null;
                    turnTo = queuedTurn;
                    queuedTurn = -1;
                    if (next != null) later(next);
                    if (turnTo >= 0) turn(turnTo);
                }
                if (plan.skipped > 0 && move == null) {
                    say(service.getResources().getQuantityString(R.plurals.cast_skipped, plan.skipped, plan.skipped));
                }
                if (move == null) post(null, false);
                if (plan.kind == SharePlan.Kind.YOUTUBE) {
                    say(service.getString(R.string.cast_youtube, to.name));
                    end();
                    return;
                }
                notifyState();
                listen();
            } catch (Link.Refused r) {
                fail("cancelled".equals(r.reason) ? null : refusal(r), "other_device".equals(r.reason));
            } catch (Link.Failure f) {
                int text = failureText(f.code);
                long retry = f.said == null ? 0 : f.said.optLong("retry_s", 0);
                String step = f.said == null ? "" : f.said.optString("step", "");
                PairWords pw = pairWords(f.getMessage());
                // the AirPlay pairing step a busy TV or a wrong code was said at
                String at = airPlay() && !linked ? Hap.stepIn(f.getMessage()) : null;
                if ("airplay_locked".equals(f.code) && retry > 0) {
                    // how long the TV said it refuses new codes (LUCH-5J): nothing goes to it until then; the step
                    // that said it, when one did
                    int m = (int) ((retry + 59) / 60);
                    fail(step.isEmpty()
                            ? (retry < 90 ? service.getString(R.string.cast_airplay_locked_s, to.name, (int) retry)
                            : service.getString(R.string.cast_airplay_locked_min, to.name, m))
                            : (retry < 90 ? service.getString(R.string.cast_airplay_locked_s_at, to.name, (int) retry, step)
                            : service.getString(R.string.cast_airplay_locked_min_at, to.name, m, step)), false);
                } else if (pw != null) {
                    // an AirPlay pairing step that failed: what it means, with its step (as every sender names it)
                    fail(service.getString(pw.text(), pw.step), false);
                } else if ("airplay_wrong_code".equals(f.code)) {
                    fail(service.getString(R.string.cast_airplay_wrong_code, to.name, at != null ? at : Hap.M4), false);
                } else if ("busy".equals(f.code) && at != null) {
                    fail(service.getString(R.string.cast_busy_at, to.name, at), false);
                } else {
                    fail(text != 0 ? service.getString(text, to.name) : service.getString(R.string.cast_failed, f.getMessage()),
                            false);
                }
            } catch (InterruptedException e) {
                fail(null, false);
            } catch (LanRoute.InTheWay v) {
                Log.w(TAG, "cast failed: a VPN takes the local traffic: " + v.getCause());
                fail(ended ? null : v.getMessage(), false);
            } catch (Exception e) {
                // A TV without Luch that is off or refuses is its doing, not this app's: no error report then.
                if (!ended && !(isOther && e instanceof IOException)) {
                    Log.w(TAG, "cast failed", e);
                    Reports.error(service, "cast failed", e, null);
                } else if (!ended) {
                    Log.i(TAG, "cast to " + other.way + " failed: " + e);
                }
                PairWords pw = pairWords(e.getMessage());
                fail(ended ? null : pw != null ? service.getString(pw.text(), pw.step)
                        : service.getString(R.string.cast_failed, String.valueOf(e.getMessage())), false);
            }
        }

        /**
         * {@code msg}, the media message of {@code p}, with its file converted where this TV cannot play it as it is
         * (PROTOCOL.md 4b): the conversion's playlist in its src, {@code via:"sender"} (a Cast TV's master playlist; a
         * DLNA TV's named as its sink names HLS, the file as it is beside it for when it refuses the playlist).
         * {@code failed}: the codec the TV said it cannot decode. {@code moving}: a moved show, which starts later by
         * the time the conversion took to open. {@code msg} itself when nothing needs converting, for a link the TV
         * fetches itself, and when this phone cannot convert it (the person told why when the plan wanted it).
         */
        private JSONObject converted(SharePlan p, List<Uri> us, JSONObject msg, String failed, boolean moving)
                throws JSONException {
            if (p == null || p.kind != SharePlan.Kind.MEDIA || msg == null || server == null) return msg;
            // a Miracast TV's file is decoded on the phone itself (ScreenPlay): nothing to convert
            if (isOther && (OtherTv.MICE.equals(other.way) || OtherTv.MIRACAST.equals(other.way))) return msg;
            SharePlan.Thing t = p.things.get(0);
            if (t.isLink() || t.index >= us.size()) return msg;
            long t0 = SystemClock.elapsedRealtime();
            int gen = mediaGen;
            // a Luch receiver closes a link quiet for 30 s: kept alive while the conversion opens
            Thread alive = isOther ? null : new Thread(() -> {
                try {
                    while (!Thread.currentThread().isInterrupted()) {
                        Thread.sleep(10_000);
                        TvLink l = link;
                        if (l != null) l.send(new JSONObject().put("t", "ping"));
                    }
                } catch (InterruptedException | IOException | JSONException ignored) {
                    // done, or gone
                }
            }, "luch-conv-alive");
            if (alive != null) {
                alive.setDaemon(true);
                alive.start();
            }
            try {
                return convertedNow(p, us, msg, failed, moving, t, t0, gen);
            } finally {
                if (alive != null) alive.interrupt();
            }
        }

        private JSONObject convertedNow(SharePlan p, List<Uri> us, JSONObject msg, String failed, boolean moving,
                                        SharePlan.Thing t, long t0, int gen) throws JSONException {
            List<String> sink = isOther && OtherTv.DLNA.equals(other.way) ? Dlna.sink(other, 3000)
                    : Collections.<String>emptyList();
            JSONObject w = isOther ? Convert.tvWelcome(other.way, other.model, sink) : welcome;
            ConvertJob.Probed probed;
            ConvertJob job;
            Uri u = us.get(t.index);
            try {
                probed = ConvertJob.probe(service, u, ConvertJob.container(t.mime, t.name), file(service, u).length());
            } catch (IOException e) {
                Log.i(TAG, "not probed: " + e.getMessage());
                if (failed != null) say(service.getString(R.string.cast_not_converted, e.getMessage()));
                return msg;
            }
            try {
                job = ConvertJob.prepare(service, probed, w, failed, msg.optDouble("start", 0));
            } catch (IOException e) {
                Log.w(TAG, "not converted: " + e.getMessage());
                say(service.getString(R.string.cast_not_converted, e.getMessage()));
                return msg;
            }
            if (job == null) return msg;
            if (ended || gen != mediaGen) {
                // the show ended, or the gallery sent the next video meanwhile
                job.close();
                return msg;
            }
            closeConv();
            conv = job;
            String base = server.share(tree(job), link.localAddress().getHostAddress());
            boolean cast = isOther && OtherTv.CAST.equals(other.way);
            if (cast && probed.probe.v != null && probed.probe.a.size() > 1) job.idle();   // it plays the master's parts
            // a Luch receiver's playlist: with the film's text subtitles as renditions where it has any (PROTOCOL.md 4b)
            String entry = cast ? "master.m3u8" : isOther ? "index.m3u8" : job.entry();
            if (isOther && !cast) job.noSubtitles();   // nothing fetches them
            JSONObject src = Convert.src(base + entry, probed.probe, job.plan);
            JSONObject out = new JSONObject(msg.toString());
            // its picture subtitle tracks beside it, for a receiver that shows them (sub_types)
            JSONArray pics = isOther ? new JSONArray() : job.picSubs(base);
            if (pics.length() > 0) {
                JSONArray subs = out.optJSONArray("subs");
                if (subs == null) subs = new JSONArray();
                for (int i = 0; i < pics.length(); i++) subs.put(pics.get(i));
                out.put("subs", subs);
            }
            if (isOther) {
                src.put("converted", true);
                if (OtherTv.DLNA.equals(other.way)) {
                    String hls = Convert.sinkHls(sink);
                    if (hls != null) src.put("mime", hls);
                    out.put("as_is", msg.getJSONArray("src").getJSONObject(0));
                }
            }
            out.put("src", new JSONArray().put(src)).put("via", "sender");
            double start = msg.optDouble("start", 0);
            if (moving && !msg.optBoolean("paused") && start > 0) {
                // the old TV played on while the conversion opened (4p), as luchd's started_later
                double took = (SystemClock.elapsedRealtime() - t0) / 1000.0;
                double later = start + msg.optDouble("rate", 1) * took;
                if (probed.probe.dur > 0) later = Math.min(later, probed.probe.dur);
                out.put("start", Math.round(later * 1000) / 1000.0);
            }
            return out;
        }

        /** {@code sent} once more, converted to fit {@code codec}, from {@code at} s (below 0: as sent); null when not. */
        private JSONObject convertedAfter(JSONObject sent, String codec, double at, boolean moving) {
            if (sent == null || conv != null || convertedRetry) return null;
            convertedRetry = true;
            int gen = mediaGen;
            try {
                JSONObject copy = new JSONObject(sent.toString());
                if (at > 0) copy.put("start", Math.round(at * 1000) / 1000.0);
                JSONObject again = converted(plan, uris, copy, codec == null ? "" : codec, moving);
                if (again == copy || gen != mediaGen) return null;
                shown = again;
                return again;
            } catch (JSONException e) {
                return null;
            }
        }

        /** Sends {@code again} (a media sent once more converted); false when there is none. */
        private boolean sendConverted(JSONObject again) throws IOException {
            if (again == null) return false;
            awaiting++;
            link.send(again);
            return true;
        }

        private void closeConv() {
            ConvertJob j = conv;
            conv = null;
            if (j != null) new Thread(j::close, "luch-conv-close").start();
        }

        /**
         * How a show of pictures is watched on a TV without Luch: what it fetched from this phone, its lines in the
         * log, and a black picture (not fetched, cut short, never shown) kept as an error report (AutoReports sends it
         * to GlitchTip): the TV's way and model, never a file's name or a link.
         */
        private OtherLink.Diag diag() {
            return new OtherLink.Diag() {
                @Override
                public ShareServer.Fetched fetched(String url) {
                    ShareServer s = server;
                    return s == null ? null : s.fetched(url);
                }

                @Override
                public void say(String line) {
                    Log.i(TAG, line);
                }

                @Override
                public void problem(String what, String detail) {
                    Log.w(TAG, "photo not shown: " + what + ": " + detail);
                    try {
                        Reports.error(service, "photo not shown on a TV without Luch: " + what, null,
                                new JSONObject().put("detail", detail).put("way", other == null ? "" : other.way)
                                        .put("model", other == null ? "" : other.model));
                    } catch (JSONException | RuntimeException e) {
                        Log.w(TAG, "photo report: " + e);
                    }
                }
            };
        }

        /** A photo that could not be made to fit went as it is: reported, as a black screen may follow. */
        private NotFitted notFitted() {
            return why -> {
                if (isOther) diag().problem("photo_not_fitted", "sent as it is after " + why + "; " + other.way + " "
                        + other.model);
            };
        }

        /** The photos' kinds for the log: "3 made to fit" or "2 as they are, 1 as a JPEG". */
        private static String photoKinds(SharePlan p) {
            int fit = 0, conv = 0, asIs = 0;
            for (SharePlan.Thing t : p.things) {
                if (t.fitted) fit++;
                else if (t.converted) conv++;
                else asIs++;
            }
            StringBuilder b = new StringBuilder();
            if (fit > 0) b.append(fit).append(" made to fit");
            if (conv > 0) b.append(b.length() > 0 ? ", " : "").append(conv).append(" as a JPEG");
            if (asIs > 0) b.append(b.length() > 0 ? ", " : "").append(asIs).append(" as they are");
            return b.toString();
        }

        /** Where the receiver fetches each thing: from here, or (a media link) from the internet itself. */
        /**
         * {@code doc}, a PDF's message, with its pages for a TV without Luch (luchd's present.rs Slides): a copy of the
         * PDF here, its pages made into 1920x1080 JPEGs with black bars when first fetched (the one shown first now,
         * before the TV is asked; the next two and the one before ahead), served to that TV only, and a black picture
         * for blanking. OtherLink shows them as photos and turns them by doc_page.
         */
        private JSONObject slides(JSONObject doc) throws IOException, JSONException {
            if (fitDir == null) fitDir = fitDir(service);
            if (!fitDir.isDirectory() && !fitDir.mkdirs()) throw new IOException("no room for the pages");
            File pdf = new File(fitDir, "doc.pdf");
            try (java.io.InputStream in = file(service, uris.get(plan.things.get(0).index)).open(0);
                 java.io.OutputStream out = new java.io.FileOutputStream(pdf)) {
                byte[] buf = new byte[1 << 16];
                for (int k; (k = in.read(buf)) > 0; ) out.write(buf, 0, k);
            }
            PdfPages pages = new PdfPages(pdf);
            pdfPages = pages;
            int n = pages.count();
            if (n <= 0) throw new Link.Failure("bad_request", "the PDF has no pages");
            Slides s = new Slides(new File(fitDir, "slides"), Slides.W, Slides.H, n, pages);
            slides = s;
            String host = link.localAddress().getHostAddress();
            String features = PhotoFit.features(PhotoFit.FIT_PROFILE);
            JSONArray items = new JSONArray();
            for (int i = 0; i < n; i++) {
                String name = "slide-" + (i + 1) + ".jpg";
                items.put(new JSONObject().put("url", server.share(s.source(i), "image/jpeg", name, host, features))
                        .put("mime", "image/jpeg").put("name", name).put("fitted", true));
            }
            int first = Math.max(0, Math.min(n - 1, doc.optInt("page")));
            s.readyAndAhead(first);
            s.black();
            String black = server.share(s.blackSource(), "image/jpeg", "black.jpg", host, features);
            Log.i(TAG, "show: a PDF of " + n + " pages as pictures to " + other.way);
            return doc.put("pages", items).put("blank", new JSONObject().put("url", black).put("name", "black.jpg"));
        }

        /**
         * An HDR photo's second link, its HDR10 picture (PROTOCOL.md 4a), for a receiver that shows them; made when the
         * TV fetches it. {@code uris} are {@code p}'s.
         */
        private JSONObject hdr(SharePlan p, JSONObject msg) throws JSONException {
            int[] max = isOther || p.kind != SharePlan.Kind.PHOTOS || welcome == null ? null : HdrPixels.max(welcome.optString("photo_hdr"));
            if (max == null || HdrStill.encoder() == null) return msg;
            JSONArray items = msg.getJSONArray("items");
            for (int i = 0; i < p.things.size() && i < items.length(); i++) {
                SharePlan.Thing t = p.things.get(i);
                if (t.isLink() || !HdrStill.has(service, uris.get(t.index))) continue;
                String key = uris.get(t.index) + "#hdr" + max[0] + "x" + max[1];
                String at = served.get(key);
                if (at == null) {
                    at = server.share(HdrStill.source(service, uris.get(t.index), max[0], max[1]), "video/hevc",
                            "hdr.h265", link.localAddress().getHostAddress());
                    served.put(key, at);
                }
                items.getJSONObject(i).put("hdr", new JSONObject().put("url", at).put("mime", "video/hevc"));
            }
            return msg;
        }

        private List<String> links() throws IOException {
            List<String> out = new ArrayList<>();
            List<Object[]> toFit = new ArrayList<>();
            for (SharePlan.Thing t : plan.things) {
                if (t.isLink() && plan.kind == SharePlan.Kind.MEDIA) {
                    out.add(null);
                    continue;
                }
                if (server == null) server = new ShareServer(link.localAddress(), link.peerAddress());
                String key = t.isLink() ? null : uris.get(t.index) + (t.fitted ? "#fit" : t.converted ? "#jpeg" : "");
                String was = key == null ? null : served.get(key);
                if (was != null) {
                    out.add(was);
                    continue;
                }
                if (t.converted && fitDir == null) fitDir = fitDir(service);
                ShareServer.Source src = t.isLink() ? relay(t.url)
                        : t.converted ? jpeg(service, uris.get(t.index), t.fitted, fitDir, t.fitted ? notFitted() : null)
                        : file(service, uris.get(t.index));
                if (t.fitted) toFit.add(new Object[]{Math.abs(out.size() - plan.index), src});
                String at = server.share(src, t.mime.isEmpty() ? "application/octet-stream" : t.mime, t.name,
                        link.localAddress().getHostAddress(), t.fitted ? PhotoFit.features(PhotoFit.FIT_PROFILE) : null);
                if (key != null) served.put(key, at);
                out.add(at);
            }
            // JPEGs made to fit: the one shown first now, before the TV has its link (its first request gets a length
            // at once: a renderer that waits on a conversion, or gets no Content-Length, may show black), unless a
            // lock the gallery's thread takes is held here; the others nearest first, on FITTING
            java.util.Collections.sort(toFit, (a, b) -> Integer.compare((Integer) a[0], (Integer) b[0]));
            for (Object[] f : toFit) {
                ShareServer.Source src = (ShareServer.Source) f[1];
                if ((Integer) f[0] == 0 && !Thread.holdsLock(this)) {
                    make(src);
                } else {
                    synchronized (fits) {
                        if (!ended) fits.add(FITTING.submit(() -> make(src)));
                    }
                }
            }
            return out;
        }

        /** What the receiver says while it shows the thing; a quiet 40 s means it is gone. */
        private void listen() throws IOException, JSONException {
            while (!ended) {
                JSONObject m;
                try {
                    m = link.next(40_000);
                } catch (SocketTimeoutException | EOFException gone) {
                    break;
                }
                TvLevels.heard(to.id, m);   // the TVs page shows its volume and battery (4e)
                if ("volume".equals(m.optString("t"))) heardVolume(m);   // the volume keys' level
                switch (m.optString("t")) {
                    case "photo_index": {
                        PhotoTurns.Heard heard = turns.heard(m.optInt("index"), SystemClock.uptimeMillis());
                        if (heard == PhotoTurns.Heard.STALE) break;   // the phone's turn after it is said back next
                        if (turns.index() != index) view = PhotoView.FIT;   // another photo: seen whole
                        index = turns.index();
                        if (heard == PhotoTurns.Heard.TV) {
                            turnedOnTv = true;
                            tvTurns++;
                            if (slideshow) slideAgain();   // the remote's photo gets its full time too
                        }
                        notifyState();
                        break;
                    }
                    case "photo_view":
                        if (m.optInt("index", -1) != index) break;   // said of a photo no longer up
                        view = PhotoView.of(m);
                        tvViews++;
                        notifyState();
                        break;
                    case "photo_ready":
                    case "media_ready":
                    case "doc_ready":
                        if (awaiting > 0) awaiting--;
                        notifyState();
                        break;
                    case "doc_page":
                        index = m.optInt("page");
                        notifyState();
                        break;
                    case "blank":
                        blanked = m.optBoolean("on");
                        notifyState();
                        break;
                    case "media_state":
                        if ("error".equals(m.optString("state")) && "cannot_decode".equals(m.optString("why"))
                                && (move == null || move.over())) {
                            double at = m.optDouble("pos", -1);
                            if (sendConverted(convertedAfter(shown, Convert.failedCodec(m), at > 0 ? at : pos, false))) break;
                        }
                        heardState(m);
                        if (move != null) {
                            // the tracks of a moved show, on the first state that lists one, also after it was taken
                            try {
                                for (JSONObject c : move.state(m, movePlan)) link.send(c);
                            } catch (JSONException ignored) {
                                // cannot happen
                            }
                        }
                        break;
                    case "stop":
                        if ((replacing || awaiting > 0) && "replaced".equals(m.optString("reason"))) {
                            replacing = false;   // the old list (or video), ended by the next one
                            break;
                        }
                        // One the TV could not play ends the same way, and is an end (its error came first).
                        if (shared != null && GalleryShow.goesOnAfter(m.optString("reason"), mediaState) && plan.kind == SharePlan.Kind.MEDIA
                                && move == null && movingTo == null) {
                            if (awaiting > 0) break;   // it ended just as the next thing went out
                            playedOut = true;
                            main.postDelayed(nothingMore, GalleryShow.WAIT_MS);
                            notifyState();
                            break;
                        }
                        if ("stopped_elsewhere".equals(m.optString("reason"))) {
                            // Another paired device stopped it (PROTOCOL.md 4o): the person is told who.
                            String who = m.optString("who");
                            fail(service.getString(R.string.cast_stopped_elsewhere,
                                    who.isEmpty() ? "Another device" : who), false);
                            return;
                        }
                        end();
                        return;
                    case "error": {
                        String code = m.optString("code"), what = m.optString("for");
                        if ("unknown".equals(code) && "photo_view".equals(what)) {
                            noZoom = true;
                        } else if ("unknown".equals(code) && "photo_index".equals(what)) {
                            oldPhotos = true;
                            turnPhotos();
                        } else if (awaiting > 0 && "cannot_decode".equals(m.optString("why")) && "media".equals(what)
                                && sendConverted(convertedAfter(shown, Convert.failedCodec(m), -1, false))) {
                            break;   // the gallery's next video, sent once more converted (4b)
                        } else if (awaiting > 0 && ("photo".equals(what) || "media".equals(what) || what.isEmpty())) {
                            // The gallery's next thing did not show. The receiver may have ended what was on the TV to
                            // make room for it (another kind) or kept it (the same kind): the phone no longer knows
                            // what is there, so the show ends, the TV told, and the person is told why. The next tap
                            // starts a new one.
                            awaiting = 0;
                            try {
                                link.send(new JSONObject().put("t", "stop"));
                            } catch (IOException ignored) {
                                // gone already
                            }
                            String detail = m.optString("detail");
                            fail(service.getString(R.string.cast_failed, detail.isEmpty() ? code : detail), false);
                            return;
                        }
                        break;
                    }
                    default:
                        break;
                }
            }
            end();
        }

        /** A video's media_state: where it is, and where a move to another TV would take it from. */
        private void heardState(JSONObject m) {
            String st = m.optString("state");
            paused = "paused".equals(st);
            mediaState = st;
            pos = m.optDouble("pos", pos);
            double d = m.optDouble("dur", 0);
            dur = Double.isNaN(d) ? 0 : d;
            rate = m.optDouble("rate", 1);
            tracks = MediaTracks.of(m, tracks);
            posAt = android.os.SystemClock.elapsedRealtime();
            synchronized (this) {
                lastState = m;
                lastStateAt = posAt;
            }
            notifyState();
        }

        /** What the new TV said while a move to it ran (ShowMove.Heard). */
        private void heard(JSONObject m) {
            TvLevels.heard(to.id, m);
            if ("volume".equals(m.optString("t"))) heardVolume(m);
            if ("media_state".equals(m.optString("t"))) heardState(m);
        }

        /** A move to this TV is over without it: the old show may be moved again. */
        private void movedAway() {
            Session from = movedFrom;
            if (from != null && from.movingTo == this) {
                from.movingTo = null;
                from.status = null;
                from.notifyState();
            }
        }

        /**
         * What a TV reached by {@code way} is asked to start when this show moves there (4p): from its last
         * media_state (before any, what was sent: loading at its start, or paused), moved on by the time since; a
         * state without a position takes the one this show kept.
         */
        private Handover.Plan planForMove(String way) throws JSONException {
            JSONObject st;
            long at;
            synchronized (this) {
                st = lastState;
                at = lastStateAt;
            }
            if (st == null) st = new JSONObject().put("t", "media_state").put("state", "loading");
            if (!st.has("pos")) st = new JSONObject(st.toString()).put("pos", pos);
            return Handover.plan(st, way, Math.max(0, SystemClock.elapsedRealtime() - at) / 1000.0);
        }

        /** A notification's button, on the main thread: the message goes from a thread of its own. */
        void button(String action) {
            new Thread(() -> {
                try {
                    if (link == null || !showing) return;
                    int step = ACTION_NEXT.equals(action) ? 1 : ACTION_PREV.equals(action) ? -1 : 0;
                    if (ACTION_TOGGLE.equals(action)) {
                        link.send(new JSONObject().put("t", "media_cmd").put("do", "toggle"));
                        paused = !paused;
                    } else if (plan.kind == SharePlan.Kind.PHOTOS && step != 0) {
                        int to = Math.max(0, Math.min(count - 1, index + step));
                        if (to == index) return;
                        index = to;
                        view = PhotoView.FIT;
                        turnedOnTv = true;   // for the gallery, as if turned on the TV: it follows
                        tvTurns++;
                        turns.sent(to, SystemClock.uptimeMillis());
                        turnPhotos();
                    } else if (plan.kind == SharePlan.Kind.DOC && step != 0) {
                        int to = Math.max(0, count > 0 ? Math.min(count - 1, index + step) : index + step);
                        if (to == index) return;
                        index = to;
                        blanked = false;   // a turn shows the page (DocActivity and luchd's album both)
                        link.send(new JSONObject().put("t", "doc_page").put("page", to));
                    } else if (plan.kind == SharePlan.Kind.DOC && ACTION_BLANK.equals(action)) {
                        blanked = !blanked;
                        link.send(new JSONObject().put("t", "blank").put("on", blanked));
                    }
                    notifyState();
                } catch (IOException | JSONException e) {
                    Log.i(TAG, "cast button: " + e);
                }
            }, "luch-cast-button").start();
        }

        /** On the sending thread, unless the show has ended meanwhile. */
        private void later(Runnable r) {
            try {
                sends.execute(r);
            } catch (java.util.concurrent.RejectedExecutionException ended) {
                // the show is over
            }
        }

        /** The gallery's next thing, sent on this connection from the sending thread (queued until the first is up). */
        void replace(List<Uri> nextUris, List<SharePlan.Shared> nextShared, int at, boolean pause) {
            Runnable r = () -> {
                try {
                    send(nextUris, nextShared, at, pause);
                } catch (IOException | JSONException e) {
                    Log.i(TAG, "gallery: " + e);
                }
            };
            synchronized (this) {
                if (!showing) {
                    queued = r;   // only the last one asked for
                    queuedTurn = -1;   // a turn before it was within the list it replaces
                    return;
                }
            }
            later(r);
        }

        private void send(List<Uri> nextUris, List<SharePlan.Shared> nextShared, int at, boolean pause)
                throws IOException, JSONException {
            if (ended || link == null) return;
            SharePlan next = SharePlan.of(nextShared, null).at(at, pause);
            if (next.kind != SharePlan.Kind.PHOTOS && next.kind != SharePlan.Kind.MEDIA) return;
            SharePlan.Problem p = next.check(welcome);
            if (p != SharePlan.Problem.NONE) {
                say(problem(p));
                return;
            }
            next = next.forReceiver(welcome, ImageProbe.types(service));
            JSONObject msg;
            synchronized (this) {
                uris = nextUris;
                shared = nextShared;
                startIndex = at;
                startPaused = pause;
                plan = next;
                lastState = next.kind != SharePlan.Kind.MEDIA ? null : new JSONObject().put("t", "media_state")
                        .put("state", pause ? "paused" : "loading").put("pos", 0).put("rate", 1);
                lastStateAt = SystemClock.elapsedRealtime();
                msg = hdr(next, next.message(links()));
                shown = msg;
                index = next.index;
                count = next.kind == SharePlan.Kind.PHOTOS ? next.things.size() : 0;
                paused = next.paused;
                mediaState = "";
                playedOut = false;
                main.removeCallbacks(nothingMore);
                pos = 0;
                dur = 0;
                rate = 1;
                tracks = MediaTracks.NONE;
                view = PhotoView.FIT;
                if (next.kind != SharePlan.Kind.PHOTOS) stopSlides();
                posAt = android.os.SystemClock.elapsedRealtime();
                turnedOnTv = false;
                awaiting++;
            }
            mediaGen++;
            closeConv();
            convertedRetry = false;   // once per video, not per session (4b)
            if (next.kind == SharePlan.Kind.MEDIA) {
                msg = converted(next, nextUris, msg, null, false);
                shown = msg;
            }
            turns.reset(next.kind == SharePlan.Kind.PHOTOS ? next.index : -1, SystemClock.uptimeMillis());
            notifyState();
            link.send(msg);
        }

        void turn(int to) {
            synchronized (this) {
                if (!showing) {
                    queuedTurn = to;   // swiped while connecting: the TV turns there once it shows the list
                    return;
                }
            }
            later(() -> {
                try {
                    if (link == null || !showing || ended || plan.kind != SharePlan.Kind.PHOTOS) return;
                    if (to < 0 || to >= count || to == index) return;
                    index = to;
                    view = PhotoView.FIT;
                    turnedOnTv = false;
                    turns.sent(to, SystemClock.uptimeMillis());
                    turnPhotos();
                    notifyState();
                } catch (IOException | JSONException e) {
                    Log.i(TAG, "gallery turn: " + e);
                }
            });
        }

        void media(String what, double value, String id) {
            later(() -> {
                try {
                    if (link == null || !showing || ended || playedOut || plan.kind != SharePlan.Kind.MEDIA) return;
                    JSONObject c = new JSONObject().put("t", "media_cmd").put("do", what);
                    if ("rate".equals(what)) {
                        c.put("rate", value);
                    } else if ("audio".equals(what) || "sub".equals(what)) {
                        c.put("id", id == null ? JSONObject.NULL : id);
                    } else if ("seek".equals(what)) {
                        c.put("pos", value);
                        pos = value;
                        posAt = android.os.SystemClock.elapsedRealtime();
                    } else if ("skip".equals(what)) {
                        c.put("by", value);
                    } else if ("toggle".equals(what) || "play".equals(what) || "pause".equals(what)) {
                        paused = "toggle".equals(what) ? !paused : "pause".equals(what);
                    }
                    link.send(c);
                    notifyState();
                } catch (IOException | JSONException e) {
                    Log.i(TAG, "gallery media: " + e);
                }
            });
        }

        /** The last view asked for goes, from the sending thread: a pinch's many steps are sent as fast as they go. */
        void view(PhotoView v) {
            synchronized (this) {
                wantView = v;
                if (viewQueued) return;
                viewQueued = true;
            }
            later(() -> {
                PhotoView next;
                synchronized (this) {
                    next = wantView;
                    viewQueued = false;
                }
                try {
                    if (link == null || !showing || ended || noZoom || plan.kind != SharePlan.Kind.PHOTOS) return;
                    if (next.same(view)) return;
                    view = next;
                    link.send(next.message(index));
                } catch (IOException | JSONException e) {
                    Log.i(TAG, "gallery view: " + e);
                }
            });
        }

        void slideshow(boolean on) {
            main.post(() -> {
                if (on == slideshow || ended) return;
                slideshow = on;
                if (on) slideAgain(); else main.removeCallbacks(slide);
                notifyState();
            });
        }

        /** The next photo in a whole {@link #SLIDE_MS} from now. On the main thread. */
        private void slideAgain() {
            main.removeCallbacks(slide);
            main.postDelayed(slide, SLIDE_MS);
        }

        private void stopSlides() {
            if (!slideshow) return;
            slideshow = false;
            main.removeCallbacks(slide);
        }

        /** A slideshow's turn: the next photo, the first after the last; the gallery follows it as a turn of the TV's. */
        private void slideOn() {
            if (!slideshow || ended) return;
            slideAgain();
            later(() -> {
                try {
                    if (link == null || !showing || ended || plan.kind != SharePlan.Kind.PHOTOS || count < 2) return;
                    int to = (index + 1) % count;
                    index = to;
                    view = PhotoView.FIT;
                    turns.sent(to, SystemClock.uptimeMillis());
                    tvTurns++;
                    turnPhotos();
                    notifyState();
                } catch (IOException | JSONException e) {
                    Log.i(TAG, "slideshow: " + e);
                }
            });
        }

        private void turnPhotos() throws IOException, JSONException {
            if (!oldPhotos) {
                link.send(new JSONObject().put("t", "photo_index").put("index", index));
                return;
            }
            synchronized (this) {
                replacing = true;
                link.send(new JSONObject(shown.toString()).put("index", index));
            }
        }

        // ---- Link.Ui ----

        @Override
        public void allowOnTv() {
            status = service.getString(R.string.cast_allow, to.name);
            post(status);
            notifyState();
        }

        /** The TV did not open its screen: the show waits there for its person, this link with it (Link.request). */
        @Override
        public void screenNotShown() {
            status = service.getString(R.string.cast_screen_not_shown, service.getString(R.string.setting_open_shows));
            post(status);
            notifyState();
        }

        @Override
        public String code() throws InterruptedException {
            status = service.getString(R.string.cast_code, to.name);
            post(status);
            String c = PairCode.ask(service, to.name);
            status = service.getString(R.string.cast_connecting, to.name);
            post(status);
            return c;
        }

        /** A Miracast sink's PIN, for photos, documents and videos shown over its screen as for the screen itself. */
        @Override
        public String micePin(String tvName, boolean wrong) throws InterruptedException {
            status = service.getString(R.string.cast_code, to.name);
            post(status);
            String pin = PairCode.askMicePin(service, tvName, wrong);
            status = service.getString(R.string.cast_connecting, to.name);
            post(status);
            return pin;
        }

        @Override
        public String airPlayCode(String tvName, boolean password, Integer hint, String why) throws InterruptedException {
            return airPlayCode(tvName, password, hint, why, 0);
        }

        @Override
        public String airPlayCode(String tvName, boolean password, Integer hint, String why, long waitMs)
                throws InterruptedException {
            status = service.getString(password ? R.string.cast_airplay_password : R.string.cast_code, to.name);
            post(status);
            String c = PairCode.askAirPlay(service, to.name, password, hint, why, waitMs);
            status = service.getString(R.string.cast_connecting, to.name);
            post(status);
            return c;
        }

        /** Another show's code for this TV is on its screen: the same code asked for again, its window back. */
        @Override
        public void airPlayCodeWaits(String tvName) {
            status = service.getString(R.string.cast_code, to.name);
            post(status);
            PairCode.again(service, to.name);   // its ask is under this show's name for the TV
        }

        @Override
        public void airPlayTryGoes(String tvName) {
            status = service.getString(R.string.cast_connecting, to.name);
            post(status);
        }

        // ---- the notification and the share screen ----

        void notifyState() {
            main.post(() -> {
                if (current != this) return;
                for (Watcher w : WATCHERS) w.changed();
                mediaSessionNow();
                Notification n = notification();
                if (Build.VERSION.SDK_INT >= 34) {
                    service.startForeground(NOTIFICATION, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                } else {
                    service.startForeground(NOTIFICATION, n);
                }
            });
        }

        private Notification notification() {
            Notification n = notification(false);
            // On a locked screen that hides private content: the controls and the TV, not the file's name.
            n.publicVersion = notification(true);
            return n;
        }

        @SuppressWarnings("deprecation")   // addAction(icon, …): the one that works from Android 5
        private Notification notification(boolean hidden) {
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                ((NotificationManager) service.getSystemService(Context.NOTIFICATION_SERVICE)).createNotificationChannel(
                        new NotificationChannel(CHANNEL, service.getString(R.string.cast_channel),
                                NotificationManager.IMPORTANCE_LOW));
                b = new Notification.Builder(service, CHANNEL);
            } else {
                b = new Notification.Builder(service);
            }
            // The tray's mark by the show's state (luch-parity spec/icons.json): starting, paused, showing.
            b.setSmallIcon(Icons.drawable(Icons.tray(false, !showing, paused, showing, false))).setOngoing(true).setOnlyAlertOnce(true)
                    .setContentTitle(service.getString(R.string.cast_notification, to.name))
                    .setVisibility(Notification.VISIBILITY_PRIVATE)   // its public version on the lock screen
                    .setCategory(Notification.CATEGORY_TRANSPORT);
            String line = status;
            if (hidden) line = null;
            else if (line == null && plan != null) {
                if (plan.kind == SharePlan.Kind.PHOTOS && count > 1) {
                    line = service.getString(R.string.cast_photo_of, index + 1, count);
                } else if (plan.kind == SharePlan.Kind.DOC) {
                    line = count > 0 ? service.getString(R.string.cast_page_of, index + 1, count)
                            : service.getString(R.string.cast_page, index + 1);
                } else if (!plan.things.isEmpty()) {
                    line = plan.things.get(0).name + (paused ? " · " + service.getString(R.string.media_paused) : "");
                }
            }
            if (line != null) b.setContentText(line);
            if (showing && plan != null) {
                boolean pages = plan.kind == SharePlan.Kind.DOC || plan.kind == SharePlan.Kind.PHOTOS && count > 1;
                if (pages) b.addAction(android.R.drawable.ic_media_previous, service.getString(R.string.cast_prev), action(ACTION_PREV));
                if (plan.kind == SharePlan.Kind.MEDIA) {
                    b.addAction(paused ? android.R.drawable.ic_media_play : android.R.drawable.ic_media_pause,
                            service.getString(paused ? R.string.cast_play : R.string.cast_pause), action(ACTION_TOGGLE));
                }
                if (plan.kind == SharePlan.Kind.DOC) {
                    b.addAction(blanked ? android.R.drawable.ic_menu_view : android.R.drawable.ic_lock_idle_lock,
                            service.getString(blanked ? R.string.cast_unblank : R.string.cast_blank), action(ACTION_BLANK));
                }
                if (pages) b.addAction(android.R.drawable.ic_media_next, service.getString(R.string.cast_next), action(ACTION_NEXT));
            }
            // "Move to ▸" (PROTOCOL.md 4p): opens the list of TVs, before Stop
            boolean moves = !hidden && movable(to.id) != null && current == this;
            if (moves) {
                b.addAction(android.R.drawable.ic_menu_share, service.getString(R.string.move_to), PendingIntent.getActivity(
                        service, 7, new Intent(service, StatusActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                | Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(StatusActivity.EXTRA_MOVE, to.id),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
            }
            b.addAction(android.R.drawable.ic_menu_close_clear_cancel, service.getString(R.string.action_stop_send),
                    action(ACTION_STOP));
            int actions = 1 + (moves ? 1 : 0) + (showing && plan != null ? (plan.kind == SharePlan.Kind.MEDIA ? 1 : 0)
                    + (plan.kind == SharePlan.Kind.DOC ? 3 : plan.kind == SharePlan.Kind.PHOTOS && count > 1 ? 2 : 0) : 0);
            Notification.MediaStyle style = new Notification.MediaStyle();
            if (media.isActive()) {
                // What plays and its controls from the session (Android 11+ draws its media player from it); the
                // title line is the thing, the TV after it.
                style.setMediaSession(media.getSessionToken());
                ShowNow n = mediaNow;
                if (n != null && status == null && !hidden) b.setContentTitle(n.title).setContentText(n.subtitle);
            }
            int[] compact = new int[Math.min(3, actions)];
            for (int i = 0; i < compact.length; i++) compact[i] = i;
            b.setStyle(style.setShowActionsInCompactView(compact));
            return b.build();
        }

        private PendingIntent action(String a) {
            return PendingIntent.getService(service, a.hashCode(), new Intent(service, CastService.class).setAction(a),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        }

        private void post(String text) {
            main.post(() -> {
                Progress p = progress;
                if (p != null && current == this) p.status(text);
            });
        }

        private void post(String error, boolean forgettable) {
            main.post(() -> {
                Progress p = progress;
                if (p != null) {
                    p.done(error, forgettable);
                } else if (error != null) {
                    Toast.makeText(service, error, Toast.LENGTH_LONG).show();
                }
            });
        }

        private void say(String text) {
            main.post(() -> Toast.makeText(service, text, Toast.LENGTH_LONG).show());
        }

        private void fail(String error, boolean forgettable) {
            if (move != null && !move.taken()) {
                // the move's words, not a share's: "Could not move to …", the old show as it was (4p)
                move.failed(error);
                movedAway();
                end();
                return;
            }
            post(error, forgettable);
            end();
        }

        // ---- the end ----

        /** Stop from here: the receiver is told, then everything closes. */
        void stop() {
            // a Stop during a move ends both shows, and the move says nothing
            ShowMove m = move;
            if (m != null) m.cancel();
            Session next = movingTo;
            movingTo = null;
            if (next != null) next.stop();
            new Thread(() -> {
                TvLink l = link;
                // a show being moved here is on the TV before it is showing here: it is told too, once the TV took
                // the request (one it refused outright, or has not answered, may show something of someone else)
                if (l != null && ShowMove.stopOnStop(showing, m)) {
                    try {
                        l.send(new JSONObject().put("t", "stop"));
                    } catch (IOException | JSONException ignored) {
                        // gone already
                    }
                }
                end();
            }, "luch-cast-stop").start();
        }

        private void end() {
            synchronized (this) {
                if (ended) return;
                ended = true;
            }
            TvLink l = link;
            if (l != null) l.close();
            if (server != null) server.close();
            synchronized (fits) {
                for (java.util.concurrent.Future<?> f : fits) f.cancel(false);
                fits.clear();
            }
            Slides sl = slides;
            if (sl != null) sl.close();
            PdfPages pp = pdfPages;
            if (pp != null) FITTING.execute(pp::close);
            File dir = fitDir;
            if (dir != null) FITTING.execute(() -> deleteTree(dir));   // after what is being made now
            closeConv();
            sends.shutdown();
            volumes.shutdown();
            main.removeCallbacks(slide);
            main.removeCallbacks(nothingMore);
            Session next = movingTo;
            if (next != null && next.move != null && !next.move.over()) next.move.oldGone();
            main.post(() -> {
                media.setActive(false);
                media.release();
                if (current != this) return;
                if (next != null && !next.ended && next.move != null && (!next.move.over() || next.move.taken())) {
                    // ended while its move runs: the show to the new TV keeps the service
                    current = next;
                    next.notifyState();
                    return;
                }
                current = null;
                for (Watcher w : WATCHERS) w.changed();
                service.stopForeground(true);
                service.stopSelf();
            });
        }

        // ---- words ----

        private String problem(SharePlan.Problem p) {
            if (isOther && p == SharePlan.Problem.NO_MODE) return service.getString(R.string.cast_other_no_mode, to.name);
            return CastService.problem(service, p, to.name);
        }

        private String refusal(Link.Refused r) {
            switch (r.reason) {
                case "denied": return service.getString(R.string.cast_denied, to.name);
                case "dismissed":
                case "timeout": return service.getString(R.string.cast_no_answer, to.name);
                // The third wrong code bans: then it says so, retry_s with it.
                case "wrong_code": return r.retryS > 0 ? banned(r) : service.getString(R.string.cast_wrong_code);
                case "banned": return banned(r);
                case "busy": return service.getString(R.string.cast_asking, to.name);
                case "other_device": return service.getString(R.string.cast_other_device, to.name);
                case "mismatch": return service.getString(R.string.cast_mismatch);
                default: return service.getString(R.string.cast_failed, r.getMessage());
            }
        }

        private String banned(Link.Refused r) {
            return service.getString(R.string.cast_banned, to.name, Math.max(1, (r.retryS + 59) / 60));
        }
    }
}
