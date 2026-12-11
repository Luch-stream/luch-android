// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

/**
 * The gallery on a screen of its own (GalleryPane), with a Back arrow: opened from elsewhere than the phone's home,
 * whose Gallery tab is the same gallery, and by the tests.
 */
public class GalleryActivity extends Activity implements GalleryPane.Host {
    private GalleryPane pane;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(Lang.wrap(base));
    }

    @Override
    protected void onCreate(Bundle state) {
        Ui.theme(this, false);
        setTheme(Ui.windowTheme());
        super.onCreate(state);
        Ui.bars(this, Ui.BG);
        pane = new GalleryPane(this, this);
        pane.restore(state);
        FrameLayout root = new FrameLayout(this);
        root.addView(pane.view(), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(pane.overlay(), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        // from edge to edge (Ui.bars): the grid under the bars, its names and keys clear of them and of the cutout
        root.setOnApplyWindowInsetsListener((v, in) -> {
            pane.fit(Ui.safe(in, false));
            return in;
        });
        Ui.protect(root, 1, Ui.BG, true);   // under the full screen view, over the grid
        if (Build.VERSION.SDK_INT >= 33) {
            // Android 13+ calls no onBackPressed for this app: the full screen view and the selection still close first
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, () -> {
                        if (!pane.back()) finish();
                    });
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        pane.save(out);
    }

    @Override
    protected void onStart() {
        super.onStart();
        OtherDiscovery.hold(this);   // TVs without Luch in the TV chip's list
        pane.start();
    }

    @Override
    protected void onStop() {
        pane.stop();
        OtherDiscovery.release();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        pane.destroy();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        pane.onRequestPermissionsResult(request);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        pane.onActivityResult(request, result, data);
    }

    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override
    public void onBackPressed() {
        if (!pane.back()) super.onBackPressed();
    }

    // ---- GalleryPane.Host ----

    @Override
    public void fullScreen(boolean on) {
        Ui.bars(this, on ? Color.BLACK : Ui.BG);
    }

    @Override
    public View.OnClickListener close() {
        return v -> finish();
    }
}
