// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * "Phone calls on computers" in a phone's settings (PROTOCOL.md 4r, docs/calls.md): each paired computer with its
 * setting (off, notification, calls) and the setup behind it ({@link CallsFlow}: the same questions as on the
 * computer, then what is shared and why, then the permissions, then the Bluetooth pairing and its result in plain
 * words); "Show who is calling" with its two ways (the call log and contacts where the build has them, the dialer's
 * notification everywhere); what is missing on the computers because a permission was refused; the experimental
 * voice through Luch with its own steps ({@link ShellSteps}). No permission is asked before its screen of why.
 */
public class CallsActivity extends Activity implements CallsFlow.Host {
    private static final int REQUEST_FLOW = 1, REQUEST_WHO = 2;
    private static final String EXTRA_FP = "fp", EXTRA_WANT = "want";
    private final Handler main = new Handler(Looper.getMainLooper());
    private CallsHub hub;
    private LinearLayout col;
    /** The setup that is running, for the computer {@link #flowFp} named {@link #flowName}. */
    private CallsFlow flow;
    private String flowFp, flowName;
    private AlertDialog dialog;

    /** A computer was allowed more on the phone's card, and a permission is missing: the page asks for it. */
    static void open(Context c, String fp, String want) {
        try {
            c.startActivity(new Intent(c, CallsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(EXTRA_FP, fp).putExtra(EXTRA_WANT, want));
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "calls: the settings page did not open: " + CallRedact.failure(e));
        }
    }

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }

    @Override
    protected void onCreate(Bundle state) {
        Ui.theme(this, false);
        setTheme(Ui.windowTheme());
        super.onCreate(state);
        hub = Calls.hub(this);
        if (hub == null) {   // a device without phone calls has no such page
            finish();
            return;
        }
        getWindow().getDecorView().setBackgroundColor(Ui.BG);
        Ui.bars(this, Ui.BG);
        col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int side = dp(20);
        col.setPadding(side, dp(24), side, dp(24));
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(col);
        Ui.padSafe(scroll, Ui.ALL_EDGES, false);
        FrameLayout page = new FrameLayout(this);
        page.addView(scroll);
        Ui.protect(page, 1, Ui.BG, true);
        setContentView(page);
        if (state == null) asked(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        asked(intent);
    }

    /** Opened for a computer's request that was allowed on the card: straight to what is shared and why. */
    private void asked(Intent i) {
        String fp = i == null ? null : i.getStringExtra(EXTRA_FP), want = i == null ? null : i.getStringExtra(EXTRA_WANT);
        if (fp == null || CallsConsent.rank(want) == 0) return;
        for (Gate.Sender s : ControlServer.gate(this).paired()) {
            if (!s.fp.equals(fp)) continue;
            begin(s);
            if (CallsConsent.NOTIFY.equals(want)) flow.no();
            flow.yes();
            show();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (hub == null) return;
        // Back from Android's settings, from Shizuku, from a store: say what is true now.
        Calls.refresh(this);
        ShellSteps steps = Calls.steps(this);
        ShizukuShell shell = Calls.shell(this);
        if (shell != null) shell.changed = () -> main.post(this::shellChanged);
        if (steps != null) steps.refresh();
        hub.btWatch((state, detail) -> main.post(() -> {
            if (flow == null) return;
            flow.bt(state, detail);
            show();
        }));
        render();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (hub == null) return;
        hub.btWatch(null);
        ShizukuShell shell = Calls.shell(this);
        if (shell != null) shell.changed = () -> { };
        main.removeCallbacks(tick);
    }

    private void shellChanged() {
        ShellSteps steps = Calls.steps(this);
        if (steps != null && hub != null) hub.consent().setShellPassed(steps.step() == ShellSteps.Step.PASSED
                || (hub.consent().shellPassed() && steps.step() != ShellSteps.Step.FAILED));
        if (!isFinishing()) render();
    }

    private int dp(int v) {
        return Ui.dp(this, v);
    }

    private static String name(Gate.Sender s) {
        return s.name == null || s.name.isEmpty() ? s.id : s.name;
    }

    private void render() {
        col.removeAllViews();
        CallsConsent consent = hub.consent();
        col.addView(Ui.text(this, getString(R.string.calls_setting), 24, Ui.TEXT, true));
        col.addView(Ui.text(this, getString(R.string.calls_about), 15, Ui.MUTED, false), Ui.below(this, 10));

        List<View> computers = new ArrayList<>();
        boolean voice = false;
        for (Gate.Sender s : ControlServer.gate(this).paired()) {
            String mode = consent.mode(s.fp);
            voice |= CallsConsent.VOICE.equals(mode);
            int word = CallsConsent.VOICE.equals(mode) ? R.string.calls_mode_voice
                    : CallsConsent.NOTIFY.equals(mode) ? R.string.calls_mode_notify : R.string.calls_mode_off;
            computers.add(row(name(s), null, getString(word), CallsConsent.rank(mode) > 0, v -> {
                begin(s);
                show();
            }));
            if (CallsConsent.VOICE.equals(mode)) {
                computers.add(row(getString(R.string.calls_pair_again), name(s), null, false, v -> {
                    begin(s);
                    flow.pairAgain();
                    main.postDelayed(tick, 1000);
                    show();
                }));
            }
        }
        if (computers.isEmpty()) {
            TextView none = Ui.text(this, getString(R.string.calls_none_paired), 16, Ui.TEXT, false);
            none.setPadding(dp(20), dp(14), dp(20), dp(14));
            computers.add(none);
        }
        group(getString(R.string.calls_group_computers), computers);

        // What a refused permission costs, said where the person can see it.
        if (consent.any()) {
            List<String> lost = new ArrayList<>();
            if (!Calls.granted(this, Calls.PHONE_STATE)) lost.add(getString(R.string.calls_lost_all));
            else if (voice) {
                if (Build.VERSION.SDK_INT >= 26 && !Calls.granted(this, TelecomActions.ANSWER)) {
                    lost.add(getString(R.string.calls_lost_answer));
                }
                if (!Calls.granted(this, TelecomActions.CALL)) lost.add(getString(R.string.calls_lost_dial));
            }
            if (!lost.isEmpty()) {
                TextView t = Ui.text(this, getString(R.string.calls_lost, android.text.TextUtils.join(", ", lost)), 14,
                        Ui.AMBER, false);
                t.setPadding(dp(8), dp(10), dp(8), 0);
                col.addView(t);
            }
        }

        List<View> who = new ArrayList<>();
        who.add(switchRow(getString(R.string.calls_who), getString(R.string.calls_who_about), consent.who(), true,
                on -> {
                    if (on) whyWho();
                    else {
                        consent.setWho(false);
                        Calls.refresh(this);
                        render();
                    }
                }));
        if (consent.who() && Build.VERSION.SDK_INT >= 22) who.add(notesRow());
        group(getString(R.string.calls_group_who), who);

        // Not in Google Play's build: nothing is said of what it cannot do.
        if (ShizukuShell.BUILT) group(getString(R.string.calls_group_voice), shellRows());
    }

    // The experimental voice through Luch.

    private List<View> shellRows() {
        List<View> rows = new ArrayList<>();
        ShellSteps steps = Calls.steps(this);
        CallsConsent consent = hub.consent();
        ShellSteps.Step step = steps.step();
        String title = getString(R.string.calls_voice);
        switch (step) {
            case OFFER:
                rows.add(row(title, getString(R.string.calls_shell_offer), getString(R.string.calls_notes_off), true,
                        v -> {
                            consent.setVoice(true);
                            steps.agree();
                            shellChanged();
                        }));
                return rows;
            case OLD_ANDROID:
                rows.add(row(title, getString(R.string.calls_voice_old), null, false, null));
                break;
            case INSTALL:
                rows.add(row(title, getString(R.string.calls_shell_install), getString(R.string.calls_shell_get), true,
                        v -> view("https://shizuku.rikka.app/download/")));
                break;
            case START:
                rows.add(row(title, getString(R.string.calls_shell_start), getString(R.string.calls_shell_open), true,
                        v -> {
                            Intent i = getPackageManager().getLaunchIntentForPackage(ShizukuShell.PACKAGE);
                            if (i != null) startActivity(i);
                        }));
                break;
            case PERMIT:
                rows.add(row(title, getString(R.string.calls_shell_permit), null, false, null));
                break;
            case DENIED:
                rows.add(row(title, getString(R.string.calls_shell_denied), getString(R.string.calls_shell_again), true,
                        v -> {
                            steps.again();
                            shellChanged();
                        }));
                break;
            case TESTING:
                rows.add(row(title, getString(R.string.calls_shell_testing), null, false, null));
                break;
            case PASSED:
                rows.add(row(title, getString(R.string.calls_shell_passed), null, false, null));
                break;
            default: {
                ShellSteps.Report r = steps.report();
                String why = r == null || r.error != null
                        ? getString(R.string.calls_shell_failed_error, r == null ? "" : r.error)
                        : !r.permission ? getString(R.string.calls_shell_failed_perm)
                        : getString(R.string.calls_shell_failed_hal);
                rows.add(row(title, why, getString(R.string.calls_shell_again), true, v -> {
                    steps.again();
                    shellChanged();
                }));
            }
        }
        rows.add(row(getString(R.string.calls_shell_off), null, null, false, v -> {
            consent.setVoice(false);
            consent.setShellPassed(false);
            steps.decline();
            render();
        }));
        return rows;
    }

    private void view(String link) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link)));
        } catch (RuntimeException e) {
            Toast.makeText(this, link, Toast.LENGTH_LONG).show();
        }
    }

    // The setup of one computer.

    private void begin(Gate.Sender s) {
        flowFp = s.fp;
        flowName = name(s);
        flow = new CallsFlow(this, android.os.SystemClock::elapsedRealtime);
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (flow == null || flow.step() == CallsFlow.Step.DONE) return;
            CallsFlow.Step before = flow.step();
            flow.tick();
            hub.tick();
            // Only a new step is a new dialog: the same one put up again every second flickers.
            if (flow != null && flow.step() != before) show();
            main.postDelayed(this, 1000);
        }
    };

    @Override
    public boolean seesCalls() {
        return Calls.granted(this, Calls.PHONE_STATE);
    }

    @Override
    public boolean bluetooth() {
        return BtRadio.permitted(this);
    }

    @Override
    public void ask(String mode) {
        List<String> ask = new ArrayList<>();
        if (!Calls.granted(this, Calls.PHONE_STATE)) ask.add(Calls.PHONE_STATE);
        if (CallsConsent.VOICE.equals(mode)) {
            if (Build.VERSION.SDK_INT >= 26 && !Calls.granted(this, TelecomActions.ANSWER)) ask.add(TelecomActions.ANSWER);
            if (!Calls.granted(this, TelecomActions.CALL)) ask.add(TelecomActions.CALL);
            if (!BtRadio.permitted(this)) ask.add(BtRadio.CONNECT);
        } else if (Build.VERSION.SDK_INT >= 26 && !Calls.granted(this, TelecomActions.ANSWER)) {
            ask.add(TelecomActions.ANSWER);   // Decline, the one button of a notification
        }
        if (ask.isEmpty() || Build.VERSION.SDK_INT < 23) main.post(() -> answered());
        else requestPermissions(ask.toArray(new String[0]), REQUEST_FLOW);
    }

    private void answered() {
        if (flow == null) return;
        flow.permissions();
        if (flow.step() == CallsFlow.Step.CONNECTING) main.postDelayed(tick, 1000);
        show();
    }

    @Override
    public void set(String mode) {
        hub.set(flowFp, mode);
        Calls.refresh(this);
    }

    @Override
    public boolean begin() {
        boolean asked = hub.btBegin(flowFp);
        if (asked) Calls.ticking(hub);
        return asked;
    }

    /** The flow's step as a dialog; the last one says the result. */
    private void show() {
        if (dialog != null) dialog.dismiss();
        dialog = null;
        if (flow == null || isFinishing()) return;
        AlertDialog.Builder b = new AlertDialog.Builder(this, Compat.alertTheme());
        CallsFlow f = flow;
        switch (f.step()) {
            case TAKE:
                b.setTitle(getString(R.string.calls_take_q, flowName)).setMessage(R.string.calls_take_about)
                        .setPositiveButton(R.string.calls_yes, (d, w) -> step(f::yes))
                        .setNegativeButton(R.string.calls_no, (d, w) -> step(f::no));
                break;
            case NOTIFY:
                b.setTitle(getString(R.string.calls_notify_q, flowName)).setMessage(R.string.calls_notify_about)
                        .setPositiveButton(R.string.calls_yes, (d, w) -> step(f::yes))
                        .setNegativeButton(R.string.calls_no, (d, w) -> step(f::no));
                break;
            case WHY:
                b.setTitle(getString(R.string.calls_why_title, flowName))
                        .setMessage(getString(CallsConsent.VOICE.equals(f.want()) ? R.string.calls_why_voice
                                : R.string.calls_why_notify, flowName))
                        .setPositiveButton(R.string.calls_why_agree, (d, w) -> step(() -> {
                            f.agreed();
                            if (f.step() == CallsFlow.Step.CONNECTING) main.postDelayed(tick, 1000);
                        }))
                        .setNegativeButton(R.string.control_disclosure_decline, (d, w) -> step(f::no));
                break;
            case PERMISSIONS:
                return;   // Android's own dialogs are up
            case CONNECTING:
                b.setMessage(getString(R.string.calls_bt_connecting, flowName));
                break;
            case PAIRING:
                b.setMessage(R.string.calls_bt_pairing);
                break;
            case CONFIRM:
                b.setMessage(getString(R.string.calls_bt_confirm, flowName, f.passkey()));
                break;
            case CHECKING:
                b.setMessage(R.string.calls_bt_checking);
                break;
            default:
                b.setMessage(result(f)).setPositiveButton(android.R.string.ok, null);
                flow = null;
                render();
        }
        dialog = b.create();
        dialog.setCanceledOnTouchOutside(false);
        // Closed with Back: nothing more is set; a pairing that began goes on and is said on the computer.
        dialog.setOnCancelListener(d -> flow = null);
        dialog.show();
    }

    private void step(Runnable what) {
        what.run();
        show();
    }

    private String result(CallsFlow f) {
        if (CallsConsent.OFF.equals(f.mode())) {
            return getString(f.failure() == null ? R.string.calls_done_off : R.string.calls_need_state, flowName);
        }
        if (CallsConsent.NOTIFY.equals(f.mode())) return getString(R.string.calls_done_notify, flowName);
        if (f.voiceOk()) return getString(R.string.calls_done_voice_ok, flowName);
        int why;
        switch (String.valueOf(f.failure())) {
            case "no_bluetooth": why = R.string.calls_bt_no_bluetooth; break;
            case "no_permission": why = R.string.calls_bt_no_permission; break;
            case "timeout": why = R.string.calls_bt_timeout; break;
            case "no_hfp": why = R.string.calls_bt_no_hfp; break;
            case "mismatch": why = R.string.calls_bt_mismatch; break;
            case "no_computer": why = R.string.calls_bt_no_computer; break;
            default: why = R.string.calls_bt_refused;
        }
        return getString(R.string.calls_done_voice_fail, flowName, getString(why));
    }

    // Rows.

    private interface Toggle {
        void set(boolean on);
    }

    /** A row with words on the left and, perhaps, a value on the right; {@code click} null: only said. */
    private View row(String label, String sub, String value, boolean strong, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(14), dp(20), dp(14));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(Ui.text(this, label, 17, Ui.TEXT, false));
        if (sub != null) words.addView(Ui.text(this, sub, 14, Ui.MUTED, false), Ui.below(this, 4));
        row.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (value != null) {
            TextView v = Ui.text(this, value, 15, strong ? Ui.AMBER : Ui.MUTED, strong);
            v.setPadding(dp(12), 0, 0, 0);
            row.addView(v);
        }
        if (click != null) {
            row.setFocusable(true);
            row.setClickable(true);
            row.setOnClickListener(click);
        }
        return row;
    }

    private View switchRow(String label, String sub, boolean on, boolean enabled, Toggle toggle) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(14), dp(20), dp(14));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(Ui.text(this, label, 17, enabled ? Ui.TEXT : Ui.MUTED, false));
        if (sub != null) words.addView(Ui.text(this, sub, 14, Ui.MUTED, false), Ui.below(this, 4));
        row.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Switch sw = new Switch(this);
        Ui.skin(sw);
        sw.setChecked(on);
        sw.setEnabled(enabled);
        sw.setContentDescription(label);
        sw.setOnCheckedChangeListener((b, checked) -> toggle.set(checked));
        row.addView(sw);
        return row;
    }

    /** "Read it from the dialer's notification": what it reads first, then Android's notification access. */
    private View notesRow() {
        boolean on = CallNotes.enabled(this);
        return row(getString(R.string.calls_notes), null, getString(on ? R.string.calls_notes_on : R.string.calls_notes_off),
                !on, v -> {
                    if (CallNotes.enabled(this)) openNotes();
                    else discloseNotes();
                });
    }

    private void group(String title, List<View> rows) {
        TextView head = Ui.label(this, title);
        head.setPadding(dp(8), dp(22), 0, dp(10));
        col.addView(head);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.round(this, Ui.CARD, 28, 0));
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) {
                View line = new View(this);
                line.setBackgroundColor(Ui.DIVIDER);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
                lp.setMargins(dp(20), 0, dp(20), 0);
                card.addView(line, lp);
            }
            card.addView(rows.get(i));
        }
        col.addView(card, Ui.below(this, 0));
    }

    // Who is calling.

    /**
     * "Show who is calling" turned on: first what is read and where it goes, then the call log and contacts where
     * this build has them, else the dialer's notification.
     */
    private void whyWho() {
        boolean log = Calls.callLogInBuild(this) && Build.VERSION.SDK_INT >= 23;
        if (!log) {
            hub.consent().setWho(true);
            Calls.refresh(this);
            render();
            if (!CallNotes.enabled(this)) discloseNotes();
            return;
        }
        AlertDialog d = new AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(R.string.calls_who)
                .setMessage(R.string.calls_who_why)
                .setPositiveButton(R.string.calls_why_agree, (x, w) -> {
                    hub.consent().setWho(true);
                    List<String> ask = new ArrayList<>();
                    if (!Calls.granted(this, Calls.CALL_LOG)) ask.add(Calls.CALL_LOG);
                    if (!Calls.granted(this, Calls.CONTACTS)) ask.add(Calls.CONTACTS);
                    if (!ask.isEmpty() && Build.VERSION.SDK_INT >= 23) {
                        requestPermissions(ask.toArray(new String[0]), REQUEST_WHO);
                    }
                    Calls.refresh(this);
                    render();
                })
                .setNegativeButton(R.string.control_disclosure_decline, (x, w) -> render())
                .setOnCancelListener(x -> render())
                .create();
        d.setCanceledOnTouchOutside(false);
        d.show();
    }

    private void discloseNotes() {
        AlertDialog d = new AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(R.string.calls_notes_title)
                .setMessage(R.string.calls_notes_text)
                .setPositiveButton(R.string.calls_notes_agree, (x, w) -> openNotes())
                .setNegativeButton(R.string.control_disclosure_decline, null)
                .create();
        d.setCanceledOnTouchOutside(false);
        d.show();
    }

    private void openNotes() {
        try {
            startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"));
        } catch (RuntimeException e) {
            Toast.makeText(this, R.string.calls_notes_off, Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == REQUEST_FLOW) {
            answered();
        } else if (request == REQUEST_WHO) {
            if (!Calls.granted(this, Calls.CALL_LOG) && !CallNotes.enabled(this)) {
                Toast.makeText(this, R.string.calls_who_denied, Toast.LENGTH_LONG).show();
            }
            Calls.refresh(this);
            render();
        }
    }
}
