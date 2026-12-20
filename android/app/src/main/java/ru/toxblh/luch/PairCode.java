// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.widget.EditText;


/**
 * The six digits a Luch TV shows when this phone pairs with it (PROTOCOL.md 3a), or the code an AirPlay TV shows (4 to
 * 8 digits; its AirPlay password where it wants one), typed here. The connection's thread asks
 * and waits; a small window over whatever is on the phone takes the digits, and a notification opens it again when
 * Android does not let it come up by itself (a service starting a window from the background). Once paired, the TV
 * lets this phone in without asking.
 */
public class PairCode extends Activity {
    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }

    private static final String CHANNEL = "pair";
    private static final int NOTIFICATION = 7;
    private static final long WAIT_S = 150;   // a Luch TV keeps its code for 2 minutes
    /** An AirPlay TV's code waits as long as luchd's (AirPlayGate.ASK_FOR_MS): for a person to find the remote. */
    private static final long AIRPLAY_WAIT_S = AirPlayGate.ASK_FOR_MS / 1000;
    /** The ask a window was opened for: it answers only that one (CodeAsk), never a later one. */
    private static final class Ask {
        final CodeAsk q;
        final String tv;
        final boolean airPlay, password, mice;
        final Integer hint;
        final String why;
        /** Until when (SystemClock.elapsedRealtime) the TV refuses tries: the field counts it down; 0 for none. */
        final long waitEnd;
        volatile PairCode shown;
        /** Its window was asked for (startActivity) and has not ended: no second one for it. */
        volatile boolean windowAsked;

        Ask(CodeAsk q, long waitMs) {
            this.q = q;
            waitEnd = waitMs > 0 ? android.os.SystemClock.elapsedRealtime() + waitMs : 0;
            tv = q.tv;
            airPlay = q.airPlay;
            password = q.password;
            mice = q.mice;
            hint = q.hint;
            why = q.why;
        }

        String taken(String typed) {
            return q.taken(typed);
        }

        boolean over() {
            return q.over();
        }
    }

    private static volatile Ask current;

    /** The code as typed for {@code tvName}, null when the person gave up or let it be. */
    static String ask(Context context, String tvName) throws InterruptedException {
        return ask(context, tvName, false, false, null, null, 0);
    }

    /**
     * The code an AirPlay TV shows (its digits, cleaned), or its AirPlay password when {@code isPassword}; null when
     * the person gave up. {@code digits}: the hint ("4 digits"), null for "Code from the TV"; {@code reason}: why it is
     * asked again (AirPlayPlay.wrongAt, FORGOTTEN), else null. Nothing goes by itself once enough is typed: only
     * Pair or Enter send it (a TV locks out after wrong codes). {@code waitMs}: the TV refuses tries that long yet
     * (AirPlayPlay.WAIT, EARLY): the field stays open and counts it down, the ask lasts that much longer.
     */
    static String askAirPlay(Context context, String tvName, boolean isPassword, Integer digits, String reason,
                             long waitMs) throws InterruptedException {
        return ask(context, tvName, true, isPassword, digits, reason, waitMs);
    }

    /** A Miracast sink's PIN (MS-MICE, 8 digits) for the screen and what goes over it; {@code wrong}: the last one was wrong. */
    static String askMicePin(Context context, String tvName, boolean wrong) throws InterruptedException {
        return ask(context, new Ask(CodeAsk.micePin(tvName, wrong), 0), MICE_WAIT_S);
    }

    /** A sink drops a source that has not proved its PIN within MS-MICE's two minutes from the connection. */
    private static final long MICE_WAIT_S = 100;

    private static String ask(Context context, String tvName, boolean ap, boolean pw, Integer digits, String reason,
                              long waitMs) throws InterruptedException {
        return ask(context, new Ask(new CodeAsk(tvName, ap, pw, digits, reason), waitMs),
                ap ? AIRPLAY_WAIT_S + (waitMs + 999) / 1000 : WAIT_S);
    }

    private static String ask(Context context, Ask a, long waitS) throws InterruptedException {
        current = a;
        Intent open = new Intent(context, PairCode.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        notify(context, a, open);
        a.windowAsked = true;
        try {
            context.startActivity(open);
        } catch (RuntimeException blocked) {
            a.windowAsked = false;   // the notification is the way then
        }
        try {
            return a.q.await(waitS);
        } finally {
            if (current == a) current = null;
            ((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(NOTIFICATION);
            PairCode w = a.shown;   // its window goes with it: nothing typed later goes anywhere
            if (w != null) w.runOnUiThread(w::finish);
        }
    }

    /**
     * The code asked for now is asked for again (another show to the same AirPlay TV while its code waits,
     * AirPlayGate): its window and notification come back, the same ask behind them.
     */
    static void again(Context context, String tvName) {
        Ask a = current;
        // only that TV's AirPlay ask: never another TV's, nor a Luch TV's six digits
        if (a == null || a.over() || !a.airPlay || !a.tv.equals(tvName)) return;
        Intent open = new Intent(context, PairCode.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        notify(context, a, open);
        if (a.shown != null || a.windowAsked) return;   // its window is up or coming: one window per ask
        a.windowAsked = true;
        try {
            context.startActivity(open);
        } catch (RuntimeException blocked) {
            a.windowAsked = false;   // the notification is the way then
        }
    }

    private static void notify(Context context, Ask a, Intent open) {
        String tvName = a.tv;
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, context.getString(R.string.pair_code_channel),
                    NotificationManager.IMPORTANCE_HIGH));
            b = new Notification.Builder(context, CHANNEL);
        } else {
            b = new Notification.Builder(context).setPriority(Notification.PRIORITY_HIGH);
        }
        PendingIntent tap = PendingIntent.getActivity(context, 7, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        nm.notify(NOTIFICATION, b.setSmallIcon(R.drawable.ic_tray_attention)
                .setContentTitle(context.getString(R.string.pair_code_title, tvName))
                .setContentText(context.getString(a.mice ? R.string.mice_pin_text : !a.airPlay ? R.string.pair_code_text
                        : a.password ? R.string.airplay_password_text : R.string.airplay_code_text))
                .setContentIntent(tap).setAutoCancel(true)
                .build());
    }

    private boolean answered;
    private Ask ask;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Ask a = current;
        if (a == null || a.over()) {
            finish();
            return;
        }
        ask = a;
        a.shown = this;
        if (a.over()) {   // it ended while this window opened
            finish();
            return;
        }
        Ui.theme(this, false);   // the dialog in the phone's dark or light; the field drawn in the dialog's theme
        boolean ap = a.airPlay, pw = a.password;
        EditText digits = new EditText(new android.view.ContextThemeWrapper(this, Compat.alertTheme()));
        if (a.mice) {
            // the phone pad: digits, and the spaces or dashes some type between them (dropped by Mice.cleanPin)
            digits.setInputType(InputType.TYPE_CLASS_PHONE);
            digits.setFilters(new InputFilter[]{new InputFilter.LengthFilter(12)});
            digits.setHint("00000000");
        } else if (pw) {
            digits.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            digits.setHint(R.string.airplay_password_hint);
        } else if (ap) {
            // the phone pad: digits, and the spaces or dashes some type between them (dropped by AirPlayCodes.clean)
            digits.setInputType(InputType.TYPE_CLASS_PHONE);
            digits.setFilters(new InputFilter[]{new InputFilter.LengthFilter(16)});
            Integer n = a.hint;
            digits.setHint(n != null ? getString(R.string.airplay_code_hint_digits, n) : getString(R.string.airplay_code_hint_tv));
        } else {
            digits.setInputType(InputType.TYPE_CLASS_NUMBER);
            digits.setFilters(new InputFilter[]{new InputFilter.LengthFilter(Pairing.DIGITS)});
            digits.setHint("000000");
        }
        digits.setGravity(Gravity.CENTER);
        digits.setTextSize(pw ? 20 : 28);
        if (!pw) digits.setLetterSpacing(0.3f);
        digits.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        digits.setSingleLine(true);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(digits);
        AlertDialog d = new AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(getString(R.string.pair_code_title, a.tv))
                .setMessage(text(a))
                .setView(box)
                .setPositiveButton(R.string.pair_code_ok, (x, w) -> done(digits.getText().toString()))
                .setNegativeButton(android.R.string.cancel, (x, w) -> done(null))
                .setOnCancelListener(x -> done(null))
                .create();
        d.setOnShowListener(x -> {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
            digits.requestFocus();
            d.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        });
        digits.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {
                if (d.getButton(AlertDialog.BUTTON_POSITIVE) != null) {
                    d.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(a.taken(s.toString()) != null);
                }
            }
        });
        // Enter sends what is typed when it can be the code; nothing is ever sent by itself
        digits.setOnEditorActionListener((v, action, event) -> {
            if (a.taken(digits.getText().toString()) == null) return true;
            done(digits.getText().toString());
            d.dismiss();
            return true;
        });
        dialog = d;
        d.show();
        if (a.waitEnd > 0) {
            // the TV's wait counted down in the dialog's words; the field stays open all along
            android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            Runnable tick = new Runnable() {
                @Override
                public void run() {
                    if (dialog != d || !d.isShowing()) return;
                    d.setMessage(text(a));
                    if (android.os.SystemClock.elapsedRealtime() < a.waitEnd) h.postDelayed(this, 1000);
                }
            };
            h.postDelayed(tick, 1000);
        }
    }

    /** The dialog's words: why it is asked (again), what to type, and the TV's wait while it lasts. */
    private String text(Ask a) {
        if (a.mice) {
            String t = getString(R.string.mice_pin_text);
            return CodeAsk.MICE_WRONG.equals(a.why) ? getString(R.string.mice_pin_wrong) + "\n\n" + t : t;
        }
        boolean ap = a.airPlay, pw = a.password;
        String why = a.why;
        String text = !ap ? getString(R.string.pair_code_text)
                : pw ? getString(R.string.airplay_password_text)
                : getString(R.string.airplay_code_text);
        long left = a.waitEnd == 0 ? 0 : (a.waitEnd - android.os.SystemClock.elapsedRealtime() + 999) / 1000;
        String wrongAt = AirPlayPlay.wrongStep(why);
        if (wrongAt != null) {
            // the step the TV said it was wrong at (M4, as a rule)
            text = getString(pw ? R.string.airplay_password_wrong : R.string.airplay_code_wrong, wrongAt) + "\n\n" + text;
        } else if (AirPlayPlay.FORGOTTEN.equals(why)) {
            text = getString(R.string.airplay_code_forgotten) + "\n\n" + text;
        } else if (AirPlayPlay.EARLY.equals(why) && left > 0) {
            text = getString(R.string.airplay_code_early, a.tv, (int) left) + "\n\n" + text;
        } else if (AirPlayPlay.WAIT.equals(why) || AirPlayPlay.EARLY.equals(why)) {
            text = getString(R.string.airplay_code_wait) + "\n\n" + text;
        }
        if (left > 0) text += "\n\n" + getString(R.string.airplay_code_countdown, (int) left);
        return text;
    }

    private AlertDialog dialog;

    private void done(String code) {
        if (answered) return;
        answered = true;
        Ask a = ask;
        if (a != null) a.q.answer(code);
        finish();
    }

    @Override
    protected void onDestroy() {
        // a window closed some other way is a "no", not a wait of two minutes
        Ask a = ask;
        if (!answered && isFinishing() && a != null) a.q.answer(null);
        if (a != null && a.shown == this) {
            a.shown = null;
            a.windowAsked = false;   // gone: asked again, it may come back
        }
        AlertDialog d = dialog;
        if (d != null && d.isShowing()) d.dismiss();
        super.onDestroy();
    }
}
