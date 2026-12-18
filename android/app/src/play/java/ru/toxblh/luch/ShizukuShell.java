// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;

import java.io.IOException;

/**
 * Google Play's build has no shell access (docs/calls.md): no Shizuku client, no provider for it, no service that
 * runs as the shell. The experimental voice through Luch is not offered there ({@link #BUILT}); the other builds
 * have the real one (src/shell).
 */
final class ShizukuShell implements ShellSteps.Shell {
    static final boolean BUILT = false;
    static final String PACKAGE = "moe.shizuku.privileged.api";
    volatile ShellSteps steps;
    volatile Runnable changed = () -> { };

    ShizukuShell(Context context) {
    }

    @Override
    public int sdk() {
        return 0;   // as on an Android too old for it: nothing to set up
    }

    @Override
    public boolean installed() {
        return false;
    }

    @Override
    public boolean running() {
        return false;
    }

    @Override
    public boolean granted() {
        return false;
    }

    @Override
    public void request() {
    }

    @Override
    public void test() {
    }

    void warm() {
    }

    CallVoice.Port open(int rate, int frameMs) throws IOException {
        throw new IOException("no shell access in this build");
    }
}
