// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The phone's photos and videos, to show on a TV in their own quality: a tap puts the original file on the TV (the
 * share machinery: ShareActivity reaches the TV, CastService serves the file and keeps the show), a swipe in the full
 * screen view turns the TV to the next one, the TV's remote turns the view here, and a video plays there with the
 * buttons here. A long press picks several to show together. Android does not tell an app which photo another app's
 * gallery has open, so following that gallery would mean showing the phone's screen.
 *
 * <p>One part of a screen, not a screen: the phone's home has it as its Gallery tab, GalleryActivity alone. The host
 * passes on its activity's calls ({@link #start}, {@link #stop}, results, Back) and puts {@link #overlay} over
 * everything, its own navigation too.
 */
final class GalleryPane implements CastService.Watcher {
    /** What the screen around the gallery does for it. */
    interface Host {
        /** The full screen view opened or closed: the host's own bars go and come back. */
        void fullScreen(boolean on);

        /** The gallery's own Back arrow (GalleryActivity alone; null: none, a tab has the system's Back only). */
        View.OnClickListener close();
    }

    static final int REQUEST_ACCESS = 81, REQUEST_PICK = 82;
    /** A swipe onto something the TV does not have yet sends it once the pages rest this long. */
    private static final long SEND_AFTER_MS = 300;
    /** The pseudo-album of what was picked and shown together. */
    private static final String PICKED = "\u0000picked";

    private final Activity a;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final Thumbs thumbs;
    private List<GalleryList.Item> all = Collections.emptyList(), items = Collections.emptyList(),
            picked = Collections.emptyList();
    private List<GalleryList.Album> albums = Collections.emptyList();
    private List<GalleryList.Row> rows = Collections.emptyList();
    private String album = "";
    private GalleryStore.Access access = GalleryStore.Access.NONE;
    private boolean loaded, started;
    private final GallerySelection selection = new GallerySelection();

    private final FrameLayout root;
    private final LinearLayout column;
    private LinearLayout body, header, nowBar;
    private ListView grid;
    private final Rows adapter = new Rows();
    private int cellPx, columns = 3;
    private TextView nowTitle, nowSub;
    private String lastUp;
    /** The TV's last move of the view the full screen view followed (CastService.Now.tvViews). */
    private int tvViews;

    private FrameLayout pagerLayer;
    private SwipePager pager;
    private LinearLayout pagerTop, pagerBottom, mediaRow;
    private TextView pagerName, pagerTv, time, slideButton;
    private Switch autoSwitch;
    private TextView rateChip, soundChip, subsChip;
    private ImageButton playButton;
    private SeekBar seek;
    private Button pagerAction;
    private boolean chromeShown = true, seeking;

