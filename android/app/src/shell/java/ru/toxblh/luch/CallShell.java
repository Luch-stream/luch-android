// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.os.Binder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;

import java.io.InputStream;
import java.io.OutputStream;

/**
 * EXPERIMENTAL. The part of Luch that runs as the shell uid, started by Shizuku as a user service (its own process,
 * {@code app_process} with this app's classes; nothing of the app's data is reachable from here but what the binder
 * carries). Android hands a call's sound only to a holder of CALL_AUDIO_INTERCEPTION, which the shell is: here the
 * firmware is asked whether it can ({@link #TEST}), and during a call the far end's voice is read and the
 * computer's microphone written ({@link #OPEN}), as PCM over two pipes. The AudioManager methods are system API,
 * reached by name; a process started this way is not held to the hidden-API list.
 *
 * <p>A binder by hand, three calls: no AIDL in this build.
 */
@android.annotation.TargetApi(33)   // started only on Android 13+ (ShellSteps.MIN_SDK)
public final class CallShell extends Binder {
    static final String DESCRIPTOR = "ru.toxblh.luch.CallShell";
    static final int TEST = FIRST_CALL_TRANSACTION, OPEN = FIRST_CALL_TRANSACTION + 1,
            CLOSE = FIRST_CALL_TRANSACTION + 2;
    /** Shizuku's own: the service is to end (its AIDL's {@code destroy}). */
    static final int DESTROY = 16777115;
    static final String INTERCEPT = "android.permission.CALL_AUDIO_INTERCEPTION";

    private final Context context;
    private AudioRecord down;
    private AudioTrack up;
    private ParcelFileDescriptor downPipe, upPipe;

    /** Shizuku 13 hands the service a context; an older one does not, and then the test says so. */
    public CallShell(Context context) {
        this.context = context;
    }

