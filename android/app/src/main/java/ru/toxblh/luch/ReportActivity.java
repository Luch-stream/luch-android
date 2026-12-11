// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.ArrayList;

/**
 * "Report a problem": one question, "what went wrong?", and a big "Say it" first in the remote's focus. Everything
 * else goes with the report by itself (ProblemReport: the log, the device, versions, the last sessions, crash
 * reports). The voice goes in by the system's speech-to-text (its activity, else its recognition service, the text
 * added to the field to fix by hand); where there is none, or it fails, a short recording (VoiceReport.MAX_SECONDS,
 * AAC) sent inside the report to the developers only, for us to turn into text: never made without a press, the
 * microphone asked for only then, never in the file Share and Save hand out, and deleted here once sent or when the
 * form closes (LuchApp clears what a killed process left). A recording that heard nothing says so: an Android TV hands
 * the remote's microphone only to its assistant.
 * <p>
 * The report's id is made when the form opens and the report stays open until Send, so more may join it first (a
 * phone's page, a computer's log: ProblemReport.Form).
 */
public final class ReportActivity extends Activity {
    private static final int REQUEST_SPEECH = 1, REQUEST_MIC = 2;
    /** After "stop", the recognition service has this long to answer before it counts as a miss. */
    private static final long SERVICE_ANSWER_MS = 5000;
    /** A whole listen by the recognition service, at most. */
    private static final long SERVICE_MAX_MS = 30_000;

    private ProblemReport.Form form;
    private ReportUpload.Dsn dsn;
    private boolean tv;
    private final VoiceReport.Speech speech = new VoiceReport.Speech();
    private boolean speechActivity, speechService, microphone;
    private VoiceReport.Way way;

    private EditText what;
    private Button voice, send, share, dropVoice;
    private TextView voiceNote;
    /** "Report LUCH-…: not sent yet", "…: sending", "…: waiting…", "…: delivered". */
    private TextView stateLine;

    /** This report's id: its number, the event's id. */
    String reportId() {
        return form.id;
    }

    /** The number and its state; {@code now} null: as the queue knows it, else not sent yet. */
    private void showState(Integer now) {
        if (stateLine == null) return;
        int s = now != null ? now : R.string.report_state_new;
        if (now == null && dsn != null) {
            ReportQueue q = ReportDelivery.queue(this);
            ReportQueue.State k = q == null ? null : q.state(form.id);
            if (k == ReportQueue.State.WAITING) s = R.string.report_state_waiting;
            else if (k == ReportQueue.State.DELIVERED) s = R.string.report_state_delivered;
            else if (k != null) s = R.string.report_state_given_up;
        }
        if (dsn == null) s = R.string.report_state_off;
        stateLine.setText(getString(R.string.report_number_state, ReportUpload.number(form.id), getString(s)));
    }
    private CheckBox hide;
    private boolean busy;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SpeechRecognizer recognizer;
    private final Runnable serviceTimeout = () -> {
        if (recognizer == null) return;
        Log.i(LuchService.TAG, "report: speech service gave no answer");
        endService();
        heard(VoiceReport.Heard.NOT_CAUGHT, null);
    };
    private Runnable afterMic;

    private MediaRecorder recorder;
    private File recording, kept;
    /** Send was pressed once with nothing written (LUCH-3): the next press sends the log alone. */
    private boolean askedBlank;
    private int keptSeconds;
    private long recordStart;
    private boolean tooBig;
    private final int[] peaks = new int[VoiceReport.MAX_SECONDS * 1000 / VoiceReport.LEVEL_MS + 20];
    private int readings;
    private final Runnable tick = this::tick;

    /**
     * The phone's page of each open report (PROTOCOL.md 6c), by the report's id: it lives over the form being made
     * again (a turn) and closes with the form or once the report is in. The form that shows now hears what comes.
     */
    private static final java.util.Map<String, ReportPage> PAGES = new java.util.HashMap<>();
    private static java.lang.ref.WeakReference<ReportActivity> shown = new java.lang.ref.WeakReference<>(null);
    private ReportPage page;
    private TextView phoneNote;
    private LinearLayout phoneBox;

    private static File pagesDir(Context c) {
        return new File(c.getCacheDir(), "report-phone");
    }