    /** What was sent to the TV last, as positions in {@code shownList}. */
    private GalleryShow.Step shown;
    private List<GalleryList.Item> shownList;
    private final GalleryFollow follow = new GalleryFollow();
    private Runnable pendingSend;
    private String reopen;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            updateMedia();
            if (pagerOpen()) main.postDelayed(this, 500);
        }
    };
    private final Luch.Listener receiversChanged = () -> main.post(this::renderHeader);

    GalleryPane(Activity a, Host host) {
        this.a = a;
        this.host = host;
        thumbs = new Thumbs(a);
        root = new FrameLayout(a);
        root.setBackgroundColor(Ui.BG);
        column = new LinearLayout(a);
        column.setOrientation(LinearLayout.VERTICAL);
        header = new LinearLayout(a);
        column.addView(header);
        body = new LinearLayout(a);
        body.setOrientation(LinearLayout.VERTICAL);
        column.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        column.addView(nowBar());
        root.addView(column, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        pagerLayer();
        grid = new ListView(a);
        grid.setAdapter(adapter);
        grid.setDivider(null);
        grid.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        grid.setClipToPadding(false);
        grid.setPadding(0, 0, 0, dp(8));
        grid.setFastScrollEnabled(true);   // a library of thousands: a handle to drag through the years
        grid.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol) v.post(() -> fitColumns(r - l));   // not within the layout pass
        });
        fitColumns(a.getResources().getDisplayMetrics().widthPixels);   // until the list is laid out
        renderHeader();
    }

    /** The grid and its bars: the host puts it where its page goes. */
    View view() {
        return root;
    }

    /** The full screen view: the host puts it over everything it has. */
    View overlay() {
        return pagerLayer;
    }

    // ---- the host's calls ----

    /** What the bars and the camera's cutout take of each edge where the host put the pane (edge to edge, Ui.bars). */
    private final android.graphics.Rect safe = new android.graphics.Rect();

    /**
     * The pane laid out around {@code safe}: its bar of names below the status bar and clear of the cutout, the grid
     * scrolling under the navigation bar to its last row above it. Called by the host as the insets change.
     */
    void fit(android.graphics.Rect safe) {
        this.safe.set(safe);
        column.setPadding(safe.left, safe.top, safe.right, 0);
        fitBottom();
    }

    /** The bottom edge's part: below the show's bar when it is there, else below the grid's last row. */
    private void fitBottom() {
        boolean bar = nowBar.getVisibility() == View.VISIBLE;
        int end = dp(8) + (bar ? 0 : safe.bottom);
        if (grid.getPaddingBottom() != end) grid.setPadding(0, 0, 0, end);
        ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) nowBar.getLayoutParams();
        if (lp.bottomMargin == dp(12) + safe.bottom) return;
        lp.bottomMargin = dp(12) + safe.bottom;
        nowBar.setLayoutParams(lp);
    }

    void restore(Bundle state) {
        if (state == null) return;
        album = state.getString("gallery_album", "");
        if (PICKED.equals(album)) album = "";   // the pick is not kept
        reopen = state.getString("gallery_open");
    }

    void save(Bundle out) {
        out.putString("gallery_album", album);
        if (pagerOpen() && pager.position() < items.size()) out.putString("gallery_open", items.get(pager.position()).uri);
    }

    /** While it can be seen: the share screen and the pairing code come up over it, and it shows their progress. */
    void start() {
        if (started) return;
        started = true;
        CastService.watch(this);
        Luch.addListener(receiversChanged);
        load();
        changed();
    }

    void stop() {
        if (!started) return;
        started = false;
        CastService.unwatch(this);
        Luch.removeListener(receiversChanged);
    }

    void destroy() {
        stop();
        main.removeCallbacksAndMessages(null);
        loader.shutdownNow();
        thumbs.close();
    }

    /** Back: the full screen view closes, then the selection goes; false when there is nothing to undo here. */
    boolean back() {
        if (pagerOpen()) {
            closePager();
            return true;
        }
        if (selection.active()) {
            selection.clear();
            adapter.notifyDataSetChanged();
            renderHeader();
            return true;
        }
        return false;
    }

    boolean pagerOpen() {
        return pagerLayer.getVisibility() == View.VISIBLE;
    }

    void onRequestPermissionsResult(int request) {
        if (request == REQUEST_ACCESS) load();
    }

    void onActivityResult(int request, int result, Intent data) {
        if (request == REQUEST_PICK && result == Activity.RESULT_OK && data != null) {
            GalleryStore.picked(a, data);
            load();
        }
    }

    // ---- what there is ----

    /** Reads the list again (a permission given, a pick, coming back), off the main thread. */
    private void load() {
        Context app = a.getApplicationContext();
        loader.execute(() -> {
            GalleryStore.Access ac = GalleryStore.access(app);
            List<GalleryList.Item> list = ac != GalleryStore.Access.NONE ? GalleryStore.library(app) : GalleryStore.pickedItems(app);
            main.post(() -> {
                if (a.isFinishing()) return;
                access = ac;
                all = list;
                loaded = true;
                selection.keepIn(all);
                albums = ac == GalleryStore.Access.NONE ? Collections.emptyList() : GalleryList.albums(list);
                boolean known = album.isEmpty() || PICKED.equals(album);
                for (GalleryList.Album al : albums) known |= al.id.equals(album);
                if (!known) album = "";
                setItems(itemsOf(album));
                render();
                if (reopen != null) {
                    int p = GalleryList.find(items, reopen);
                    reopen = null;
                    if (p >= 0) open(p, false);
                }
            });
        });
    }

    private List<GalleryList.Item> itemsOf(String id) {
        if (PICKED.equals(id)) return picked;
        // out of the list of everything, not out of reach: their own album still has them
        if (id.isEmpty() && !screenshots()) return GalleryList.withoutScreenshots(all);
        return GalleryList.in(all, id);
    }

    private void setItems(List<GalleryList.Item> next) {
        if (GalleryList.sameFiles(items, next)) return;   // read again, unchanged: what is shown keeps its places
        // a send waiting for the pages to rest counted in the old list
        if (pendingSend != null) main.removeCallbacks(pendingSend);
        pendingSend = null;
        String open = pagerOpen() && pager.position() < items.size() ? items.get(pager.position()).uri : null;
        items = next;
        regroup();
        if (open != null) {
            if (items.isEmpty()) {
                closePager();
            } else {
                int p = GalleryList.find(items, open);   // the same file, where it is now
                pager.show(p >= 0 ? p : Math.min(pager.position(), items.size() - 1), false);
                chrome();
            }
        }
    }

    /** The grid's lines again: the list or the number of columns changed. */
    private void regroup() {
        rows = GalleryList.rows(items, columns, TimeZone.getDefault());
        adapter.notifyDataSetChanged();
    }

    // ---- the top ----

    /** The title (or what is picked), the TV things go to, and the picker's button where files are picked. */
    private void renderHeader() {
        header.removeAllViews();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(host.close() != null ? 8 : 20), dp(12), dp(12), dp(10));
        if (selection.active()) {
            header.addView(iconButton(R.drawable.ic_close, a.getString(R.string.rename_cancel), Ui.TEXT, v -> back()));
            TextView n = Ui.text(a, a.getString(R.string.gallery_selected_n, selection.size()), 20, Ui.TEXT, true);
            n.setPadding(dp(8), 0, 0, 0);
            header.addView(n, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            Button show = Ui.button(a, a.getString(R.string.share_label), true, R.drawable.ic_cast, v -> showPicked());
            show.setTextSize(15);
            show.setPadding(dp(16), 0, dp(18), 0);
            header.addView(show, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
            return;
        }
        if (host.close() != null) header.addView(iconButton(R.drawable.ic_back, a.getString(R.string.gallery_close), Ui.TEXT, host.close()));
        // a tab is called what the bar calls it; a screen of its own says what it holds
        TextView title = host.close() != null ? Ui.text(a, a.getString(R.string.gallery_title), 22, Ui.TEXT, true)
                : Ui.text(a, a.getString(R.string.nav_gallery), 30, Ui.TEXT, true);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(dp(host.close() != null ? 8 : 0), 0, dp(8), 0);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        boolean library = access != GalleryStore.Access.NONE;
        if (loaded && !library && !all.isEmpty()) {
            // where the picked files are listed: more of them, or others
            TextView pick = Ui.text(a, a.getString(R.string.gallery_pick_short), 15, Ui.AMBER, true);
            pick.setPadding(dp(12), dp(10), dp(12), dp(10));
            pick.setOnClickListener(v -> pick());
            header.addView(pick);
        }
        header.addView(tvChip());
    }

    /** The TV the next tap shows on: the one showing now, else the one used last, else the only one around. */
    private View tvChip() {
        CastService.Now n = CastService.now();
        Luch.Receiver r = target();
        String name = n != null ? n.tv : r != null ? r.name : a.getString(R.string.gallery_tv_none);
        LinearLayout chip = new LinearLayout(a);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setBackground(Ui.round(a, n != null ? Ui.AMBER_CONTAINER : Color.TRANSPARENT, 20, n != null ? 0 : Ui.OUTLINE));
        chip.setPadding(dp(12), 0, dp(8), 0);
        ImageView icon = new ImageView(a);
        icon.setImageResource(Icons.drawable(Icons.castRow(n != null, n != null && n.showing, n != null && n.paused,
                r != null ? r.name : null, r != null ? r.model : null)));
        icon.setColorFilter(n != null ? Ui.AMBER : Ui.MUTED);
        chip.addView(icon, new LinearLayout.LayoutParams(dp(20), dp(20)));
        TextView t = Ui.text(a, name, 14, n != null || r != null ? Ui.TEXT : Ui.MUTED, n != null);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setMaxWidth(dp(150));
        t.setPadding(dp(8), 0, dp(2), 0);
        chip.addView(t);
        ImageView more = new ImageView(a);
        more.setImageResource(R.drawable.ic_expand);
        more.setColorFilter(Ui.MUTED);
        chip.addView(more, new LinearLayout.LayoutParams(dp(20), dp(20)));
        chip.setContentDescription(a.getString(R.string.gallery_pick_tv) + ": " + name);
        chip.setOnClickListener(v -> pickTv());
        chip.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
        return chip;
    }

    /** The TV picked here (or used last for anything), if it is around; else the first one found. */
    private Luch.Receiver target() {
        List<Luch.Receiver> found = ReceiverChoice.order(OtherTvs.listedForFiles(Luch.receivers()), lastTv());
        return found.isEmpty() ? null : found.get(0);
    }

    private String lastTv() {
        return a.getSharedPreferences("luch", Context.MODE_PRIVATE).getString("share_last", null);
    }

    /** Which TV: the list of those around; a show going on moves to the one picked. */
    private void pickTv() {
        List<Luch.Receiver> found = ReceiverChoice.order(OtherTvs.listedForFiles(Luch.receivers()), lastTv());
        if (found.isEmpty()) {
            Toast.makeText(a, R.string.no_receivers, Toast.LENGTH_LONG).show();
            return;
        }
        CastService.Now n = CastService.now();
        String current = n != null ? n.receiverId : found.get(0).id;
        String[] names = new String[found.size()];
        int checked = 0;
        for (int i = 0; i < names.length; i++) {
            names[i] = found.get(i).name;
            if (found.get(i).id.equals(current)) checked = i;
        }
        new AlertDialog.Builder(a, Compat.alertTheme())
                .setTitle(R.string.gallery_pick_tv)
                .setSingleChoiceItems(names, checked, (d, which) -> {
                    d.dismiss();
                    Luch.Receiver to = found.get(which);
                    a.getSharedPreferences("luch", Context.MODE_PRIVATE).edit().putString("share_last", to.id).apply();
                    CastService.Now now = CastService.now();
                    if (now != null && !to.id.equals(now.receiverId)) {
                        // what is up moves to the other TV
                        int p = now.up == null ? -1 : GalleryList.find(items, now.up.toString());
                        if (p >= 0) cast(p, now.paused);
                        else CastService.cancel();
                    }
                    renderHeader();
                })
                .show();
    }

    // ---- the list ----

    /** The list, the albums, or what to do to see anything. */
    private void render() {
        body.removeAllViews();
        renderHeader();
        if (!loaded) return;
        boolean library = access != GalleryStore.Access.NONE;
        if (!library && all.isEmpty()) {
            body.addView(askCard());
            return;
        }
        if (access == GalleryStore.Access.SELECTED) body.addView(selectedBanner());
        if (albums.size() > 1 || !picked.isEmpty()) body.addView(albumChips());
        if (all.isEmpty()) {
            TextView none = Ui.text(a, a.getString(R.string.gallery_empty), 16, Ui.MUTED, false);
            none.setGravity(Gravity.CENTER);
            none.setPadding(dp(24), dp(48), dp(24), 0);
            body.addView(none);
            return;
        }
        if (grid.getParent() != null) ((ViewGroup) grid.getParent()).removeView(grid);
        body.addView(grid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        if (grid.getWidth() > 0) fitColumns(grid.getWidth());
    }

    /** No access yet: why it is asked for, and the two ways to give it (the play build has only the picker). */
    private View askCard() {
        LinearLayout card = Ui.card(a);
        card.addView(Ui.tile(a, R.drawable.ic_gallery, Ui.AMBER_CONTAINER, Ui.AMBER, 56));
        TextView t = Ui.text(a, a.getString(R.string.gallery_access_title), 20, Ui.TEXT, true);
        t.setPadding(0, dp(16), 0, dp(8));
        card.addView(t);
        card.addView(Ui.text(a, a.getString(GalleryStore.library() ? R.string.gallery_access_text : R.string.gallery_pick_text),
                15, Ui.MUTED, false));
        if (GalleryStore.library()) {
            boolean refused = refusedForGood();
            card.addView(Ui.button(a, a.getString(refused ? R.string.gallery_open_settings : R.string.gallery_allow), true,
                    v -> askAccess()), pill(20));
            card.addView(Ui.button(a, a.getString(R.string.gallery_pick), false, v -> pick()), pill(10));
        } else {
            card.addView(Ui.button(a, a.getString(R.string.gallery_pick), true, v -> pick()), pill(20));
        }
        LinearLayout wrap = new LinearLayout(a);
        wrap.setPadding(dp(16), dp(8), dp(16), 0);
        wrap.addView(card, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return wrap;
    }

    private View selectedBanner() {
        LinearLayout row = new LinearLayout(a);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(Ui.round(a, Ui.CARD, 16, 0));
        row.setPadding(dp(16), dp(10), dp(8), dp(10));
        row.addView(Ui.text(a, a.getString(R.string.gallery_selected), 14, Ui.MUTED, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView change = Ui.text(a, a.getString(R.string.gallery_change), 15, Ui.AMBER, true);
        change.setPadding(dp(12), dp(8), dp(12), dp(8));
        change.setOnClickListener(v -> askAccess());
        row.addView(change);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(12), 0, dp(12), dp(8));
        row.setLayoutParams(lp);
        return row;
    }

    private View albumChips() {
        HorizontalScrollView scroll = new HorizontalScrollView(a);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(a);
        row.setPadding(dp(12), 0, dp(12), dp(10));
        row.addView(chip(a.getString(R.string.gallery_all), itemsOf("").size(), ""));
        for (GalleryList.Album al : albums) {
            if (GalleryList.isScreenshots(al.name)) {
                row.addView(screenshotsSwitch());
                break;
            }
        }
        if (!picked.isEmpty()) row.addView(chip(a.getString(R.string.gallery_album_picked), picked.size(), PICKED));
        for (GalleryList.Album al : albums) row.addView(chip(al.name, al.count, al.id));
        scroll.addView(row);
        return scroll;
    }

    private boolean screenshots() {
        return a.getSharedPreferences("luch", Context.MODE_PRIVATE).getBoolean(GalleryList.SCREENSHOTS, true);
    }

    /** Beside "All", which it changes: off, the screenshots are left out of it. */
    private View screenshotsSwitch() {
        Switch sw = new Switch(a);
        Ui.skin(sw);
        sw.setText(R.string.gallery_screenshots);
        sw.setTextSize(15);
        sw.setTextColor(Ui.TEXT);
        sw.setSwitchPadding(dp(8));
        sw.setChecked(screenshots());
        sw.setOnCheckedChangeListener((b, on) -> {
            a.getSharedPreferences("luch", Context.MODE_PRIVATE).edit().putBoolean(GalleryList.SCREENSHOTS, on).apply();
            // once the switch has moved: the row it is in is made again
            main.post(() -> {
                setItems(itemsOf(album));
                render();
            });
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40));
        lp.setMargins(dp(4), 0, dp(12), 0);
        sw.setLayoutParams(lp);
        return sw;
    }

    private View chip(String name, int count, String id) {
        boolean on = id.equals(album);
        TextView t = Ui.text(a, name + "  " + count, 15, on ? Ui.TEXT : Ui.MUTED, on);
        t.setSingleLine(true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(16), 0, dp(16), 0);
        t.setBackground(on ? Ui.round(a, Ui.TILE, 12, 0) : Ui.round(a, Color.TRANSPARENT, 12, Ui.OUTLINE));
        t.setOnClickListener(v -> openAlbum(id));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40));
        lp.rightMargin = dp(8);
        t.setLayoutParams(lp);
        return t;
    }

    private void openAlbum(String id) {
        if (id.equals(album)) return;
        album = id;
        setItems(itemsOf(album));
        render();
        grid.setSelection(0);
    }

    /** About 110 dp a cell, three at least: four on a phone held upright, more on its side and on a tablet. */
    private void fitColumns(int width) {
        if (width <= 0) return;
        float dp = width / a.getResources().getDisplayMetrics().density;
        int cols = Math.max(3, Math.round(dp / 110f));
        int px = (width - gap() * (cols - 1)) / cols;
        if (cols == columns && px == cellPx) return;
        columns = cols;
        cellPx = px;
        regroup();
    }

    private int gap() {
        return dp(2);
    }

    // ---- access ----

    private void askAccess() {
        if (Build.VERSION.SDK_INT < 23) return;   // granted at install
        if (refusedForGood()) {
            try {
                a.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", a.getPackageName(), null)));
            } catch (ActivityNotFoundException ignored) {
                // no settings app
            }
            return;
        }
        a.getSharedPreferences("luch", Context.MODE_PRIVATE).edit().putBoolean("gallery_asked", true).apply();
        a.requestPermissions(GalleryStore.permissions(), REQUEST_ACCESS);
    }

    /** Refused with "don't ask again" (or twice, on 11+): Android shows no question any more, only its settings do. */
    private boolean refusedForGood() {
        if (Build.VERSION.SDK_INT < 23 || !a.getSharedPreferences("luch", Context.MODE_PRIVATE).getBoolean("gallery_asked", false)) {
            return false;
        }
        if (access != GalleryStore.Access.NONE) return false;
        return !a.shouldShowRequestPermissionRationale(GalleryStore.permissions()[0]);
    }

    private void pick() {
        try {
            a.startActivityForResult(GalleryStore.picker(a), REQUEST_PICK);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(a, R.string.gallery_no_picker, Toast.LENGTH_LONG).show();
        }
    }

    // ---- the grid ----

    /** The grid's lines: a day's heading, or a row of squares. */
    private final class Rows extends BaseAdapter {
        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public Object getItem(int i) {
            return rows.get(i);
        }

        @Override
        public long getItemId(int i) {
            return i;
        }

        @Override
        public int getViewTypeCount() {
            return 2;
        }

        @Override
        public int getItemViewType(int i) {
            return rows.get(i).header ? 0 : 1;
        }

        @Override
        public boolean isEnabled(int i) {
            return false;   // the squares take the taps, not the line
        }

        @Override
        public View getView(int i, View old, ViewGroup parent) {
            GalleryList.Row row = rows.get(i);
            if (row.header) {
                TextView t = old instanceof TextView ? (TextView) old : dayHeading();
                t.setText(dayName(row.day));
                return t;
            }
            LinearLayout line = old instanceof LinearLayout ? (LinearLayout) old : new LinearLayout(a);
            line.setPadding(0, 0, 0, gap());
            int px = Math.max(1, cellPx);
            for (int k = 0; k < columns; k++) {
                Cell c;
                if (k < line.getChildCount()) {
                    c = (Cell) line.getChildAt(k);
                } else {
                    c = new Cell(a);
                    line.addView(c);
                }
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(px, px);
                lp.rightMargin = k < columns - 1 ? gap() : 0;
                c.setLayoutParams(lp);
                int p = row.start + k;
                if (p >= row.end) {
                    c.setVisibility(View.INVISIBLE);
                    c.image.setTag(null);
                    continue;
                }
                c.setVisibility(View.VISIBLE);
                bind(c, p, px);
            }
            for (int k = line.getChildCount() - 1; k >= columns; k--) line.removeViewAt(k);
            return line;
        }
    }

    private TextView dayHeading() {
        TextView t = Ui.text(a, "", 15, Ui.TEXT, true);
        t.setPadding(dp(16), dp(18), dp(16), dp(10));
        return t;
    }

    /** "Today", "Yesterday", "Tue, 10 Mar", "10 Mar 2024". */
    private String dayName(long day) {
        long today = GalleryList.dayOf(System.currentTimeMillis(), java.util.Calendar.getInstance());
        if (day == today) return a.getString(R.string.gallery_today);
        if (day == GalleryList.dayOf(today - 12 * 3600_000L, java.util.Calendar.getInstance())) {
            return a.getString(R.string.gallery_yesterday);
        }
        int flags = DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_ABBREV_MONTH;
        java.util.Calendar c = java.util.Calendar.getInstance();
        int year = c.get(java.util.Calendar.YEAR);
        c.setTimeInMillis(day);
        flags |= c.get(java.util.Calendar.YEAR) == year ? DateUtils.FORMAT_SHOW_WEEKDAY | DateUtils.FORMAT_ABBREV_WEEKDAY
                : DateUtils.FORMAT_SHOW_YEAR;
        return DateUtils.formatDateTime(a, day, flags);
    }

    private void bind(Cell c, int p, int px) {
        GalleryList.Item it = items.get(p);
        thumbs.thumb(c.image, it, px);
        c.badge.setVisibility(it.video ? View.VISIBLE : View.GONE);
        if (it.video) c.badge.setText("▶ " + GalleryList.duration(it.durationMs));
        c.ring.setVisibility(it.uri.equals(lastUp) ? View.VISIBLE : View.GONE);
        boolean picking = selection.active(), on = picking && selection.has(it);
        c.mark(picking, on);
        c.setContentDescription(it.name);
        c.setOnClickListener(v -> {
            if (selection.active()) toggle(it);
            else open(p, true);
        });
        c.setOnLongClickListener(v -> {
            toggle(it);
            return true;
        });
    }

    private void toggle(GalleryList.Item it) {
        if (!selection.toggle(it)) {
            Toast.makeText(a, a.getString(R.string.gallery_selection_full, GalleryShow.MAX), Toast.LENGTH_SHORT).show();
            return;
        }
        adapter.notifyDataSetChanged();
        renderHeader();
    }

    /** What was picked, shown together: it becomes an album of its own, paged through here and on the TV. */
    private void showPicked() {
        picked = selection.in(all);
        selection.clear();
        album = PICKED;
        items = Collections.emptyList();   // never "the same files" as before: the pager moves onto the new list
        setItems(picked);
        render();
        if (!picked.isEmpty()) open(0, true);
    }

    /** A square of the grid: the thumbnail, a video's length, a ring round the one on the TV, a tick when picked. */
    private static final class Cell extends FrameLayout {
        final ImageView image;
        final TextView badge;
        final View ring;
        final ImageView tick;

        Cell(Context c) {
            super(c);
            image = new ImageView(c);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setBackgroundColor(Ui.CARD);
            addView(image, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            badge = Ui.text(c, "", 12, Color.WHITE, true);
            badge.setShadowLayer(4, 0, 1, Color.BLACK);
            badge.setPadding(0, 0, Ui.dp(c, 6), Ui.dp(c, 4));
            addView(badge, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END));
            ring = new View(c);
            android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
            g.setColor(0x33FFBA5F);
            g.setStroke(Ui.dp(c, 3), Ui.AMBER);
            ring.setBackground(g);
            addView(ring, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            tick = new ImageView(c);
            int p = Ui.dp(c, 3);
            tick.setPadding(p, p, p, p);
            LayoutParams tp = new LayoutParams(Ui.dp(c, 24), Ui.dp(c, 24), Gravity.TOP | Gravity.END);
            tp.setMargins(0, Ui.dp(c, 6), Ui.dp(c, 6), 0);
            addView(tick, tp);
        }

        /** While picking: a hollow circle, or a filled tick and the picture drawn in a little. */
        void mark(boolean picking, boolean on) {
            tick.setVisibility(picking ? VISIBLE : GONE);
            if (picking) {
                android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
                d.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                d.setColor(on ? Ui.AMBER : 0x55000000);
                d.setStroke(Ui.dp(getContext(), 2), on ? Ui.AMBER : Color.WHITE);
                tick.setBackground(d);
                tick.setImageResource(on ? R.drawable.ic_check : 0);
                tick.setColorFilter(Ui.ON_AMBER);
            }
            float s = on ? 0.84f : 1f;
            image.setScaleX(s);
            image.setScaleY(s);
        }
    }

    // ---- the show on the TV ----

    private View nowBar() {
        nowBar = new LinearLayout(a);
        nowBar.setGravity(Gravity.CENTER_VERTICAL);
        nowBar.setBackground(Ui.round(a, Ui.CARD_HIGH, 24, 0));
        nowBar.setPadding(dp(16), dp(10), dp(10), dp(10));
        View dot = new View(a);
        dot.setBackground(Ui.round(a, Ui.AMBER, 6, 0));
        nowBar.addView(dot, new LinearLayout.LayoutParams(dp(12), dp(12)));
        LinearLayout words = new LinearLayout(a);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPadding(dp(14), 0, dp(8), 0);
        nowTitle = Ui.text(a, "", 16, Ui.TEXT, true);
        nowTitle.setSingleLine(true);
        nowTitle.setEllipsize(TextUtils.TruncateAt.END);
        nowSub = Ui.text(a, "", 14, Ui.MUTED, false);
        nowSub.setSingleLine(true);
        nowSub.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        words.addView(nowTitle);
        words.addView(nowSub);
        nowBar.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button stop = Ui.button(a, a.getString(R.string.action_stop), true, R.drawable.ic_stop, v -> CastService.cancel());
        stop.setPadding(dp(16), 0, dp(18), 0);
        nowBar.addView(stop, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        nowBar.setOnClickListener(v -> {
            CastService.Now n = CastService.now();
            int p = n == null || n.up == null ? -1 : GalleryList.find(items, n.up.toString());
            if (p >= 0) open(p, false);
        });
        nowBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(12), dp(4), dp(12), dp(12));
        nowBar.setLayoutParams(lp);
        return nowBar;
    }

    /** CastService.Watcher: the show began, turned, played or ended. */
    @Override
    public void changed() {
        CastService.Now n = CastService.now();
        String up = n == null || n.up == null ? null : n.up.toString();
        if (!TextUtils.equals(up, lastUp)) {
            lastUp = up;
            adapter.notifyDataSetChanged();
        }
        nowBar.setVisibility(n == null ? View.GONE : View.VISIBLE);
        fitBottom();
        if (n != null) {
            nowTitle.setText(a.getString(R.string.cast_notification, n.tv));
            nowSub.setText(subtitle(n));
        }
        // the TV's remote (or the slideshow) turned: the phone follows, once for each of its turns
        if (n != null && pagerOpen()) {
            int p = follow.follow(n.tvTurns, GalleryList.find(items, up), pager.position(), pager.dragging());
            if (p >= 0) {
                pager.show(p, false);
                if (shown != null && shownList == items && shown.indexOf(p) >= 0) shown = moved(shown, shown.indexOf(p));
            }
            // the remote zoomed or looked around: the phone shows the same part
            ZoomImage z = zoomShown();
            if (n.tvViews != tvViews && z != null && up != null && up.equals(items.get(pager.position()).uri)) {
                z.set(n.view);
            }
        }
        if (n != null) tvViews = n.tvViews;
        renderHeader();
        chrome();
    }

    private String subtitle(CastService.Now n) {
        if (n.status != null) return n.status;
        if (!n.showing) return a.getString(R.string.cast_connecting, n.tv);
        if (n.loading) return a.getString(R.string.gallery_loading);
        int p = n.up == null ? -1 : GalleryList.find(all, n.up.toString());
        String name = p >= 0 ? all.get(p).name : "";
        if (n.kind == SharePlan.Kind.MEDIA && n.paused) return name + " · " + a.getString(R.string.media_paused);
        if (n.slideshow) return name + " · " + a.getString(R.string.gallery_slideshow);
        return name;
    }

    /** A tap: the full screen view at {@code position}, and ({@code cast}) that file on the TV. */
    private void open(int position, boolean cast) {
        if (position < 0 || position >= items.size()) return;
        boolean was = pagerOpen();
        pagerLayer.setVisibility(View.VISIBLE);
        pagerLayer.requestApplyInsets();   // its bars clear of the status bar from the first frame
        pager.show(position, false);
        chromeShown = true;
        if (!was) {
            CastService.Now n = CastService.now();
            follow.reset(n == null ? 0 : n.tvTurns);
            main.removeCallbacks(tick);
            main.post(tick);
            host.fullScreen(true);
        }
        if (cast) cast(position, false);
        chrome();
    }

    private void closePager() {
        if (!pagerOpen()) return;
        pagerLayer.setVisibility(View.GONE);
        main.removeCallbacks(tick);
        host.fullScreen(false);
        int p = pager.position();
        int r = GalleryList.rowOf(rows, p);
        if (r >= 0) grid.setSelection(Math.max(0, r - 1));
    }

    /**
     * Puts {@code items[position]} on the TV: over the show going on when there is one on the TV picked, else
     * through the share screen, which reaches the TV, pairs, and wakes it as for any share.
     */
    private void cast(int position, boolean paused) {
        send(items, GalleryShow.at(items, position), paused);
    }

    /** Sends {@code step}, whose positions are in {@code list}. */
    private void send(List<GalleryList.Item> list, GalleryShow.Step step, boolean paused) {
        List<Uri> uris = new ArrayList<>();
        List<SharePlan.Shared> shared = new ArrayList<>();
        for (int p : step.positions) {
            GalleryList.Item it = list.get(p);
            uris.add(Uri.parse(it.uri));
            shared.add(new SharePlan.Shared(it.mime, it.name));
        }
        shown = step;
        shownList = list;
        CastService.Now n = CastService.now();
        String to = lastTv();
        if (n != null && (to == null || to.equals(n.receiverId)) && CastService.replace(uris, shared, step.index, paused)) {
            return;
        }
        Intent share = CastService.share(a, uris, shared, step.index, paused);
        if (to != null) share.putExtra(CastService.EXTRA_TO, to);
        a.startActivity(share);
    }

    private boolean autoplay() {
        return a.getSharedPreferences("luch", Context.MODE_PRIVATE).getBoolean(GalleryShow.AUTOPLAY, false);
    }

    /** The pages came to rest on {@code position}: the TV turns there too, while something is shown. */
    private void settled(int position) {
        chrome();
        if (pendingSend != null) main.removeCallbacks(pendingSend);
        pendingSend = null;
        if (CastService.now() == null || position >= items.size()) return;
        GalleryShow.Turn t = GalleryShow.turn(shownList == items ? shown : null, items, position);
        if (t.index >= 0) {
            CastService.turn(t.index);
            shown = moved(shown, t.index);
        } else if (t.send != null) {
            // a video paged onto starts, or waits for Play on the TV (the person's choice); a photo out of the TV's
            // list comes with a new list
            GalleryShow.Step step = t.send;
            List<GalleryList.Item> list = items;   // the step's positions are in this one (setItems drops it)
            pendingSend = () -> {
                pendingSend = null;
                if (items == list && CastService.now() != null) send(list, step, GalleryShow.waits(step, autoplay()));
            };
            main.postDelayed(pendingSend, SEND_AFTER_MS);
        }
    }

    private static GalleryShow.Step moved(GalleryShow.Step s, int index) {
        return new GalleryShow.Step(s.video, new ArrayList<>(s.positions), index);
    }

    // ---- the full screen view ----

    private void pagerLayer() {
        pagerLayer = new FrameLayout(a);
        pagerLayer.setBackgroundColor(Color.BLACK);
        pagerLayer.setClickable(true);
        pager = new SwipePager(a);
        pager.setPages(new SwipePager.Pages() {
            @Override
            public int count() {
                return items.size();
            }

            @Override
            public View make(Context c) {
                FrameLayout page = new FrameLayout(c);
                ZoomImage.Base img = new ZoomImage.Base(c);
                page.addView(img, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                ImageView sharp = new ImageView(c);
                page.addView(sharp, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                page.setTag(new ZoomImage(img, sharp));
                ImageView play = new ImageView(c);
                play.setImageResource(R.drawable.ic_play);
                play.setColorFilter(Color.WHITE);
                play.setBackground(Ui.round(c, 0x88000000, 36, 0));
                int pad = Ui.dp(c, 16);
                play.setPadding(pad, pad, pad, pad);
                page.addView(play, new FrameLayout.LayoutParams(Ui.dp(c, 72), Ui.dp(c, 72), Gravity.CENTER));
                return page;
            }

            @Override
            public void bind(View page, int position) {
                FrameLayout f = (FrameLayout) page;
                GalleryList.Item it = items.get(position);
                // not laid out yet (just opened): the screen's size, which it is about to be
                android.util.DisplayMetrics dm = a.getResources().getDisplayMetrics();
                int w = pager.getWidth() > 0 ? pager.getWidth() : dm.widthPixels;
                int h = pager.getHeight() > 0 ? pager.getHeight() : dm.heightPixels;
                ((ZoomImage) f.getTag()).picture(it.video ? null : original(it));
                thumbs.full((ImageView) f.getChildAt(0), it, w, h, Math.max(1, cellPx));
                f.getChildAt(2).setVisibility(it.video ? View.VISIBLE : View.GONE);
            }
        }, new SwipePager.Listener() {
            @Override
            public void settled(int position) {
                GalleryPane.this.settled(position);
            }

            @Override
            public void tapped() {
                chromeShown = !chromeShown;
                chrome();
            }
        });
        pager.setZoomer(zoomer());
        pagerLayer.addView(pager, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        pagerTop = new LinearLayout(a);
        pagerTop.setGravity(Gravity.CENTER_VERTICAL);
        pagerTop.setBackground(new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xCC000000, 0x00000000}));
        pagerTop.setPadding(dp(8), dp(8), dp(12), dp(24));
        pagerTop.addView(iconButton(R.drawable.ic_back, a.getString(R.string.gallery_close), Color.WHITE, v -> closePager()));
        pagerName = Ui.text(a, "", 16, Color.WHITE, false);
        pagerName.setSingleLine(true);
        pagerName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        pagerName.setPadding(dp(8), 0, dp(8), 0);
        pagerTop.addView(pagerName, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        pagerTv = Ui.text(a, "", 14, Ui.ON_AMBER, true);
        pagerTv.setSingleLine(true);
        pagerTv.setEllipsize(TextUtils.TruncateAt.END);
        pagerTv.setMaxWidth(dp(200));
        pagerTv.setBackground(Ui.round(a, Ui.AMBER, 16, 0));
        pagerTv.setPadding(dp(12), dp(6), dp(12), dp(6));
        pagerTv.setOnClickListener(v -> CastService.cancel());
        pagerTop.addView(pagerTv);
        pagerLayer.addView(pagerTop, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        pagerBottom = new LinearLayout(a);
        pagerBottom.setOrientation(LinearLayout.VERTICAL);
        pagerBottom.setGravity(Gravity.CENTER_HORIZONTAL);
        pagerBottom.setBackground(new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP, new int[]{0xDD000000, 0x00000000}));
        pagerBottom.setPadding(dp(16), dp(28), dp(16), dp(16));
        pagerBottom.addView(mediaControls(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout row = new LinearLayout(a);
        row.setGravity(Gravity.CENTER_VERTICAL);
        autoSwitch = new Switch(a);
        Ui.skin(autoSwitch);
        autoSwitch.setText(R.string.gallery_autoplay);
        autoSwitch.setTextSize(15);
        autoSwitch.setTextColor(Color.WHITE);
        autoSwitch.setSwitchPadding(dp(8));
        autoSwitch.setChecked(autoplay());
        autoSwitch.setOnCheckedChangeListener((b, on) -> a.getSharedPreferences("luch", Context.MODE_PRIVATE).edit()
                .putBoolean(GalleryShow.AUTOPLAY, on).apply());
        row.addView(autoSwitch);
        row.addView(new View(a), new LinearLayout.LayoutParams(0, 1, 1));
        slideButton = pill(R.drawable.ic_slideshow, a.getString(R.string.gallery_slideshow), v -> {
            CastService.Now n = CastService.now();
            if (n != null) CastService.slideshow(!n.slideshow);
        });
        row.addView(slideButton);
        pagerBottom.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        pagerAction = Ui.button(a, a.getString(R.string.share_label), true, R.drawable.ic_cast, v -> {
            int p = pager.position();
            if (p < items.size()) cast(p, false);
        });
        pagerBottom.addView(pagerAction, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(52)));
        pagerLayer.addView(pagerBottom, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        pagerLayer.setVisibility(View.GONE);
        safeZone();
    }

    /**
     * The full screen view lies over the whole window, the status bar, the camera's cutout and the gesture bar
     * included (Android 15 lays every window out under them): the picture goes under them, the bar on top and the
     * keys below keep clear of them, each by what its edge loses.
     */
    private void safeZone() {
        int topL = dp(8), topT = dp(8), topR = dp(12), topB = dp(24);
        int botL = dp(16), botT = dp(28), botR = dp(16), botB = dp(16);
        pagerLayer.setOnApplyWindowInsetsListener((v, in) -> {
            android.graphics.Rect e = edges(in);
            pagerTop.setPadding(topL + e.left, topT + e.top, topR + e.right, topB);
            pagerBottom.setPadding(botL + e.left, botT, botR + e.right, botB + e.bottom);
            return in;
        });
    }

    /** What the system bars and the cutout take of each edge, shown or not: the bars come back with a swipe. */
    @SuppressWarnings("deprecation")   // the window's own insets before Android 11
    private static android.graphics.Rect edges(android.view.WindowInsets in) {
        android.graphics.Rect r = new android.graphics.Rect();
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            android.graphics.Insets i = in.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars()
                    | android.view.WindowInsets.Type.displayCutout());
            r.set(i.left, i.top, i.right, i.bottom);
        } else {
            r.set(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(), in.getSystemWindowInsetRight(),
                    in.getSystemWindowInsetBottom());
        }
        return r;
    }

    /** The photo's file, for the zoom to decode the part seen from. */
    private ZoomImage.Original original(GalleryList.Item it) {
        Uri u = Uri.parse(it.uri);
        return new ZoomImage.Original() {
            @Override
            public java.io.InputStream open() throws java.io.IOException {
                java.io.InputStream in = a.getContentResolver().openInputStream(u);
                if (in == null) throw new java.io.IOException("gone");
                return in;
            }

            @Override
            public int rotation() {
                return it.orientation != 0 ? it.orientation : Thumbs.exif(a.getContentResolver(), u);
            }
        };
    }

    /** The zoom of the photo shown, null on a video's page. */
    private ZoomImage zoomShown() {
        int p = pager.position();
        if (p >= items.size() || items.get(p).video) return null;
        return (ZoomImage) pager.current().getTag();
    }

    /**
     * Two fingers zoom into the photo shown, one drags it about once zoomed, a double tap goes in twice as far or
     * back to the whole; while the TV shows this photo it looks at the same part.
     */
    private SwipePager.Zoomer zoomer() {
        final boolean[] pinched = new boolean[1];
        android.view.ScaleGestureDetector pinch = new android.view.ScaleGestureDetector(a,
                new android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(android.view.ScaleGestureDetector d) {
                        ZoomImage z = zoomShown();
                        int[] size = z == null ? null : z.size();
                        if (size == null || size[0] <= 0) return false;
                        look(z, z.view().zoomAt(d.getScaleFactor(), d.getFocusX(), d.getFocusY(), size[0], size[1],
                                pager.getWidth(), pager.getHeight()));
                        return true;
                    }
                });
        GestureDetector drag = new GestureDetector(a, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                ZoomImage z = zoomShown();
                int[] size = z == null ? null : z.size();
                if (size == null || size[0] <= 0 || z.view().fitted() || pinched[0]) return false;
                look(z, z.view().by(dx, dy, size[0], size[1], pager.getWidth(), pager.getHeight()));
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                ZoomImage z = zoomShown();
                if (z == null || z.view().fitted()) return false;   // the pager's own tap shows the buttons
                chromeShown = !chromeShown;
                chrome();
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                ZoomImage z = zoomShown();
                int[] size = z == null ? null : z.size();
                if (size == null || size[0] <= 0) return false;
                look(z, z.view().fitted() ? PhotoView.FIT.zoomAt(2, e.getX(), e.getY(), size[0], size[1],
                        pager.getWidth(), pager.getHeight()) : PhotoView.FIT);
                return true;
            }
        });
        return e -> {
            ZoomImage z = zoomShown();
            if (z == null) return false;
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) pinched[0] = false;
            pinch.onTouchEvent(e);
            drag.onTouchEvent(e);
            if (e.getPointerCount() > 1 || pinch.isInProgress()) pinched[0] = true;
            return pinched[0] || !z.view().fitted();
        };
    }

    /** The photo shown looked at as {@code v}, and the TV with it when it shows this photo. */
    private void look(ZoomImage z, PhotoView v) {
        PhotoView now = z.set(v);
        CastService.Now n = CastService.now();
        int p = pager.position();
        if (n != null && n.kind == SharePlan.Kind.PHOTOS && n.up != null && p < items.size()
                && n.up.toString().equals(items.get(p).uri)) {
            CastService.view(now);
        }
    }

    /** A video's buttons: the seek bar and its time, back 10 s, play, forward 10 s, then speed, sound, subtitles. */
    private View mediaControls() {
        mediaRow = new LinearLayout(a);
        mediaRow.setOrientation(LinearLayout.VERTICAL);
        LinearLayout seekRow = new LinearLayout(a);
        seekRow.setGravity(Gravity.CENTER_VERTICAL);
        seek = new SeekBar(a);
        seek.setMax(1000);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                CastService.Now n = CastService.now();
                if (user && n != null && n.dur > 0) time.setText(times(p / 1000.0 * n.dur, n.dur));
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
                seeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                seeking = false;
                CastService.Now n = CastService.now();
                if (n != null && n.dur > 0) CastService.media("seek", s.getProgress() / 1000.0 * n.dur);
            }
        });
        seekRow.addView(seek, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        time = Ui.text(a, "", 13, Color.WHITE, false);
        seekRow.addView(time);
        mediaRow.addView(seekRow);
        LinearLayout buttons = new LinearLayout(a);
        buttons.setGravity(Gravity.CENTER);
        buttons.addView(iconButton(R.drawable.ic_rewind, a.getString(R.string.gallery_back10), Color.WHITE,
                v -> CastService.media("skip", -10)));
        playButton = iconButton(R.drawable.ic_pause, a.getString(R.string.cast_pause), Ui.ON_AMBER,
                v -> CastService.media("toggle", 0));
        playButton.setBackground(Ui.round(a, Ui.AMBER, 28, 0));
        LinearLayout.LayoutParams big = new LinearLayout.LayoutParams(dp(64), dp(64));
        big.setMargins(dp(28), 0, dp(28), 0);
        buttons.addView(playButton, big);
        buttons.addView(iconButton(R.drawable.ic_forward, a.getString(R.string.gallery_fwd10), Color.WHITE,
                v -> CastService.media("skip", 10)));
        mediaRow.addView(buttons, Ui.below(a, 4));
        LinearLayout extras = new LinearLayout(a);
        extras.setGravity(Gravity.CENTER);
        rateChip = pill(R.drawable.ic_speed, "1×", v -> chooseRate());
        soundChip = pill(R.drawable.ic_audio, a.getString(R.string.gallery_sound), v -> chooseTrack(false));
        subsChip = pill(R.drawable.ic_subtitles, a.getString(R.string.gallery_subtitles), v -> chooseTrack(true));
        extras.addView(rateChip);
        extras.addView(soundChip);
        extras.addView(subsChip);
        mediaRow.addView(extras, Ui.below(a, 12));
        return mediaRow;
    }

    /** A small round-ended button over the picture: an icon and a word. */
    private TextView pill(int icon, String label, View.OnClickListener click) {
        TextView t = Ui.text(a, label, 14, Color.WHITE, true);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setBackground(Ui.round(a, 0x33FFFFFF, 18, 0));
        t.setPadding(dp(12), dp(8), dp(14), dp(8));
        android.graphics.drawable.Drawable d = a.getResources().getDrawable(icon).mutate();
        d.setColorFilter(Color.WHITE, android.graphics.PorterDuff.Mode.SRC_IN);
        d.setBounds(0, 0, dp(18), dp(18));
        t.setCompoundDrawables(d, null, null, null);
        t.setCompoundDrawablePadding(dp(6));
        t.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(4), 0, dp(4), 0);
        t.setLayoutParams(lp);
        return t;
    }

    private void chooseRate() {
        CastService.Now n = CastService.now();
        if (n == null) return;
        String[] names = new String[MediaTracks.RATES.length];
        for (int i = 0; i < names.length; i++) names[i] = MediaTracks.rateLabel(MediaTracks.RATES[i]);
        new AlertDialog.Builder(a, Compat.alertTheme())
                .setTitle(R.string.gallery_speed)
                .setSingleChoiceItems(names, MediaTracks.rateIndex(n.rate), (d, which) -> {
                    d.dismiss();
                    CastService.media("rate", MediaTracks.RATES[which]);
                })
                .show();
    }

    /** The video's sound tracks, or its subtitles with "Off" first. */
    private void chooseTrack(boolean subs) {
        CastService.Now n = CastService.now();
        if (n == null) return;
        List<MediaTracks.Track> list = subs ? n.tracks.subs : n.tracks.audio;
        int extra = subs ? 1 : 0;
        String[] names = new String[list.size() + extra];
        if (subs) names[0] = a.getString(R.string.gallery_subs_off);
        for (int i = 0; i < list.size(); i++) names[i + extra] = list.get(i).name(i);
        int checked = MediaTracks.indexOf(list, subs ? n.tracks.subId : n.tracks.audioId) + extra;
        new AlertDialog.Builder(a, Compat.alertTheme())
                .setTitle(subs ? R.string.gallery_subtitles : R.string.gallery_sound)
                .setSingleChoiceItems(names, Math.max(subs ? 0 : -1, checked), (d, which) -> {
                    d.dismiss();
                    String id = which < extra ? null : list.get(which - extra).id;
                    CastService.track(subs ? "sub" : "audio", id);
                })
                .show();
    }

    /** What is over the full screen picture: its name, the TV it is on, a video's buttons, the slideshow, or "Show on TV". */
    private void chrome() {
        if (!pagerOpen()) return;
        int p = pager.position();
        GalleryList.Item it = p < items.size() ? items.get(p) : null;
        CastService.Now n = CastService.now();
        pagerTop.setVisibility(chromeShown ? View.VISIBLE : View.GONE);
        pagerName.setText(it == null ? "" : it.name);
        pagerTv.setVisibility(n != null ? View.VISIBLE : View.GONE);
        if (n != null) pagerTv.setText(a.getString(R.string.gallery_on_tv, n.tv) + "  ✕");
        boolean onTv = it != null && n != null && n.up != null && it.uri.equals(n.up.toString());
        boolean controls = onTv && it.video && n.kind == SharePlan.Kind.MEDIA;
        boolean photos = onTv && !it.video && n.kind == SharePlan.Kind.PHOTOS && n.showing;
        boolean action = it != null && (n == null || it.video && !onTv);
        mediaRow.setVisibility(controls ? View.VISIBLE : View.GONE);
        // the page's own Play is for a video not on the TV: there the buttons below are the ones
        ((FrameLayout) pager.current()).getChildAt(2).setVisibility(it != null && it.video && !controls ? View.VISIBLE : View.GONE);
        slideButton.setVisibility(photos ? View.VISIBLE : View.GONE);
        autoSwitch.setVisibility(n != null ? View.VISIBLE : View.GONE);
        if (photos) {
            slideButton.setText(n.slideshow ? R.string.gallery_slideshow_stop : R.string.gallery_slideshow);
            slideButton.setBackground(Ui.round(a, n.slideshow ? Ui.AMBER : 0x33FFFFFF, 18, 0));
            slideButton.setTextColor(n.slideshow ? Ui.ON_AMBER : Color.WHITE);
            slideButton.getCompoundDrawables()[0].setColorFilter(n.slideshow ? Ui.ON_AMBER : Color.WHITE,
                    android.graphics.PorterDuff.Mode.SRC_IN);
        }
        pagerAction.setVisibility(action && !controls ? View.VISIBLE : View.GONE);
        if (action) pagerAction.setText(n == null ? R.string.share_label : R.string.gallery_play_on_tv);
        pagerBottom.setVisibility(chromeShown && (n != null || action) ? View.VISIBLE : View.GONE);
        updateMedia();
    }

    private void updateMedia() {
        if (mediaRow.getVisibility() != View.VISIBLE) return;
        CastService.Now n = CastService.now();
        if (n == null) return;
        boolean playing = !n.paused;
        playButton.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        playButton.setContentDescription(a.getString(playing ? R.string.cast_pause : R.string.cast_play));
        rateChip.setText(MediaTracks.rateLabel(n.rate));
        soundChip.setVisibility(n.tracks.audio.size() > 1 ? View.VISIBLE : View.GONE);
        subsChip.setVisibility(n.tracks.subs.isEmpty() ? View.GONE : View.VISIBLE);
        if (seeking) return;
        double pos = n.position();
        seek.setEnabled(n.dur > 0);
        seek.setProgress(n.dur > 0 ? (int) Math.round(pos / n.dur * 1000) : 0);
        time.setText(times(pos, n.dur));
    }

    private static String times(double pos, double dur) {
        String p = GalleryList.duration((long) (pos * 1000));
        return dur > 0 ? p + " / " + GalleryList.duration((long) (dur * 1000)) : p;
    }

    // ---- helpers ----

    private ImageButton iconButton(int icon, String what, int ink, View.OnClickListener click) {
        ImageButton b = new ImageButton(a);
        b.setImageResource(icon);
        b.setColorFilter(ink);
        b.setBackground(Ui.round(a, Color.TRANSPARENT, 24, 0));
        b.setContentDescription(what);
        b.setOnClickListener(click);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        return b;
    }

    private LinearLayout.LayoutParams pill(int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        p.topMargin = dp(topDp);
        return p;
    }

    private int dp(int v) {
        return Ui.dp(a, v);
    }
}
