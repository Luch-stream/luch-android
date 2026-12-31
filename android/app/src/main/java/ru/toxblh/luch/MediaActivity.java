// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.text.Cue;
import androidx.media3.common.text.CueGroup;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.DecoderCounters;
import androidx.media3.exoplayer.DecoderReuseEvaluation;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.video.VideoRendererEventListener;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.MergingMediaSource;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Plays a {@link MediaCast} full screen with Media3's ExoPlayer: progressive files, HLS (MPEG-TS or fMP4, separate
 * sound tracks), DASH and Smooth Streaming, the player's own pick of quality; FFmpeg's sound decoders where the build
 * has them (not F-Droid's). The remote: OK or Play/Pause toggles, left/right skip, up shows the
 * controls, down (or Menu, or a long OK) the buttons for sound track, subtitles, quality and speed, Back stops. Every change goes back as {@code media_state}.
 */
@OptIn(markerClass = UnstableApi.class)
public class MediaActivity extends Activity implements SurfaceHolder.Callback, Player.Listener {
    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }

    private final BackGuard backGuard = new BackGuard();
    /** The show for the system's media controls and Assistant (TvSession); null before onCreate made it. */
    private TvSession tvSession;
    static final float[] RATES = {0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f};
    private static final long REPORT_MS = 5000, OSD_MS = 3000, LOAD_MS = 30_000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaCast cast;
    private ExoPlayer player;
    private boolean prepared, surfaceReady, ended;
    private final LiveJumps liveJumps = new LiveJumps();
    /** The screen's close after an end or a failure, waiting (closeSoon). */
    private Runnable closing;
    private String state = "loading";
    /** The player waits for data while it should play: told as "loading", so a sender stops moving its clock. */
    private boolean buffering;
    private float rate = 1f;
    private boolean wantPlaying = true;
    /** Where to start or come back to, in ms (a new video's {@code start}, or where it was when the screen went). */
    private long resumeAt;
    private int videoW, videoH;
    private String lastBy = "receiver";
    /** The labels of the subtitles the sender listed, by their ids. */
    private final Map<String, String> senderSubs = new HashMap<>();
    /** The sender's picture subtitle files (PROTOCOL.md 4b), in its order: their ids. */
    private final List<String> pictureSubs = new ArrayList<>();
    /** Those fetched so far, into files of the app's cache (main thread only): none holds up the film. */
    private final Map<String, java.io.File> sidecarFiles = new HashMap<>();
    /** The ones the player holds, merged with the film in this order (child 1, 2, ...). */
    private List<String> sidecars = new ArrayList<>();
    /** Counts casts: a fetch for an earlier one is dropped. */
    private volatile int sidecarGen;
    /** The fetches of this cast, stopped when it ends. */
    private final List<Thread> sidecarFetches = new ArrayList<>();
    /** Sidecars that came close together are merged in one go: one rebuffer. */
    private final Runnable mergeSidecars = this::mergeSidecars;
    /** The film's own source factory, for making the player's source again when more sidecars came. */
    private DefaultMediaSourceFactory filmSources;
    /** A subtitle chosen (by the sender or on the TV) for this cast: no forced track is put over it. */
    private boolean subChosen;
    /** A forced track was looked for once this cast: a new quality does not switch one on again. */
    private boolean forcedShown;
    /** Sidecars came, none chosen yet: a forced one is shown once the player has their tracks. */
    private boolean forcedAfterMerge;
    /** The sender's subtitles it marks forced, by their ids: shown from the start, as a file's forced track is. */
    private final java.util.Set<String> senderForced = new java.util.HashSet<>();
    /** Picture subtitles over the video (the text ones are {@link #subtitle}). */
    private BitmapCuesView bitmapCues;

    private FrameLayout root;
    private SurfaceView surface;
    /** Over {@link #surface} while the video is a turned one ({@link #showTurned}), else null. */
    private TextureView turned;
    /** The presenter's pointer and ink over the video (PROTOCOL.md 4h). */
    private InkView ink;
    private TextView subtitle, message, title, time, badge;
    /** The tab the video came from, over the title (PROTOCOL.md 4b, "The page"). */
    private LinearLayout siteRow;
    private android.widget.ImageView siteIcon;
    private TextView siteText;
    /** Subtitles, quality and speed under the controls: at the start and with up (PlayerLine). */
    private TextView stateLine;
    private boolean lineShownAtStart;
    /** Whether the controls are up (or coming up), as against hidden or fading out. */
    private boolean osdVisible;
    private Bar bar;
    private LinearLayout osd;
    /** Seeking held on the remote: where it will go once the key is let go, or -1. */
    private long seekTarget = -1;
    private AlertDialog menu;
    private PlayerBar choices;
    /** Previous and next episode (PROTOCOL.md 4b), the row under {@link #choices}; the card near the end. */
    private PlayerBar episodes;
    private LinearLayout episodeCard;
    private TextView episodeText, episodeCancel;
    private EpisodeNav.Ending ending = new EpisodeNav.Ending();
    /** The screen while it exists, for tests. */
    static volatile MediaActivity shown;
    /** The source playing when the quality menu picked another; null for the cast's own pick. */
    private String quality;
    /** A subtitle to switch on again once a new quality has loaded its subtitles. */
    private String subAfterSwitch;
    private static final long BAR_MS = 8000;
    private final Runnable closeBar = this::closeBar;

    /** Why the last cast failed when it was the TV's decoders (PROTOCOL.md 4b, media_state "why"), else null. */
    private JSONObject cannotDecode;
    /** What the playback really does (decoder, size, drops), set against the criteria (PlayCaps); null before. */
    private PlayFacts facts;
    /**
     * Frames shown and dropped since {@link #facts} began, across the counters starting over, and the time played
     * then: a size of an HLS stream is one facts.
     */
    private final FrameCounts frames = new FrameCounts();
    private long playedAtStart;
    /** Time played in this player, and since when it plays (elapsed realtime), or -1. */
    private long played, playingSince = -1;
    private String decoderName;
    private Format videoFormat;
    private long decoderInitMs = -1;
    private boolean factsLogged;

    private final Runnable reporter = new Runnable() {
        @Override
        public void run() {
            updateFacts();
            if ("playing".equals(state)) report(null);
            main.postDelayed(this, REPORT_MS);
        }
    };
    /** A link that never answers would leave "loading" up for ever. */
    private final Runnable loadTimeout = () -> {
        if ("loading".equals(state) && !prepared) fail("did not load in " + LOAD_MS / 1000 + " s");
    };
    private final Runnable hideOsd = () -> {
        if (seekTarget < 0 && "playing".equals(state) && !choices.isOpen()) fadeOsd(300);
    };
    private final Runnable tickOsd = new Runnable() {
        @Override
        public void run() {
            updateOsd();
            episodeTick();
            main.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Ui.theme(this, true);   // over a picture: always dark
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        MirrorActivity.comeUp(this);   // over the TV's sleep, lock screen and screensaver
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        surface = new SurfaceView(this);
        surface.getHolder().addCallback(this);
        root.addView(surface, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        bitmapCues = new BitmapCuesView(this);
        root.addView(bitmapCues, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        subtitle = Ui.text(this, "", 26, Color.WHITE, false);
        subtitle.setGravity(Gravity.CENTER);
        subtitle.setShadowLayer(6, 0, 2, Color.BLACK);
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        sp.bottomMargin = Ui.dp(this, 64);
        root.addView(subtitle, sp);

        message = Ui.text(this, "", 22, Ui.MUTED, false);
        message.setGravity(Gravity.CENTER);
        root.addView(message, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        osd = new LinearLayout(this);
        osd.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 32);
        osd.setPadding(pad, pad, pad, pad);
        osd.setBackground(new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{0xE0000000, 0x00000000}));
        siteRow = new LinearLayout(this);
        siteRow.setOrientation(LinearLayout.HORIZONTAL);
        siteRow.setGravity(Gravity.CENTER_VERTICAL);
        siteIcon = new android.widget.ImageView(this);
        siteIcon.setVisibility(View.GONE);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20));
        ip.rightMargin = Ui.dp(this, 8);
        siteRow.addView(siteIcon, ip);
        siteText = Ui.text(this, "", 16, Ui.MUTED, false);
        siteText.setSingleLine(true);
        siteText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        siteRow.addView(siteText);
        siteRow.setVisibility(View.GONE);
        LinearLayout.LayoutParams srp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        srp.bottomMargin = Ui.dp(this, 6);
        osd.addView(siteRow, srp);
        title = Ui.text(this, "", 22, Ui.TEXT, true);
        osd.addView(title);
        bar = new Bar(this);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 18));
        bp.topMargin = Ui.dp(this, 12);
        osd.addView(bar, bp);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        time = Ui.text(this, "", 16, Ui.MUTED, false);
        row.addView(time, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        badge = Ui.text(this, "", 16, Ui.AMBER, true);
        row.addView(badge);
        osd.addView(row);
        stateLine = Ui.text(this, "", 16, Ui.TEXT, false);
        stateLine.setVisibility(View.GONE);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = Ui.dp(this, 8);
        osd.addView(stateLine, lp2);
        choices = new PlayerBar(this);
        choices.setVisibility(View.GONE);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        cp.topMargin = Ui.dp(this, 16);
        osd.addView(choices, cp);
        root.addView(osd, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        addEpisodeViews();
        ink = new InkView(this, out -> InkView.viewFrame(surface, ink, out), () -> {
            MediaCast c = MediaCast.current;
            return c == null ? null : c.control;
        });
        root.addView(ink, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        // Android 15+ lays every window out under the system bars: a show takes the whole screen, the bars hidden (a
        // swipe brings them back for a moment), the camera's side left black.
        Ui.immersive(this, false);
        shown = this;

        MediaCast m = MediaCast.current;
        if (m == null) {
            finish();
            return;
        }
        // The app opts into the new back handling (Android 13+), where onBackPressed is no longer called.
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::back);
        }
        tvSession = new TvSession(this, this::sessionCommand);
        take(m);
        main.postDelayed(reporter, REPORT_MS);
        main.post(tickOsd);
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        MediaCast m = MediaCast.current;
        if (m != null && m != cast) take(m);
    }

    /** Starts {@code m}, replacing whatever played. */
    void take(MediaCast m) {
        if (closing != null) main.removeCallbacks(closing);
        closing = null;
        if (cast != null) cast.detach(this);
        cast = m;
        ink.reset();
        releasePlayer();
        quality = null;
        subAfterSwitch = null;
        subChosen = false;
        forcedShown = false;
        forcedAfterMerge = false;
        fetchSidecars(m);
        cannotDecode = null;
        ended = false;
        resetEpisodes();
        rate = m.rate;
        wantPlaying = !m.paused;
        resumeAt = (long) (m.start * 1000);
        videoW = videoH = 0;
        title.setText(m.title);
        showPage(m);
        lineShownAtStart = false;
        stateLine.setVisibility(View.GONE);
        message.setText(m.title.isEmpty() ? getString(R.string.media_loading) : m.title + "\n" + getString(R.string.media_loading));
        subtitle.setText("");
        bitmapCues.show(java.util.Collections.emptyList());
        state = "loading";
        livePlayed = 0;
        liveCounted = -1;
        buffering = false;
        lastBy = "sender";
        report(null);
        showOsd();
        main.removeCallbacks(loadTimeout);   // counted from open(): only a screen with a surface loads
        if (surfaceReady) open();
        for (MediaCast.Early c : m.attach(this)) command(c.cmd, c.by);
    }

    private void open() {
        MediaCast m = cast;
        if (m == null || player != null) return;
        prepared = false;
        // The load is timed from here, with a surface to play on: a player in the background (after Home) that takes
        // a new cast has none and loads nothing until its screen is in front; till then ScreenOpener's minute counts,
        // not this (the same with or without a player there already).
        main.removeCallbacks(loadTimeout);
        main.postDelayed(loadTimeout, LOAD_MS);
        try {
            DefaultHttpDataSource.Factory http = http(m, 15000);
            // FFmpeg's sound decoders first where the build has them (DTS, TrueHD, AC-3 on a TV without the licence);
            // the picture always from the TV's own decoders (MediaCodec, hardware first, then Android's software
            // ones when they can): the library's FFmpeg video decoder would be found as well, and a TV's CPU cannot
            // decode a film with it. The renderer holds formats to this TV's criteria (CappedVideoRenderer).
            PlayCaps caps = PlayProbe.caps(this);
            DefaultRenderersFactory renderers = new DefaultRenderersFactory(this) {
                @Override
                protected void buildVideoRenderers(Context context, int mode, MediaCodecSelector selector,
                        boolean fallback, Handler handler, VideoRendererEventListener listener, long joining,
                        ArrayList<Renderer> out) {
                    out.add(new CappedVideoRenderer(new MediaCodecVideoRenderer.Builder(context)
                            .setCodecAdapterFactory(getCodecAdapterFactory())
                            .setMediaCodecSelector(selector)
                            .setAllowedJoiningTimeMs(joining)
                            .setEnableDecoderFallback(fallback)
                            .setEventHandler(handler)
                            .setEventListener(listener)
                            .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY), caps));
                }
            }
                    .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
                    .setEnableDecoderFallback(true);
            DefaultMediaSourceFactory sources = new DefaultMediaSourceFactory(new DefaultDataSource.Factory(this, http));
            filmSources = sources;
            ExoPlayer p = new ExoPlayer.Builder(this, renderers)
                    .setMediaSourceFactory(sources)
                    .build();
            player = p;
            p.addListener(this);
            p.addAnalyticsListener(analytics);
            putVideoOn(p);
            // The sender's subtitles start switched off, as a file's own do; a forced one is chosen once the tracks
            // are known (showForced).
            p.setTrackSelectionParameters(p.getTrackSelectionParameters().buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build());
            p.setPlaybackParameters(new PlaybackParameters(rate));
            p.setMediaSource(source(m));
            p.setPlayWhenReady(wantPlaying);
            p.prepare();
        } catch (RuntimeException e) {
            fail(String.valueOf(e));
        }
    }

    /** The HTTP requests to the sender, with its headers; {@code readMs} the longest wait for its next bytes. */
    private static DefaultHttpDataSource.Factory http(MediaCast m, int readMs) {
        Map<String, String> headers = new HashMap<>(m.headers);
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(8000)
                .setReadTimeoutMs(readMs)
                .setAllowCrossProtocolRedirects(true);
        String agent = headers.remove("User-Agent");
        if (agent != null) http.setUserAgent(agent);
        http.setDefaultRequestProperties(headers);
        return http;
    }

    /**
     * The film, and each picture subtitle file fetched so far merged with it (a subtitle track of it, from the same
     * start). The files come from memory: one the sender is still making holds nothing up.
     */
    private MediaSource source(MediaCast m) {
        MediaSource film = filmSources.createMediaSource(item(m));
        sidecars = PictureSubs.ready(pictureSubs, lengths());
        if (sidecars.isEmpty()) return film;
        List<MediaSource> merged = new ArrayList<>();
        merged.add(film);
        DefaultMediaSourceFactory files = new DefaultMediaSourceFactory(new DefaultDataSource.Factory(this));
        for (String id : sidecars) {
            merged.add(files.createMediaSource(new MediaItem.Builder()
                    .setUri(Uri.fromFile(sidecarFiles.get(id)))
                    .setMimeType(MimeTypes.APPLICATION_MATROSKA)
                    .build()));
        }
        return new MergingMediaSource(merged.toArray(new MediaSource[0]));
    }

    private Map<String, Long> lengths() {
        Map<String, Long> n = new HashMap<>();
        for (Map.Entry<String, java.io.File> e : sidecarFiles.entrySet()) n.put(e.getKey(), e.getValue().length());
        return n;
    }

    /** Stops this cast's fetches and lets go of its files. */
    private void dropSidecars() {
        sidecarGen++;
        for (Thread t : sidecarFetches) t.interrupt();
        sidecarFetches.clear();
        main.removeCallbacks(mergeSidecars);
        java.io.File[] old = new java.io.File(getCacheDir(), "sidecars").listFiles();
        for (int i = 0; old != null && i < old.length; i++) //noinspection ResultOfMethodCallIgnored
            old[i].delete();
        sidecarFiles.clear();
    }

    /**
     * Fetches the cast's picture subtitle files, each on a thread of its own. A sender answers one only once it has
     * read the whole film (a minute's wait, then 503): it is asked again while that may still come
     * (PictureSubs.fetchAgain); one that does not come is left out, the film plays on without it.
     */
    private void fetchSidecars(MediaCast m) {
        dropSidecars();
        int gen = sidecarGen;
        pictureSubs.clear();
        sidecars = new ArrayList<>();
        java.io.File dir = new java.io.File(getCacheDir(), "sidecars");
        SenderPath path = SenderPath.of(m.control);
        DefaultDataSource.Factory fetch = new DefaultDataSource.Factory(this, http(m, 75_000));
        for (int i = 0; i < m.subs.size(); i++) {
            JSONObject s = m.subs.get(i);
            if (!PictureSubs.is(s)) continue;
            String id = s.optString("id", "s" + i);
            pictureSubs.add(id);
            Uri uri = Uri.parse(SenderPath.fetchUrl(path, s.optString("url")));
            java.io.File file = new java.io.File(dir, gen + "-" + id + ".mks");
            Thread t = new Thread(() -> {
                long since = android.os.SystemClock.elapsedRealtime();
                for (int tries = 0; gen == sidecarGen; tries++) {
                    int code;
                    androidx.media3.datasource.DataSource d = fetch.createDataSource();
                    // Into a file, not memory: a film's PGS track runs to tens of MB.
                    try (java.io.OutputStream out = new java.io.FileOutputStream(mkdirs(dir, file))) {
                        d.open(new androidx.media3.datasource.DataSpec(uri));
                        byte[] buf = new byte[65536];
                        for (int n; (n = d.read(buf, 0, buf.length)) != C.RESULT_END_OF_INPUT; ) out.write(buf, 0, n);
                        out.close();
                        main.post(() -> sidecarCame(gen, id, file));
                        return;
                    } catch (HttpDataSource.InvalidResponseCodeException e) {
                        code = e.responseCode;
                    } catch (java.io.IOException e) {
                        code = -1;
                    } catch (RuntimeException e) {
                        code = 0;   // not asked again
                    } finally {
                        androidx.media3.datasource.DataSourceUtil.closeQuietly(d);
                    }
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                    if (!PictureSubs.fetchAgain(code, android.os.SystemClock.elapsedRealtime() - since)) {
                        Log.i(LuchService.TAG, "media: picture subtitles " + id + " not fetched (" + code + ")");
                        return;
                    }
                    try {
                        Thread.sleep(PictureSubs.fetchPause(tries));
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }, "luch-sidecar-" + id);
            t.setDaemon(true);
            sidecarFetches.add(t);
            t.start();
        }
    }

    private static java.io.File mkdirs(java.io.File dir, java.io.File file) {
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return file;
    }

    /** A picture subtitle file has come: merged with the others that come within a second. */
    private void sidecarCame(int gen, String id, java.io.File file) {
        if (gen != sidecarGen || cast == null) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
            return;
        }
        sidecarFiles.put(id, file);
        // Whenever the player gets its track (now, or a player made later), a forced one is shown if none was chosen.
        if (!subChosen) forcedAfterMerge = true;
        main.removeCallbacks(mergeSidecars);
        main.postDelayed(mergeSidecars, 1000);
    }

    /**
     * The player made again with the picture subtitle files that came, from where it plays, as it played, the subtitle
     * chosen kept. No player (it is made with them), or one that failed or ended: nothing.
     */
    private void mergeSidecars() {
        MediaCast m = cast;
        ExoPlayer p = player;
        if (m == null || p == null || ended || closing != null || "error".equals(state)
                || !PictureSubs.grown(sidecars, PictureSubs.ready(pictureSubs, lengths()))) return;
        try {
            if (prepared) {
                long at = p.getCurrentPosition();
                if (subChosen) {
                    JSONObject sel = stateJson(null).optJSONObject("sel");
                    subAfterSwitch = sel == null || sel.isNull("sub") ? null : sel.optString("sub");
                }
                p.setMediaSource(source(m), at);
            } else {
                p.setMediaSource(source(m));
                // Loading again: the wait counted from now.
                main.removeCallbacks(loadTimeout);
                main.postDelayed(loadTimeout, LOAD_MS);
            }
            p.prepare();
        } catch (JSONException | RuntimeException e) {
            fail(String.valueOf(e));
        }
    }

    /** What to play: the chosen source with its kind (links often have no extension), and the sender's subtitles. */
    private MediaItem item(MediaCast m) {
        JSONObject q = currentQuality(m);
        // A link-local IPv6 link (no zone in it) through the control connection's relay on loopback (PROTOCOL.md 2).
        SenderPath path = SenderPath.of(m.control);
        MediaItem.Builder b = new MediaItem.Builder().setUri(Uri.parse(SenderPath.fetchUrl(path, quality != null ? quality : m.url)));
        String kind = MediaLink.streamMime(q.optString("mime"));
        if (kind != null) b.setMimeType(kind);
        List<MediaItem.SubtitleConfiguration> subs = new ArrayList<>();
        senderSubs.clear();
        senderForced.clear();
        for (int i = 0; i < m.subs.size(); i++) {
            JSONObject s = m.subs.get(i);
            String id = s.optString("id", "s" + i);
            String label = s.optString("label", s.optString("lang", "#" + (i + 1)));
            senderSubs.put(id, label);
            if (s.optBoolean("forced")) senderForced.add(id);
            // A picture track's Matroska file: merged with the film (prepare), not a subtitle file.
            if (PictureSubs.is(s)) continue;
            subs.add(new MediaItem.SubtitleConfiguration.Builder(Uri.parse(SenderPath.fetchUrl(path, s.optString("url"))))
                    .setMimeType(MediaLink.subtitleMime(s.optString("mime"), s.optString("url")))
                    .setLanguage(s.optString("lang", null))
                    .setLabel(label)
                    .setId(id)
                    .build());
        }
        return b.setSubtitleConfigurations(subs).build();
    }

    // ---- what the player says -----------------------------------------------------------------------------

    @Override
    public void onPlaybackStateChanged(int playbackState) {
        ExoPlayer p = player;
        if (p == null) return;
        switch (playbackState) {
            case Player.STATE_READY:
                buffering = false;
                message.setText("");
                if (!prepared) {
                    prepared = true;
                    if (!forcedShown) {
                        forcedShown = true;
                        showForced();
                    }
                    // A live stream ignores where the page was in its own window of it.
                    if (resumeAt > 0 && !p.isCurrentMediaItemLive()) seek(resumeAt);
                    setState(wantPlaying ? "playing" : "paused");
                } else {
                    report(null);
                }
                break;
            case Player.STATE_BUFFERING:
                if (prepared) {
                    buffering = true;
                    message.setText(getString(R.string.media_loading));
                    report(null);
                }
                break;
            case Player.STATE_ENDED:
                if (ended) return;
                ended = true;
                lastBy = "receiver";
                setState("ended");
                if (!nextAtEnd()) closeSoon("ended", 1500);
                break;
            default:
                break;
        }
    }

    @Override
    public void onPlayerError(PlaybackException e) {
        if (beyondTheDecoders(e) || backToLive(e)) return;
        // A refused piece says which host and what status (the whole link may carry a token, so not the link).
        Throwable c = e.getCause();
        JSONObject details = new JSONObject();
        try {
            details.put("error", e.getErrorCodeName()).put("state", state);
            MediaCast m = cast;
            if (m != null && m.url != null) {
                String path = Uri.parse(m.url).getLastPathSegment();
                details.put("type", path == null || path.lastIndexOf('.') < 0 ? "" : path.substring(path.lastIndexOf('.') + 1));
            }
        } catch (JSONException | RuntimeException ignored) {
        }
        if (c instanceof HttpDataSource.InvalidResponseCodeException) {
            HttpDataSource.InvalidResponseCodeException h = (HttpDataSource.InvalidResponseCodeException) c;
            String host = h.dataSpec.uri.getHost();
            // The site's host says what was watched: only in a developer's build (ru.toxblh.luch.dev).
            if (BuildConfig.APPLICATION_ID.endsWith(".dev")) {
                try {
                    details.put("host", host);
                } catch (JSONException ignored) {
                }
            }
            Reports.error(this, "media: HTTP " + h.responseCode, null, details);
            fail("HTTP " + h.responseCode + " from " + host);
            return;
        }
        Reports.error(this, "media: " + e.getErrorCodeName(), e, details);
        fail("player error " + e.getErrorCodeName() + (c == null || c.getMessage() == null ? "" : ": " + c.getMessage()));
    }

    @Override
    public void onVideoSizeChanged(VideoSize size) {
        if (size.width <= 0 || size.height <= 0) return;
        videoW = Math.round(size.width * size.pixelWidthHeightRatio);
        videoH = size.height;
        fit();
    }

    @Override
    public void onCues(CueGroup cues) {
        bitmapCues.show(cues.cues);
        StringBuilder text = new StringBuilder();
        for (Cue c : cues.cues) {
            if (c.text == null) continue;
            if (text.length() > 0) text.append('\n');
            text.append(c.text);
        }
        subtitle.setText(text);
    }

    @Override
    public void onTracksChanged(Tracks tracks) {
        showTurned(isTurned(tracks));
        // A source made again first has no tracks: what is chosen waits for its real ones.
        if (tracks.getGroups().isEmpty()) {
            report(null);
        } else if (forcedAfterMerge && prepared && hasSidecarTrack()) {
            forcedAfterMerge = false;
            showForced();
        } else if (subAfterSwitch != null && prepared) {
            String id = subAfterSwitch;
            subAfterSwitch = null;
            selectSub(id);
        } else {
            report(null);
        }
    }

    /**
     * A live stream moved on past where this one was (a long pause, a slow network, LUCH-EL): played on from its live
     * edge, as the player's own guide says, instead of ending the show. One that keeps falling behind is an error.
     */
    private boolean backToLive(PlaybackException e) {
        ExoPlayer p = player;
        if (p == null || e.errorCode != PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
                || !liveJumps.allowed(SystemClock.elapsedRealtime())) return false;
        Log.i(LuchService.TAG, "media: behind the live window, on from the live edge");
        p.seekToDefaultPosition();
        p.prepare();
        return true;
    }

    /**
     * A video the TV's decoders cannot play (LUCH-2S: VP9 2160p on a TV whose decoders stop at 1080p): not Luch's
     * fault, so no report. The person and the sender are told what it is ("this TV cannot decode VP9 2160p"), and
     * it is counted (PlayProbe.cannotDecode). A decoder that said it could and failed is still a report.
     */
    private boolean beyondTheDecoders(PlaybackException e) {
        if (!(e instanceof ExoPlaybackException)) return false;
        ExoPlaybackException x = (ExoPlaybackException) e;
        Format f = x.rendererFormat;
        if (x.type != ExoPlaybackException.TYPE_RENDERER || f == null || !MimeTypes.isVideo(f.sampleMimeType)) {
            return false;
        }
        PlayCaps.Level level = PlayProbe.caps(this).fit(f.sampleMimeType, f.width, f.height, f.frameRate).level;
        if (!PlayCaps.cannotDecode(e.getErrorCodeName(), x.rendererFormatSupport == C.FORMAT_HANDLED, level)) {
            return false;
        }
        String mime = f.sampleMimeType;
        Log.i(LuchService.TAG, "media: " + e.getErrorCodeName() + ", format beyond the decoders: " + f
                + (e.getCause() == null ? "" : " (" + e.getCause() + ")"));
        PlayProbe.cannotDecode(this, mime, f.width, f.height, f.frameRate, "player");
        cannotDecode = MediaLink.format(mime, f.width, f.height, f.frameRate);
        message.setText(getString(R.string.media_cannot_decode, PlayCaps.describe(mime, f.width, f.height, f.frameRate)));
        lastBy = "receiver";
        state = "error";
        report(PlayCaps.cannotDecodeDetail(mime, f.width, f.height, f.frameRate));
        closeSoon("error", 5000);
        return true;
    }

    // ---- what the playback really does (PlayFacts) ------------------------------------------------------------

    private final AnalyticsListener analytics = new AnalyticsListener() {
        // Called on the main thread. A new format comes before the decoder made for it: the facts begin once the
        // decoder is there, or at once when the one there goes on with it (another size of a stream).
        @Override
        public void onVideoDecoderInitialized(EventTime t, String name, long initializedMs, long initMs) {
            decoderName = name;
            decoderInitMs = initMs;
            startFacts(videoFormat);
        }

        @Override
        public void onVideoInputFormatChanged(EventTime t, Format format, DecoderReuseEvaluation reuse) {
            videoFormat = format;
            if (reuse != null && reuse.result != DecoderReuseEvaluation.REUSE_RESULT_NO) startFacts(format);
        }

        @Override
        public void onIsPlayingChanged(EventTime t, boolean playing) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (playing && playingSince < 0) playingSince = now;
            if (!playing && playingSince >= 0) {
                played += now - playingSince;
                playingSince = -1;
            }
        }
    };

    private long playedMs() {
        return played + (playingSince >= 0 ? android.os.SystemClock.elapsedRealtime() - playingSince : 0);
    }

    private void startFacts(Format format) {
        ExoPlayer p = player;
        if (p == null || format == null || !MimeTypes.isVideo(format.sampleMimeType) || decoderName == null) return;
        PlayFacts old = facts;
        if (old != null && old.w == format.width && old.h == format.height && old.decoder.equals(decoderName)) return;
        finishFacts();
        DecoderCounters c = p.getVideoDecoderCounters();
        if (c != null) c.ensureUpdated();
        frames.start(c, c == null ? 0 : c.renderedOutputBufferCount, c == null ? 0 : c.droppedBufferCount);
        playedAtStart = playedMs();
        facts = new PlayFacts(format.sampleMimeType, decoderName, PlayProbe.hardware(this, decoderName),
                format.width, format.height, format.frameRate);
        facts.initMs = decoderInitMs;
        factsLogged = false;
        PlayCaps.Fit fit = PlayProbe.caps(this).fit(format.sampleMimeType, format.width, format.height, format.frameRate);
        Log.i(LuchService.TAG, "media: decoder " + decoderName + " for " + PlayCaps.describe(format.sampleMimeType,
                format.width, format.height, format.frameRate) + (format.frameRate > 0 ? " at " + format.frameRate
                + " fps" : "") + ", init " + decoderInitMs + " ms; criteria: "
                + fit.level.name().toLowerCase(Locale.ROOT) + (fit.decoder == null ? "" : " by " + fit.decoder));
        PlayProbe.now(facts);
    }

    /** The decoder's counters into the facts; once 10 s have played, a line in the log. */
    private void updateFacts() {
        ExoPlayer p = player;
        PlayFacts f = facts;
        if (p == null || f == null) return;
        DecoderCounters c = p.getVideoDecoderCounters();
        if (c == null) return;
        c.ensureUpdated();
        frames.at(c, c.renderedOutputBufferCount, c.droppedBufferCount);
        f.update(playedMs() - playedAtStart, frames.rendered(), frames.dropped());
        PlayProbe.now(f);
        if (!factsLogged && f.playedMs >= 10_000) {
            factsLogged = true;
            Log.i(LuchService.TAG, "media: playing " + f.line());
        }
    }

    /** The facts so far are set against the criteria (and may change them for next time). */
    private void finishFacts() {
        updateFacts();
        PlayFacts f = facts;
        facts = null;
        if (f != null) PlayProbe.finished(this, f);
    }

    private void fail(String detail) {
        Log.w(LuchService.TAG, "media: " + detail);
        message.setText(getString(R.string.media_failed));
        lastBy = "receiver";
        state = "error";
        report(detail);
        closeSoon("error", 3000);
    }

    /**
     * Closes the screen in a moment, once the sender has seen the end or the error; the cast it was for is told why.
     * A new cast meanwhile (a sender trying the link another way right after a failure) keeps the screen: take()
     * drops this, or the new cast's screen would close under it and the sender hear that it ended.
     */
    private void closeSoon(String reason, long ms) {
        MediaCast m = cast;
        if (closing != null) main.removeCallbacks(closing);
        closing = () -> {
            closing = null;
            if (m == null || m != cast) return;
            m.endedHere(reason);
            finish();
        };
        main.postDelayed(closing, ms);
    }

    // ---- commands, from the sender or from the remote --------------------------------------------------------

    void command(JSONObject c, String by) {
        if ("state".equals(c.optString("do"))) { // a question, not a change: "by" stays who changed it last
            report(null);
            return;
        }
        lastBy = by;
        String what = c.optString("do");
        switch (what) {
            case "play":
                play(true);
                break;
            case "pause":
                play(false);
                break;
            case "toggle":
                play(!wantPlaying);
                break;
            case "seek":
                seek((long) (c.optDouble("pos", 0) * 1000));
                break;
            case "skip":
                seek(position() + (long) (c.optDouble("by", 0) * 1000));
                break;
            case "rate":
                rate = clampRate((float) c.optDouble("rate", 1));
                applyRate();
                report(null);
                break;
            case "audio":
                selectAudio(c.optString("id"));
                break;
            case "sub":
                subChosen = true;
                forcedAfterMerge = false;
                selectSub(c.isNull("id") ? null : c.optString("id"));
                break;
            case "next":
            case "prev":
                // Another device's Next or Previous (PROTOCOL.md 4o): as the episode row's buttons.
                goEpisode(what);
                break;

            default:
                Log.i(LuchService.TAG, "media_cmd ignored: " + what);
        }
        showOsd();
    }

    private static float clampRate(float r) {
        return Float.isNaN(r) || r <= 0 ? 1f : Math.max(0.25f, Math.min(4f, r));
    }

    private void play(boolean on) {
        wantPlaying = on;
        ExoPlayer p = player;
        if (p == null || !prepared || ended) return;
        p.setPlayWhenReady(on);
        setState(on ? "playing" : "paused");
    }

    private void seek(long ms) {
        ExoPlayer p = player;
        if (p == null || !prepared) {
            resumeAt = Math.max(0, ms);
            return;
        }
        // A live stream is not sought in: a page's player sends where it was in its own window of it.
        long dur = p.getDuration();
        if (p.isCurrentMediaItemLive() || dur == C.TIME_UNSET) return;
        long to = Math.max(0, Math.min(ms, dur - 500));
        p.seekTo(to);
        if (ended && to < dur - 1000) ended = false;
    }

    private void applyRate() {
        ExoPlayer p = player;
        if (p != null) p.setPlaybackParameters(new PlaybackParameters(rate));
    }

    /** The groups of one kind of track (audio or text), in the player's order: their index is our track id. */
    private List<Tracks.Group> groups(int type) {
        List<Tracks.Group> out = new ArrayList<>();
        ExoPlayer p = player;
        if (p == null) return out;
        for (Tracks.Group g : p.getCurrentTracks().getGroups()) if (g.getType() == type) out.add(g);
        return out;
    }

    /** A text group's id: the sender's own for a subtitle it listed, "t<n>" for one in the stream. */
    private String subId(Tracks.Group g, int n) {
        String id = g.getTrackFormat(0).id;
        // A track of a picture subtitle file merged with the film.
        String sidecar = sidecars.isEmpty() ? null : PictureSubs.sidecarId(id, sidecars);
        if (sidecar != null) return sidecar;
        if (id != null) {
            // Side-loaded tracks' ids come with the player's own prefix ("1:s0").
            String bare = id.substring(id.lastIndexOf(':') + 1);
            if (senderSubs.containsKey(bare)) return bare;
            if (senderSubs.containsKey(id)) return id;
        }
        return "t" + n;
    }

    /**
     * A forced subtitle track (the file's mark, a forced HLS rendition, or the sender's) is shown from the start, as
     * players show one; the rest stay off until chosen (PROTOCOL.md 4b).
     */
    private void showForced() {
        List<Tracks.Group> text = groups(C.TRACK_TYPE_TEXT);
        List<Boolean> forced = new ArrayList<>();
        for (int i = 0; i < text.size(); i++) {
            Format f = text.get(i).getTrackFormat(0);
            forced.add((f.selectionFlags & C.SELECTION_FLAG_FORCED) != 0 || senderForced.contains(subId(text.get(i), i)));
        }
        int k = PictureSubs.shownAtStart(forced);
        if (k >= 0) selectSub(subId(text.get(k), k));
    }

    /** Whether the player's tracks are those of a source with the sidecars merged (made again with them). */
    private boolean hasSidecarTrack() {
        List<Tracks.Group> text = groups(C.TRACK_TYPE_TEXT);
        for (int i = 0; i < text.size(); i++)
            if (PictureSubs.sidecarId(text.get(i).getTrackFormat(0).id, sidecars) != null) return true;
        return false;
    }

    private void selectAudio(String id) {
        ExoPlayer p = player;
        if (p == null || !prepared || id == null || !id.startsWith("a")) return;
        try {
            Tracks.Group g = groups(C.TRACK_TYPE_AUDIO).get(Integer.parseInt(id.substring(1)));
            p.setTrackSelectionParameters(p.getTrackSelectionParameters().buildUpon()
                    .setOverrideForType(new TrackSelectionOverride(g.getMediaTrackGroup(), 0)).build());
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "audio track " + id + ": " + e);
        }
        report(null);
    }

    private void selectSub(String id) {
        ExoPlayer p = player;
        if (p == null || !prepared) return;
        subtitle.setText("");
        bitmapCues.show(java.util.Collections.emptyList());
        TrackSelectionParameters.Builder b = p.getTrackSelectionParameters().buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT);
        Tracks.Group chosen = null;
        List<Tracks.Group> text = groups(C.TRACK_TYPE_TEXT);
        for (int i = 0; id != null && i < text.size(); i++) if (id.equals(subId(text.get(i), i))) chosen = text.get(i);
        if (chosen == null) {
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true);
        } else {
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(new TrackSelectionOverride(chosen.getMediaTrackGroup(), 0));
        }
        p.setTrackSelectionParameters(b.build());
        report(null);
    }

    // ---- reporting -------------------------------------------------------------------------------------------

    private void setState(String s) {
        state = s;
        report(null);
        if ("playing".equals(s) && !lineShownAtStart) {
            lineShownAtStart = true;   // once a video starts: what it plays with
            showLine();
        }
        showOsd();
    }

    private long position() {
        ExoPlayer p = player;
        return p == null || !prepared ? resumeAt : p.getCurrentPosition();
    }

    /** How long a live stream has played here (ms), and when that was last counted (elapsed realtime, or -1). */
    private long livePlayed, liveCounted = -1;

    /**
     * The position to show and report: for a live stream, how long it has played here (the position in its window
     * runs backwards and jumps as the window slides on); otherwise the position.
     */
    private long shownPosition() {
        ExoPlayer p = player;
        if (p == null || !prepared || !p.isCurrentMediaItemLive()) return position();
        long now = android.os.SystemClock.elapsedRealtime();
        livePlayed = MediaLink.played(livePlayed, liveCounted, now, p.isPlaying());
        liveCounted = now;
        return livePlayed;
    }

    /** The length in ms; -1 when unknown, and for a live stream (its window is no length to show). */
    private long duration() {
        ExoPlayer p = player;
        if (p == null || !prepared || p.isCurrentMediaItemLive()) return -1;
        long d = p.getDuration();
        return d == C.TIME_UNSET ? -1 : d;
    }

    /** One {@code media_state} line (PROTOCOL.md section 4b) to the sender that started it. */
    JSONObject stateJson(String detail) throws JSONException {
        long dur = duration();
        boolean live = prepared && player != null && player.isCurrentMediaItemLive();
        JSONObject s = new JSONObject()
                .put("t", "media_state")
                .put("state", buffering && "playing".equals(state) ? "loading" : state)
                .put("pos", shownPosition() / 1000.0)
                .put("dur", live || dur <= 0 ? JSONObject.NULL : dur / 1000.0)
                .put("rate", (double) rate)
                .put("live", live)
                .put("by", lastBy);
        if (videoW > 0) s.put("w", videoW).put("h", videoH);
        JSONArray audio = new JSONArray(), subs = new JSONArray();
        String selAudio = null, selSub = null;
        if (player != null && prepared) {
            List<Tracks.Group> a = groups(C.TRACK_TYPE_AUDIO);
            for (int i = 0; i < a.size(); i++) {
                Format f = a.get(i).getTrackFormat(0);
                audio.put(new JSONObject().put("id", "a" + i).put("lang", lang(f)).put("label", trackLabel(f, i)));
                if (a.get(i).isSelected()) selAudio = "a" + i;
            }
            List<Tracks.Group> t = groups(C.TRACK_TYPE_TEXT);
            for (int i = 0; i < t.size(); i++) {
                Format f = t.get(i).getTrackFormat(0);
                String id = subId(t.get(i), i);
                String label = senderSubs.containsKey(id) ? senderSubs.get(id) : trackLabel(f, i);
                subs.put(new JSONObject().put("id", id).put("lang", lang(f)).put("label", label));
                if (t.get(i).isSelected()) selSub = id;
            }
        }
        s.put("tracks", new JSONObject().put("audio", audio).put("sub", subs));
        s.put("sel", new JSONObject().put("audio", selAudio == null ? JSONObject.NULL : selAudio)
                .put("sub", selSub == null ? JSONObject.NULL : selSub));
        if (detail != null) s.put("detail", detail);
        if (cannotDecode != null && "error".equals(state)) s.put("why", "cannot_decode").put("format", cannotDecode);
        return s;
    }

    private static String lang(Format f) {
        String l = f.language;
        return l == null || "und".equals(l) ? "" : l;
    }

    private static String trackLabel(Format f, int i) {
        if (f.label != null && !f.label.isEmpty()) return f.label;
        String lang = lang(f);
        if (lang.isEmpty()) return "#" + i;
        Locale l = new Locale(lang);
        String name = l.getDisplayLanguage();
        return name.isEmpty() ? lang : name;
    }

    private void report(String detail) {
        MediaCast m = cast;
        if (m == null) return;
        try {
            JSONObject s = stateJson(detail);
            m.state(s);
            if (tvSession != null) tvSession.show(ShowNow.media(s, m.title, m.nav, m.poster));
        } catch (JSONException ignored) {
        }
    }

    /** What the system's media controls see changed without a media_state to the sender (the episodes' offer). */
    private void sessionChanged() {
        MediaCast m = cast;
        if (m == null || tvSession == null) return;
        try {
            tvSession.show(ShowNow.media(stateJson(null), m.title, m.nav, m.poster));
        } catch (JSONException ignored) {
        }
    }

    /**
     * A command of the system's media controls or Assistant (TvSession), as the remote's: media_cmd to the player,
     * media_go for an episode, stop as Back without its second press.
     */
    private void sessionCommand(ShowNow n, JSONObject msg) {
        MediaCast m = cast;
        if (m == null || isFinishing()) return;
        switch (msg.optString("t")) {
            case "media_cmd":
                command(msg, "receiver");
                break;
            case "media_go":
                goEpisode(msg.optString("to"));
                break;
            case "stop":
                m.endedHere("back");
                cast = null;
                finish();
                break;
            default:
                break;
        }
    }

    // ---- the screen ----------------------------------------------------------------------------------------

    private void showOsd() {
        updateOsd();
        osd.animate().cancel();
        osd.setAlpha(1f);
        osdVisible = true;
        main.removeCallbacks(hideOsd);
        main.postDelayed(hideOsd, OSD_MS);
    }

    /** The controls fade out; the state line goes with them (it comes back at the next start, or with up). */
    private void fadeOsd(long ms) {
        main.removeCallbacks(hideOsd);
        osdVisible = false;
        osd.animate().alpha(0f).setDuration(ms).withEndAction(() -> {
            if (!osdVisible) stateLine.setVisibility(View.GONE);
        }).start();
    }

    /** Up: the controls come up with the state line, or go when they are up. */
    private void toggleOsd() {
        if (osdVisible && seekTarget < 0) {
            fadeOsd(200);
        } else {
            showLine();
            showOsd();
        }
    }

    private void showLine() {
        updateLine();
        stateLine.setVisibility(View.VISIBLE);
    }

    private void updateLine() {
        MediaCast m = cast;
        boolean hasSubs = false;
        String sub = null;
        try {
            JSONObject st = stateJson(null);
            JSONArray subs = st.optJSONObject("tracks").optJSONArray("sub");
            hasSubs = subs != null && subs.length() > 0;
            JSONObject sel = st.optJSONObject("sel");
            if (hasSubs && !sel.isNull("sub")) sub = label(subs, sel.optString("sub"), null);
        } catch (JSONException ignored) {
        }
        String source = m != null && m.qualities.size() > 1 ? MediaLink.qualityLabel(currentQuality(m)) : "";
        stateLine.setText(PlayerLine.text(new PlayerLine.Words(getString(R.string.media_subs_short),
                getString(R.string.media_subs_off), getString(R.string.media_speed_title)),
                hasSubs, sub, videoW, videoH, source, rate));
    }

    /** The tab's icon and title over the media's title, when the sender said (PROTOCOL.md 4b, "The page"). */
    private void showPage(MediaCast m) {
        TabPage p = m.page;
        String line = p == null ? "" : p.line(m.title);
        siteText.setText(line);
        siteIcon.setImageDrawable(null);
        siteIcon.setVisibility(View.GONE);
        siteRow.setVisibility(line.isEmpty() ? View.GONE : View.VISIBLE);
        if (p == null || p.icon.isEmpty()) return;
        int px = Ui.dp(this, 20);
        new Thread(() -> {
            android.graphics.Bitmap b = TvSession.fetchPicture(SenderPath.fetchUrl(SenderPath.of(m.control), p.icon),
                    Math.max(px, 64));
            if (b == null) return;
            runOnUiThread(() -> {
                if (cast != m || isFinishing()) return;
                siteIcon.setImageBitmap(b);
                siteIcon.setVisibility(View.VISIBLE);
                siteRow.setVisibility(View.VISIBLE);
            });
        }, "luch-page-icon").start();
    }

    /** For tests: whether the controls are up. */
    boolean osdUp() {
        return osdVisible;
    }

    /** For tests: the state line while it shows, else null. */
    String stateLineShown() {
        return osdVisible && stateLine.getVisibility() == View.VISIBLE ? stateLine.getText().toString() : null;
    }

    /** For tests: the tab's line over the title ("" when none), and whether its icon shows. */
    String siteLine() {
        return siteRow.getVisibility() == View.VISIBLE ? siteText.getText().toString() : "";
    }

    boolean siteIconShown() {
        return siteIcon.getVisibility() == View.VISIBLE && siteIcon.getDrawable() != null;
    }

    private void updateOsd() {
        long pos = seekTarget >= 0 ? seekTarget : shownPosition();
        long dur = duration();
        bar.set(dur > 0 ? (float) pos / dur : 0f);
        time.setText(dur > 0 ? clock(pos) + " / " + clock(dur) : clock(pos));
        String b = "";
        if ("paused".equals(state)) b = getString(R.string.media_paused);
        if (rate != 1f) b = (b.isEmpty() ? "" : b + "  ·  ") + speed(rate);
        badge.setText(b);
        if (stateLine.getVisibility() == View.VISIBLE) updateLine();
    }

    static String speed(float r) {
        return (r == (int) r ? String.valueOf((int) r) : String.valueOf(r)) + "×";
    }

    static String clock(long ms) {
        long s = Math.max(0, ms / 1000);
        return s >= 3600
                ? String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
                : String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    /** Whether the video that plays says it is to be turned: a phone films upright lying down and only marks it so. */
    private static boolean isTurned(Tracks tracks) {
        for (Tracks.Group g : tracks.getGroups()) {
            if (g.getType() != C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < g.length; i++) {
                if (g.isTrackSelected(i)) return g.getTrackFormat(i).rotationDegrees != 0;
            }
        }
        return false;
    }

    /**
     * A turned video goes to a TextureView. The turn is only a mark on the decoder's buffers, and whoever shows them
     * has to follow it: a SurfaceView's go straight to the TV's video layer, and some ignore the mark (Amlogic: MIBOX4,
     * Android 9), so the picture lay on its side, squeezed into the upright rectangle fit() had made for it. A
     * TextureView is drawn by the app's own renderer, which turns it on every device. Other videos stay on the
     * SurfaceView: the video layer costs less and is the way to HDR. It stays below either way, its callbacks say when
     * the screen is there.
     */
    private void showTurned(boolean on) {
        if (on == (turned != null)) return;
        if (on) {
            turned = new TextureView(this);
            root.addView(turned, root.indexOfChild(surface) + 1, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        }
        TextureView gone = on ? null : turned;
        if (!on) turned = null;
        if (player != null) putVideoOn(player);
        if (gone != null) root.removeView(gone);
        fit();
    }

    private void putVideoOn(ExoPlayer p) {
        if (turned != null) p.setVideoTextureView(turned);
        else p.setVideoSurfaceHolder(surface.getHolder());
    }

    /** The surface the size of the video, centred: black bars, never stretched. */
    private void fit() {
        if (videoW <= 0 || videoH <= 0) return;
        int w = root.getWidth(), h = root.getHeight();
        if (w <= 0 || h <= 0) {
            root.post(this::fit);
            return;
        }
        float scale = Math.min((float) w / videoW, (float) h / videoH);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surface.getLayoutParams();
        lp.width = Math.round(videoW * scale);
        lp.height = Math.round(videoH * scale);
        lp.gravity = Gravity.CENTER;
        surface.setLayoutParams(lp);
        if (turned != null) turned.setLayoutParams(new FrameLayout.LayoutParams(lp.width, lp.height, Gravity.CENTER));
        // Picture subtitles are placed on the video's own rectangle.
        FrameLayout.LayoutParams bp = (FrameLayout.LayoutParams) bitmapCues.getLayoutParams();
        bp.width = lp.width;
        bp.height = lp.height;
        bp.gravity = Gravity.CENTER;
        bitmapCues.setLayoutParams(bp);
    }

    /** The buttons under the video, the focus on speed; they close by themselves when left alone. */
    private void openBar() {
        if (menu != null && menu.isShowing()) return;
        JSONObject st;
        try {
            st = stateJson(null);
        } catch (JSONException e) {
            return;
        }
        JSONArray audio = st.optJSONObject("tracks").optJSONArray("audio");
        JSONArray subs = st.optJSONObject("tracks").optJSONArray("sub");
        JSONObject sel = st.optJSONObject("sel");
        String selAudio = sel.isNull("audio") ? null : sel.optString("audio");
        String selSub = sel.isNull("sub") ? null : sel.optString("sub");
        List<PlayerBar.Choice> list = new ArrayList<>();
        if (audio != null && audio.length() > 1) {
            list.add(new PlayerBar.Choice(getString(R.string.media_audio_short), label(audio, selAudio, "—"),
                    () -> trackMenu(audio, "audio", selAudio, false)));
        }
        if (subs != null && subs.length() > 0) {
            list.add(new PlayerBar.Choice(getString(R.string.media_subs_short),
                    label(subs, selSub, getString(R.string.media_subs_off)), () -> trackMenu(subs, "sub", selSub, true)));
        }
        MediaCast m = cast;
        if (m != null && m.qualities.size() > 1) {
            list.add(new PlayerBar.Choice(getString(R.string.media_quality), MediaLink.qualityLabel(currentQuality(m)),
                    this::qualityMenu));
        }
        list.add(new PlayerBar.Choice(getString(R.string.media_speed_title), speed(rate), this::speedMenu));
        choices.show(list);
        showEpisodes();
        showOsd();
        main.removeCallbacks(hideOsd);
        keepBar();
    }

    /** The focused button's label while the buttons are open, else null (for tests). */
    String focusedButton() {
        if (!choices.isOpen()) return null;
        return episodes.hasFocus() ? episodes.focusedLabel() : choices.focusedLabel();
    }

    private void keepBar() {
        main.removeCallbacks(closeBar);
        main.postDelayed(closeBar, BAR_MS);
    }

    private void closeBar() {
        main.removeCallbacks(closeBar);
        if (!choices.isOpen()) return;
        choices.hide();
        episodes.hide();
        showOsd();
    }

    private static String label(JSONArray tracks, String id, String none) {
        for (int i = 0; tracks != null && id != null && i < tracks.length(); i++) {
            JSONObject t = tracks.optJSONObject(i);
            if (id.equals(t.optString("id"))) return t.optString("label");
        }
        return none;
    }

    private JSONObject currentQuality(MediaCast m) {
        String url = quality != null ? quality : m.url;
        for (JSONObject q : m.qualities) if (url.equals(q.optString("url"))) return q;
        return m.qualities.get(0);
    }

    private void qualityMenu() {
        MediaCast m = cast;
        if (m == null) return;
        String[] labels = new String[m.qualities.size()];
        JSONObject now = currentQuality(m);
        int chosen = 0;
        for (int i = 0; i < labels.length; i++) {
            labels[i] = MediaLink.qualityLabel(m.qualities.get(i));
            if (m.qualities.get(i) == now) chosen = i;
        }
        choose(getString(R.string.media_quality), labels, chosen, which -> switchQuality(m.qualities.get(which)));
    }

    /** Another source of the same video, from where it is now, playing or paused as it was, its subtitle kept. */
    private void switchQuality(JSONObject q) {
        MediaCast m = cast;
        String url = q.optString("url");
        if (m == null || url.equals(quality != null ? quality : m.url)) return;
        try {
            JSONObject sel = stateJson(null).optJSONObject("sel");
            subAfterSwitch = sel.isNull("sub") ? null : sel.optString("sub");
        } catch (JSONException e) {
            subAfterSwitch = null;
        }
        if (prepared) resumeAt = position();
        quality = url;
        releasePlayer();
        subtitle.setText("");
        bitmapCues.show(java.util.Collections.emptyList());
        state = "loading";
        livePlayed = 0;
        liveCounted = -1;
        buffering = false;
        message.setText(getString(R.string.media_loading));
        main.removeCallbacks(loadTimeout);   // counted from open()
        report(null);
        if (surfaceReady) open();
    }

    /** What a list does with the row picked (java.util.function is Android 7+). */
    private interface Pick {
        void at(int index);
    }

    /** One list to pick from, the current one marked; the bar closes once something is picked. */
    private void choose(String title, String[] labels, int chosen, Pick pick) {
        main.removeCallbacks(closeBar);
        menu = new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle(title)
                .setSingleChoiceItems(labels, chosen, (d, which) -> {
                    pick.at(which);
                    d.dismiss();
                    closeBar();
                })
                .setOnCancelListener(d -> keepBar())
                .create();
        // The remote starts on the current choice: Android 16 opens the list on its first row however it was set.
        menu.setOnShowListener(d -> {
            android.widget.ListView lv = ((AlertDialog) d).getListView();
            if (lv != null) lv.post(() -> lv.setSelection(chosen));
        });
        menu.show();
    }

    private void speedMenu() {
        String[] labels = new String[RATES.length];
        int chosen = 2;
        for (int i = 0; i < RATES.length; i++) {
            labels[i] = speed(RATES[i]);
            if (RATES[i] == rate) chosen = i;
        }
        choose(getString(R.string.media_speed_title), labels, chosen, which -> {
            try {
                command(new JSONObject().put("do", "rate").put("rate", (double) RATES[which]), "receiver");
            } catch (JSONException ignored) {
            }
        });
    }

    private void trackMenu(JSONArray tracks, String kind, String selected, boolean offItem) {
        List<String> labels = new ArrayList<>(), ids = new ArrayList<>();
        if (offItem) {
            labels.add(getString(R.string.media_subs_off));
            ids.add(null);
        }
        int chosen = 0;
        for (int i = 0; i < tracks.length(); i++) {
            JSONObject t = tracks.optJSONObject(i);
            labels.add(t.optString("label"));
            ids.add(t.optString("id"));
            if (t.optString("id").equals(selected)) chosen = labels.size() - 1;
        }
        choose(getString(kind.equals("audio") ? R.string.media_audio : R.string.media_subs),
                labels.toArray(new String[0]), chosen, which -> {
                    try {
                        JSONObject c = new JSONObject().put("do", kind);
                        c.put("id", ids.get(which) == null ? JSONObject.NULL : ids.get(which));
                        command(c, "receiver");
                    } catch (JSONException ignored) {
                    }
                });
    }

    // ---- the remote ----------------------------------------------------------------------------------------

    @Override
    public boolean onKeyDown(int key, KeyEvent e) {
        if (choices.isOpen()) {
            keepBar();
            switch (key) {
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    (episodes.hasFocus() ? episodes : choices).move(-1);   // between the buttons, by their order
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    (episodes.hasFocus() ? episodes : choices).move(1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    if (episodes.hasFocus()) choices.move(0);   // back to the first row
                    else closeBar();
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    if (episodes.isOpen() && !episodes.hasFocus()) episodes.move(0);   // to the episodes' row
                    return true;
                default:
                    break;
            }
        }
        switch (key) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                e.startTracking();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_SPACE:
                local("toggle", 0);
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                local("play", 0);
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                local("pause", 0);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                holdSeek(-1, e.getRepeatCount());
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                holdSeek(1, e.getRepeatCount());
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                toggleOsd();
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_MENU:
                openBar();
                return true;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                if (goEpisode(key == KeyEvent.KEYCODE_MEDIA_NEXT ? "next" : "prev")) return true;
                return super.onKeyDown(key, e);
            default:
                return super.onKeyDown(key, e);
        }
    }

    @Override
    public boolean onKeyLongPress(int key, KeyEvent e) {
        if (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER) {
            openBar();
            return true;
        }
        return super.onKeyLongPress(key, e);
    }

    @Override
    public boolean onKeyUp(int key, KeyEvent e) {
        switch (key) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                if (e.isCanceled() || (e.getFlags() & KeyEvent.FLAG_LONG_PRESS) != 0) return true;
                if (ending.cardUp()) cancelCard();   // OK on the "next episode" card is its Cancel
                else local("toggle", 0);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if (seekTarget >= 0) {
                    long to = seekTarget;
                    seekTarget = -1;
                    try {
                        command(new JSONObject().put("do", "seek").put("pos", to / 1000.0), "receiver");
                    } catch (JSONException ignored) {
                    }
                }
                return true;
            default:
                return super.onKeyUp(key, e);
        }
    }

    /**
     * Left or right: 10 s a press; held, the target moves on (10 s steps, 30 s after two seconds) and the seek
     * happens once, when the key is let go.
     */
    private void holdSeek(int dir, int repeat) {
        if (seekTarget < 0) seekTarget = position();
        if (repeat == 0 || repeat % 3 == 0) {
            long step = repeat > 40 ? 30_000 : 10_000;
            long dur = duration();
            seekTarget = Math.max(0, seekTarget + dir * step);
            if (dur > 0) seekTarget = Math.min(seekTarget, dur - 1000);
        }
        showOsd();
    }

    private void local(String what, double by) {
        try {
            command(new JSONObject().put("do", what).put("by", by), "receiver");
        } catch (JSONException ignored) {
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getAction() == MotionEvent.ACTION_UP) {
            if (osd.getAlpha() < 0.5f) showOsd();
            else local("toggle", 0);
            return true;
        }
        return true;
    }

    // Android 12 and older only: from 13 the app opts into OnBackInvokedCallback (registered in onCreate).

    @android.annotation.SuppressLint("GestureBackNavigation")

    @Override
    public void onBackPressed() {
        back();
    }

    /** Back on the remote: the sender is told, and the video stops. */
    private void back() {
        if (menu != null && menu.isShowing()) {
            menu.dismiss();
            return;
        }
        if (choices.isOpen()) {
            closeBar();
            return;
        }
        if (ending.cardUp()) {   // Back cancels the "next episode" card; the video plays on
            cancelCard();
            return;
        }
        if (!backGuard.confirm(this)) return;
        MediaCast m = cast;
        if (m != null) m.endedHere("back");
        cast = null;
        finish();
    }

    // ---- episodes: previous and next (PROTOCOL.md 4b); the timing is EpisodeNav's -----------------------------

    private final Runnable hideEpisodeCard = () -> episodeCard.setVisibility(View.GONE);

    private void addEpisodeViews() {
        episodes = new PlayerBar(this);
        episodes.setVisibility(View.GONE);
        LinearLayout.LayoutParams ep = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        ep.topMargin = Ui.dp(this, 12);
        osd.addView(episodes, ep);
        episodeCard = new LinearLayout(this);
        episodeCard.setOrientation(LinearLayout.VERTICAL);
        episodeCard.setGravity(Gravity.END);
        int pad = Ui.dp(this, 16);
        episodeCard.setPadding(pad, pad, pad, pad);
        episodeCard.setBackground(Ui.round(this, 0xE0292A2F, 16, 0));
        episodeText = Ui.text(this, "", 18, Ui.TEXT, true);
        episodeText.setSingleLine(true);   // one line whatever the sender's title: cut with "…"
        episodeText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        episodeCard.addView(episodeText);
        episodeCancel = Ui.text(this, getString(R.string.episode_cancel), 17, Ui.ON_AMBER, true);
        int padH = Ui.dp(this, 20), padV = Ui.dp(this, 8);
        episodeCancel.setPadding(padH, padV, padH, padV);
        episodeCancel.setBackground(Ui.round(this, Ui.AMBER, 24, 0));
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        cp.topMargin = Ui.dp(this, 12);
        episodeCard.addView(episodeCancel, cp);
        episodeCard.setVisibility(View.GONE);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        lp.topMargin = lp.rightMargin = Ui.dp(this, 32);
        root.addView(episodeCard, lp);
    }

    /** A new video: its own end, no card. */
    private void resetEpisodes() {
        ending = new EpisodeNav.Ending();
        main.removeCallbacks(hideEpisodeCard);
        episodeCard.setVisibility(View.GONE);
        if (choices.isOpen()) showEpisodes();
    }

    private EpisodeNav nav() {
        MediaCast m = cast;
        return m == null ? null : m.nav;
    }

    /** The row of the episodes there are, under the open bar; the focus stays where it was. */
    private void showEpisodes() {
        EpisodeNav nav = nav();
        List<PlayerBar.Choice> list = new ArrayList<>();
        if (nav != null && nav.prev != null) {
            list.add(new PlayerBar.Choice(EpisodeNav.button(getString(R.string.episode_prev), nav.prev, false), null,
                    () -> goEpisode("prev")));
        }
        if (nav != null && nav.next != null) {
            list.add(new PlayerBar.Choice(EpisodeNav.button(getString(R.string.episode_next), nav.next, true), null,
                    () -> goEpisode("next")));
        }
        boolean focused = episodes.hasFocus();
        if (list.isEmpty()) {
            episodes.hide();
            if (focused) choices.move(0);
        } else {
            episodes.show(list, false);
            if (focused) episodes.move(0);
        }
    }

    /** A note in the card's place, without Cancel ("Switching…", or that it failed). */
    private void episodeNote(String text) {
        main.removeCallbacks(hideEpisodeCard);
        episodeText.setText(text);
        episodeCancel.setVisibility(View.GONE);
        episodeCard.setVisibility(View.VISIBLE);
    }

    /** Twice a second: the card's countdown (held unless it plays), its end, and the switch given up on after 40 s. */
    private void episodeTick() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (ending.gaveUp(now)) {
            Log.i(LuchService.TAG, "media_go: no new media in " + EpisodeNav.GIVE_UP_MS / 1000 + " s");
            switchFailed();
            return;
        }
        if (ending.waiting()) return;
        ExoPlayer p = player;
        boolean live = p != null && prepared && p.isCurrentMediaItemLive();
        boolean wasUp = ending.cardUp();
        boolean plays = p != null && EpisodeNav.Ending.counts(p.getPlaybackState(), p.getPlayWhenReady(),
                p.getPlaybackSuppressionReason());
        int left = !prepared || ended ? -1 : ending.card(nav(), position(), duration(), live, now, plays);
        if (left == 0) {
            goEpisode("next");
        } else if (left > 0) {
            String next = EpisodeNav.label(nav().next);
            String text = getString(R.string.episode_next_in, left) + (next.isEmpty() ? "" : " · " + next);
            episodeText.setText(text);
            episodeCancel.setVisibility(View.VISIBLE);
            episodeCard.setVisibility(View.VISIBLE);
        } else if (wasUp) {
            episodeCard.setVisibility(View.GONE);
        }
    }

    /** media_go for {@code to}; false when nav has no such episode. Asked once until it comes or fails. */
    private boolean goEpisode(String to) {
        MediaCast m = cast;
        EpisodeNav nav = nav();
        if (nav == null || !nav.has(to)) return false;
        if (ending.waiting()) return true;
        Log.i(LuchService.TAG, "media_go " + to);
        m.go(to);
        ending.asked(android.os.SystemClock.elapsedRealtime());
        closeBar();
        episodeNote(getString(R.string.episode_switching));
        return true;
    }

    private void cancelCard() {
        ending.cancel();
        episodeCard.setVisibility(View.GONE);
    }

    /** The video ended: true when the next episode is asked for (or already was) instead of the end. */
    private boolean nextAtEnd() {
        if (!ending.atEnd(nav())) return false;
        goEpisode("next");
        return true;
    }

    /** The switch failed or was given up on: said for a moment; after the end the screen closes as before. */
    private void switchFailed() {
        episodeNote(getString(R.string.episode_failed));
        main.postDelayed(hideEpisodeCard, 3000);
        if (ending.ended()) closeSoon("ended", 3000);
    }

    /** A media_nav for {@code m} (MediaCast, on the UI thread). */
    void navChanged(MediaCast m) {
        if (m != cast) return;
        if (choices.isOpen()) showEpisodes();
        if (m.nav == null && ending.cardUp()) cancelCard();
        sessionChanged();
    }

    /** nav_failed for media_go from {@code m}'s sender (MediaCast, on the UI thread). */
    void navFailed(MediaCast m, String detail) {
        if (m != cast || !ending.failed()) return;
        Log.i(LuchService.TAG, "media_go failed: " + detail);
        switchFailed();
    }

    // ---- lifecycle ----------------------------------------------------------------------------------------

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        if (player == null) open();
        else putVideoOn(player);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    /** The screen went (Home, the TV asleep): where it was is kept, and it goes on, paused, when it comes back. */
    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        main.removeCallbacks(loadTimeout);   // again from open() once the surface is back
        if (player != null && !isFinishing()) {
            resumeAt = position();
            if (!"loading".equals(state)) {
                wantPlaying = false;
                lastBy = "receiver";
                state = "paused";
                report(null);
            }
        }
        releasePlayer();
    }

    private void releasePlayer() {
        finishFacts();
        played = 0;
        playingSince = -1;
        decoderName = null;
        videoFormat = null;
        decoderInitMs = -1;
        ExoPlayer p = player;
        player = null;
        prepared = false;
        if (p != null) {
            p.removeListener(this);
            p.release();
        }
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
        if (shown == this) shown = null;
        dropSidecars();   // fetches still going are stopped, the files let go of
        main.removeCallbacksAndMessages(null);
        if (tvSession != null) tvSession.release();
        if (menu != null) menu.dismiss();
        releasePlayer();
        MediaCast m = cast;
        if (m != null) {
            m.detach(this);
            if (MediaCast.current == m && isFinishing()) m.endedHere("screen_closed");
        }
        super.onDestroy();
    }

    /** The progress line: played part in amber over a dim track. */
    static final class Bar extends View {
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG), done = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float part;

        Bar(Context c) {
            super(c);
            track.setColor(0x66FFFFFF);
            done.setColor(Ui.AMBER);
        }

        void set(float p) {
            float v = Math.max(0, Math.min(1, p));
            if (v != part) {
                part = v;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            float h = getHeight() / 3f, y = (getHeight() - h) / 2f, r = h / 2f;
            c.drawRoundRect(0, y, getWidth(), y + h, r, r, track);
            c.drawRoundRect(0, y, getWidth() * part, y + h, r, r, done);
            // The knob whole at either end: its centre no nearer an edge than its radius.
            float knob = getHeight() / 2f;
            c.drawCircle(Math.max(knob, Math.min(getWidth() - knob, getWidth() * part)), knob, knob, done);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean has) {
        super.onWindowFocusChanged(has);
        if (has) Ui.immersive(this, false);   // the bars a swipe brought back go again
    }
}