    /** What the phone sent joins this form: its texts into the field, its files listed. */
    private static void fromPhone() {
        ReportActivity a = shown.get();
        if (a != null) a.runOnUiThread(a::takeFromPhone);
    }

    private void takeFromPhone() {
        if (page == null || isDestroyed()) return;
        for (String t : page.takeTexts()) {
            // Added at the end, where the person's own typing on the TV is not disturbed.
            what.append(what.getText().toString().trim().isEmpty() ? t : "\n" + t);
        }
        java.util.List<ReportPage.Item> files = page.files();
        if (files.isEmpty() || phoneNote == null) return;
        StringBuilder names = new StringBuilder();
        for (ReportPage.Item i : files) names.append(names.length() > 0 ? ", " : "").append(i.name);
        phoneNote.setText(getString(R.string.report_phone_added, names.toString()));
    }

    /** On a TV that sends reports: the page and its QR code. A phone's own form has its gallery at hand. */
    private void openPage() {
        if (!tv || dsn == null) return;
        // IPv4, else a global IPv6 in brackets (PROTOCOL.md 1e); never a link-local one, which a browser cannot open
        String address = Compat.browserHost(this);
        if (address.equals("?")) {
            // no network, or a link-local IPv6 address alone: no page nobody could reach
            Log.i(LuchService.TAG, "report page: no address a phone's browser can open");
            return;
        }
        synchronized (PAGES) {
            page = PAGES.get(form.id);
            if (page == null) {
                File[] old = pagesDir(this).listFiles();   // what a killed form left
                for (int i = 0; old != null && i < old.length; i++) {
                    if (!PAGES.containsKey(old[i].getName())) {
                        File[] in = old[i].listFiles();
                        for (int j = 0; in != null && j < in.length; j++) in[j].delete();
                        old[i].delete();
                    }
                }
                try {
                    page = new ReportPage(new File(pagesDir(this), form.id), 0, ReportActivity::fromPhone);
                    PAGES.put(form.id, page);
                } catch (IOException e) {
                    Log.w(LuchService.TAG, "report: no page for a phone: " + e);
                    return;
                }
            }
        }
        String url = page.url(address);
        QrView qr = new QrView(this);
        qr.setPlain(true);
        qr.setText(url);
        phoneBox.addView(qr, new LinearLayout.LayoutParams(Ui.dp(this, 170), Ui.dp(this, 170)));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPadding(Ui.dp(this, 20), 0, 0, 0);
        words.addView(Ui.text(this, getString(R.string.report_phone_scan), 18, Ui.TEXT, false));
        words.addView(Ui.text(this, url, 15, Ui.MUTED, false), Ui.below(this, 6));
        phoneNote = Ui.text(this, "", 16, Ui.TEXT, false);
        words.addView(phoneNote, Ui.below(this, 8));
        phoneBox.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        phoneBox.setVisibility(View.VISIBLE);
        Log.i(LuchService.TAG, "report: a phone can add to it at port " + page.port());
    }

    /** A form left (Home, another app) closes its page after this long away: nothing listens for a form not used. */
    private static final long AWAY_MS = 15 * 60_000;
    private static final Handler LATER = new Handler(Looper.getMainLooper());
    private static final java.util.Map<String, Runnable> EXPIRES = new java.util.HashMap<>();

