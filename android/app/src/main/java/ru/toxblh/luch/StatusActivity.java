// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * What the receiver is doing, in Material 3 Expressive. Idle: it is ready, under which name and address, which senders are
 * nearby, two switches. While a picture is received: from whom, to this device, and the figures of the last second.
 */
public class StatusActivity extends Activity {
    private static final String DEMO_TV = "Living room TV";
    private static final Luch.Peer DEMO_SENDER = new Luch.Peer("demo", "Linux Laptop", "192.168.1.20");

    private LinearLayout content, root, right;
    private boolean wide, tvMode, focused;
    private LinearLayout nav;
    private QrView qr;
    private TextView whoView;
    private final java.util.List<android.animation.Animator> pulses = new java.util.ArrayList<>();
    /** The pulses rest a while after the last key: a TV that never sleeps (a projector, an emulator) does not
     *  redraw its home sixty times a second for hours. */
    private static final long PULSE_FOR_MS = 120_000;
    private boolean calmed;
    private final Runnable calm = () -> {
        calmed = true;
        for (android.animation.Animator a : pulses) rest(a);
    };
    private android.window.OnBackInvokedCallback backCb;
    private boolean backOn;
    /** 0 receive, 1 send. */
    private int tab;
    /**
     * A phone's (and a tablet's) home: three pages under a bar of three, the TVs around first (the phone is mostly a
     * sender), then its photos and videos, then the settings, where the phone as a receiver is too.
     */
    private static final int PAGE_TVS = 0, PAGE_GALLERY = 1, PAGE_SETTINGS = 2;
    private int page;
    private ScrollView scroll;
    private FrameLayout pageArea;
    private LinearLayout navBar;
    private GalleryPane gallery;
    private ImageButton scanFab;
    private boolean started, browsing, sweeping, othersHeld;
    /** The phone's pull to refresh around the TVs page (luch-parity spec/refresh.json). */
    private androidx.swiperefreshlayout.widget.SwipeRefreshLayout swipe;
    /** The refresh under way, or null. */
    private Refresh refresh;
    /** What the last refresh could not do (Wi-Fi Direct not searched: why), said under the list until the next. */
    private List<Refresh.Start> refreshHints = Collections.emptyList();
    private boolean receivingNow, sendingNow;
    private Luch.Receiver pending;
    /**
     * The way to {@link #pending} other than Luch's, chosen before the capture question: that question pauses this
     * screen, whose look for TVs without Luch then stops and forgets them, so it would be gone by the answer.
     */
    private OtherTv pendingWay;
    private static final int REQUEST_CAPTURE = 77;
    private final Luch.Listener listener = () -> runOnUiThread(() -> {
        render();
        VpnNotes.showIn(this);   // a VPN in the show's way, said once (VpnNotes)
    });
    /** The pairing card's button to focus after this redraw, or null. */
    private Button pairFocus;
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());

    /** On a TV the text is a fifth larger: it is read from the sofa. */
    @Override
    protected void attachBaseContext(Context base) {
        // DeviceClass reads the configuration and the package manager, not a system service: the context is not
        // attached yet, and system services fail then on some Android versions
        if (DeviceClass.tv(base)) {
            android.content.res.Configuration c = new android.content.res.Configuration(base.getResources().getConfiguration());
            c.fontScale = 1.1f;
            base = base.createConfigurationContext(c);
        }
        super.attachBaseContext(Lang.wrap(base));
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("page", page);
        if (gallery != null) gallery.save(out);
    }

    @Override
    protected void onCreate(Bundle state) {
        Ui.theme(this, false);
        setTheme(Ui.windowTheme());
        super.onCreate(state);
        tvMode = Ui.isTv(this);
        // Made again after a language choice (or a rotation): stay on the page that was open.
        page = state != null ? state.getInt("page", PAGE_TVS)
                : getSharedPreferences("luch", MODE_PRIVATE).getInt("phone_page", PAGE_TVS);
        if (Luch.enabled(this)) LuchService.start(this);
        Ui.bars(this, Ui.BG);
        scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        scroll.setFillViewport(true);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setFocusable(false); // otherwise the scroll view itself takes the first focus and the first D-pad press is lost
        FrameLayout outer = new FrameLayout(this);
        // a phone's column at most 640 dp wide, in the middle of what the bars and the cutout leave (fitShell)
        content = new LinearLayout(this) {
            @Override
            protected void onMeasure(int width, int height) {
                int max = dp(640);
                if (!tvMode && MeasureSpec.getMode(width) != MeasureSpec.UNSPECIFIED && MeasureSpec.getSize(width) > max) {
                    width = MeasureSpec.makeMeasureSpec(max, MeasureSpec.EXACTLY);
                }
                super.onMeasure(width, height);
            }
        };
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        if (tvMode) content.setPadding(dp(48), dp(28), dp(48), dp(32));
        else content.setPadding(pad, dp(20), pad, dp(20));
        root = content;
        outer.addView(content, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER_HORIZONTAL));
        // A TV's screen is the size of the screen: the receiver's card always whole in the middle of the left half, the
        // panel on the right scrolling by itself as the remote's focus goes down it. A phone's pages scroll.
        View top;
        if (tvMode) {
            outer.setBackgroundColor(Ui.BG);
            top = outer;
        } else {
            scroll.addView(outer, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            top = phoneShell(state);
        }
        setContentView(top);
        // Android 15+ lays a TV's window out under its bars (and the cutout) too: the page keeps clear of them, its
        // background showing through. A phone's is laid out from edge to edge on every version (phoneShell).
        if (tvMode && Build.VERSION.SDK_INT >= 35) {
            outer.setClipToPadding(false);
            outer.setOnApplyWindowInsetsListener((v, in) -> {
                android.graphics.Insets bars = in.getInsets(android.view.WindowInsets.Type.systemBars()
                        | android.view.WindowInsets.Type.displayCutout());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return in;
            });
        }
        // the store screenshots' TVs, in the gallery's list too
        if (getIntent().getBooleanExtra("demo", false)) for (Luch.Receiver r : DEMO_TVS) Luch.receiver(r.id, r);
        scroll.post(() -> {
            openLink(getIntent());
            openMove(getIntent());
        });
        // A sender's offer to open the screen comes as a notification (Android 13+ asks once).
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {"android.permission.POST_NOTIFICATIONS"}, 1);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        openLink(intent);
        openMove(intent);
    }

    /** A notification's "Move to ▸" (PROTOCOL.md 4p): the list of TVs for the show on the TV it names. */
    static final String EXTRA_MOVE = "move_from";

    private void openMove(Intent intent) {
        String on = intent == null ? null : intent.getStringExtra(EXTRA_MOVE);
        if (on == null) return;
        intent.removeExtra(EXTRA_MOVE);
        moveMenu(on);
    }

    /** A scanned code: ask, then show this screen on the device the code names. */
    private void openLink(Intent intent) {
        android.net.Uri u = intent == null ? null : intent.getData();
        if (u == null || !"luch".equals(u.getScheme()) || !"connect".equals(u.getHost())) return;
        setIntent(new Intent(this, StatusActivity.class));
        // An IPv6 host in brackets, its zone dropped (PROTOCOL.md 1e); a name, a signed port: refused.
        Address.Link link = Address.readLink(u.toString(), Luch.PORT);
        String name = u.getQueryParameter("name");
        if (link == null || Sender.active()) return;
        String host = link.host;
        int port = link.port;
        if (name == null) name = host;
        Luch.Receiver known = null;
        for (Luch.Receiver r : Luch.receivers()) {
            for (String a : r.addresses) if (host.equals(a) || Address.sameHost(host, a)) known = r;
        }
        tab = 1;
        page = PAGE_TVS;
        render();
        if (known != null) {
            askToShow(known, host);
            return;
        }
        String title = name;
        Address a = Address.parse(host);
        if (a == null || !a.isV6() || !a.isLinkLocal()) {
            askToShow(new Luch.Receiver(host, title, "", host, port, ""), host);
            return;
        }
        // A link-local address means nothing without an interface: this phone's own LAN one, each in turn (PROTOCOL.md 1e).
        new Thread(() -> {
            String zoned = Compat.reachLinkLocal(this, host, port);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (zoned == null) {   // no link-local address of this phone's on a LAN: nothing reaches it
                    Toast.makeText(this, getString(R.string.link_no_ipv6, host), Toast.LENGTH_LONG).show();
                    return;
                }
                askToShow(new Luch.Receiver(host, title, "", zoned, port, ""), host);
            });
        }, "luch-link-zone").start();
    }

    private void askToShow(Luch.Receiver target, String host) {
        new android.app.AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(getString(R.string.link_title, target.name))
                .setMessage(getString(R.string.link_message, host))
                .setPositiveButton(R.string.show_btn, (d, w) -> startSend(target))
                .setNegativeButton(R.string.rename_cancel, null)
                .show();
    }

    /** Whether this screen is in front now: a pairing request then shows here, not in a toast (PairPrompt). */
    static volatile boolean inFront;

    /** The show card as last drawn: a document's page turned, blanked, or the show begun or ended draws the page again. */
    private String castDrawn;
    private final CastService.Watcher castWatch = () -> {
        if (tvMode || page != PAGE_TVS) return;
        String now = castKey(CastService.now());
        if (!now.equals(castDrawn)) render();
    };

    static String castKey(CastService.Now n) {
        if (n == null) return "";
        return n.receiverId + "|" + n.kind + "|" + n.showing + "|" + n.status
                + (n.kind == SharePlan.Kind.DOC ? "|" + n.page + "/" + n.pages + "|" + n.blanked : "");
    }

    @Override
    protected void onResume() {
        super.onResume();
        Ui.theme(this, false);
        inFront = true;
        Luch.addListener(listener);
        CastService.watch(castWatch);
        VpnNotes.showIn(this);
        TvLevels.onChange(id -> runOnUiThread(() -> showLevels(id)));
        // A phone whose receiver is off keeps no list of TVs: it looks for them while its home is in front.
        if (!tvMode && !Luch.enabled(this) && !browsing) {
            ReceiverBrowse.hold(this);
            browsing = true;
        }
        // Receivers mDNS does not bring (a network that drops multicast, a head unit on this phone's own hotspot) are
        // asked for one by one (PROTOCOL.md 1b), whether this phone's own receiver is on or off.
        if (!tvMode && !sweeping) {
            LanSweep.hold(this);
            sweeping = true;
        }
        // TVs without Luch (Cast, DLNA, AirPlay) take the phone's videos and photos: looked for while it is in front
        if (!tvMode && !othersHeld) {
            OtherDiscovery.hold(this);
            othersHeld = true;
        }
        calmed = false;
        backFromAllow();
        render();
        stir();
        if (SleepService.returnedTooSoon(this) || !askSleepOnce()) hintCecOnce();
        if (refreshOnResume) {
            refreshOnResume = false;
            if (!tvMode && page == PAGE_TVS) startRefresh();
        }
        if (!getIntent().getBooleanExtra("demo", false)) Updater.checkSoon(this);
        // Back from Android's page for "display over other apps" still without it: the adb way.
        ScreenOpener.afterAsking(this);
        // A show whose screen the system did not let up waits for this: Luch is in front now, so it opens.
        ScreenOpener.openPending(this);
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        if (gallery != null && page == PAGE_GALLERY) gallery.start();
    }

    @Override
    protected void onStop() {
        started = false;
        if (gallery != null) gallery.stop();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (gallery != null) gallery.destroy();
        if (askDialog != null) askDialog.dismiss();
        stopAsking();
        super.onDestroy();
    }

    /**
     * On a TV, once: offer to turn on the accessibility service that lets a computer put the TV to sleep, saying
     * what it is for before Android's own warning does.
     */
    private boolean askSleepOnce() {
        if (!tvMode || !SleepService.supported() || SleepService.enabled(this)) return false;
        android.content.SharedPreferences prefs = getSharedPreferences("luch", MODE_PRIVATE);
        if (prefs.getBoolean("sleep_asked", false) || getIntent().getBooleanExtra("demo", false)) return false;
        prefs.edit().putBoolean("sleep_asked", true).apply();
        new android.app.AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(R.string.sleep_ask_title)
                .setMessage(R.string.sleep_ask_message)
                .setPositiveButton(R.string.sleep_ask_open, (d, w) -> SleepService.openSettings(this))
                .setNegativeButton(R.string.sleep_ask_later, null)
                .show();
        return true;
    }

    /**
     * On a box on a TV's HDMI input whose HDMI-CEC is off (HdmiCec), once: a show wakes the box but leaves the TV off
     * or on another input, so say where CEC is turned on. Not where the setting cannot be read (Android 13+).
     */
    private void hintCecOnce() {
        if (!tvMode || getIntent().getBooleanExtra("demo", false)) return;
        android.content.SharedPreferences prefs = getSharedPreferences("luch", MODE_PRIVATE);
        // Cheapest first: the properties are read by a process of their own, only where CEC is known off.
        if (prefs.getBoolean(HdmiCec.PREF_HINTED, false)) return;
        Boolean on = HdmiCec.enabled(this);
        if (!Boolean.FALSE.equals(on) || !HdmiCec.hint(HdmiCec.source(), on, false)) return;
        prefs.edit().putBoolean(HdmiCec.PREF_HINTED, true).apply();
        new android.app.AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(R.string.cec_hint_title)
                .setMessage(R.string.cec_hint_message)
                .setPositiveButton(R.string.sleep_ask_open, (d, w) -> {
                    try {
                        startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS));
                    } catch (RuntimeException ignored) {
                        // no settings app to open: the message said where
                    }
                })
                .setNegativeButton(R.string.sleep_ask_later, null)
                .show();
    }

    @Override
    protected void onPause() {
        inFront = false;
        stopRefresh();   // before the looks are let go: its own finds go with theirs
        if (browsing) {
            ReceiverBrowse.release(true);
            browsing = false;
        }
        if (sweeping) {
            LanSweep.release(true);
            sweeping = false;
        }
        if (othersHeld) {
            OtherDiscovery.release();
            othersHeld = false;
        }
        updateAnswer = null;
        Luch.removeListener(listener);
        CastService.unwatch(castWatch);
        TvLevels.onChange(null);
        root.removeCallbacks(calm);
        for (android.animation.Animator a : pulses) a.pause();
        super.onPause();
    }

    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        stir();
    }

    /** Someone is here: the pulses go on, and rest again a while after. */
    private void stir() {
        root.removeCallbacks(calm);
        root.postDelayed(calm, PULSE_FOR_MS);
        if (!calmed) return;
        calmed = false;
        for (android.animation.Animator a : pulses) a.start();
    }

    private static void rest(android.animation.Animator a) {
        a.cancel();
        if (a instanceof android.animation.ObjectAnimator
                && ((android.animation.ObjectAnimator) a).getTarget() instanceof View) {
            View v = (View) ((android.animation.ObjectAnimator) a).getTarget();
            v.setScaleX(1f);
            v.setScaleY(1f);
            v.setAlpha(1f);
        }
    }

    private void render() {
        // Demo values for store screenshots, so no real name or address is ever in one:
        //   adb shell am start -n ru.toxblh.luch/.StatusActivity --ez demo true
        boolean demo = getIntent().getBooleanExtra("demo", false);
        boolean tv = Ui.isTv(this);
        String name = demo ? DEMO_TV : Luch.name(this);
        List<Luch.Peer> connected = demo ? Collections.singletonList(DEMO_SENDER) : Luch.connected();
        List<Luch.Peer> nearby = demo ? Collections.singletonList(DEMO_SENDER) : Luch.nearby();
        MirrorSession session = MirrorSession.current;
        MirrorSession.Live live = demo || session == null ? null : session.live();
        boolean enabled = demo || Luch.enabled(this);
        askAnswered();

        for (android.animation.Animator a : pulses) a.cancel();
        pulses.clear();
        // The screen is made anew on every change: the remote's focus goes back where it was, not to the top.
        int[] focusAt = pathTo(getCurrentFocus());
        pairFocus = null;
        root.removeAllViews();
        content = root;
        if (!tvMode) {
            renderPhone(demo, name, connected, nearby, live, enabled);
            rings(root);
            restoreFocus(focusAt);
            syncBack();
            return;
        }
        pairCard();
        boolean sending = Sender.active() || ScreenCapture.active();
        if (live != null) tab = 0;
        else if (sending) tab = 1;
        receivingNow = live != null;
        sendingNow = sending;
        tvTop(name);
        wide = wide();
        if (wide) {
            LinearLayout body = new LinearLayout(this);
            LinearLayout left = new LinearLayout(this);
            left.setOrientation(LinearLayout.VERTICAL);
            right = new LinearLayout(this);
            right.setOrientation(LinearLayout.VERTICAL);
            right.setPadding(dp(tvMode ? 14 : 20), 0, 0, 0);
            body.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));
            ScrollView panel = new ScrollView(this);
            panel.setFillViewport(true);
            panel.setOverScrollMode(View.OVER_SCROLL_NEVER);
            panel.setVerticalScrollBarEnabled(false);
            panel.setFocusable(false);   // the first press of the remote goes to a row, not to the scroll view
            panel.setClipToPadding(false);
            panel.addView(right, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            body.addView(panel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
            if (tvMode) bp.topMargin = dp(24);
            root.addView(body, bp);
            content = left;
        }
        if (tab == 1) {
            sendContent(sending, live != null);
        } else if (live != null) {
            statusLine(getString(R.string.state_live), Ui.clock(live.sinceMs));
            Luch.Peer from = connected.isEmpty() ? null : connected.get(0);
            content.addView(Ui.flowCard(this, from, live, tv, name), Ui.below(this, 0));
            split();
            content.addView(Ui.stats(this, live), Ui.below(this, wide ? 0 : 6));
            spacer();
            Button stop = Ui.button(this, getString(R.string.action_stop), true, R.drawable.ic_stop, v -> {
                MirrorSession s = MirrorSession.current;
                if (s != null) s.stopByReceiver(MirrorSession.BY_BACK);
            });
            content.addView(stop, pill(0));
            content.addView(Ui.button(this, getString(R.string.action_open), false, R.drawable.ic_fullscreen,
                    v -> startActivity(new Intent(this, MirrorActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))), pill(12));
        } else {
            readyCard(name, demo ? "192.168.1.50" : address(), enabled, tv);
            if (tvMode) {
                View hero = content.getChildAt(content.getChildCount() - 1);
                hero.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                ((LinearLayout) hero).setGravity(Gravity.CENTER);
                split();
                LinearLayout panel = Ui.card(this);
                right.addView(panel, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                content = panel;
                nearbyList(nearby, tv, name);
                // Inside the panel, above the settings: below them it falls off the bottom of a TV's screen.
                updateButton(demo);
                spacer();
                settingsCard(enabled);
            } else {
                split();
                nearbyList(nearby, tv, name);
            }
            if (enabled) findMe();
        }
        if (!(tvMode && tab != 1 && live == null)) updateButton(demo);
        rings(root);
        restoreFocus(focusAt);
        syncBack();
    }

    /**
     * The focus where it was before the redraw ({@link #pathTo}), or on a pairing request's card when one came, else on
     * a TV the tab: at once, so a press in between never finds nothing focused, and again after the layout when it
     * did not take (a screen not attached yet, as from onCreate).
     */
    private void restoreFocus(int[] focusAt) {
        Button ask = pairFocus;
        // At once, in the same pass as the screen made anew: a press of the remote in between would find nothing
        // focused (FocusWalkTest). A ScrollView brings it into view once it is laid out.
        View again = ask != null ? ask : viewAt(focusAt);
        if (again != null && again.isFocusable() && again.isShown()) again.requestFocus();
        if (tvMode && getCurrentFocus() == null && nav != null && nav.getChildAt(tab) != null) {
            nav.getChildAt(tab).requestFocus();
        }
        root.post(() -> {
            // The request's card is the first thing on the screen: all of it in view, its name and code too.
            if (ask != null && root.getParent() != null && root.getParent().getParent() instanceof ScrollView) {
                ((ScrollView) root.getParent().getParent()).scrollTo(0, 0);
            }
            if (ask != null && right != null && right.getParent() instanceof ScrollView) {
                ((ScrollView) right.getParent()).scrollTo(0, 0);
            }
            if (getCurrentFocus() == null && again != null && again.isFocusable() && again.isShown()) {
                again.requestFocus();
            }
            if (tvMode && getCurrentFocus() == null && nav != null && nav.getChildAt(tab) != null) {
                nav.getChildAt(tab).requestFocus();
            }
        });
    }

    /** Where {@code v} is under {@link #root}, as child indices; null when it is not there. */
    private int[] pathTo(View v) {
        List<Integer> path = new ArrayList<>();
        while (v != null && v != root) {
            if (!(v.getParent() instanceof ViewGroup)) return null;
            ViewGroup parent = (ViewGroup) v.getParent();
            path.add(0, parent.indexOfChild(v));
            v = parent;
        }
        if (v == null) return null;
        int[] out = new int[path.size()];
        for (int i = 0; i < out.length; i++) out[i] = path.get(i);
        return out;
    }

    /** The view at {@code path} under {@link #root} (see {@link #pathTo}), or null. */
    private View viewAt(int[] path) {
        if (path == null) return null;
        View v = root;
        for (int i : path) {
            if (!(v instanceof ViewGroup) || i >= ((ViewGroup) v).getChildCount()) return null;
            v = ((ViewGroup) v).getChildAt(i);
        }
        return v;
    }

    /**
     * A sender the device does not know yet is asking to pair: the same card as over other apps, on the app's own screen,
     * when that card cannot be drawn (a TV without the "display over other apps" permission has nowhere else to show
     * the code).
     */
    private void pairCard() {
        PairPrompt p = PairPrompt.current;
        // One card: the one over other apps when it is drawn (it is on top of this screen too), else this one.
        if (p == null || p.overApps() || getIntent().getBooleanExtra("demo", false)) return;
        LinearLayout card = Ui.card(this);
        card.addView(Ui.text(this, getString(R.string.pair_title, p.name()), tvMode ? 22 : 18, Ui.TEXT, true));
        card.addView(Ui.text(this, p.bodyText(), tvMode ? 18 : 15, Ui.MUTED, false), Ui.below(this, 6));
        String code = p.codeSpaced();
        if (code != null) {
            TextView digits = Ui.text(this, code, tvMode ? 56 : 40, Ui.AMBER, true);
            digits.setLetterSpacing(0.15f);
            card.addView(digits, Ui.below(this, 8));
        }
        // The same buttons as the card over other apps (PairPrompt.render): none once answered, Deny with the code.
        LinearLayout buttons = new LinearLayout(this);
        Button focus = null;
        if (p.offersAllow()) {
            Button allow = Ui.button(this, getString(R.string.pair_allow), true, v -> p.pressAllow());
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(0, dp(48), 1);
            bp.rightMargin = dp(8);
            buttons.addView(allow, bp);
            if (p.focusesAllow()) focus = allow;
        }
        if (p.offersDeny()) {
            Button deny = Ui.button(this, getString(R.string.pair_deny), false, v -> p.pressDeny());
            buttons.addView(deny, new LinearLayout.LayoutParams(0, dp(48), 1));
            if (focus == null) focus = deny;
        }
        if (buttons.getChildCount() > 0) card.addView(buttons, Ui.below(this, 14));
        pairFocus = focus;
        root.addView(card, Ui.below(this, 12));
    }

    // ---- the two modes: receive and send ---------------------------------------------------------------------

    /** Opens a mode on a TV, or says why it cannot be entered now. */
    private void switchTab(int mode) {
        if (mode == tab) return;
        if (mode == 1 && receivingNow) {
            Toast.makeText(this, R.string.busy_receiving, Toast.LENGTH_SHORT).show();
        } else if (mode == 0 && sendingNow) {
            Toast.makeText(this, R.string.busy_sending, Toast.LENGTH_SHORT).show();
        } else {
            tab = mode;
            render();
        }
    }

    private void sendContent(boolean sending, boolean receiving) {
        Sender.Session session = Sender.current;
        Sender.Live live = sending && session != null ? session.live : null;
        ScreenCapture other = ScreenCapture.current;
        if (sending && session == null && other != null) {
            // the screen on a TV without Luch (ScreenCapture through a ScreenSink): its name, what it took, Stop
            statusLine(getString(R.string.state_sending), "");
            ScreenSink.Format f = other.format();
            LinearLayout card = Ui.card(this);
            card.addView(Ui.label(this, getString(R.string.flow_to)));
            card.addView(Ui.device(this, other.tvName, f == null ? getString(R.string.connecting)
                    : getString(R.string.screen_other_format, MirrorSession.codecName(f.mime),
                    f.width + "\u00d7" + f.height), Ui.senderIcon(other.tvName), Ui.TILE, Ui.TEXT));
            content.addView(card, Ui.below(this, 0));
            spacer();
            content.addView(Ui.button(this, getString(R.string.action_stop_send), true, R.drawable.ic_stop,
                    v -> ScreenCapture.stopCurrent()), pill(0));
            return;
        }
        if (sending) {
            statusLine(getString(R.string.state_sending), live == null ? "" : Ui.clock(live.sinceMs));
            if (live == null) {
                content.addView(Ui.text(this, getString(R.string.connecting), 16, Ui.MUTED, false), Ui.below(this, 8));
            } else {
                LinearLayout card = Ui.card(this);
                card.addView(Ui.label(this, getString(R.string.flow_from)));
                card.addView(Ui.device(this, getString(Ui.kind(this) == 2 ? R.string.this_tv : Ui.kind(this) == 1 ? R.string.this_tablet : R.string.this_phone),
                        getString(R.string.from_screen, Luch.name(this)), Ui.isTv(this) ? R.drawable.ic_kind_tv : R.drawable.ic_kind_phone,
                        Ui.AMBER, Ui.ON_AMBER));
                LinearLayout mid = new LinearLayout(this);
                mid.setPadding(dp(12), dp(8), 0, dp(8));
                ImageView arrow = new ImageView(this);
                arrow.setImageResource(R.drawable.ic_arrow_down);
                arrow.setColorFilter(Ui.AMBER);
                mid.addView(arrow, new LinearLayout.LayoutParams(dp(24), dp(24)));
                LinearLayout cap = new LinearLayout(this);
                cap.setOrientation(LinearLayout.VERTICAL);
                cap.setPadding(dp(32), dp(8), 0, 0);
                cap.addView(Ui.text(this, live.codec + " " + live.res.replace('x', '\u00d7') + ", " + live.fps + " "
                        + getString(R.string.unit_fps), 18, Ui.AMBER, true));
                cap.addView(Ui.text(this, Ui.number("%.1f", live.mbps) + " " + getString(R.string.unit_mbit) + ", "
                        + (live.lost == 0 ? getString(R.string.no_loss) : getString(R.string.lost_n, live.lost)), 15, Ui.MUTED,
                        false));
                mid.addView(cap, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                card.addView(mid);
                card.addView(Ui.label(this, getString(R.string.flow_to)));
                card.addView(Ui.device(this, live.peerName, live.peerAddress, Ui.senderIcon(live.peerName), Ui.TILE, Ui.TEXT));
                content.addView(card, Ui.below(this, 0));
                split();
                LinearLayout grid = new LinearLayout(this);
                grid.setOrientation(LinearLayout.VERTICAL);
                LinearLayout a = new LinearLayout(this);
                a.addView(Ui.stat(this, getString(R.string.stat_latency), Ui.number("%.0f", live.delayMs), getString(R.string.unit_ms)),
                        Ui.statParams(this, true));
                a.addView(Ui.stat(this, getString(R.string.stat_sent), String.valueOf(live.fps), getString(R.string.unit_fps)),
                        Ui.statParams(this, false));
                LinearLayout b = new LinearLayout(this);
                b.addView(Ui.stat(this, getString(R.string.stat_network), Ui.number("%.0f", live.rttMs), getString(R.string.unit_rtt)),
                        Ui.statParams(this, true));
                b.addView(Ui.stat(this, getString(R.string.stat_encoder), live.encoder, ""), Ui.statParams(this, false));
                grid.addView(a);
                grid.addView(b);
                content.addView(grid, Ui.below(this, 6));
            }
            spacer();
            Sender.Session moving = session == null ? null : session.movingTo;
            if (moving != null) {
                content.addView(Ui.text(this, getString(R.string.move_moving, moving.to.name), 16, Ui.MUTED, false),
                        Ui.below(this, 8));
            }
            if (session != null && Sender.movable(session.to.id) != null) {
                // "Move to ▸" (PROTOCOL.md 4p): the screen goes on on another TV
                String on = session.to.id;
                content.addView(Ui.button(this, getString(R.string.move_to), false, R.drawable.ic_kind_tv,
                        v -> moveMenu(on)), pill(0));
            }
            content.addView(Ui.button(this, getString(R.string.action_stop_send), true, R.drawable.ic_stop,
                    v -> Sender.stop()), pill(0));
            return;
        }
        LinearLayout intro = Ui.card(this);
        intro.addView(Ui.text(this, getString(Ui.kind(this) == 2 ? R.string.send_title_tv : Ui.kind(this) == 1 ? R.string.send_title_tablet : R.string.send_title), tvMode ? 32 : 22, Ui.TEXT, true));
        TextView sub = Ui.text(this, getString(receiving ? R.string.busy_receiving : R.string.send_sub), 15, Ui.MUTED, false);
        sub.setPadding(0, dp(8), 0, 0);
        if (tvMode) sub.setGravity(Gravity.CENTER);
        intro.addView(sub);
        if (tvMode) {
            intro.setGravity(Gravity.CENTER);
            intro.setPadding(dp(40), dp(24), dp(40), dp(24));
            content.addView(intro, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            split();
            LinearLayout panel = Ui.card(this);
            right.addView(panel, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            content = panel;
        } else {
            content.addView(intro, Ui.below(this, 16));
        }
        TextView head = Ui.label(this, getString(R.string.where_to));
        head.setPadding(dp(8), dp(22), 0, dp(10));
        content.addView(head);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.round(this, tvMode ? Ui.CARD_HIGH : Ui.CARD, 28, 0));
        List<Luch.Receiver> list = Luch.receivers();
        if (list.isEmpty()) {
            TextView none = Ui.text(this, getString(R.string.no_receivers), 16, Ui.MUTED, false);
            none.setPadding(dp(24), dp(20), dp(24), dp(20));
            card.addView(none);
        }
        for (int i = 0; i < list.size(); i++) {
            Luch.Receiver r = list.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(20), dp(14), dp(20), dp(14));
            row.addView(Ui.tile(this, Ui.senderIcon(r.name), Ui.TILE, Ui.TEXT, 48));
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(dp(16), 0, 0, 0);
            col.addView(Ui.text(this, r.name, 18, Ui.TEXT, false));
            addWays(row, col, r, r.address);
            row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            TextView go = Ui.text(this, getString(R.string.show_btn), 15, receiving ? Ui.MUTED : Ui.ON_AMBER, true);
            go.setBackground(Ui.round(this, receiving ? Ui.CARD_HIGH : Ui.AMBER, 20, 0));
            go.setPadding(dp(16), dp(8), dp(16), dp(8));
            go.setOnClickListener(v -> {
                if (receiving) Toast.makeText(this, R.string.busy_receiving, Toast.LENGTH_SHORT).show();
                else startSend(r);
            });
            row.addView(go);
            card.addView(row);
            if (i < list.size() - 1) {
                View line = new View(this);
                line.setBackgroundColor(Ui.DIVIDER);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
                lp.leftMargin = dp(84);
                card.addView(line, lp);
            }
        }
        content.addView(card, Ui.below(this, 0));
        if (!tvMode) split();
        TextView vh = Ui.label(this, getString(R.string.video_label));
        vh.setPadding(dp(8), dp(22), 0, dp(10));
        content.addView(vh);
        content.addView(codecChips(), Ui.below(this, 0));
        spacer();
        content.addView(senderOptions(), Ui.below(this, 20));
    }

    /** The codec the screen is sent in: automatic, or one of those this phone can encode. */
    private View codecChips() {
        LinearLayout chips = new LinearLayout(this);
        // AV1 only on a phone with a hardware AV1 encoder (Sender.encoderFor)
        boolean av1 = Sender.canSendAv1();
        String[] keys = av1 ? new String[] {"auto", "av1", "hevc", "avc"} : new String[] {"auto", "hevc", "avc"};
        String[] names = av1 ? new String[] {getString(R.string.codec_auto), "AV1", "HEVC", "H.264"}
                : new String[] {getString(R.string.codec_auto), "HEVC", "H.264"};
        String chosen = codecPref();
        for (int i = 0; i < keys.length; i++) {
            final String key = keys[i];
            boolean on = key.equals(chosen);
            TextView c = Ui.text(this, names[i], 16, on ? Ui.TEXT : Ui.MUTED, on);
            c.setGravity(Gravity.CENTER);
            c.setBackground(on ? Ui.round(this, Ui.TILE, 12, 0) : Ui.round(this, Color.TRANSPARENT, 12, Ui.OUTLINE));
            c.setOnClickListener(v -> {
                getSharedPreferences("luch", MODE_PRIVATE).edit().putString("sender_codec", key).apply();
                render();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(44), 1);
            lp.setMargins(i == 0 ? 0 : dp(4), 0, i == keys.length - 1 ? 0 : dp(4), 0);
            chips.addView(c, lp);
        }
        return chips;
    }

    /** Whether this phone's sound goes with its screen, and whether the TV shows how hot the phone is. */
    private View senderOptions() {
        // The sender's two switches in one card: two cards did not fit a TV's panel.
        LinearLayout options = new LinearLayout(this);
        options.setOrientation(LinearLayout.VERTICAL);
        options.setBackground(Ui.round(this, tvMode ? Ui.CARD_HIGH : Ui.CARD, 28, 0));
        options.setPadding(dp(20), dp(4), dp(20), dp(4));
        LinearLayout sound = optionRow(getString(R.string.sound_label));
        if (Build.VERSION.SDK_INT >= 29) {
            sound.addView(optionSwitch(getSharedPreferences("luch", MODE_PRIVATE).getBoolean("send_audio", true),
                    on -> getSharedPreferences("luch", MODE_PRIVATE).edit().putBoolean("send_audio", on).apply()));
        } else {
            sound.addView(Ui.text(this, getString(R.string.sound_android10), 15, Ui.MUTED, false));
        }
        options.addView(sound);
        if (Build.VERSION.SDK_INT >= 29) {
            options.addView(optionLine());
            options.addView(sendSoundRow());
        }
        View line = new View(this);
        line.setBackgroundColor(Ui.DIVIDER);
        options.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        // Off by default: a hot TV then shows no badge over the picture (PROTOCOL.md 5, watch_device).
        LinearLayout watch = optionRow(getString(R.string.watch_device_label));
        watch.addView(optionSwitch(Sender.watchDevice(this), on -> getSharedPreferences("luch", MODE_PRIVATE).edit()
                .putBoolean(Sender.WATCH_DEVICE, on).apply()));
        options.addView(watch);
        return options;
    }

    /** A phone's own photos and videos, each shown on a TV in its own quality: the Gallery page. */
    private View galleryRow() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(Ui.round(this, Ui.CARD, 28, 0));
        row.setPadding(dp(20), dp(16), dp(20), dp(16));
        row.addView(Ui.tile(this, R.drawable.ic_gallery, Ui.AMBER_CONTAINER, Ui.AMBER, 48));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), 0, dp(8), 0);
        col.addView(Ui.text(this, getString(R.string.gallery_title), 18, Ui.TEXT, true));
        col.addView(Ui.text(this, getString(R.string.gallery_entry_sub), 15, Ui.MUTED, false));
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        ImageView go = new ImageView(this);
        go.setImageResource(R.drawable.ic_chevron);
        go.setColorFilter(Ui.MUTED);
        row.addView(go, new LinearLayout.LayoutParams(dp(24), dp(24)));
        row.setOnClickListener(v -> showPage(PAGE_GALLERY));
        return row;
    }

    private View optionLine() {
        View line = new View(this);
        line.setBackgroundColor(Ui.DIVIDER);
        line.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        return line;
    }

    /** The sender's "Sound format": Auto (what the receiver lists first), Opus or raw PCM (Sender.chooseSound). */
    private View sendSoundRow() {
        View row = choiceRow(getString(R.string.sound_format), new String[] {"auto", "opus", "pcm"},
                new String[] {getString(R.string.codec_auto), "Opus", "PCM"}, Sender.soundPref(this),
                key -> getSharedPreferences("luch", MODE_PRIVATE).edit().putString(Sender.SOUND_PREF, key).apply());
        row.setPadding(0, dp(12), 0, dp(12));
        return row;
    }

    /** The receiver's "Sound format": Auto (Opus first) or PCM first in what it tells senders (Caps.soundFormats). */
    private View soundFormatRow() {
        return choiceRow(getString(R.string.sound_format), new String[] {"auto", "pcm"},
                new String[] {getString(R.string.codec_auto), "PCM"}, Caps.pcmFirst(this) ? "pcm" : "auto",
                key -> Caps.setPcmFirst(this, "pcm".equals(key)));
    }

    private interface Choice {
        void set(String key);
    }

    /** A row with its value on the right; OK opens the choices, and the screen shows the one taken. */
    private View choiceRow(String label, String[] keys, String[] names, String now, Choice choice) {
        int checked = 0;
        for (int i = 0; i < keys.length; i++) if (keys[i].equals(now)) checked = i;
        final int was = checked;
        return valueRow(label, names[checked], v -> new android.app.AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(label)
                .setSingleChoiceItems(names, was, (d, which) -> {
                    d.dismiss();
                    choice.set(keys[which]);
                    render();
                })
                .show());
    }

    /**
     * Under a TV's name: how it is reached and what that can do (Ways), then "Other ways…" with every way to it and
     * what each is for; a long press on the row opens the same list.
     */
    private void addWays(View row, LinearLayout col, Luch.Receiver r, String extra) {
        List<Ways.Way> ways = Ways.forReceiver(r);
        col.addView(WayViews.line(this, Ways.chosen(ways, pickedWay(r.id)), true, extra));
        TextView other = Ui.text(this, getString(R.string.ways_other_ways), 14, Ui.AMBER, false);
        other.setPadding(0, dp(6), 0, 0);
        View.OnClickListener explain = v -> WayViews.choose(this, r.name, ways, pickedWay(r.id), w -> {
            getSharedPreferences("luch", MODE_PRIVATE).edit().putString("way_" + r.id, w.key).apply();
            render();
        });
        other.setFocusable(true);
        other.setOnClickListener(explain);
        col.addView(other);
        if (ByAddress.isKept(this, r)) {   // added by its address (the scan screen): kept until forgotten here
            TextView forget = Ui.text(this, getString(R.string.address_forget), 14, Ui.AMBER, false);
            forget.setPadding(0, dp(6), 0, 0);
            forget.setFocusable(true);
            forget.setOnClickListener(v -> new android.app.AlertDialog.Builder(this, Compat.alertTheme())
                    .setTitle(getString(R.string.address_forget_title, r.name))
                    .setMessage(R.string.address_forget_message)
                    .setPositiveButton(R.string.forget_yes, (d, w) -> {
                        ByAddress.forget(this, r.id);
                        Luch.receiverGone(Luch.SWEPT + r.id);   // an announced one stays: its own network finds it
                        render();
                    })
                    .setNegativeButton(R.string.rename_cancel, null)
                    .show());
            col.addView(forget);
        }
        row.setOnLongClickListener(v -> {
            explain.onClick(v);
            return true;
        });
    }

    /** The way picked by hand for a receiver in "Other ways…", or null for the automatic one. */
    private String pickedWay(String id) {
        return getSharedPreferences("luch", MODE_PRIVATE).getString("way_" + id, null);
    }

    /** A row of the sender's options card: its words, then what changes it. */
    private LinearLayout optionRow(String label) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(12), 0, dp(12));
        row.addView(Ui.text(this, label, 17, Ui.TEXT, false), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return row;
    }

    private interface Toggle {
        void set(boolean on);
    }

    private Switch optionSwitch(boolean on, Toggle toggle) {
        Switch sw = new Switch(this);
        Ui.skin(sw);
        sw.setChecked(on);
        sw.setOnCheckedChangeListener((b, checked) -> toggle.set(checked));
        return sw;
    }

    private String codecPref() {
        return getSharedPreferences("luch", MODE_PRIVATE).getString("sender_codec", "auto");
    }

    /** Android asks once per session whether this app may record the screen; the answer starts the capture. */
    private void startSend(Luch.Receiver r) {
        // Miracast over Wi-Fi Direct: not while this phone's own group serves a sender; the phone's Wi-Fi may pause
        OtherTv way = OtherTvs.isOther(r.id) || pickedWay(r.id) != null ? SenderService.otherWay(this, r) : null;
        if (way == null && OtherTvs.isOther(r.id)) {
            Log.w(LuchService.TAG, "show screen: no way to that TV now");
            return;
        }
        String picked = pickedWay(r.id);
        if (ScreenSinks.pickedGone(picked, way)) {
            Toast.makeText(this, getString(R.string.ways_picked_gone, r.name, getString(Ways.name(picked))),
                    Toast.LENGTH_LONG).show();
        }
        if (way != null && OtherTv.MIRACAST.equals(way.way)) {
            if (DirectGroup.up()) {
                Toast.makeText(this, R.string.miracast_direct_busy, Toast.LENGTH_LONG).show();
                return;
            }
            Toast.makeText(this, R.string.miracast_direct_wifi, Toast.LENGTH_LONG).show();
        }
        pending = r;
        pendingWay = way;
        // the sound of the phone is captured under the microphone permission (Android 10+): asked once, here
        if (Build.VERSION.SDK_INT >= 29 && getSharedPreferences("luch", MODE_PRIVATE).getBoolean("send_audio", true)
                && checkSelfPermission("android.permission.RECORD_AUDIO") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {"android.permission.RECORD_AUDIO"}, REQUEST_AUDIO);
            return;
        }
        askCapture();
    }

    private static final int REQUEST_AUDIO = 79;

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == REQUEST_AUDIO && pending != null) askCapture(); // without it the picture goes alone
        if (request == REQUEST_NEARBY) Nearby.start(this);
        if (request == REQUEST_WFD && WfdScout.granted(this)) {
            refreshHints = Collections.emptyList();
            refreshOnResume = true;
        }
        if (gallery != null) gallery.onRequestPermissionsResult(request);
    }

    private void askCapture() {
        android.media.projection.MediaProjectionManager m =
                (android.media.projection.MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        try {
            startActivityForResult(m.createScreenCaptureIntent(), REQUEST_CAPTURE);
        } catch (ActivityNotFoundException | SecurityException none) {
            // Some TVs leave out Android's screen capture question (its activity in System UI): nothing to show from
            // here (LUCH-10, a Yandex TV).
            pending = null;
            Log.i(LuchService.TAG, "no screen capture here: " + none.getMessage());
            Toast.makeText(this, R.string.send_no_capture, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (gallery != null) gallery.onActivityResult(request, result, data);
        if (request != REQUEST_CAPTURE || pending == null) return;
        Luch.Receiver r = pending;
        OtherTv way = pendingWay;
        pending = null;
        pendingWay = null;
        if (result == RESULT_OK && data != null) {
            SenderService.start(this, result, data, r, codecPref(), way);
        }
    }

    /** TV: logo, the two modes as big pills in the middle, the device name at the edge. */
    private void tvTop(String name) {
        // Three fixed slots: the pills stay in the middle of the screen whatever the name length is.
        FrameLayout bar = new FrameLayout(this);
        LinearLayout brand = new LinearLayout(this);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        brand.addView(Ui.tile(this, R.drawable.ic_luch, Ui.TILE, Ui.AMBER, 48));
        TextView title = Ui.text(this, getString(R.string.app_title), 26, Ui.AMBER, true);
        title.setPadding(dp(14), 0, 0, 0);
        brand.addView(title);
        bar.addView(brand, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START | Gravity.CENTER_VERTICAL));
        nav = new LinearLayout(this);
        nav.setBackground(Ui.round(this, Color.TRANSPARENT, 28, Ui.OUTLINE));
        nav.setPadding(dp(4), dp(4), dp(4), dp(4));
        String[] names = {getString(R.string.tab_receive), getString(R.string.tab_send)};
        for (int i = 0; i < 2; i++) {
            final int mode = i;
            TextView t = Ui.text(this, names[i], 20, tab == i ? Ui.TEXT : Ui.MUTED, tab == i);
            t.setGravity(Gravity.CENTER);
            t.setBackground(Ui.round(this, tab == i ? Ui.TILE : Color.TRANSPARENT, 24, 0));
            t.setOnClickListener(v -> switchTab(mode));
            t.setFocusableInTouchMode(true); // a TV can still be in touch mode after a tap; focus must land anyway
            // Left/right on the pills opens the neighbouring mode at once; focus stays on the pills.
            t.setOnKeyListener((v, key, e) -> {
                if (e.getAction() != android.view.KeyEvent.ACTION_DOWN
                        || (key != android.view.KeyEvent.KEYCODE_DPAD_LEFT && key != android.view.KeyEvent.KEYCODE_DPAD_RIGHT)) {
                    return false;
                }
                int to = key == android.view.KeyEvent.KEYCODE_DPAD_LEFT ? 0 : 1;
                if (to == tab) {
                    // Past the last pill: on to the name, which opens its editor.
                    if (to == 1 && whoView != null) whoView.requestFocus();
                    return true;
                }
                focused = false;
                switchTab(to);
                return true;
            });
            nav.addView(t, new LinearLayout.LayoutParams(dp(170), dp(48)));
        }
        bar.addView(nav, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));
        // A long name shrinks a little, then ends in dots.
        TextView who = Ui.text(this, name + " Luch", 17, Ui.MUTED, false);
        who.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        who.setSingleLine(true);
        who.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if (Build.VERSION.SDK_INT >= 26) who.setAutoSizeTextTypeUniformWithConfiguration(13, 17, 1, TypedValue.COMPLEX_UNIT_SP);
        whoView = who;
        who.setOnClickListener(v -> renameDialog());
        who.setBackground(Ui.round(this, Color.TRANSPARENT, 16, 0));
        who.setPadding(dp(12), dp(8), dp(12), dp(8));
        bar.addView(who, new FrameLayout.LayoutParams(dp(240), ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL));
        root.addView(bar, Ui.below(this, 0));
    }

    /** The name other devices see. Typed with the on-screen keyboard (on a TV also by voice, through the keyboard's microphone). */
    private void renameDialog() {
        android.widget.EditText field = new android.widget.EditText(this);
        field.setSingleLine(true);
        field.setFilters(new android.text.InputFilter[] {new android.text.InputFilter.LengthFilter(30)});
        field.setText(Luch.customName(this));
        field.setHint(Luch.systemName(this));
        field.setSelectAllOnFocus(true);
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(field, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(R.string.rename_title)
                .setMessage(R.string.rename_message)
                .setView(box)
                .setPositiveButton(R.string.rename_save, (d, w) -> {
                    Luch.setCustomName(this, field.getText().toString());
                    render();
                })
                .setNegativeButton(R.string.rename_cancel, null);
        if (!Luch.customName(this).isEmpty()) {
            b.setNeutralButton(R.string.rename_reset, (d, w) -> {
                Luch.setCustomName(this, "");
                render();
            });
        }
        b.show();
    }

    @Override
    public void onWindowFocusChanged(boolean has) {
        super.onWindowFocusChanged(has);
        if (has && tvMode && nav != null && getCurrentFocus() == null) nav.getChildAt(tab).requestFocus();
    }

    /** Back goes one step: from "Send" to "Receive" first, only then out of the app. */
    private boolean backStep() {
        if (!tvMode) {
            // a phone: the gallery's full screen view or its selection, then the first page, then out
            if (page == PAGE_GALLERY && gallery.back()) return true;
            if (page != PAGE_TVS) {
                showPage(PAGE_TVS);
                return true;
            }
            return false;
        }
        if (tab == 1 && !sendingNow) {
            switchTab(0);
            return true;
        }
        return false;
    }

    // Android 12 and older only: from 13 the app opts into OnBackInvokedCallback (registered in onCreate).

    @android.annotation.SuppressLint("GestureBackNavigation")

    @Override
    public void onBackPressed() {
        if (!backStep()) super.onBackPressed();
    }

    /** Android 13+: the callback exists only while there is a step to go back to, so the system keeps its own exit animation otherwise. */
    private void syncBack() {
        if (Build.VERSION.SDK_INT < 33) return;
        boolean need = tvMode ? tab == 1 && !sendingNow : page != PAGE_TVS;
        if (need == backOn) return;
        backOn = need;
        if (backCb == null) backCb = () -> backStep();
        if (need) getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCb);
        else getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCb);
    }

    /** A soft pulse around the icon while the receiver is on. */
    private void pulse(View v) {
        android.animation.ObjectAnimator a = android.animation.ObjectAnimator.ofPropertyValuesHolder(v,
                android.animation.PropertyValuesHolder.ofFloat("scaleX", 1f, 1.16f),
                android.animation.PropertyValuesHolder.ofFloat("scaleY", 1f, 1.16f),
                android.animation.PropertyValuesHolder.ofFloat("alpha", 1f, 0.45f));
        a.setDuration(1500);
        a.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        a.setRepeatMode(android.animation.ValueAnimator.REVERSE);
        a.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
        if (!calmed) a.start();
        pulses.add(a);
    }

    private void statusLine(String label, String right) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(22), dp(4), dp(14));
        View d = new View(this);
        d.setBackground(Ui.round(this, Ui.AMBER, 6, 0));
        row.addView(d, new LinearLayout.LayoutParams(dp(12), dp(12)));
        TextView t = Ui.text(this, label, 22, Ui.TEXT, true);
        t.setPadding(dp(14), 0, 0, 0);
        row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView clock = Ui.text(this, right, 16, Ui.MUTED, false);
        clock.setBackground(Ui.round(this, Ui.CARD_HIGH, 20, 0));
        clock.setPadding(dp(16), dp(8), dp(16), dp(8));
        row.addView(clock);
        content.addView(row, Ui.below(this, 0));
    }

    private void readyCard(String name, String address, boolean enabled, boolean tv) {
        LinearLayout card = Ui.card(this);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        // a phone on its side is only about 400 dp high: the card gets tighter, and the address chips (the code says it all) go
        boolean compact = wide && !tvMode && getResources().getConfiguration().screenHeightDp < 480;
        if (compact) card.setPadding(dp(20), dp(12), dp(20), dp(12));
        else card.setPadding(dp(20), dp(32), dp(20), dp(28));
        FrameLayout halo = new FrameLayout(this);
        int ring = enabled ? Ui.AMBER : Ui.MUTED;
        halo.setBackground(Ui.round(this, enabled ? Ui.HALO_OUTER : Ui.CARD_HIGH, 48, 0));
        FrameLayout inner = new FrameLayout(this);
        inner.setBackground(Ui.round(this, enabled ? Ui.HALO_INNER : Ui.TILE, 32, 0));
        ImageView wifi = new ImageView(this);
        wifi.setImageResource(R.drawable.ic_wifi);
        wifi.setColorFilter(ring);
        inner.addView(wifi, new FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER));
        halo.addView(inner, new FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER));
        if (enabled) pulse(halo);
        if (wide && enabled && !address.equals("?")) {
            // the icon on the left, the code coming out of it to the right
            if (qr == null) qr = new QrView(this);
            if (qr.getParent() != null) ((ViewGroup) qr.getParent()).removeView(qr);
            qr.setPlain(false);
            qr.setText(link(name, address));
            // the beam starts at the icon's centre
            FrameLayout row = new FrameLayout(this);
            FrameLayout slot = new FrameLayout(this); // room for the pulse, which grows past the icon
            slot.addView(halo, new FrameLayout.LayoutParams(dp(96), dp(96), Gravity.CENTER));
            int slotSize = compact ? 108 : 124;
            FrameLayout.LayoutParams qp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(compact ? 92 : 112),
                    Gravity.START | Gravity.CENTER_VERTICAL);
            qp.leftMargin = dp(slotSize / 2); // the beam starts at the icon's centre
            row.addView(qr, qp);
            row.addView(slot, new FrameLayout.LayoutParams(dp(slotSize), dp(slotSize), Gravity.START | Gravity.CENTER_VERTICAL)); // the icon over the beam
            card.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            card.addView(halo, new LinearLayout.LayoutParams(dp(96), dp(96)));
        }
        TextView big = Ui.text(this, enabled ? getString(R.string.state_ready_big) : getString(R.string.state_off), 30, Ui.TEXT, true);
        big.setGravity(Gravity.CENTER);
        big.setPadding(0, dp(compact ? 2 : 18), 0, dp(compact ? 2 : 8));
        if (compact) big.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        card.addView(big);
        TextView sub = Ui.text(this, getString(Ui.kind(this) == 2 ? R.string.visible_as_tv : Ui.kind(this) == 1 ? R.string.visible_as_tablet : R.string.visible_as_phone), 16, Ui.MUTED, false);
        sub.setGravity(Gravity.CENTER);
        card.addView(sub);
        TextView nm = Ui.text(this, name + " Luch", 19, Ui.TEXT, true);
        nm.setGravity(Gravity.CENTER);
        nm.setPadding(0, dp(4), 0, dp(compact ? 0 : 14));
        card.addView(nm);
        if (compact) {
            content.addView(card, Ui.below(this, 12));
            return;
        }
        LinearLayout chips = new LinearLayout(this);
        chips.setGravity(Gravity.CENTER);
        chips.addView(chip(address));
        chips.addView(chip(networkKind() + getString(R.string.port_n, Luch.PORT)));
        card.addView(chips);
        if (wide || !enabled || address.equals("?")) {
            content.addView(card, Ui.below(this, 20));
            return;
        }
        // a phone held upright: a tap turns the card over, the code is on its back
        TextView tap = Ui.text(this, getString(R.string.qr_tap), 13, Ui.MUTED, false);
        tap.setGravity(Gravity.CENTER);
        tap.setPadding(0, dp(14), 0, 0);
        card.addView(tap);
        LinearLayout back = qrBack(name, address);
        FrameLayout holder = new FrameLayout(this);
        float dist = getResources().getDisplayMetrics().density * 8000;
        card.setCameraDistance(dist);
        back.setCameraDistance(dist);
        holder.addView(card, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        holder.addView(back, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        (flipped ? card : back).setVisibility(View.INVISIBLE);
        card.setOnClickListener(v -> flip(card, back));
        back.setOnClickListener(v -> flip(card, back));
        content.addView(holder, Ui.below(this, 20));
    }

    private boolean flipped;

    private LinearLayout qrBack(String name, String address) {
        LinearLayout b = Ui.card(this);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(20), dp(20), dp(20), dp(20));
        if (qr == null) qr = new QrView(this);
        if (qr.getParent() != null) ((ViewGroup) qr.getParent()).removeView(qr);
        qr.setPlain(true);
        qr.setText(link(name, address));
        b.addView(qr, new LinearLayout.LayoutParams(dp(210), dp(210)));
        TextView caption = Ui.text(this, getString(R.string.qr_scan), 16, Ui.MUTED, false);
        caption.setGravity(Gravity.CENTER);
        caption.setPadding(0, dp(14), 0, dp(4));
        b.addView(caption);
        TextView nm = Ui.text(this, name + " Luch", 18, Ui.TEXT, true);
        nm.setGravity(Gravity.CENTER);
        b.addView(nm);
        TextView hint = Ui.text(this, getString(R.string.qr_back), 13, Ui.MUTED, false);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, dp(10), 0, 0);
        b.addView(hint);
        return b;
    }

    /** Turns the card over: the face turns edge-on, the other face comes round. */
    private void flip(View front, View back) {
        final View from = flipped ? back : front, to = flipped ? front : back;
        from.animate().rotationY(90f).setDuration(190).withEndAction(() -> {
            from.setVisibility(View.INVISIBLE);
            from.setRotationY(0f);
            to.setRotationY(-90f);
            to.setVisibility(View.VISIBLE);
            flipped = !flipped;
            if (flipped && qr != null) qr.replay();
            to.animate().rotationY(0f).setDuration(190).start();
        }).start();
    }

    /**
     * What the code says: a phone with Luch opens it, picks this device and starts showing its screen here; a
     * computer's camera reads it too (PROTOCOL.md 1e), and its one-time token pairs it.
     */
    private String link(String name, String address) { // name is not used any more, see below
        // short on purpose: fewer, bigger dots scan better; the name comes from the sender's own list when it knows the device
        return new Card(Card.RECEIVER, Luch.id(this), address, Luch.PORT, Card.Pairing.current()).link();
    }

    private TextView chip(String s) {
        TextView t = Ui.text(this, s, 16, Ui.TEXT, false);
        t.setPadding(dp(16), dp(8), dp(16), dp(8));
        t.setBackground(Ui.round(this, Color.TRANSPARENT, 20, Ui.OUTLINE));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        p.setMargins(dp(4), 0, dp(4), 0);
        t.setLayoutParams(p);
        return t;
    }

    private void nearbyList(List<Luch.Peer> peers, boolean tv, String name) {
        TextView head = Ui.label(this, getString(R.string.senders_nearby));
        head.setPadding(dp(8), dp(22), 0, dp(10));
        content.addView(head);
        peerCard(peers);
        TextView hint = Ui.text(this, getString(tv ? R.string.hint_choose_tv : R.string.hint_choose, name), 15, Ui.MUTED, false);
        hint.setPadding(dp(8), dp(14), dp(8), 0);
        content.addView(hint);
    }

    private void peerCard(List<Luch.Peer> peers) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.round(this, Ui.CARD, 28, 0));
        if (peers.isEmpty()) {
            TextView none = Ui.text(this, getString(R.string.nearby_none), 16, Ui.MUTED, false);
            none.setPadding(dp(24), dp(20), dp(24), dp(20));
            card.addView(none);
        }
        // Senders that take a request for their screen (PROTOCOL.md 4n): a paired one is asked from its row.
        List<String> paired = ScreenAsk.ids(ControlServer.gate(this).paired());
        for (int i = 0; i < peers.size(); i++) {
            Luch.Peer p = peers.get(i);
            ScreenAsk.Can can = ScreenAsk.can(p, paired);
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(20), dp(14), dp(20), dp(14));
            row.addView(Ui.tile(this, Ui.senderIcon(p.name), Ui.TILE, Ui.TEXT, 48));
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(dp(16), 0, 0, 0);
            col.addView(Ui.text(this, p.name, 18, Ui.TEXT, false));
            col.addView(Ui.text(this, p.address, 15, Ui.MUTED, false));
            row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            View dot = new View(this);
            dot.setBackground(Ui.round(this, can == ScreenAsk.Can.ASK ? Ui.AMBER : Ui.MUTED, 4, 0));
            LinearLayout.LayoutParams dp8 = new LinearLayout.LayoutParams(dp(8), dp(8));
            dp8.rightMargin = dp(8);
            row.addView(dot, dp8);
            int state = can == ScreenAsk.Can.ASK ? R.string.ask_screen_action
                    : can == ScreenAsk.Can.PAIR_FIRST ? R.string.ask_pair_first : R.string.waiting;
            row.addView(Ui.text(this, getString(state), 16, can == ScreenAsk.Can.ASK ? Ui.TEXT : Ui.MUTED, false));
            if (can != ScreenAsk.Can.NO) {
                row.setFocusable(true);
                row.setClickable(true);
                row.setBackground(Ui.focusable(this, Color.TRANSPARENT, 0));
                row.setOnClickListener(v -> askScreen(p, can));
            }
            card.addView(row);
            if (i < peers.size() - 1) {
                View line = new View(this);
                line.setBackgroundColor(Ui.DIVIDER);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
                lp.leftMargin = dp(84);
                card.addView(line, lp);
            }
        }
        content.addView(card, Ui.below(this, 0));
    }

    /** The request for a screen under way, its dialog, and the wait for the mirror after a yes. */
    private ScreenAsk.Run asking;
    private AlertDialog askDialog;
    private String askingName;
    /** The sender said yes: the next mirror is its show, and the dialog goes when it comes. */
    private boolean askYes;
    private final Runnable notStarted = () -> {
        if (askDialog != null && askDialog.isShowing() && askingName != null) {
            askDialog.setMessage(getString(R.string.ask_not_started, askingName));
        }
    };

    /**
     * Asks sender {@code p} for its screen (PROTOCOL.md 4n): a dialog with what it answers, Cancel withdrawing the
     * request. A yes waits for its mirror, which opens on its own; a sender this TV is not paired with is explained.
     */
    private void askScreen(Luch.Peer p, ScreenAsk.Can can) {
        if (asking != null) asking.cancel();
        main.removeCallbacks(notStarted);
        if (askDialog != null) askDialog.dismiss();
        askingName = p.name;
        askDialog = new AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(getString(R.string.ask_title, p.name))
                .setMessage(getString(can == ScreenAsk.Can.ASK ? R.string.ask_connecting : R.string.ask_not_paired, p.name))
                .setNegativeButton(android.R.string.cancel, (d, w) -> stopAsking())
                .setOnCancelListener(d -> stopAsking())
                .show();
        if (can != ScreenAsk.Can.ASK) return;
        askYes = false;
        ScreenAsk.Run[] mine = new ScreenAsk.Run[1];
        mine[0] = ScreenAsk.start(this, p, st -> main.post(() -> {
            // A late state of a request withdrawn meanwhile belongs to no dialog.
            if (asking != mine[0] || askDialog == null || !askDialog.isShowing()) return;
            askDialog.setMessage(askWords(st, p.name));
            if (st.kind == ScreenAsk.Kind.YES) {
                askYes = true;
                main.postDelayed(notStarted, ScreenAsk.START_MS);
            }
        }));
        asking = mine[0];
    }

    private String askWords(ScreenAsk.State st, String name) {
        int id = ScreenAsk.words(st);
        if (id == R.string.ask_unavailable && !st.detail.isEmpty()) return st.detail;
        if (id == R.string.ask_busy_retry || id == R.string.ask_denied_retry) {
            int[] w = ScreenAsk.wait(st.retryS);
            return getString(id, name, getString(w[0], w[1]));
        }
        return getString(id, name);
    }

    private void stopAsking() {
        if (asking != null) asking.cancel();
        asking = null;
        askYes = false;
        main.removeCallbacks(notStarted);
        askDialog = null;
    }

    /** The mirror a yes promised has come: its screen opens by itself, the dialog goes. */
    private void askAnswered() {
        if (askYes && askDialog != null && MirrorSession.current != null && !MirrorSession.current.ended()) {
            askDialog.dismiss();
            stopAsking();
        }
    }

    /**
     * For a computer that cannot find this TV on the network (PROTOCOL.md 1): a line when one nearby is looking
     * (heard over Bluetooth), and the address said by sound for its microphone.
     */
    private void findMe() {
        if (System.currentTimeMillis() - Nearby.lookingAt < 120_000) {
            TextView t = Ui.text(this, getString(R.string.sender_looking), 15, Ui.AMBER, false);
            t.setPadding(dp(4), dp(16), dp(4), 0);
            content.addView(t);
        }
        content.addView(Ui.button(this, getString(R.string.action_say_address), false, v -> {
            if (!Nearby.say(this)) Toast.makeText(this, R.string.status_no_address, Toast.LENGTH_SHORT).show();
        }), pill(12));
        askBluetoothOnce();
    }

    /**
     * Android 12+ asks for "Nearby devices" before an app may advertise, and "direct" (PROTOCOL.md 4m) needs Wi-Fi
     * Direct's permission and Bluetooth's connect; each asked once, in one dialog, and the TV works without them.
     */
    private void askBluetoothOnce() {
        if (Build.VERSION.SDK_INT < Direct.MIN_SDK || getIntent().getBooleanExtra("demo", false)) return;
        android.content.SharedPreferences prefs = getSharedPreferences("luch", MODE_PRIVATE);
        java.util.List<String> ask = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31 && Nearby.NO_PERMISSION.equals(Nearby.unavailable(this))
                && !prefs.getBoolean("nearby_asked", false)) {
            prefs.edit().putBoolean("nearby_asked", true).apply();
            ask.add("android.permission.BLUETOOTH_ADVERTISE");
            ask.add("android.permission.BLUETOOTH_SCAN");
        }
        if (DirectGroup.worthAsking(this) && !prefs.getBoolean("direct_asked", false)) {
            prefs.edit().putBoolean("direct_asked", true).apply();
            for (String p : Direct.permissions(Build.VERSION.SDK_INT)) {
                if (checkSelfPermission(p) != android.content.pm.PackageManager.PERMISSION_GRANTED) ask.add(p);
            }
        }
        if (!ask.isEmpty()) requestPermissions(ask.toArray(new String[0]), REQUEST_NEARBY);
    }

    private static final int REQUEST_NEARBY = 80;

    private void settingsCard(boolean enabled) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.round(this, Ui.CARD, 28, 0));
        card.addView(switchRow(getString(R.string.setting_background), enabled, (b, on) -> {
            Luch.setEnabled(this, on);
            render();
        }));
        // On a TV the notification is only a fallback; nobody turns it off there.
        if (!tvMode) {
            View line = new View(this);
            line.setBackgroundColor(Ui.DIVIDER);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
            lp.setMargins(dp(20), 0, dp(20), 0);
            card.addView(line, lp);
            card.addView(switchRow(getString(R.string.setting_offer), Luch.offerNotification(this),
                    (b, on) -> Luch.setOfferNotification(this, on)));
        }
        // Whether a show opens by itself, from the background: without it a cast is only a toast (ScreenOpener).
        card.addView(divider());
        card.addView(openShowsRow());
        // Who may connect (PROTOCOL.md 3a): at home pairings stay; a guest's computer is forgotten at standby.
        Gate gate = ControlServer.gate(this);
        card.addView(divider());
        card.addView(switchRow(getString(R.string.setting_guest), gate.guest(), (b, on) -> gate.setGuest(on)));
        int paired = gate.paired().size();
        if (paired > 0) {
            card.addView(divider());
            View forget = Ui.text(this, getString(R.string.setting_paired, paired), 17, Ui.TEXT, false);
            forget.setPadding(dp(20), dp(14), dp(20), dp(14));
            forget.setFocusable(true);
            forget.setClickable(true);
            // One press of OK on the remote would undo every pairing: asked first, "Cancel" in focus.
            forget.setOnClickListener(v -> new android.app.AlertDialog.Builder(this,
                    Compat.alertTheme())
                    .setTitle(getString(R.string.forget_title, paired))
                    .setMessage(R.string.forget_message)
                    .setPositiveButton(R.string.forget_yes, (d, w) -> {
                        gate.forgetAll();
                        render();
                    })
                    .setNegativeButton(R.string.rename_cancel, null)
                    .show()
                    .getButton(android.content.DialogInterface.BUTTON_NEGATIVE).requestFocus());
            card.addView(forget);
        }
        for (View row : blockedRows(gate)) {
            card.addView(divider());
            card.addView(row);
        }
        if (SleepService.supported()) {
            View line = new View(this);
            line.setBackgroundColor(Ui.DIVIDER);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
            lp.setMargins(dp(20), 0, dp(20), 0);
            card.addView(line, lp);
            card.addView(sleepRow());
        }
        // Sync's acoustic calibration plays only when a sender asks; here its detector runs on a recording made up in
        // memory, silently. A developer's check: not in the settings of a release.
        if (BuildConfig.DEBUG) {
            card.addView(divider());
            card.addView(dryRunRow());
        }
        card.addView(divider());
        card.addView(languageRow());
        card.addView(divider());
        card.addView(soundFormatRow());
        if (Updater.offered(this)) {
            card.addView(divider());
            card.addView(checkUpdateRow());
        }
        card.addView(divider());
        card.addView(reportRow());
        if (AutoReports.available()) {
            card.addView(divider());
            card.addView(autoReportsRow());
        }
        // Last, as in a computer's tray menu: a TV has no notification shade and no tiles to quit from.
        card.addView(divider());
        card.addView(tvQuitRow());
        content.addView(card, Ui.below(this, 20));
    }

    /** "Quit Luch" on a TV: one press of OK would switch the receiver off, so it is asked first, "Cancel" in focus. */
    private View tvQuitRow() {
        View quit = Ui.text(this, getString(R.string.quit), 17, Ui.TEXT, false);
        quit.setPadding(dp(20), dp(14), dp(20), dp(14));
        quit.setFocusable(true);
        quit.setClickable(true);
        quit.setOnClickListener(v -> new android.app.AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(R.string.quit_title)
                .setMessage(Luch.enabled(this) ? R.string.quit_what : R.string.quit_what_off)
                .setPositiveButton(R.string.quit_yes, (d, w) -> QuitReceiver.quit(this))
                .setNegativeButton(R.string.rename_cancel, null)
                .show()
                .getButton(android.content.DialogInterface.BUTTON_NEGATIVE).requestFocus());
        return quit;
    }

    /** A row that shows a value on the right and does something when pressed. */
    private View valueRow(String label, String value, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(14), dp(20), dp(14));
        row.addView(Ui.text(this, label, 17, Ui.TEXT, false), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(Ui.text(this, value, 15, Ui.MUTED, false));
        row.setFocusable(true);
        row.setClickable(true);
        row.setOnClickListener(click);
        return row;
    }

    /** One group of the settings page: a caption over a card of rows. */
    private LinearLayout group(String title, View... rows) {
        TextView head = Ui.label(this, title);
        head.setPadding(dp(8), dp(22), 0, dp(10));
        content.addView(head);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.round(this, Ui.CARD, 28, 0));
        for (int i = 0; i < rows.length; i++) {
            if (i > 0) card.addView(divider());
            card.addView(rows[i]);
        }
        content.addView(card, Ui.below(this, 0));
        return card;
    }

    /**
     * A phone's Settings page: General (name, language, look), Showing this screen (codec, sound), This phone as a
     * screen (the receiver: ready or off, its code, the senders around), Security, Updates, Diagnostics.
     */
    private void settingsPage(boolean enabled, String name, String address, List<Luch.Peer> nearby, boolean demo) {
        pageTitle(getString(R.string.settings));

        Gate gate = ControlServer.gate(this);
        List<View> general = new ArrayList<>();
        general.add(valueRow(getString(R.string.rename_title), name, v -> renameDialog()));
        general.add(languageRow());
        general.add(lookRow());
        group(getString(R.string.group_general), general.toArray(new View[0]));

        TextView send = Ui.label(this, getString(R.string.group_send));
        send.setPadding(dp(8), dp(22), 0, dp(10));
        content.addView(send);
        content.addView(codecChips(), Ui.below(this, 0));
        content.addView(senderOptions(), Ui.below(this, 10));
        // The AirPlay TVs this phone paired with (their code typed once): each can be forgotten, to pair again.
        List<AirPlayPairings.Paired> airplay = AirPlayPlay.pairings.paired();
        if (!airplay.isEmpty()) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(Ui.round(this, Ui.CARD, 28, 0));
            card.addView(airPlayPairedRow(airplay));
            content.addView(card, Ui.below(this, 10));
        }

        // The phone as a receiver: what a TV is first of all, on a phone one group among the settings.
        TextView recv = Ui.label(this, getString(R.string.group_receive));
        recv.setPadding(dp(8), dp(22), 0, dp(0));
        content.addView(recv);
        readyCard(name, address, enabled, false);
        LinearLayout switches = new LinearLayout(this);
        switches.setOrientation(LinearLayout.VERTICAL);
        switches.setBackground(Ui.round(this, Ui.CARD, 28, 0));
        switches.addView(switchRow(getString(R.string.setting_background), enabled, (b, on) -> {
            Luch.setEnabled(this, on);
            render();
        }));
        switches.addView(divider());
        switches.addView(switchRow(getString(R.string.setting_offer), Luch.offerNotification(this),
                (b, on) -> Luch.setOfferNotification(this, on)));
        switches.addView(divider());
        switches.addView(openShowsRow());
        // What this phone, as a receiver, tells senders about its sound: a receiver's setting, so it is here.
        switches.addView(divider());
        switches.addView(soundFormatRow());
        content.addView(switches, Ui.below(this, 10));
        if (enabled) {
            nearbyList(nearby, false, name);
            findMe();
        }

        List<View> security = new ArrayList<>();
        security.add(switchRow(getString(R.string.setting_guest), gate.guest(), (b, on) -> gate.setGuest(on)));
        security.add(switchRow(getString(R.string.setting_screen_asked), ScreenAsked.enabled(this), (b, on) -> {
            ScreenAsked.setEnabled(this, on);
            LuchService.askChanged();
        }));
        int paired = gate.paired().size();
        if (paired > 0) security.add(forgetRow(gate, paired));
        security.addAll(blockedRows(gate));
        if (SleepService.supported()) security.add(sleepRow());
        group(getString(R.string.group_security), security.toArray(new View[0]));

        // This phone's camera and microphone for a paired computer (PROTOCOL.md 4q).
        if (CameraHost.possible(this)) {
            CameraConsent cameras = CameraHost.consent(this);
            java.util.Set<String> fps = new java.util.HashSet<>();
            for (Gate.Sender p : gate.paired()) fps.add(p.fp);
            cameras.keepOnly(fps);   // a forgotten computer's setting goes with its pairing
            List<View> camera = new ArrayList<>();
            camera.add(switchRow(getString(R.string.setting_camera_offer), cameras.offered(), (b, on) -> {
                cameras.setOffered(on);
                render();
            }));
            if (cameras.offered()) {
                camera.add(switchRow(getString(R.string.setting_camera_mic_only), cameras.micOnly(), (b, on) -> {
                    cameras.setMicOnly(on);
                    render();
                }));
                if (!cameras.micOnly()) {
                    camera.add(cameraFacingRow(cameras));
                    camera.add(cameraSizeRow(cameras));
                    camera.add(cameraRateRow(cameras));
                }
                if (paired > 0) camera.add(cameraAtOnceRow(gate, cameras));
                if (!cameras.rules().isEmpty()) camera.add(cameraRulesRow(gate, cameras));
                if (CameraHost.session(this).usedBy() != null) {
                    camera.add(valueRow(getString(R.string.camera_preview_title), CameraHost.session(this).usedBy(),
                            v -> startActivity(new android.content.Intent(this, CameraPreview.class))));
                }
            }
            group(getString(R.string.group_camera), camera.toArray(new View[0]));
        }

        if (Updater.offered(this)) {
            group(getString(R.string.group_updates),
                    valueRow(getString(R.string.version_label), Updater.currentVersion(this), v -> { }),
                    checkUpdateRow());
        }

        List<View> diag = new ArrayList<>();
        diag.add(reportRow());
        if (AutoReports.available()) diag.add(autoReportsRow());
        if (BuildConfig.DEBUG) diag.add(dryRunRow());
        if (BuildConfig.DEBUG) diag.add(otherScreenRow());
        group(getString(R.string.group_diagnostics), diag.toArray(new View[0]));

        // Last, as in a computer's tray menu.
        LinearLayout last = new LinearLayout(this);
        last.setOrientation(LinearLayout.VERTICAL);
        last.setBackground(Ui.round(this, Ui.CARD, 28, 0));
        last.addView(quitRow());
        content.addView(last, Ui.below(this, 22));
    }

    /**
     * "Quit Luch": everything stops until Luch is opened again, or the next boot where the receiver is on
     * (QuitReceiver).
     */
    private View quitRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(20), dp(14), dp(20), dp(14));
        row.addView(Ui.text(this, getString(R.string.quit), 17, Ui.TEXT, false));
        String what = getString(Luch.enabled(this) ? R.string.quit_what : R.string.quit_what_off);
        row.addView(Ui.text(this, what, 14, Ui.MUTED, false));
        row.setFocusable(true);
        row.setClickable(true);
        row.setOnClickListener(v -> QuitReceiver.quit(this));
        return row;
    }

    /** A choice of a few, in a dialog: the row shows the chosen one's name. */
    private View choiceRow(String label, String[] names, int chosen, Ui.Pick pick) {
        return valueRow(label, names[Math.max(0, Math.min(chosen, names.length - 1))], v ->
                new android.app.AlertDialog.Builder(this, Compat.alertTheme())
                        .setTitle(label)
                        .setSingleChoiceItems(names, chosen, (d, which) -> {
                            d.dismiss();
                            pick.accept(which);
                            render();
                        })
                        .show());
    }

    /** The lens a computer gets when it names none (and has used none yet): the phone's own pick, back or front. */
    private View cameraFacingRow(CameraConsent cameras) {
        List<String> codes = new ArrayList<>(), names = new ArrayList<>();
        codes.add("");
        names.add(getString(R.string.setting_camera_lens_auto));
        if (CameraHost.hasFacing(this, "back")) {
            codes.add("back");
            names.add(getString(R.string.setting_camera_lens_back));
        }
        if (CameraHost.hasFacing(this, "front")) {
            codes.add("front");
            names.add(getString(R.string.setting_camera_lens_front));
        }
        int at = Math.max(0, codes.indexOf(cameras.facing()));
        return choiceRow(getString(R.string.setting_camera_lens), names.toArray(new String[0]), at,
                i -> cameras.setFacing(codes.get(i)));
    }

    private static final int[] CAMERA_HEIGHTS = {0, 1080, 720, 480};
    private static final int[] CAMERA_RATES = {0, 30, 24, 15};

    private View cameraSizeRow(CameraConsent cameras) {
        String[] names = new String[CAMERA_HEIGHTS.length];
        int at = 0;
        for (int i = 0; i < names.length; i++) {
            names[i] = CAMERA_HEIGHTS[i] == 0 ? getString(R.string.setting_camera_as_asked) : CAMERA_HEIGHTS[i] + "p";
            if (CAMERA_HEIGHTS[i] == cameras.maxHeight()) at = i;
        }
        return choiceRow(getString(R.string.setting_camera_size), names, at, i -> cameras.setMaxHeight(CAMERA_HEIGHTS[i]));
    }

    private View cameraRateRow(CameraConsent cameras) {
        String[] names = new String[CAMERA_RATES.length];
        int at = 0;
        for (int i = 0; i < names.length; i++) {
            names[i] = CAMERA_RATES[i] == 0 ? getString(R.string.setting_camera_as_asked)
                    : getString(R.string.setting_camera_fps, CAMERA_RATES[i]);
            if (CAMERA_RATES[i] == cameras.maxFps()) at = i;
        }
        return choiceRow(getString(R.string.setting_camera_rate), names, at, i -> cameras.setMaxFps(CAMERA_RATES[i]));
    }

    /**
     * "Computers with a decision": each one that starts at once or is never given the camera, by name; one picked is
     * asked about again from then on (its decision taken back), after a question.
     */
    private View cameraRulesRow(Gate gate, CameraConsent cameras) {
        java.util.Map<String, CameraConsent.Rule> rules = cameras.rules();
        return valueRow(getString(R.string.setting_camera_decided), String.valueOf(rules.size()), v -> {
            List<String> fps = new ArrayList<>(rules.keySet());
            String[] names = new String[fps.size()];
            for (int i = 0; i < names.length; i++) {
                String name = fps.get(i);
                for (Gate.Sender c : gate.paired()) {
                    if (c.fp.equals(fps.get(i))) name = c.name.isEmpty() ? c.id : c.name;
                }
                names[i] = getString(rules.get(fps.get(i)) == CameraConsent.Rule.START
                        ? R.string.camera_decided_start : R.string.camera_decided_never, name);
            }
            new android.app.AlertDialog.Builder(this, Compat.alertTheme())
                    .setTitle(R.string.camera_decided_title)
                    .setItems(names, (d, which) -> new android.app.AlertDialog.Builder(this, Compat.alertTheme())
                            .setMessage(getString(R.string.camera_decided_revoke, names[which]))
                            .setPositiveButton(R.string.camera_decided_revoke_yes, (x, w) -> {
                                cameras.setRule(fps.get(which), CameraConsent.Rule.ASK);
                                render();
                            })
                            .setNegativeButton(R.string.rename_cancel, null)
                            .show())
                    .setPositiveButton(R.string.camera_at_once_done, null)
                    .show();
        });
    }

    /**
     * "Start without asking": which paired computers get the camera at once (the phone stands by a monitor), ticked
     * in a list; the others are asked about each time.
     */
    private View cameraAtOnceRow(Gate gate, CameraConsent cameras) {
        List<Gate.Sender> computers = gate.paired();
        List<String> at = new ArrayList<>();
        for (Gate.Sender c : computers) {
            if (cameras.rule(c.fp) == CameraConsent.Rule.START) at.add(c.name.isEmpty() ? c.id : c.name);
        }
        String value = at.isEmpty() ? getString(R.string.setting_camera_at_once_none) : android.text.TextUtils.join(", ", at);
        return valueRow(getString(R.string.setting_camera_at_once), value, v -> {
            String[] names = new String[computers.size()];
            boolean[] on = new boolean[computers.size()];
            for (int i = 0; i < names.length; i++) {
                Gate.Sender c = computers.get(i);
                names[i] = c.name.isEmpty() ? c.id : c.name;
                on[i] = cameras.rule(c.fp) == CameraConsent.Rule.START;
            }
            new android.app.AlertDialog.Builder(this, Compat.alertTheme())
                    .setTitle(R.string.camera_at_once_title)
                    .setMultiChoiceItems(names, on, (d, which, checked) -> cameras.setRule(computers.get(which).fp,
                            checked ? CameraConsent.Rule.START : CameraConsent.Rule.ASK))
                    .setPositiveButton(R.string.camera_at_once_done, null)
                    .setOnDismissListener(d -> render())
                    .show();
        });
    }

    /** "AirPlay TVs paired (N)": the list, one picked is forgotten after a question ("Cancel" in focus). */
    private View airPlayPairedRow(List<AirPlayPairings.Paired> paired) {
        View row = Ui.text(this, getString(R.string.setting_airplay_paired, paired.size()), 17, Ui.TEXT, false);
        row.setPadding(dp(20), dp(14), dp(20), dp(14));
        row.setFocusable(true);
        row.setClickable(true);
        row.setOnClickListener(v -> {
            String[] names = new String[paired.size()];
            for (int i = 0; i < names.length; i++) {
                names[i] = paired.get(i).name.isEmpty() ? paired.get(i).tvId : paired.get(i).name;
            }
            new android.app.AlertDialog.Builder(this, Compat.alertTheme())
                    .setTitle(R.string.airplay_forget_title)
                    .setItems(names, (d, which) -> new android.app.AlertDialog.Builder(this, Compat.alertTheme())
                            .setMessage(getString(R.string.airplay_forget_one, names[which]))
                            .setPositiveButton(R.string.forget_yes, (d2, w) -> {
                                AirPlayPlay.pairings.forget(paired.get(which).tvId);
                                render();
                            })
                            .setNegativeButton(R.string.rename_cancel, null)
                            .show()
                            .getButton(android.content.DialogInterface.BUTTON_NEGATIVE).requestFocus())
                    .setNegativeButton(R.string.rename_cancel, null)
                    .show();
        });
        return row;
    }

    /** "Paired computers: N": one press of OK would undo every pairing, so it is asked first, "Cancel" in focus. */
    private View forgetRow(Gate gate, int paired) {
        View forget = Ui.text(this, getString(R.string.setting_paired, paired), 17, Ui.TEXT, false);
        forget.setPadding(dp(20), dp(14), dp(20), dp(14));
        forget.setFocusable(true);
        forget.setClickable(true);
        forget.setOnClickListener(v -> new android.app.AlertDialog.Builder(this,
                Compat.alertTheme())
                .setTitle(getString(R.string.forget_title, paired))
                .setMessage(R.string.forget_message)
                .setPositiveButton(R.string.forget_yes, (d, w) -> {
                    gate.forgetAll();
                    render();
                })
                .setNegativeButton(R.string.rename_cancel, null)
                .show()
                .getButton(android.content.DialogInterface.BUTTON_NEGATIVE).requestFocus());
        return forget;
    }

    /**
     * A sender not let in for an hour after refusals (Deny, wrong codes; PROTOCOL.md 3a), with Unblock: the person at
     * the TV lets it ask again sooner. Nothing in the demo.
     */
    private List<View> blockedRows(Gate gate) {
        List<View> rows = new ArrayList<>();
        if (getIntent().getBooleanExtra("demo", false)) return rows;
        for (Gate.Blocked b : gate.blocked()) {
            String who = b.name.isEmpty() ? String.valueOf(b.address) : b.address == null ? b.name
                    : b.name + " (" + b.address + ")";
            int min = (int) Math.max(1, (b.leftMs + 59_999) / 60_000);
            // The action in amber, as "Set up" of the sleep row: the whole row takes the focus and OK.
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(20), dp(14), dp(20), dp(14));
            row.addView(Ui.text(this, getString(R.string.blocked_row, who, min), 17, Ui.TEXT, false),
                    new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            TextView action = Ui.text(this, getString(R.string.unblock), 15, Ui.AMBER, true);
            action.setPadding(dp(12), 0, 0, 0);
            row.addView(action);
            row.setFocusable(true);
            row.setClickable(true);
            row.setOnClickListener(v -> {
                gate.unblock(b);
                Toast.makeText(this, getString(R.string.toast_unblocked, b.name.isEmpty() ? who : b.name),
                        Toast.LENGTH_SHORT).show();
                render();
            });
            rows.add(row);
        }
        return rows;
    }

    private View divider() {
        View line = new View(this);
        line.setBackgroundColor(Ui.DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.setMargins(dp(20), 0, dp(20), 0);
        line.setLayoutParams(lp);
        return line;
    }

    /** Runs the calibration's detector on a recording made up in memory, and says what it found. */
    private View dryRunRow() {
        TextView t = Ui.text(this, getString(R.string.calibration_run), 15, Ui.AMBER, true);
        t.setPadding(dp(20), dp(14), dp(20), dp(14));
        t.setFocusable(true);
        t.setClickable(true);
        t.setOnClickListener(v -> new Thread(() -> {
            ru.toxblh.luch.sync.DryRun.Outcome o = ru.toxblh.luch.sync.DryRun.run(System.nanoTime());
            String text = o.accepted ? getString(R.string.calibration_measured, o.measuredMs, o.trueMs, o.psrDb)
                    : getString(R.string.calibration_refused, o.why);
            runOnUiThread(() -> t.setText(text));
        }, "luch-calibration-dry-run").start());
        return t;
    }

    /** Debug builds: a test picture to a Miracast or DLNA TV through the new screen ways (OtherScreenDev). */
    private View otherScreenRow() {
        TextView t = Ui.text(this, getString(R.string.other_screen_test), 15, Ui.AMBER, true);
        t.setPadding(dp(20), dp(14), dp(20), dp(14));
        t.setFocusable(true);
        t.setClickable(true);
        t.setOnClickListener(v -> {
            t.setText(R.string.other_screen_looking);
            OtherScreenDev.start(this, out -> t.setText(getString(R.string.other_screen_test) + "\n" + out));
        });
        return t;
    }

    /** The app's language: the system's or one of {@link Lang#CODES}; the screen is made again with it. */
    private View languageRow() {
        String now = Lang.get(this);
        String name = getString(R.string.language_system);
        for (int i = 1; i < Lang.CODES.length; i++) if (Lang.CODES[i].equals(now)) name = Lang.NAMES[i];
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(14), dp(20), dp(14));
        row.addView(Ui.text(this, getString(R.string.setting_language), 17, Ui.TEXT, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(Ui.text(this, name, 15, Ui.MUTED, false));
        row.setFocusable(true);
        row.setClickable(true);
        row.setOnClickListener(v -> {
            String[] items = new String[Lang.CODES.length];
            int checked = 0;
            for (int i = 0; i < items.length; i++) {
                items[i] = i == 0 ? getString(R.string.language_system) : Lang.NAMES[i];
                if (Lang.CODES[i].equals(now)) checked = i;
            }
            new android.app.AlertDialog.Builder(this, Compat.alertTheme())
                    .setTitle(R.string.setting_language)
                    .setSingleChoiceItems(items, checked, (d, which) -> {
                        d.dismiss();
                        if (!Lang.CODES[which].equals(now)) {
                            Lang.set(this, Lang.CODES[which]);
                            recreate();
                        }
                    })
                    .show();
        });
        return row;
    }

    /** Asks the release feed now, not at the next daily check; the answer is in the row, an update found gets its button. */
    private View checkUpdateRow() {
        // The answer is kept in a field: the check's result redraws the screen, and with it this row.
        TextView t = Ui.text(this, updateAnswer != null ? updateAnswer : getString(R.string.check_update), 17, Ui.TEXT, false);
        t.setPadding(dp(20), dp(14), dp(20), dp(14));
        t.setFocusable(true);
        t.setClickable(true);
        t.setOnClickListener(v -> {
            updateAnswer = getString(R.string.update_checking);
            t.setText(updateAnswer);
            new Thread(() -> {
                String answer;
                try {
                    Updater.Release r = Updater.checkNow(this);
                    answer = r == null ? getString(R.string.update_latest, Updater.currentVersion(this))
                            : getString(R.string.update_found, r.version);
                } catch (java.io.IOException e) {
                    answer = getString(R.string.update_check_failed);
                }
                String text = answer;
                runOnUiThread(() -> {
                    updateAnswer = text;
                    render();
                });
            }, "luch-update-check-now").start();
        });
        return t;
    }

    /** What the last "Check for updates" answered, shown in its row until the screen is left. */
    private String updateAnswer;

    /** One file with this device's log and what it runs on, for the person to send where they like (ProblemReport). */
    private View reportRow() {
        TextView t = Ui.text(this, getString(R.string.report_problem), 17, Ui.TEXT, false);
        t.setPadding(dp(20), dp(14), dp(20), dp(14));
        t.setFocusable(true);
        t.setClickable(true);
        t.setOnClickListener(v -> ProblemReport.ask(this));
        return t;
    }

    /** Crashes and failures to the developers by themselves (AutoReports): on until turned off. */
    private View autoReportsRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(20), dp(2), dp(20), dp(12));
        LinearLayout top = optionRow(getString(R.string.auto_reports));
        top.addView(optionSwitch(AutoReports.enabled(this), on -> AutoReports.setEnabled(this, on)));
        row.addView(top);
        row.addView(Ui.text(this, getString(R.string.auto_reports_what), 14, Ui.MUTED, false));
        return row;
    }

    /**
     * "Open shows by itself": whether Luch may draw over other apps, which Android 10+ wants before an app in the
     * background brings its screen up. Off: Android's page for it, the app's page, or the adb line (ScreenOpener.ask).
     */
    private View openShowsRow() {
        boolean on = ScreenOpener.canOverlay(this);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(14), dp(20), dp(14));
        row.addView(Ui.text(this, getString(R.string.setting_open_shows), 17, Ui.TEXT, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(Ui.text(this, getString(on ? R.string.setting_open_shows_on : R.string.setting_open_shows_set_up),
                15, on ? Ui.MUTED : Ui.AMBER, !on));
        // Also when on: the same page turns it off again.
        row.setFocusable(true);
        row.setClickable(true);
        row.setOnClickListener(v -> ScreenOpener.ask(this));
        return row;
    }

    /** Turning the TV off from a computer: on, or a way to the accessibility switch that turns it on. */
    private View sleepRow() {
        boolean on = SleepService.enabled(this);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(14), dp(20), dp(14));
        row.addView(Ui.text(this, getString(R.string.setting_sleep), 17, Ui.TEXT, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(Ui.text(this, getString(on ? R.string.setting_sleep_on : R.string.setting_sleep_set_up), 15,
                on ? Ui.MUTED : Ui.AMBER, !on));
        // Also when on: the same page turns it off again.
        row.setFocusable(true);
        row.setClickable(true);
        row.setOnClickListener(v -> SleepService.openSettings(this));
        return row;
    }

    private View switchRow(String label, boolean on, CompoundButton.OnCheckedChangeListener l) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), dp(14), dp(20), dp(14));
        row.addView(Ui.text(this, label, 17, Ui.TEXT, false), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Switch sw = new Switch(this);
        Ui.skin(sw);
        sw.setChecked(on);
        sw.setOnCheckedChangeListener(l);
        row.addView(sw);
        return row;
    }

    /** Remote control: everything tappable can take focus and shows an amber ring while it has it. */
    private void rings(View v) {
        if (Build.VERSION.SDK_INT >= 23 && (v.hasOnClickListeners() || v instanceof CompoundButton)) {
            v.setFocusable(true);
            // The ring takes the corner radius of the view's own fill, so the two always match.
            float radius = dp(24);
            if (Build.VERSION.SDK_INT >= 24 && v.getBackground() instanceof android.graphics.drawable.GradientDrawable) {
                radius = ((android.graphics.drawable.GradientDrawable) v.getBackground()).getCornerRadius();
            }
            android.graphics.drawable.GradientDrawable ring = new android.graphics.drawable.GradientDrawable();
            ring.setColor(Color.TRANSPARENT);
            ring.setCornerRadius(radius);
            ring.setStroke(dp(3), Ui.AMBER);
            v.setOnFocusChangeListener((x, on) -> x.setForeground(on ? ring : null));
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) rings(g.getChildAt(i));
        }
    }

    /** Tablet and TV: the second half of the screen goes into the right column. */
    private void split() {
        if (wide) content = right;
    }

    private boolean wide() {
        return Ui.isTv(this) || getResources().getConfiguration().screenWidthDp >= 840;
    }

    private void spacer() {
        content.addView(new View(this), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
    }

    private LinearLayout.LayoutParams pill(int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
        p.topMargin = dp(topDp);
        return p;
    }

    private void updateButton(boolean demo) {
        // Only in the GitHub build, when a newer release is out (Updater).
        Updater.Release r = demo ? null : Updater.available;
        if (r == null) return;
        boolean debugKey = Updater.stuckOnDebugKey(this);
        if (debugKey || Updater.foreignKey(this) || Updater.otherKey(this, r)) {
            // Not a button that can only fail again (LUCH-29, LUCH-42): what to do instead, where the release is, and
            // the button that opens it.
            content.addView(Ui.text(this, getString(debugKey ? R.string.update_debug_key : R.string.update_other_key,
                    r.version, Updater.RELEASE_APK, Updater.RELEASES_ALS), 15, Ui.MUTED, false), Ui.below(this, 12));
            content.addView(Ui.button(this, getString(R.string.update_download), false, v -> openReleases()), pill(12));
            String note = Updater.note;
            if (note != null) content.addView(Ui.text(this, note, 15, Ui.MUTED, false), Ui.below(this, 12));
            return;
        }
        Button b = Ui.button(this, Updater.installing ? getString(R.string.update_installing) : getString(R.string.update_to, r.version),
                false, v -> installUpdate());
        b.setEnabled(!Updater.installing);
        content.addView(b, pill(12));
        String note = Updater.note;
        if (note != null && !Updater.installing) {
            content.addView(Ui.text(this, note, 15, Ui.MUTED, false), Ui.below(this, 12));
            content.addView(Ui.button(this, getString(R.string.update_download), false, v -> openReleases()), pill(12));
        }
    }

    private void installUpdate() {
        Updater.Release r = Updater.available;
        if (r == null) return;
        Log.i(LuchService.TAG, "update " + r.version + ": asked for on the status screen");
        // Android 8+ asks per app whether it may install apps; before it, the system-wide "unknown sources" switch
        // applies and the installer itself says so.
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            // Android asks once whether Luch may install apps; some TVs have no page for it.
            try {
                Intent allow = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName()));
                if (SettingsPages.stubbed(this, allow)) throw new ActivityNotFoundException("only a stub");
                startActivity(allow);
                Updater.markAsked(this, true);   // in the preferences: Android 11 ends the app when it is allowed
                Log.i(LuchService.TAG, "update: may not install apps, Android's install unknown apps page opened");
            } catch (ActivityNotFoundException | SecurityException e) {
                Log.w(LuchService.TAG, "update: may not install apps and there is no page to allow it: " + e);
                Updater.note = getString(R.string.update_no_allow_page);
                render();
            }
            return;
        }
        Updater.start(this, r, true);
    }

    /**
     * Back from Android's "install unknown apps" page: on with the update, or why it does not go on. Also in a new
     * process (Android 11 ends the app when the permission is given): the release check then goes on with it.
     */
    private void backFromAllow() {
        if (!Updater.asked(this) || Build.VERSION.SDK_INT < 26) return;
        if (getPackageManager().canRequestPackageInstalls()) {
            if (Updater.available == null) {
                Log.i(LuchService.TAG, "update: allowed to install apps, going on once the release check answers");
                return;   // Updater.checkSoon, just after this, finds the release and goes on (takeAsked)
            }
            Updater.markAsked(this, false);
            Log.i(LuchService.TAG, "update: allowed to install apps, going on");
            installUpdate();
            return;
        }
        Updater.markAsked(this, false);
        // Nothing happened here before, and nothing was logged: the update just did not come (LUCH-3D, Samsung).
        boolean autoBlocker = Updater.autoBlockerLikely(Build.MANUFACTURER, Build.VERSION.SDK_INT);
        Log.w(LuchService.TAG, "update: back without the permission to install apps" + (autoBlocker ? " (Samsung: Auto Blocker?)" : ""));
        Updater.note = getString(autoBlocker ? R.string.update_not_allowed_samsung : R.string.update_not_allowed);
    }

    /** The release APK in a browser, for an update this app cannot install itself. */
    private void openReleases() {
        Log.i(LuchService.TAG, "update: the release APK asked for in a browser");
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(Updater.RELEASE_APK)));
        } catch (ActivityNotFoundException e) {
            Log.w(LuchService.TAG, "update: no browser for the release APK");
            String none = getString(R.string.update_no_browser, Updater.RELEASE_APK, Updater.RELEASES_ALS);
            String note = Updater.note;
            if (note == null || !note.endsWith(none)) Updater.note = (note == null ? "" : note + "\n\n") + none;
            render();
        }
    }

    /** "Wi‑Fi, " or "Ethernet, " before the port, nothing when the kind of network is not known. */
    private String networkKind() {
        if (Build.VERSION.SDK_INT < 23) return "";
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        NetworkCapabilities caps = cm == null ? null : cm.getNetworkCapabilities(lan(cm));
        if (caps == null) return "";
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "Wi‑Fi, ";
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "Ethernet, ";
        return "";
    }

    /**
     * The Wi‑Fi or Ethernet network senders reach us on. Not the active one: with a VPN on, that is the tunnel, and its
     * address is not where anyone on the LAN can find us.
     */
    @android.annotation.TargetApi(23)   // its callers return early before Android 6
    static android.net.Network lan(ConnectivityManager cm) {
        for (android.net.Network n : cm.getAllNetworks()) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    && (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) {
                return n;
            }
        }
        return cm.getActiveNetwork();
    }

    /** The QR code's host (PROTOCOL.md 1e): IPv4 on the LAN, else a stable IPv6 one in brackets; "?" for none. */
    private String address() {
        return Compat.lanHost(this);
    }

    // ---- a phone's home ----

    /**
     * The phone's frame: the page (a scrolling one, or the gallery) with the bar of pages under it, or on a tablet a
     * rail of them on its left; the gallery's full screen view over all of it.
     */
    private View phoneShell(Bundle state) {
        gallery = new GalleryPane(this, new GalleryPane.Host() {
            @Override
            public void fullScreen(boolean on) {
                navBar.setVisibility(on ? View.GONE : View.VISIBLE);
                Ui.bars(StatusActivity.this, on ? Color.BLACK : Ui.BG);
            }

            @Override
            public View.OnClickListener close() {
                return null;
            }
        });
        gallery.restore(state);
        pageArea = new FrameLayout(this);
        // Pulled down on the TVs page: every look for TVs again at once, Wi-Fi Direct's for Miracast screens too.
        swipe = new androidx.swiperefreshlayout.widget.SwipeRefreshLayout(this);
        swipe.setColorSchemeColors(Ui.AMBER);
        swipe.setProgressBackgroundColorSchemeColor(Ui.CARD);
        swipe.setOnRefreshListener(this::startRefresh);
        swipe.addView(scroll, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        pageArea.addView(swipe, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        pageArea.addView(gallery.view(), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        boolean rail = Ui.kind(this) == 1;
        navBar = new LinearLayout(this);
        navBar.setOrientation(rail ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        navBar.setBackgroundColor(Ui.CARD);
        LinearLayout frame = new LinearLayout(this);
        frame.setOrientation(rail ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        frame.setBackgroundColor(Ui.BG);
        if (rail) {
            navBar.setGravity(Gravity.CENTER_HORIZONTAL);
            navBar.setPadding(0, dp(20), 0, 0);
            frame.addView(navBar, new LinearLayout.LayoutParams(dp(88), ViewGroup.LayoutParams.MATCH_PARENT));
            frame.addView(pageArea, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));
        } else {
            frame.addView(pageArea, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
            frame.addView(navBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(80)));
        }
        FrameLayout shell = new FrameLayout(this);
        shell.addView(frame, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        shell.addView(gallery.overlay(), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        // the way to add a device: the camera for its code, over the TVs page, above the bar of pages
        scanFab = new ImageButton(this);
        scanFab.setImageResource(R.drawable.ic_add);
        scanFab.setColorFilter(Ui.ON_AMBER);
        scanFab.setBackground(Ui.round(this, Ui.AMBER, 28, 0));
        scanFab.setElevation(dp(6));
        scanFab.setContentDescription(getString(R.string.scan_add));
        scanFab.setOnClickListener(v -> startActivity(new Intent(this, ScanActivity.class)));
        FrameLayout.LayoutParams fp = new FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM | Gravity.END);
        fp.setMargins(0, 0, dp(20), dp(rail ? 24 : 80 + 20));
        shell.addView(scanFab, fp);
        // From edge to edge (Ui.bars): the pages scroll under the status bar and the bar of pages goes under the
        // navigation bar, each in its own colour; words and keys stay clear of the bars and the camera's cutout.
        scroll.setClipToPadding(false);
        // over the page that scrolls, under the gallery and the full screen view; with the rail the page reaches the
        // bottom edge too, under the navigation bar's buttons
        Ui.protect(pageArea, 1, Ui.BG, rail);
        shell.setOnApplyWindowInsetsListener((v, in) -> {
            fitShell(Ui.safe(in, false), rail);
            return in;
        });
        return shell;
    }

    /** The phone's home laid out around {@code safe}, the bars' and the cutout's part of each edge. */
    private void fitShell(android.graphics.Rect safe, boolean rail) {
        android.graphics.Rect page;
        ViewGroup.LayoutParams np = navBar.getLayoutParams();
        if (rail) {   // the rail down the left edge takes that edge, the page the other three
            navBar.setPadding(safe.left, dp(20) + safe.top, 0, safe.bottom);
            np.width = dp(88) + safe.left;
            page = new android.graphics.Rect(0, safe.top, safe.right, safe.bottom);
        } else {   // the bar of pages along the bottom takes that edge
            navBar.setPadding(safe.left, 0, safe.right, safe.bottom);
            np.height = dp(80) + safe.bottom;
            page = new android.graphics.Rect(safe.left, safe.top, safe.right, 0);
        }
        navBar.setLayoutParams(np);
        scroll.setPadding(page.left, page.top, page.right, page.bottom);
        // the pull's spinner comes down from below the status bar, not from under it
        if (swipe != null) swipe.setProgressViewOffset(false, page.top - dp(40), page.top + dp(64));
        gallery.fit(page);
        ViewGroup.MarginLayoutParams fp = (ViewGroup.MarginLayoutParams) scanFab.getLayoutParams();
        fp.setMargins(0, 0, dp(20) + safe.right, dp(rail ? 24 : 80 + 20) + safe.bottom);
        scanFab.setLayoutParams(fp);
    }

    /** The bar of pages: an icon in a pill that fills for the page open, and its name under it. */
    private void nav() {
        navBar.removeAllViews();
        boolean rail = navBar.getOrientation() == LinearLayout.VERTICAL;
        int[] icons = {R.drawable.ic_kind_tv, R.drawable.ic_gallery, R.drawable.ic_settings};
        String[] names = {getString(R.string.nav_tvs), getString(R.string.nav_gallery), getString(R.string.settings)};
        for (int i = 0; i < 3; i++) {
            final int to = i;
            boolean on = page == i;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            ImageView icon = new ImageView(this);
            icon.setImageResource(icons[i]);
            icon.setColorFilter(on ? Ui.AMBER : Ui.MUTED);
            icon.setBackground(on ? Ui.round(this, Ui.AMBER_CONTAINER, 16, 0) : null);
            icon.setPadding(dp(20), dp(4), dp(20), dp(4));
            item.addView(icon, new LinearLayout.LayoutParams(dp(64), dp(32)));
            TextView label = Ui.text(this, names[i], 12, on ? Ui.TEXT : Ui.MUTED, on);
            label.setPadding(0, dp(4), 0, 0);
            label.setGravity(Gravity.CENTER);
            label.setSingleLine(true);
            item.addView(label, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            item.setContentDescription(names[i]);
            item.setSelected(on);
            item.setOnClickListener(v -> showPage(to));
            item.setBackground(Ui.round(this, Color.TRANSPARENT, 16, 0));
            navBar.addView(item, rail ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(76))
                    : new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));
        }
    }

    /** Opens page {@code to} of a phone's home (remembered for the next start); the same page again goes to its top. */
    private void showPage(int to) {
        if (to == page) {
            scroll.smoothScrollTo(0, 0);
            return;
        }
        page = to;
        getSharedPreferences("luch", MODE_PRIVATE).edit().putInt("phone_page", to).apply();
        scroll.scrollTo(0, 0);
        render();
    }

    /** A phone's page: the gallery, the TVs around, or the settings; a picture coming in takes the first. */
    private void renderPhone(boolean demo, String name, List<Luch.Peer> connected, List<Luch.Peer> nearby,
            MirrorSession.Live live, boolean enabled) {
        wide = false;
        boolean asked = PairPrompt.current != null && !PairPrompt.current.overApps() && !demo;
        if (live != null || asked) page = page == PAGE_GALLERY ? PAGE_TVS : page;   // the request's card, not the grid
        receivingNow = live != null;
        sendingNow = Sender.active() || ScreenCapture.active();
        nav();
        if (scanFab != null) scanFab.setVisibility(page == PAGE_TVS && !sendingNow ? View.VISIBLE : View.GONE);
        boolean grid = page == PAGE_GALLERY;
        scroll.setVisibility(grid ? View.GONE : View.VISIBLE);
        // only the TVs page refreshes; a refresh under way keeps its spinner where it may still be pulled
        boolean pullable = page == PAGE_TVS && live == null && !sendingNow && !demo;
        // a show starting stops it: no search off the channel, no second sweep, while the stream comes up
        if (live != null || sendingNow) stopRefresh();
        swipe.setEnabled(pullable || refresh != null);
        swipe.setVisibility(grid ? View.GONE : View.VISIBLE);
        gallery.view().setVisibility(grid ? View.VISIBLE : View.GONE);
        if (grid) {
            if (started) gallery.start();
            return;
        }
        gallery.stop();
        pairCard();
        if (page == PAGE_SETTINGS) {
            settingsPage(enabled, name, demo ? "192.168.1.50" : address(), nearby, demo);
            updateButton(demo);
            return;
        }
        if (live != null) {
            pageTitle(getString(R.string.app_title));
            statusLine(getString(R.string.state_live), Ui.clock(live.sinceMs));
            Luch.Peer from = connected.isEmpty() ? null : connected.get(0);
            content.addView(Ui.flowCard(this, from, live, false, name), Ui.below(this, 0));
            content.addView(Ui.stats(this, live), Ui.below(this, 6));
            content.addView(Ui.button(this, getString(R.string.action_stop), true, R.drawable.ic_stop, v -> {
                MirrorSession s = MirrorSession.current;
                if (s != null) s.stopByReceiver(MirrorSession.BY_BACK);
            }), pill(16));
            content.addView(Ui.button(this, getString(R.string.action_open), false, R.drawable.ic_fullscreen,
                    v -> startActivity(new Intent(this, MirrorActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))), pill(12));
            return;
        }
        tvsPage(demo);
        updateButton(demo);
    }

    /** A page's name, large, where a phone's thumb does not need to reach. */
    private void pageTitle(String title) {
        TextView t = Ui.text(this, title, 30, Ui.TEXT, true);
        t.setPadding(dp(4), dp(8), 0, dp(4));
        content.addView(t, Ui.below(this, 0));
    }

    private static final Luch.Receiver[] DEMO_TVS = {
            new Luch.Receiver("demo-tv", DEMO_TV, "", "192.168.1.50", Luch.PORT, "hevc"),
            new Luch.Receiver("demo-projector", "Bedroom projector", "", "192.168.1.51", Luch.PORT, "hevc")};

    /**
     * The TVs page: what this phone shows now (its screen, or the gallery's photos and videos) with Stop, then the
     * TVs around, each with "Show screen" and its photos, then the way into the gallery.
     */
    private void tvsPage(boolean demo) {
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.tile(this, R.drawable.ic_luch, Ui.TILE, Ui.AMBER, 44));
        TextView title = Ui.text(this, getString(R.string.app_title), 30, Ui.TEXT, true);
        title.setPadding(dp(14), 0, 0, 0);
        head.addView(title);
        content.addView(head, Ui.below(this, 4));
        if (sendingNow) {
            sendContent(true, false);
            return;
        }
        CastService.Now n = CastService.now();
        castDrawn = castKey(n);
        if (n != null) content.addView(castCard(n), Ui.below(this, 20));
        TextView label = Ui.label(this, getString(R.string.nav_tvs_nearby));
        label.setPadding(dp(8), dp(24), 0, dp(10));
        content.addView(label);
        List<Luch.Receiver> list = OtherTvs.listed(Luch.receivers());
        if (demo) list = java.util.Arrays.asList(DEMO_TVS);
        list = ReceiverChoice.order(list, getSharedPreferences("luch", MODE_PRIVATE).getString("share_last", null));
        // Each TV's volume and battery under its name: what is known now, each probe's answer as it comes (4e).
        levelViews.clear();
        if (!demo) TvLevels.ask(this, list);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.round(this, Ui.CARD, 28, 0));
        if (list.isEmpty()) {
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setPadding(dp(24), dp(28), dp(24), dp(28));
            card.addView(Ui.tile(this, R.drawable.ic_kind_tv, Ui.TILE, Ui.MUTED, 56));
            TextView none = Ui.text(this, getString(R.string.no_receivers), 18, Ui.TEXT, true);
            none.setGravity(Gravity.CENTER);
            none.setPadding(0, dp(14), 0, dp(6));
            card.addView(none);
            TextView hint = Ui.text(this, getString(R.string.tvs_empty_hint), 15, Ui.MUTED, false);
            hint.setGravity(Gravity.CENTER);
            card.addView(hint);
        }
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) card.addView(divider());
            card.addView(tvRow(list.get(i), n));
        }
        content.addView(card, Ui.below(this, 0));
        View miracast = demo ? null : miracastNote(list);
        if (miracast != null) content.addView(miracast, Ui.below(this, 12));
        content.addView(galleryRow(), Ui.below(this, 16));
        if (!demo) askList(Luch.nearby());
    }

    /** The other way round: the devices nearby this phone can ask for their screen (PROTOCOL.md 4n), when there are any. */
    private void askList(List<Luch.Peer> nearby) {
        List<String> paired = ScreenAsk.ids(ControlServer.gate(this).paired());
        List<Luch.Peer> can = new ArrayList<>();
        for (Luch.Peer p : nearby) if (ScreenAsk.can(p, paired) != ScreenAsk.Can.NO) can.add(p);
        if (can.isEmpty()) return;
        TextView head = Ui.label(this, getString(R.string.ask_list));
        head.setPadding(dp(8), dp(22), 0, dp(10));
        content.addView(head);
        peerCard(can);
    }

    // ---- pull to refresh (luch-parity spec/refresh.json) ----

    private static final int REQUEST_WFD = 84;   // GalleryPane takes 81 and 82, Nearby 80
    /** Granted from the note: the refresh starts once the page is back in front (the looks are held then). */
    private boolean refreshOnResume;

    /**
     * Every look for TVs again at once (Luch's announcements, the sweep, Cast, AirPlay and DLNA, Wi-Fi Direct for
     * Miracast screens); the list stays meanwhile. The spinner stops when they are done or after 10 s; then what was
     * listed and not heard again by a look that finished whole leaves.
     */
    private void startRefresh() {
        if (refresh != null) return;
        if (tvMode || isFinishing()) {
            swipe.setRefreshing(false);
            return;
        }
        Luch.recheckBegin();
        OtherTvs.recheckBegin();
        swipe.setRefreshing(true);
        Refresh[] self = new Refresh[1];
        self[0] = new Refresh(Refresh.phone(ReceiverBrowse.scan(this), LanSweep.scan(this), OtherDiscovery.scan(),
                WfdScout.scan(this)), (ms, r) -> {
            main.postDelayed(r, ms);
            return () -> main.removeCallbacks(r);
        }, result -> main.post(() -> refreshed(self[0], result)));
        refresh = self[0];
        refresh.start();
    }

    private void refreshed(Refresh which, Refresh.Result result) {
        if (which != refresh) return;   // one the page stopped
        refresh = null;
        Luch.recheckEnd(result.finished);
        if (result.finished.contains("others")) OtherTvs.recheckEnd(java.util.Arrays.asList("mdns", "ssdp"));
        refreshHints = result.hints;
        Log.i(LuchService.TAG, "refresh: finished " + result.finished + ", hints " + result.hints
                + (result.wfdSearched ? ", Wi-Fi Direct peers " + WfdScout.peers().size() : ""));
        if (swipe != null) swipe.setRefreshing(false);
        render();
    }

    /** The page went: the looks stop, nothing leaves the list. */
    private void stopRefresh() {
        if (refresh == null) return;
        Refresh r = refresh;
        refresh = null;
        r.cancel();
        Luch.recheckEnd(Collections.emptyList());
        OtherTvs.recheckEnd(Collections.emptyList());
        if (swipe != null) swipe.setRefreshing(false);
    }

    /**
     * Under the list: the Miracast screens the last refresh found over Wi-Fi Direct that no other way lists (Luch
     * cannot show on one: Android keeps Miracast to the system, so the phone's own Cast is offered where it has one),
     * or why Wi-Fi Direct was not searched. Null when there is nothing to say.
     */
    private View miracastNote(List<Luch.Receiver> listed) {
        // the screens themselves are rows now (way "miracast", OtherTvs.direct): the note says what that way does
        boolean screens = false;
        for (Luch.Receiver r : listed) {
            if (!OtherTvs.isOther(r.id)) continue;
            for (Ways.Way w : Ways.forReceiver(r)) screens |= "miracast".equals(w.key);
        }
        String text = null;
        View.OnClickListener tap = null;
        if (screens) {
            text = getString(R.string.refresh_miracast_try);
        } else if (refreshHints.contains(Refresh.Start.NO_PERMISSION)) {
            text = getString(R.string.refresh_wfd_permission);
            String[] p = WfdScout.permissions();
            if (p.length > 0 && Build.VERSION.SDK_INT >= 23) tap = v -> requestPermissions(p, REQUEST_WFD);
        } else if (refreshHints.contains(Refresh.Start.WIFI_OFF)) {
            text = getString(R.string.refresh_wfd_wifi_off);
        } else if (refreshHints.contains(Refresh.Start.LOCATION_OFF)) {
            text = getString(R.string.refresh_wfd_location_off);
        }
        if (text == null) return null;
        LinearLayout note = new LinearLayout(this);
        note.setOrientation(LinearLayout.VERTICAL);
        note.setBackground(Ui.round(this, Ui.CARD, 20, 0));
        note.setPadding(dp(18), dp(14), dp(18), dp(14));
        TextView t = Ui.text(this, text, 14, Ui.MUTED, false);
        note.addView(t);
        if (tap != null) {
            note.setOnClickListener(tap);
            note.addView(Ui.button(this, getString(R.string.refresh_allow), false, tap), pill(10));
        }
        if (screens) {
            Intent cast = new Intent("android.settings.CAST_SETTINGS");
            if (Wfd.castSettingsUseful(systemWifiDisplay(), SettingsPages.there(this, cast))) {
                note.addView(Ui.button(this, getString(R.string.refresh_open_cast), false, R.drawable.ic_way_miracast,
                        v -> {
                            try {
                                startActivity(cast);
                            } catch (RuntimeException e) {
                                Log.w(LuchService.TAG, "refresh: no Cast settings (" + e + ")");
                            }
                        }), pill(10));
            }
        }
        return note;
    }

    /** The framework's config_enableWifiDisplay: whether the system's Cast has Miracast; null when it has no such flag. */
    private static Boolean systemWifiDisplay() {
        android.content.res.Resources sys = android.content.res.Resources.getSystem();
        int id = sys.getIdentifier("config_enableWifiDisplay", "bool", "android");
        if (id == 0) return null;
        try {
            return sys.getBoolean(id);
        } catch (android.content.res.Resources.NotFoundException e) {
            return null;
        }
    }

    /** The TVs page's line of each TV's volume and battery, by receiver id; filled anew with the page. */
    private final java.util.Map<String, TextView> levelViews = new java.util.HashMap<>();

    /** A TV's levels as known now, hidden while nothing is. */
    private void showLevels(String receiverId) {
        TextView v = levelViews.get(receiverId);
        if (v == null) return;
        String text = TvLevels.text(receiverId);
        // What the TV shows, from whom (PROTOCOL.md 4o), on its own line; a tap offers its controls.
        String show = TvLevels.showText(receiverId, Luch.id(this));
        if (!show.isEmpty()) text = text.isEmpty() ? show : text + "\n" + show;
        v.setText(text);
        v.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        boolean controls = !TvLevels.buttons(receiverId).isEmpty() || movable(receiverId) != null;
        v.setClickable(controls);
        v.setOnClickListener(controls ? x -> showControls(receiverId) : null);
    }

    /** The TV's show's controls (4o): each press goes on a connection of its own, off the main thread. */
    private void showControls(String receiverId) {
        Luch.Receiver to = null;
        for (Luch.Receiver r : Luch.receivers()) if (r.id.equals(receiverId)) to = r;
        java.util.List<TvShow.Button> buttons = TvLevels.buttons(receiverId);
        // "Move to ▸" last, when the show there is this phone's own (PROTOCOL.md 4p)
        boolean move = movable(receiverId) != null;
        if (to == null || (buttons.isEmpty() && !move)) return;
        String[] labels = new String[buttons.size() + (move ? 1 : 0)];
        for (int i = 0; i < buttons.size(); i++) labels[i] = buttons.get(i).label;
        if (move) labels[labels.length - 1] = getString(R.string.move_to);
        Luch.Receiver tv = to;
        new android.app.AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(getString(R.string.show_controls_title, tv.name))
                .setItems(labels, (d, i) -> {
                    if (i == buttons.size()) {
                        moveMenu(receiverId);
                        return;
                    }
                    new Thread(() -> {
                        String no = ShowControl.press(getApplicationContext(), tv, buttons.get(i));
                        if (no != null) {
                            runOnUiThread(() -> android.widget.Toast.makeText(this,
                                    getString(R.string.show_control_failed, no), android.widget.Toast.LENGTH_LONG).show());
                        }
                    }, "luch-show-control").start();
                })
                .show();
    }

    /** The kind of this phone's own show on a TV that "Move to" moves (4p): "media", "mirror", or null. */
    private static String movable(String receiverId) {
        String kind = CastService.movable(receiverId);
        return kind != null ? kind : Sender.movable(receiverId);
    }

    /**
     * "Move to ▸" (PROTOCOL.md 4p): the other TVs this phone's show on {@code onId} may go to, in the list's order, a
     * TV whose ways cannot take it greyed out with why (Handover.targets); a tap moves it there.
     */
    private boolean moveMenu(String onId) {
        String kind = movable(onId);
        if (kind == null) {
            Toast.makeText(this, R.string.move_nothing, Toast.LENGTH_SHORT).show();
            return false;
        }
        List<Luch.Receiver> list = ReceiverChoice.order(OtherTvs.listed(Luch.receivers()), null);
        List<Handover.Tv> tvs = new java.util.ArrayList<>();
        for (Luch.Receiver r : list) {
            List<String> ways = new java.util.ArrayList<>();
            for (Ways.Way w : Ways.forReceiver(r)) ways.add(w.key);
            tvs.add(new Handover.Tv(r.id, r.name, ways, TvLevels.modes(r.id)));
        }
        List<Handover.Item> items = Handover.targets(kind, onId, tvs, Sender.MIRROR_WAYS);
        if (items.isEmpty()) {
            Toast.makeText(this, R.string.move_none, Toast.LENGTH_SHORT).show();
            return false;
        }
        String[] labels = new String[items.size()];
        for (int i = 0; i < labels.length; i++) {
            // the reason in the person's language; Handover's English is the one parity holds
            Handover.Item it = items.get(i);
            labels[i] = it.enabled() ? it.label : it.label.substring(0, it.label.length() - it.reason.length())
                    + MoveWords.reason(this, it.reason);
        }
        android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<String>(this,
                android.R.layout.select_dialog_item, labels) {
            @Override
            public boolean areAllItemsEnabled() {
                return false;
            }

            @Override
            public boolean isEnabled(int position) {
                return items.get(position).enabled();
            }

            @Override
            public View getView(int position, View convert, ViewGroup parent) {
                View v = super.getView(position, convert, parent);
                v.setAlpha(isEnabled(position) ? 1f : 0.4f);
                return v;
            }
        };
        new android.app.AlertDialog.Builder(this, Compat.alertTheme())
                .setTitle(R.string.move_to_title)
                .setAdapter(adapter, (d, i) -> {
                    Handover.Item it = items.get(i);
                    if (!it.enabled()) return;
                    Luch.Receiver to = null;
                    for (Luch.Receiver r : list) if (r.id.equals(it.id)) to = r;
                    boolean started = to != null && ("media".equals(kind) ? CastService.move(this, to) : Sender.move(this, to));
                    if (!started) Toast.makeText(this, R.string.move_nothing, Toast.LENGTH_SHORT).show();
                })
                .show();
        return true;
    }

    /** One TV: its name and address, its photos (the gallery, on it), its screen button, and the way to it. */
    private View tvRow(Luch.Receiver r, CastService.Now n) {
        boolean showing = n != null && r.id.equals(n.receiverId);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(14), dp(12), dp(4));
        // Showing on it: the row's state (luch-parity spec/icons.json, row), else what kind of device it is.
        int icon = Icons.drawable(Icons.castRow(showing, n != null && n.showing, n != null && n.paused, r.name, r.model));
        row.addView(Ui.tile(this, icon, showing ? Ui.AMBER_CONTAINER : Ui.TILE, showing ? Ui.AMBER : Ui.TEXT, 48));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), 0, dp(8), 0);
        TextView nm = Ui.text(this, r.name, 17, Ui.TEXT, true);
        nm.setSingleLine(true);
        nm.setEllipsize(android.text.TextUtils.TruncateAt.END);
        col.addView(nm);
        // a screen found over Wi-Fi Direct has no address: the way says where it is
        String where = r.address.isEmpty() ? getString(R.string.miracast_direct_where) : r.address;
        col.addView(Ui.text(this, showing ? getString(R.string.tv_showing) : where, 14, showing ? Ui.AMBER : Ui.MUTED, false));
        TextView levels = Ui.text(this, "", 14, Ui.MUTED, false);
        levelViews.put(r.id, levels);
        col.addView(levels);
        showLevels(r.id);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        ImageButton photos = new ImageButton(this);
        photos.setImageResource(R.drawable.ic_gallery);
        photos.setColorFilter(Ui.TEXT);
        photos.setBackground(Ui.round(this, Ui.BUTTON_TONAL, 20, 0));
        photos.setContentDescription(getString(R.string.tv_photos, r.name));
        photos.setOnClickListener(v -> {
            getSharedPreferences("luch", MODE_PRIVATE).edit().putString("share_last", r.id).apply();
            showPage(PAGE_GALLERY);
        });
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(dp(44), dp(40));
        pp.rightMargin = dp(8);
        // Only where a way plays files: a TV's browser shows the screen and plays the sound, no photos. Any of its ways:
        // a show takes the one picked when it does that, else the best that does (Luch's screen beside its AirPlay).
        List<String> can = Ways.canAny(Ways.forReceiver(r));
        if (can.contains("media") || can.contains("photo")) row.addView(photos, pp);
        TextView go = Ui.text(this, getString(R.string.tv_show_screen), 14, receivingNow ? Ui.MUTED : Ui.ON_AMBER, true);
        go.setGravity(Gravity.CENTER);
        go.setBackground(Ui.round(this, receivingNow ? Ui.CARD_HIGH : Ui.AMBER, 20, 0));
        go.setPadding(dp(14), 0, dp(14), 0);
        go.setOnClickListener(v -> {
            if (receivingNow) Toast.makeText(this, R.string.busy_receiving, Toast.LENGTH_SHORT).show();
            else if (!getIntent().getBooleanExtra("demo", false)) startSend(r);
        });
        // A TV without Luch shows no screen from the phone: its videos and photos only
        if (can.contains("mirror")) row.addView(go, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
        // The way to it and Other ways… under the buttons, from below the name to the card's edge: a phone's row is
        // too narrow beside them for the way's name and its badges.
        LinearLayout tv = new LinearLayout(this);
        tv.setOrientation(LinearLayout.VERTICAL);
        tv.addView(row);
        LinearLayout ways = new LinearLayout(this);
        ways.setOrientation(LinearLayout.VERTICAL);
        ways.setPadding(dp(16 + 48 + 14), 0, dp(12), dp(14));
        addWays(tv, ways, r, null);
        tv.addView(ways);
        return tv;
    }

    /** The gallery's show going on: on which TV, what is up, Stop; a tap opens the gallery on it. */
    private View castCard(CastService.Now n) {
        LinearLayout card = new LinearLayout(this);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(Ui.round(this, Ui.AMBER_CONTAINER, 28, 0));
        card.setPadding(dp(16), dp(14), dp(12), dp(14));
        card.addView(Ui.tile(this, R.drawable.ic_cast, Ui.AMBER, Ui.ON_AMBER, 48));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), 0, dp(8), 0);
        col.addView(Ui.text(this, getString(R.string.cast_notification, n.tv), 17, Ui.TEXT, true));
        String what = n.status != null ? n.status : n.kind == SharePlan.Kind.MEDIA ? getString(R.string.tv_video)
                : n.kind == SharePlan.Kind.DOC ? getString(R.string.tv_doc) : getString(R.string.tv_photos_on);
        col.addView(Ui.text(this, what, 14, Ui.MUTED, false));
        card.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (CastService.movable(n.receiverId) != null) {
            // "Move to ▸" (PROTOCOL.md 4p): the video goes on on another TV
            Button moveTo = Ui.button(this, getString(R.string.move_to), false, R.drawable.ic_cast, v -> moveMenu(n.receiverId));
            moveTo.setTextSize(15);
            moveTo.setPadding(dp(14), 0, dp(16), 0);
            LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
            mp.rightMargin = dp(8);
            card.addView(moveTo, mp);
        }
        Button stop = Ui.button(this, getString(R.string.action_stop), true, R.drawable.ic_stop, v -> CastService.cancel());
        stop.setTextSize(15);
        stop.setPadding(dp(14), 0, dp(16), 0);
        card.addView(stop, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        card.setOnClickListener(v -> showPage(PAGE_GALLERY));
        if (n.kind != SharePlan.Kind.DOC || !n.showing) return card;
        // a document shared from another app: its pages turn here too, not only from the notification
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(card);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, 0);
        Button back = Ui.button(this, getString(R.string.cast_prev), false, R.drawable.ic_previous, v -> CastService.page(-1));
        back.setEnabled(n.canTurn(-1));
        TextView where = Ui.text(this, n.blanked ? getString(R.string.cast_blank) : n.pages > 0
                ? getString(R.string.cast_page_of, n.page + 1, n.pages) : getString(R.string.cast_page, n.page + 1),
                15, Ui.TEXT, true);
        where.setGravity(Gravity.CENTER);
        Button next = Ui.button(this, getString(R.string.cast_next), true, R.drawable.ic_next, v -> CastService.page(1));
        next.setEnabled(n.canTurn(1));
        row.addView(back, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)));
        row.addView(where, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(next, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)));
        box.addView(row);
        Button black = Ui.button(this, getString(n.blanked ? R.string.cast_unblank : R.string.cast_blank), false,
                R.drawable.ic_stop, v -> CastService.blank());
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        bp.topMargin = dp(8);
        box.addView(black, bp);
        return box;
    }

    /** Dark, light, or as the system says (Ui.light); the screen is made again in it. */
    private View lookRow() {
        String[] keys = {Ui.LOOK_SYSTEM, Ui.LOOK_DARK, Ui.LOOK_LIGHT};
        String[] names = {getString(R.string.look_system), getString(R.string.look_dark), getString(R.string.look_light)};
        String now = getSharedPreferences("luch", MODE_PRIVATE).getString(Ui.LOOK, Ui.LOOK_SYSTEM);
        int checked = 0;
        for (int i = 0; i < keys.length; i++) if (keys[i].equals(now)) checked = i;
        final int was = checked;
        return valueRow(getString(R.string.setting_look), names[checked], v -> new android.app.AlertDialog.Builder(this,
                Compat.alertTheme())
                .setTitle(R.string.setting_look)
                .setSingleChoiceItems(names, was, (d, which) -> {
                    d.dismiss();
                    if (which == was) return;
                    getSharedPreferences("luch", MODE_PRIVATE).edit().putString(Ui.LOOK, keys[which]).apply();
                    recreate();
                })
                .show());
    }

    private int dp(int v) {
        return Ui.dp(this, v);
    }
}
