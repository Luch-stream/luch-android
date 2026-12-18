// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import rikka.shizuku.Shizuku;

/**
 * EXPERIMENTAL. Shell access through Shizuku (dev.rikka.shizuku:api, MIT) for a call's voice ({@link ShellSteps},
 * {@link CallShell}): whether Shizuku is installed, running and allows Luch, its permission request, and the user
 * service that runs {@link CallShell} as the shell. The library needs Android 7.0; every use is behind
 * {@link ShellSteps#MIN_SDK} (Android 13), below which nothing of it is touched.
 */
final class ShizukuShell implements ShellSteps.Shell {
    static final boolean BUILT = true;
    static final String PACKAGE = "moe.shizuku.privileged.api";
    private static final int REQUEST = 4718;
    private final Context context;
    volatile ShellSteps steps;
    /** Told when anything changed (any thread): the page shows it. */
    volatile Runnable changed = () -> { };
    private IBinder service;
    private boolean listening;

    ShizukuShell(Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public int sdk() {
        return Build.VERSION.SDK_INT;
    }

    @Override
    public boolean installed() {
        try {
            context.getPackageManager().getPackageInfo(PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    @Override
    public boolean running() {
        if (Build.VERSION.SDK_INT < ShellSteps.MIN_SDK) return false;
        listen();
        try {
            return Shizuku.pingBinder();
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    public boolean granted() {
        try {
            return running() && !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Shizuku coming, going and answering is heard from the first look on. */
    private synchronized void listen() {
        if (listening) return;
        listening = true;
        Shizuku.addBinderReceivedListener(() -> look());
        Shizuku.addBinderDeadListener(() -> {
            synchronized (ShizukuShell.this) {
                service = null;
            }
            look();
        });
        Shizuku.addRequestPermissionResultListener((code, result) -> {
            ShellSteps s = steps;
            if (code == REQUEST && s != null) s.permission(result == PackageManager.PERMISSION_GRANTED);
            changed.run();
        });
    }

    private void look() {
        ShellSteps s = steps;
        if (s != null) s.refresh();
        changed.run();
    }

    @Override
    public void request() {
        try {
            Shizuku.requestPermission(REQUEST);
        } catch (RuntimeException e) {
            ShellSteps s = steps;
            if (s != null) s.permission(false);
        }
    }

    private Shizuku.UserServiceArgs args() {
        return new Shizuku.UserServiceArgs(new ComponentName(context.getPackageName(), CallShell.class.getName()))
                .daemon(false).processNameSuffix("callshell").debuggable(BuildConfig.DEBUG)
                .version(BuildConfig.VERSION_CODE);
    }

    private long bindingSince;
    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            synchronized (ShizukuShell.this) {
                service = binder;
                bindingSince = 0;
                ShizukuShell.this.notifyAll();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            synchronized (ShizukuShell.this) {
                service = null;
                bindingSince = 0;
            }
        }
    };

    /**
     * Starts the shell's side when it is not up, and does not wait: Shizuku answers on the main thread, which a
     * caller may be keeping busy. Called whenever the voice is said to work, so that it is there by the time a
     * call's voice is asked for. The shell's process lives while this app holds it.
     */
    void warm() {
        synchronized (this) {
            if (service != null && service.pingBinder()) return;
            service = null;
            long now = android.os.SystemClock.elapsedRealtime();
            if (bindingSince != 0 && now - bindingSince < 30_000) return;
            bindingSince = now;
        }
        try {
            Shizuku.bindUserService(args(), conn);
        } catch (RuntimeException e) {
            synchronized (this) {
                bindingSince = 0;
            }
        }
    }

    /** The shell's side, started when needed; null when it did not come within {@code waitMs}. Not on the main thread. */
    private IBinder service(long waitMs) {
        warm();
        long end = android.os.SystemClock.elapsedRealtime() + waitMs;
        synchronized (this) {
            try {
                while (service == null) {
                    long left = end - android.os.SystemClock.elapsedRealtime();
                    if (left <= 0) break;
                    wait(left);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return service;
        }
    }

    @Override
    public void test() {
        new Thread(() -> {
            String line = null;
            IBinder b = service(10_000);
            if (b != null) {
                Parcel data = Parcel.obtain(), reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(CallShell.DESCRIPTOR);
                    b.transact(CallShell.TEST, data, reply, 0);
                    reply.readException();
                    line = reply.readString();
                } catch (android.os.RemoteException | RuntimeException e) {
                    line = new ShellSteps.Report(-1, false, false, e.toString()).line();
                } finally {
                    data.recycle();
                    reply.recycle();
                }
            }
            ShellSteps.Report r = ShellSteps.Report.parse(line);
            Log.i(LuchService.TAG, "calls: the shell's test: " + r.line());
            ShellSteps s = steps;
            if (s != null) s.tested(r);
            changed.run();
        }, "luch-call-shell-test").start();
    }

    /** A call's two directions as a {@link CallVoice.Port}; throws with the shell's words when it cannot. */
    CallVoice.Port open(int rate, int frameMs) throws IOException {
        // No waiting here: the caller holds the calls' lock, and the shell's side was asked for when the voice was
        // said to work (warm).
        IBinder b = service(0);
        if (b == null) throw new IOException("the shell's side is not up yet");
        int frameBytes = rate * frameMs / 1000 * 2;
        ParcelFileDescriptor[] down = ParcelFileDescriptor.createPipe(), up = ParcelFileDescriptor.createPipe();
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        String error;
        try {
            data.writeInterfaceToken(CallShell.DESCRIPTOR);
            data.writeInt(rate);
            data.writeInt(frameBytes);
            data.writeParcelable(down[1], 0);
            data.writeParcelable(up[0], 0);
            b.transact(CallShell.OPEN, data, reply, 0);
            reply.readException();
            error = reply.readString();
        } catch (android.os.RemoteException | RuntimeException e) {
            error = e.toString();
        } finally {
            data.recycle();
            reply.recycle();
            down[1].close();
            up[0].close();
        }
        if (error != null) {
            down[0].close();
            up[1].close();
            // The shell's words: an exception's class and Android's own message, nothing of the call.
            Log.w(LuchService.TAG, "calls: the shell could not open the call's sound: " + error);
            throw new IOException(error);
        }
        InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(down[0]);
        OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(up[1]);
        return new CallVoice.Port() {
            @Override
            public byte[] read() throws IOException {
                byte[] frame = new byte[frameBytes];
                int have = 0;
                while (have < frameBytes) {
                    int n = in.read(frame, have, frameBytes - have);
                    if (n < 0) return null;
                    have += n;
                }
                return frame;
            }

            @Override
            public void write(byte[] pcm, int off, int len) throws IOException {
                out.write(pcm, off, len);
            }

            @Override
            public void close() {
                try {
                    in.close();
                    out.close();
                } catch (IOException ignored) {
                    // closed
                }
                Parcel d = Parcel.obtain(), r = Parcel.obtain();
                try {
                    d.writeInterfaceToken(CallShell.DESCRIPTOR);
                    b.transact(CallShell.CLOSE, d, r, 0);
                } catch (android.os.RemoteException | RuntimeException gone) {
                    // the shell is gone: so is the call's sound
                } finally {
                    d.recycle();
                    r.recycle();
                }
            }
        };
    }
}
