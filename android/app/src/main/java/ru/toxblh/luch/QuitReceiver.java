// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * "Quit Luch", at the end of the settings (a TV asks first) and on the receiver's notification, as a computer's tray
 * menu has it: what this device shows and what is shown on it end, the receiver stops (its notification,
 * announcement, ports, Bluetooth card and Wi-Fi Direct group go with it) and Luch's screens close, those opened in
 * another app's task too (the share sheet's "Show on TV"). The receiver's switch stays as it is: opening Luch, the
 * tile or the next boot start it again where it is on, an app update does not ({@link Luch#quit}; the receiver's own
 * start clears the mark, whoever starts it).
 * The accessibility services the person turned on are bound by the system, not by the app, and do nothing by
 * themselves.
 */
public class QuitReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        quit(context);
    }

    /** What a quit does, one step each; {@link #run} keeps their order (QuitReceiverTest). */
    interface Steps {
        /** The quit mark first: nothing stopped below may bring the receiver back after an update. */
        void markQuit();

        /** This device's screen on a TV. */
        void stopSender();

        /** What was shared to a TV. */
        void cancelCast();

        /** The receiver, and with it the shows on this screen. */
        void stopReceiver();

        /** Every screen of Luch, in its own tasks or in another app's. */
        void closeScreens();

        /** The tile and whatever else shows the state. */
        void changed();
    }

    static void run(Steps steps) {
        steps.markQuit();
        steps.stopSender();
        steps.cancelCast();
        steps.stopReceiver();
        steps.closeScreens();
        steps.changed();
    }

    /** On the main thread: it finishes Luch's screens. */
    static void quit(Context context) {
        Log.i(LuchService.TAG, "quit");
        Context app = context.getApplicationContext();
        run(new Steps() {
            @Override
            public void markQuit() {
                Luch.setQuit(app, true);
            }

            @Override
            public void stopSender() {
                // The notification's Stop does the same. The session stops its service itself: stopped from here, a
                // service not yet in the foreground would end the app.
                Sender.stop();
            }

            @Override
            public void cancelCast() {
                // Its session tells the TV and stops its service.
                CastService.cancel();
            }

            @Override
            public void stopReceiver() {
                // Closing its connections ends the shows on this screen.
                app.stopService(new Intent(app, LuchService.class));
            }

            @Override
            public void closeScreens() {
                ActivityManager am = (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    for (ActivityManager.AppTask task : am.getAppTasks()) {
                        try {
                            task.finishAndRemoveTask();
                        } catch (RuntimeException gone) {
                            // the task ended meanwhile
                        }
                    }
                }
                // Every screen, also a share screen in the task of the app it was shared from, which getAppTasks does
                // not list (finish() again on one already removed with its task does nothing).
                for (Activity a : OPEN) {
                    if (!a.isFinishing()) a.finish();
                }
            }

            @Override
            public void changed() {
                Luch.notifyListeners();
            }
        });
    }

    /**
     * Luch's screens open now, whatever task they are in (LuchApp registers {@link #TRACK}). A screen opened ends a
     * quit (none is opened during one): opening Luch, sharing to a TV, with the receiver switched on or off.
     */
    private static final Set<Activity> OPEN = new CopyOnWriteArraySet<>();

    static final Application.ActivityLifecycleCallbacks TRACK = new Application.ActivityLifecycleCallbacks() {
        @Override
        public void onActivityCreated(Activity a, Bundle state) {
            OPEN.add(a);
            if (Luch.quit(a)) Luch.setQuit(a, false);
        }

        @Override
        public void onActivityDestroyed(Activity a) {
            OPEN.remove(a);
        }

        @Override
        public void onActivityStarted(Activity a) {
        }

        @Override
        public void onActivityResumed(Activity a) {
        }

        @Override
        public void onActivityPaused(Activity a) {
        }

        @Override
        public void onActivityStopped(Activity a) {
        }

        @Override
        public void onActivitySaveInstanceState(Activity a, Bundle state) {
        }
    };
}