    public CallShell() {
        this(null);
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws android.os.RemoteException {
        switch (code) {
            case TEST:
                data.enforceInterface(DESCRIPTOR);
                reply.writeNoException();
                reply.writeString(test());
                return true;
            case OPEN: {
                data.enforceInterface(DESCRIPTOR);
                int rate = data.readInt(), frameBytes = data.readInt();
                ParcelFileDescriptor d = data.readParcelable(ParcelFileDescriptor.class.getClassLoader());
                ParcelFileDescriptor u = data.readParcelable(ParcelFileDescriptor.class.getClassLoader());
                reply.writeNoException();
                reply.writeString(open(rate, frameBytes, d, u));
                return true;
            }
            case CLOSE:
                data.enforceInterface(DESCRIPTOR);
                close();
                reply.writeNoException();
                return true;
            case DESTROY:
                close();
                System.exit(0);
                return true;
            default:
                return super.onTransact(code, data, reply, flags);
        }
    }

    private AudioManager audio() {
        return (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
    }

    /** {@link ShellSteps.Report#line}: who this runs as, whether it may, whether the firmware can. */
    private String test() {
        int uid = Process.myUid();
        boolean permission = false, interceptable = false;
        String error = null;
        try {
            if (context == null) throw new IllegalStateException("Shizuku is too old: it gave no context");
            permission = context.checkPermission(INTERCEPT, Process.myPid(), uid)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
            Object can = AudioManager.class.getMethod("isPstnCallAudioInterceptable").invoke(audio());
            interceptable = Boolean.TRUE.equals(can);
        } catch (java.lang.reflect.InvocationTargetException e) {
            error = String.valueOf(e.getCause());
        } catch (ReflectiveOperationException | RuntimeException e) {
            error = e.toString();
        }
        return new ShellSteps.Report(uid, permission, interceptable, error).line();
    }

    /**
     * During a call: the far end's voice into {@code d}, what comes from {@code u} to the far end, mono 16-bit PCM
     * at {@code rate} (Android resamples the call's own rate). Null, or why not, in words.
     */
    private synchronized String open(int rate, int frameBytes, ParcelFileDescriptor d, ParcelFileDescriptor u) {
        close();
        try {
            if (context == null) throw new IllegalStateException("Shizuku is too old: it gave no context");
            asShell();
            AudioManager am = audio();
            AudioFormat in = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build();
            AudioFormat out = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build();
            AudioRecord rec = (AudioRecord) AudioManager.class
                    .getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat.class).invoke(am, in);
            AudioTrack trk = (AudioTrack) AudioManager.class
                    .getMethod("getCallUplinkInjectionAudioTrack", AudioFormat.class).invoke(am, out);
            rec.startRecording();
            trk.play();
            down = rec;
            up = trk;
            downPipe = d;
            upPipe = u;
            Thread a = new Thread(() -> pumpDown(rec, d, frameBytes), "luch-call-down");
            Thread b = new Thread(() -> pumpUp(trk, u, frameBytes), "luch-call-up");
            a.setDaemon(true);
            b.setDaemon(true);
            a.start();
            b.start();
            return null;
        } catch (java.lang.reflect.InvocationTargetException e) {
            close();
            shut(d);
            shut(u);
            return String.valueOf(e.getCause());
        } catch (ReflectiveOperationException | RuntimeException e) {
            close();
            shut(d);
            shut(u);
            return e.toString();
        }
    }

    private boolean shellNamed;

    /**
     * Android's sound server takes a recording only from a package that belongs to the caller's uid. This process
     * is the shell's (uid 2000) but was set up with Luch's package, so the call's AudioRecord is refused
     * (seen on the Android 16 emulator: "AudioFlinger could not create record track, status: -1"). The process's
     * application is replaced by one of the shell's own package, which the uid does own.
     */
    private void asShell() throws ReflectiveOperationException {
        if (shellNamed || Process.myUid() != Process.SHELL_UID) return;
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("currentActivityThread").invoke(null);
        Context shell;
        try {
            shell = context.createPackageContext("com.android.shell", 0);
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            throw new IllegalStateException("no shell package on this phone");
        }
        // A package context keeps its maker's name for the system's checks: the shell's own is put there.
        for (Class<?> c = shell.getClass(); c != null; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field op = c.getDeclaredField("mOpPackageName");
                op.setAccessible(true);
                op.set(shell, "com.android.shell");
                java.lang.reflect.Field source = c.getDeclaredField("mAttributionSource");
                source.setAccessible(true);
                source.set(shell, new android.content.AttributionSource.Builder(Process.myUid())
                        .setPackageName("com.android.shell").build());
                break;
            } catch (NoSuchFieldException higher) {
                // not this class
            }
        }
        android.app.Application app = new android.app.Application();
        java.lang.reflect.Method attach = android.app.Application.class.getDeclaredMethod("attach", Context.class);
        attach.setAccessible(true);
        attach.invoke(app, shell);
        java.lang.reflect.Field initial = at.getDeclaredField("mInitialApplication");
        initial.setAccessible(true);
        initial.set(thread, app);
        shellNamed = true;
    }

    private static void pumpDown(AudioRecord rec, ParcelFileDescriptor to, int frameBytes) {
        byte[] frame = new byte[frameBytes];
        try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(to)) {
            while (true) {
                int have = 0;
                while (have < frameBytes) {
                    int n = rec.read(frame, have, frameBytes - have);
                    if (n <= 0) return;   // stopped, or the call is over
                    have += n;
                }
                out.write(frame);
            }
        } catch (java.io.IOException | RuntimeException over) {
            // the app closed its end
        }
    }

    private static void pumpUp(AudioTrack trk, ParcelFileDescriptor from, int frameBytes) {
        byte[] frame = new byte[frameBytes];
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(from)) {
            while (true) {
                int have = 0;
                while (have < frameBytes) {
                    int n = in.read(frame, have, frameBytes - have);
                    if (n < 0) return;
                    have += n;
                }
                if (trk.write(frame, 0, frameBytes) < 0) return;
            }
        } catch (java.io.IOException | RuntimeException over) {
            // the app closed its end
        }
    }

    private synchronized void close() {
        AudioRecord r = down;
        AudioTrack t = up;
        down = null;
        up = null;
        try {
            if (r != null) {
                r.stop();
                r.release();
            }
        } catch (RuntimeException ignored) {
            // already released
        }
        try {
            if (t != null) {
                t.stop();
                t.release();
            }
        } catch (RuntimeException ignored) {
            // already released
        }
        shut(downPipe);
        shut(upPipe);
        downPipe = null;
        upPipe = null;
    }

    private static void shut(ParcelFileDescriptor p) {
        try {
            if (p != null) p.close();
        } catch (java.io.IOException ignored) {
            // closed
        }
    }
}