    @Override
    protected void onStart() {
        super.onStart();
        Runnable r = EXPIRES.remove(form.id);
        if (r != null) LATER.removeCallbacks(r);
        synchronized (PAGES) {
            if (page != null && PAGES.get(form.id) != page) {   // closed while away
                page = null;
                phoneBox.setVisibility(View.GONE);
            }
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (page == null || isChangingConfigurations() || isFinishing()) return;
        String id = form.id;
        Runnable r = () -> {
            EXPIRES.remove(id);
            if (!ReportSends.flying(id)) closePage(id);
        };
        EXPIRES.put(id, r);
        LATER.postDelayed(r, AWAY_MS);
    }

    /** The page is done with: the report is in, or the form closed. */
    private void closePage() {
        closePage(form.id);
        page = null;
    }

    private static void closePage(String id) {
        synchronized (PAGES) {
            ReportPage p = PAGES.remove(id);
            if (p != null) p.close();
        }
    }

    /** What a recording left in the cache: at the app's start (a killed form's), and when a form opens or closes. */
    static void clearVoice(Context c, File keep) {
        File[] old = voiceDir(c).listFiles();
        for (int i = 0; old != null && i < old.length; i++) {
            if (!old[i].equals(keep)) old[i].delete();
        }
    }

    private static File voiceDir(Context c) {
        File d = new File(c.getCacheDir(), "voice");
        d.mkdirs();
        return d;
    }

    @Override
    protected void onCreate(Bundle state) {
        tv = Ui.isTv(this);
        Ui.theme(this, tv);
        setTheme(Ui.windowTheme());
        super.onCreate(state);
        String id = state == null ? null : state.getString("id");
        form = new ProblemReport.Form(id != null ? id : ReportUpload.newEventId());
        form.idle = () -> busy(false);
        if (state != null) {
            form.input = state.getString("input", "typed");
            String path = state.getString("kept");
            File f = path == null ? null : new File(path);
            if (f != null && f.isFile()) {
                kept = f;
                keptSeconds = state.getInt("keptSeconds", 1);
            }
            if (state.getBoolean("speechBroken")) speech.note(VoiceReport.Heard.FAILED);
        }
        clearVoice(this, kept);   // all but a recording this form had before it was made again
        dsn = ReportUpload.Dsn.parse(BuildConfig.REPORT_DSN);
        PackageManager pm = getPackageManager();
        speechActivity = !pm.queryIntentActivities(speechIntent(), 0).isEmpty();
        speechService = SpeechRecognizer.isRecognitionAvailable(this);
        microphone = pm.hasSystemFeature(PackageManager.FEATURE_MICROPHONE);
        Log.i(LuchService.TAG, "report form: speech activity " + speechActivity + ", service " + speechService
                + ", microphone " + microphone + ", server " + (dsn != null));

        getWindow().getDecorView().setBackgroundColor(Ui.BG);
        Ui.bars(this, Ui.BG);
        setContentView(layout());
        if (state != null) {
            what.setText(state.getString("what", ""));
            hide.setChecked(state.getBoolean("hide", true));
        }
        refresh();
        shown = new java.lang.ref.WeakReference<>(this);
        openPage();
        // A new report (not this form made again): the computers paired with this TV may add to it (6d).
        if (tv && state == null) ReportTell.all(this, form.id);
        takeFromPhone();
        if (kept != null) note(recordedNote(VoiceReport.Level.VOICE));
        else if (state != null && "voice".equals(form.input)) form.input = "typed";   // the recording is gone
        if (way != VoiceReport.Way.TYPE_ONLY) voice.requestFocus();
        else send.requestFocus();   // the field would bring up the keyboard at once on a phone
        watchSend();
    }

    private View layout() {
        int side = Ui.dp(this, tv ? 64 : 20), top = Ui.dp(this, tv ? 36 : 24);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(side, top, side, top);

        col.addView(Ui.text(this, getString(R.string.report_problem), tv ? 30 : 24, Ui.TEXT, true));
        col.addView(Ui.text(this, getString(R.string.report_question), tv ? 24 : 20, Ui.TEXT, false),
                Ui.below(this, 12));

        voice = Ui.button(this, getString(R.string.report_say), true, R.drawable.ic_mic, v -> onVoice());
        voice.setTextSize(TypedValue.COMPLEX_UNIT_SP, tv ? 22 : 19);
        voice.setMinHeight(Ui.dp(this, tv ? 72 : 60));
        voice.setMinWidth(Ui.dp(this, 320));
        LinearLayout.LayoutParams vp = Ui.below(this, 16);
        vp.width = tv ? ViewGroup.LayoutParams.WRAP_CONTENT : ViewGroup.LayoutParams.MATCH_PARENT;
        col.addView(voice, vp);

        voiceNote = Ui.text(this, "", tv ? 17 : 15, Ui.MUTED, false);
        col.addView(voiceNote, Ui.below(this, 12));

        dropVoice = Ui.button(this, getString(R.string.report_record_delete), false, v -> {
            drop();
            refresh();
            voice.requestFocus();
        });
        LinearLayout.LayoutParams dp = Ui.below(this, 8);
        dp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
        col.addView(dropVoice, dp);

        what = new EditText(this);
        what.setSaveEnabled(false);   // kept in onSaveInstanceState with the rest of the form
        what.setHint(R.string.report_hint);
        what.setMinLines(3);
        what.setGravity(Gravity.TOP | Gravity.START);
        what.setTextSize(TypedValue.COMPLEX_UNIT_SP, tv ? 20 : 18);
        what.setTextColor(Ui.TEXT);
        what.setHintTextColor(Ui.MUTED);
        col.addView(what, Ui.below(this, 16));

        hide = new CheckBox(this);
        hide.setSaveEnabled(false);
        hide.setText(R.string.report_hide);
        hide.setTextColor(Ui.TEXT);
        hide.setTextSize(TypedValue.COMPLEX_UNIT_SP, tv ? 18 : 16);
        hide.setChecked(true);
        col.addView(hide, Ui.below(this, 8));

        TextView attached = Ui.text(this, getString(R.string.report_attached), tv ? 16 : 14, Ui.MUTED, false);
        col.addView(attached, Ui.below(this, 8));
        // its number at once, with what is true of it: not sent, waiting to go by itself, delivered (ReportQueue)
        stateLine = Ui.text(this, "", tv ? 16 : 14, Ui.MUTED, false);
        col.addView(stateLine, Ui.below(this, 4));
        showState(null);

        phoneBox = new LinearLayout(this);
        phoneBox.setOrientation(LinearLayout.HORIZONTAL);
        phoneBox.setGravity(Gravity.CENTER_VERTICAL);
        phoneBox.setVisibility(View.GONE);
        col.addView(phoneBox, Ui.below(this, 16));

        // The remote moves down the column as laid out: Say it, Delete the recording (when there is one), the
        // field, the box, then Send with Share beside it.
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(tv ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        send = Ui.button(this, getString(dsn != null ? R.string.report_send : R.string.report_make), true,
                v -> onSend());
        send.setMinHeight(Ui.dp(this, tv ? 64 : 56));
        row.addView(send, buttonParams(false));
        if (dsn != null) {
            share = Ui.button(this, getString(R.string.report_share), false, v -> onShare());
            share.setMinHeight(Ui.dp(this, tv ? 64 : 56));
            row.addView(share, buttonParams(true));
        }
        col.addView(row, Ui.below(this, 20));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(col);
        // from edge to edge (Ui.bars): the form scrolls under the bars, clear of them, the cutout and the keyboard
        if (tv) return scroll;
        Ui.padSafe(scroll, Ui.ALL_EDGES, true);
        FrameLayout page = new FrameLayout(this);
        page.addView(scroll);
        Ui.protect(page, 1, Ui.BG, true);
        return page;
    }

    private LinearLayout.LayoutParams buttonParams(boolean second) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                tv ? ViewGroup.LayoutParams.WRAP_CONTENT : ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        if (second) {
            if (tv) p.leftMargin = Ui.dp(this, 20);
            else p.topMargin = Ui.dp(this, 12);
        }
        return p;
    }

    /** One string of two: the TV's ("this TV", the remote) or a phone's and a tablet's ("this device"). */
    private String say(int onTv, int onPhone, Object... args) {
        return getString(tv ? onTv : onPhone, args);
    }

    /** What to do instead of the voice: write with the remote or send from elsewhere; on a phone, type. */
    private String otherWay() {
        return say(R.string.report_other_way_tv, R.string.report_other_way_phone);
    }

    /** The voice button and its note for the way offered now. */
    private void refresh() {
        way = VoiceReport.choose(speechActivity, speechService, microphone, dsn != null, speech.broken());
        dropVoice.setVisibility(kept != null && recorder == null ? View.VISIBLE : View.GONE);
        if (recorder != null) return;   // tick() words it while recording
        switch (way) {
            case SPEECH_ACTIVITY:
                voice.setVisibility(View.VISIBLE);
                voice.setText(R.string.report_say);
                break;
            case SPEECH_SERVICE:
                voice.setVisibility(View.VISIBLE);
                voice.setText(recognizer != null ? R.string.report_listening : R.string.report_say);
                if (recognizer == null && !micGranted()) note(getString(R.string.report_mic_reason));
                break;
            case RECORD:
                voice.setVisibility(View.VISIBLE);
                voice.setText(kept != null ? R.string.report_record_again : R.string.report_record);
                if (kept == null) {
                    note(say(R.string.report_record_note_tv, R.string.report_record_note_phone,
                            VoiceReport.clock(VoiceReport.MAX_SECONDS), host()));
                }
                break;
            default:
                voice.setVisibility(View.GONE);
                note(say(R.string.report_type_only_tv, R.string.report_type_only_phone) + " " + otherWay());
                break;
        }
    }

    private void note(String text) {
        voiceNote.setText(text);
        voiceNote.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** Where a recording goes, as the person can check it: the report server's host. */
    private String host() {
        try {
            String h = dsn == null ? null : new URI(dsn.envelope).getHost();
            return h == null ? "" : h;
        } catch (java.net.URISyntaxException e) {
            return "";
        }
    }

    private void busy(boolean on) {
        busy = on;
        send.setEnabled(!on);
        if (share != null) share.setEnabled(!on);
    }

    private void onVoice() {
        if (busy) return;
        switch (way) {
            case SPEECH_ACTIVITY:
                listenWithActivity();
                break;
            case SPEECH_SERVICE:
                if (recognizer != null) {
                    recognizer.stopListening();
                    handler.removeCallbacks(serviceTimeout);
                    handler.postDelayed(serviceTimeout, SERVICE_ANSWER_MS);
                } else {
                    withMic(this::listenWithService);
                }
                break;
            case RECORD:
                if (recorder != null) stopRecording();
                else withMic(this::startRecording);
                break;
            default:
                break;
        }
    }

    private Intent speechIntent() {
        return new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.report_question))
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
    }

