// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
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
 * "Phone calls on computers" in a phone's settings (PROTOCOL.md 4r, docs/calls.md): a switch per paired computer,
 * each off until turned on; "Show who is calling" with its two ways (the call log and contacts where the build has
 * them, the dialer's notification everywhere); the experimental voice, greyed with the reason while it cannot work.
 * Before the first switch-on the person reads what is shared and agrees (Google Play's prominent disclosure); each
 * permission is asked when the switch that needs it is turned, never before.
 */
public class CallsActivity extends Activity {
    private static final int REQUEST_ON = 1, REQUEST_WHO = 2;
    private CallsHub hub;
    /** The computer whose switch waits for the permissions' answer. */
    private String pending;
    private LinearLayout col;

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
        if (state != null) pending = state.getString("pending");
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
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("pending", pending);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (hub == null) return;
        // Back from Android's settings (notification access, a permission taken away): say what is true now.
        Calls.refresh(this);
        render();
    }

    private int dp(int v) {
        return Ui.dp(this, v);
    }

    private void render() {
        col.removeAllViews();
        CallsConsent consent = hub.consent();
        col.addView(Ui.text(this, getString(R.string.calls_setting), 24, Ui.TEXT, true));
        col.addView(Ui.text(this, getString(R.string.calls_about), 15, Ui.MUTED, false), Ui.below(this, 10));

        List<View> computers = new ArrayList<>();
        for (Gate.Sender s : ControlServer.gate(this).paired()) {
            String name = s.name == null || s.name.isEmpty() ? s.id : s.name;
            computers.add(switchRow(name, null, consent.on(s.fp), true, on -> {
                if (on) turnOn(s.fp);
                else {
                    hub.set(s.fp, false);
                    render();
                }
            }));
        }
        if (computers.isEmpty()) {
            TextView none = Ui.text(this, getString(R.string.calls_none_paired), 16, Ui.TEXT, false);
            none.setPadding(dp(20), dp(14), dp(20), dp(14));
            computers.add(none);
        }
        group(getString(R.string.calls_group_computers), computers);

        List<View> who = new ArrayList<>();
        who.add(switchRow(getString(R.string.calls_who), getString(R.string.calls_who_about), consent.who(), true,
                on -> {
                    consent.setWho(on);
                    if (on) askWho();
                    Calls.refresh(this);
                    render();
                }));
        if (consent.who() && Build.VERSION.SDK_INT >= 22) who.add(notesRow());
        group(getString(R.string.calls_group_who), who);

        // The experiment: no switch to turn while this phone cannot do it; the reason instead.
        List<View> voice = new ArrayList<>();
        boolean can = ShellAccess.unavailable(this) == null;
        voice.add(switchRow(getString(R.string.calls_voice), can ? null : getString(ShellAccess.reason(this)),
                can && consent.voice(), can, consent::setVoice));
        group(getString(R.string.calls_group_voice), voice);
    }

    private interface Toggle {
        void set(boolean on);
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
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(14), dp(20), dp(14));
        row.addView(Ui.text(this, getString(R.string.calls_notes), 17, Ui.TEXT, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(Ui.text(this, getString(on ? R.string.calls_notes_on : R.string.calls_notes_off), 15,
                on ? Ui.MUTED : Ui.AMBER, !on));
        row.setFocusable(true);
        row.setClickable(true);
        row.setOnClickListener(v -> {
            if (CallNotes.enabled(this)) openNotes();
            else discloseNotes();
        });
        return row;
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

    /** A computer's switch turned on: the disclosure once, then the permissions, then it is on. */
    private void turnOn(String fp) {
        if (!hub.consent().disclosed()) {
            AlertDialog d = new AlertDialog.Builder(this, Compat.alertTheme())
                    .setTitle(R.string.calls_disclosure_title)
                    .setMessage(R.string.calls_disclosure_text)
                    .setPositiveButton(R.string.calls_disclosure_agree, (x, w) -> {
                        hub.consent().setDisclosed();
                        turnOn(fp);
                    })
                    .setNegativeButton(R.string.control_disclosure_decline, (x, w) -> render())
                    .setOnCancelListener(x -> render())
                    .create();
            d.setCanceledOnTouchOutside(false);
            d.show();
            return;
        }
        List<String> ask = new ArrayList<>();
        if (!Calls.granted(this, Calls.PHONE_STATE)) ask.add(Calls.PHONE_STATE);
        if (Build.VERSION.SDK_INT >= 26 && !Calls.granted(this, TelecomActions.ANSWER)) ask.add(TelecomActions.ANSWER);
        if (!Calls.granted(this, TelecomActions.CALL)) ask.add(TelecomActions.CALL);
        if (!ask.isEmpty() && Build.VERSION.SDK_INT >= 23) {
            pending = fp;
            requestPermissions(ask.toArray(new String[0]), REQUEST_ON);
            return;
        }
        on(fp);
    }

    /** On, when the phone may at least see its calls; answering and dialling are offered only with their own. */
    private void on(String fp) {
        if (Calls.granted(this, Calls.PHONE_STATE)) {
            hub.set(fp, true);
            Calls.refresh(this);
        } else {
            Toast.makeText(this, R.string.calls_need_state, Toast.LENGTH_LONG).show();
        }
        render();
    }

    /** "Show who is calling" turned on: the call log and contacts where this build has them, else the notification. */
    private void askWho() {
        if (Build.VERSION.SDK_INT < 23) return;
        if (!Calls.callLogInBuild(this)) {
            if (!CallNotes.enabled(this)) discloseNotes();
            return;
        }
        List<String> ask = new ArrayList<>();
        if (!Calls.granted(this, Calls.CALL_LOG)) ask.add(Calls.CALL_LOG);
        if (!Calls.granted(this, Calls.CONTACTS)) ask.add(Calls.CONTACTS);
        if (!ask.isEmpty()) requestPermissions(ask.toArray(new String[0]), REQUEST_WHO);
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
        if (request == REQUEST_ON && pending != null) {
            String fp = pending;
            pending = null;
            on(fp);
        } else if (request == REQUEST_WHO) {
            if (!Calls.granted(this, Calls.CALL_LOG) && !CallNotes.enabled(this)) {
                Toast.makeText(this, R.string.calls_who_denied, Toast.LENGTH_LONG).show();
            }
            Calls.refresh(this);
            render();
        }
    }
}