    private void listenWithActivity() {
        try {
            startActivityForResult(speechIntent(), REQUEST_SPEECH);
        } catch (ActivityNotFoundException | SecurityException e) {
            Log.w(LuchService.TAG, "report: no speech activity after all: " + e);
            heard(VoiceReport.Heard.FAILED, null);
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != REQUEST_SPEECH) return;
        String text = first(data == null ? null : data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS));
        heard(VoiceReport.activityResult(result, text != null), text);
    }

    private static String first(ArrayList<String> results) {
        if (results == null || results.isEmpty() || results.get(0) == null) return null;
        String t = results.get(0).trim();
        return t.isEmpty() ? null : t;
    }

    private void listenWithService() {
        SpeechRecognizer r;
        try {
            r = SpeechRecognizer.createSpeechRecognizer(this);
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "report: speech service did not start: " + e);
            heard(VoiceReport.Heard.FAILED, null);
            return;
        }
        recognizer = r;
        r.setRecognitionListener(new RecognitionListener() {
            @Override
            public void onReadyForSpeech(Bundle params) {
            }

            @Override
            public void onBeginningOfSpeech() {
            }

            @Override
            public void onRmsChanged(float rmsdB) {
            }

            @Override
            public void onBufferReceived(byte[] buffer) {
            }

            @Override
            public void onEndOfSpeech() {
            }

            @Override
            public void onError(int error) {
                if (recognizer != r) return;   // one that was cancelled or timed out
                Log.i(LuchService.TAG, "report: speech service error " + error);
                endService();
                heard(VoiceReport.serviceError(error), null);
            }

            @Override
            public void onResults(Bundle results) {
                if (recognizer != r) return;
                String text = first(results == null ? null
                        : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION));
                endService();
                heard(text != null ? VoiceReport.Heard.TEXT : VoiceReport.Heard.NOT_CAUGHT, text);
            }

            @Override
            public void onPartialResults(Bundle partialResults) {
            }

            @Override
            public void onEvent(int eventType, Bundle params) {
            }
        });
        try {
            r.startListening(speechIntent());
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "report: speech service did not listen: " + e);
            endService();
            heard(VoiceReport.Heard.FAILED, null);
            return;
        }
        handler.postDelayed(serviceTimeout, SERVICE_MAX_MS);
        note("");
        refresh();
    }

    private void endService() {
        handler.removeCallbacks(serviceTimeout);
        SpeechRecognizer r = recognizer;
        recognizer = null;
        if (r == null) return;
        try {
            r.cancel();
            r.destroy();
        } catch (RuntimeException ignored) {
            // already gone
        }
    }

    /** What speech-to-text gave: the text added to the field, or why not and what next. */
    private void heard(VoiceReport.Heard h, String text) {
        Log.i(LuchService.TAG, "report: speech " + h);
        speech.note(h);
        boolean wasSpeech = way == VoiceReport.Way.SPEECH_ACTIVITY || way == VoiceReport.Way.SPEECH_SERVICE;
        refresh();
        boolean stillSpeech = way == VoiceReport.Way.SPEECH_ACTIVITY || way == VoiceReport.Way.SPEECH_SERVICE;
        switch (h) {
            case TEXT:
                String now = VoiceReport.append(what.getText().toString(), text);
                what.setText(now);
                what.setSelection(now.length());
                form.input = "speech";
                note(getString(R.string.report_heard));
                send.requestFocus();
                return;
            case NOT_CAUGHT:
                if (stillSpeech) {
                    note(getString(R.string.report_not_caught));
                    return;
                }
                break;
            case FAILED:
                break;
            default:
                return;
        }
        // Speech-to-text gave up just now: why, then what the next way says (a recording, or writing).
        if (wasSpeech) {
            note(say(R.string.report_speech_failed_tv, R.string.report_speech_failed_phone) + "\n\n"
                    + voiceNote.getText());
        }
        if (way == VoiceReport.Way.TYPE_ONLY) what.requestFocus();
    }

    private boolean micGranted() {
        return Build.VERSION.SDK_INT < 23
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    /** The microphone permission, asked for only now, the reason already on the screen; then {@code then}. */
    private void withMic(Runnable then) {
        if (micGranted()) {
            then.run();
            return;
        }
        afterMic = then;
        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_MIC);
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != REQUEST_MIC) return;
        // After the process was made again, what was pressed is gone: the button's way now.
        Runnable then = afterMic != null ? afterMic : this::onVoice;
        afterMic = null;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            then.run();
        } else {
            note(getString(R.string.report_mic_denied) + " " + otherWay());
            what.requestFocus();
        }
    }

    private void startRecording() {
        File out = new File(voiceDir(this), "voice-" + form.id + "-" + SystemClock.elapsedRealtime() + ".m4a");
        MediaRecorder r = new MediaRecorder();
        tooBig = false;
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC);
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            r.setAudioChannels(1);
            r.setAudioSamplingRate(VoiceReport.SAMPLE_RATE);
            r.setAudioEncodingBitRate(VoiceReport.BIT_RATE);
            r.setMaxDuration(VoiceReport.MAX_SECONDS * 1000);
            // An encoder that takes more than the bit rate asked stops here, not past what the report can carry.
            r.setMaxFileSize(ReportUpload.FILES_MAX - 16 * 1024);
            r.setOutputFile(out.getAbsolutePath());
            r.setOnInfoListener((mr, info, extra) -> {
                if (info == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED
                        || info == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) {
                    handler.post(this::stopRecording);
                }
            });
            r.prepare();
            r.start();
            r.getMaxAmplitude();   // its first answer is always 0: from now on
        } catch (IOException | RuntimeException e) {
            Log.w(LuchService.TAG, "report: the microphone did not open: " + e);
            r.release();
            out.delete();
            note(getString(R.string.report_mic_failed, String.valueOf(e.getMessage())) + " " + otherWay());
            what.requestFocus();
            return;
        }
        recorder = r;
        recording = out;
        readings = 0;
        recordStart = SystemClock.elapsedRealtime();
        dropVoice.setVisibility(View.GONE);
        note(getString(R.string.report_recording_note, host()));
        tick();
    }

    private void tick() {
        handler.removeCallbacks(tick);
        if (recorder == null) return;
        int seconds = (int) ((SystemClock.elapsedRealtime() - recordStart) / 1000);
        voice.setText(getString(R.string.report_recording, VoiceReport.clock(seconds),
                VoiceReport.clock(VoiceReport.MAX_SECONDS)));
        try {
            int peak = recorder.getMaxAmplitude();
            if (readings < peaks.length) peaks[readings++] = peak;
        } catch (RuntimeException ignored) {
            // stopped meanwhile
        }
        handler.postDelayed(tick, VoiceReport.LEVEL_MS);
    }

    /**
     * The recording ended (pressed, a minute up, or as big as it may be): kept if it heard anything, a quiet one with
     * a warning; one with no sound at all deleted, with the reason why.
     */
    private void stopRecording() {
        MediaRecorder r = recorder;
        if (r == null) return;
        handler.removeCallbacks(tick);
        recorder = null;
        boolean ok = true;
        try {
            r.stop();
        } catch (RuntimeException e) {
            ok = false;   // stopped before anything was written
        }
        r.release();
        int seconds = (int) Math.min(VoiceReport.MAX_SECONDS,
                Math.round((SystemClock.elapsedRealtime() - recordStart) / 1000.0));
        VoiceReport.Level level = VoiceReport.judge(peaks, readings);
        long size = recording.length();
        Log.i(LuchService.TAG, "report: recorded " + seconds + " s, " + size + " bytes, " + level + ", "
                + readings + " readings");
        if (ok && level != VoiceReport.Level.NO_SIGNAL && size > 0 && size <= ReportUpload.FILES_MAX) {
            drop();
            kept = recording;
            keptSeconds = Math.max(1, seconds);
            form.input = "voice";
            recording = null;
            refresh();
            note(recordedNote(level));
            send.requestFocus();
            return;
        }
        recording.delete();
        recording = null;
        refresh();
        if (!ok || size == 0) note(getString(R.string.report_record_failed) + " " + otherWay());
        else if (size > ReportUpload.FILES_MAX) note(getString(R.string.report_too_long));
        else note(say(R.string.report_no_mic_tv, R.string.report_no_mic_phone) + " " + otherWay());
        what.requestFocus();
    }

    private String recordedNote(VoiceReport.Level level) {
        String s = say(R.string.report_recorded_tv, R.string.report_recorded_phone, VoiceReport.clock(keptSeconds),
                host());
        return level == VoiceReport.Level.TOO_QUIET ? s + "\n\n" + getString(R.string.report_quiet) : s;
    }

    /** The kept recording deleted (the person's choice, a new one, the form closed or the report sent). */
    private void drop() {
        if (kept != null) kept.delete();
        kept = null;
        if ("voice".equals(form.input)) form.input = "typed";
    }

    private void stopVoice() {
        if (recorder != null) stopRecording();
        if (recognizer != null) {
            endService();
            refresh();
        }
    }

    /** The form as it is now, the kept recording read in (at most FILES_MAX: a quick read). */
    private ProblemReport.Form collect(boolean withFiles) {
        form.what = what.getText().toString();
        form.hide = hide.isChecked();
        form.files.clear();
        if (withFiles && kept != null) {
            try {
                form.files.add(new ReportUpload.Attachment("voice.m4a", "audio/mp4", read(kept),
                        "voice recording, " + VoiceReport.clock(keptSeconds)));
            } catch (IOException e) {
                Log.w(LuchService.TAG, "report: the recording could not be read: " + e);
            }
        }
        if (withFiles && page != null) {
            takeFromPhone();
            form.what = what.getText().toString();
            form.files.addAll(page.attachments());   // to the developers only, as the voice
        }
        return form;
    }

    private void onSend() {
        if (busy) return;
        stopVoice();
        if (dsn == null) {   // a build that sends nowhere: Send makes the file
            onShare();
            return;
        }
        if (page != null) takeFromPhone();   // what the phone sent counts as written
        boolean files = page != null && !page.files().isEmpty();
        if (ReportUpload.askFirst(what.getText().toString(), kept != null, files, askedBlank)) {
            // LUCH-3: a report with nothing written carries the log alone; ask once, a second press sends it.
            askedBlank = true;
            // A toast: setError's text shows only while the field has focus, and focus goes to Say it.
            Toast.makeText(this, R.string.report_blank, Toast.LENGTH_LONG).show();
            what.setError(getString(R.string.report_blank));
            (voice != null && voice.getVisibility() == View.VISIBLE && voice.isEnabled() ? voice : what).requestFocus();
            return;
        }
        // One send per report: a second press, or this form made again while it is on its way, watches that one.
        ProblemReport.send(getApplicationContext(), dsn, collect(true));
        watchSend();
    }

    /** The file for the share sheet or Download/: never with the recording, which goes to the developers only. */
    private void onShare() {
        if (busy) return;
        stopVoice();
        if (kept != null) Toast.makeText(this, R.string.report_voice_not_in_file, Toast.LENGTH_LONG).show();
        busy(true);
        ProblemReport.share(this, collect(false));
    }

    private static byte[] read(File f) throws IOException {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream((int) f.length());
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        }
        return b.toByteArray();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("id", form.id);
        out.putString("what", what.getText().toString());
        out.putBoolean("hide", hide.isChecked());
        out.putString("input", form.input);
        out.putBoolean("speechBroken", speech.broken());
        if (kept != null) {
            out.putString("kept", kept.getAbsolutePath());
            out.putInt("keptSeconds", keptSeconds);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        // Nothing listens or records behind the person's back: away from the form, it stops (a recording is kept).
        if (recorder != null) stopRecording();
        if (recognizer != null) stopVoice();
    }

    /** The send of this report shown here: its progress with a Cancel, then how it ended (ReportSends). */
    private final ReportSends.Watcher watcher = new ReportSends.Watcher() {
        @Override
        public void progress(long done, long total) {
            runOnUiThread(() -> {
                if (bar != null) bar.setProgress((int) (done * 1000 / Math.max(1, total)));
            });
        }

        @Override
        public void done(ReportSends.Outcome o) {
            runOnUiThread(() -> {
                hideProgress();
                if (isFinishing() || isDestroyed()) return;
                if (o.sent != null || o.queued) {
                    // in, or kept in the queue with its own copy: no other copy of the voice stays on the device
                    drop();
                    form.files.clear();
                    closePage();   // nor of what the phone sent; its page is gone with it
                }
                showState(o.sent != null ? R.string.report_state_delivered
                        : o.queued ? R.string.report_state_waiting : R.string.report_state_new);
                busy(false);
                ProblemReport.show(ReportActivity.this, o);
            });
        }
    };

    private AlertDialog progress;
    private android.widget.ProgressBar bar;

    /**
     * Shows this report's send, when one is on its way (this form made again meanwhile, or the one that pressed
     * Send) or its end waits for a form: the buttons stay off until it is over.
     */
    private void watchSend() {
        if (!ReportSends.flying(form.id)) return;
        showState(R.string.report_state_sending);
        busy(true);
        showProgress();
        if (!ReportSends.watch(form.id, watcher)) {   // it ended in between, heard by no one
            hideProgress();
            busy(false);
        }
    }

    private void showProgress() {
        if (progress != null) return;
        int pad = Ui.dp(this, 24);
        bar = new android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(pad, Ui.dp(this, 16), pad, 0);
        box.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        progress = new AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(R.string.report_sending)
                .setView(box)
                .setCancelable(false)
                .setNegativeButton(R.string.rename_cancel, (d, w) -> ReportSends.cancel(form.id))
                .show();
    }

    private void hideProgress() {
        if (progress != null && !isDestroyed() && progress.isShowing()) progress.dismiss();
        progress = null;
        bar = null;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ReportSends.unwatch(form.id, watcher);
        hideProgress();
        handler.removeCallbacksAndMessages(null);
        endService();
        if (recorder != null) {
            try {
                recorder.stop();
            } catch (RuntimeException ignored) {
                // nothing written
            }
            recorder.release();
            recorder = null;
        }
        if (recording != null) recording.delete();
        if (shown.get() == this) shown = new java.lang.ref.WeakReference<>(null);
        if (isFinishing()) {
            drop();
            clearVoice(this, null);
            // A send on its way still reads the phone's files: the page goes when it ends.
            String id = form.id;
            boolean waits = ReportSends.flying(id) && ReportSends.watch(id, new ReportSends.Watcher() {
                @Override
                public void progress(long done, long total) {
                }

                @Override
                public void done(ReportSends.Outcome o) {
                    closePage(id);
                }
            });
            if (!waits) closePage();
        }
    }
}
