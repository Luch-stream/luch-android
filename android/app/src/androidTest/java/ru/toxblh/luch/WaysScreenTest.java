// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * The list of TVs with two receivers found (a Luch TV and a browser with the web receiver), a phone's TVs page or a
 * TV's "Send" tab: each row says the way it is reached, and "Other ways…" opens the list of ways. Leaves screenshots in /data/local/tmp
 * (ways-row.png, ways-other.png) for a person to look at. No real TV: receivers found on the network are dropped.
 */
@RunWith(AndroidJUnit4.class)
public class WaysScreenTest {
    private static final List<String> OURS = Arrays.asList("Living room TV", "Kitchen TV");
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private Activity activity;

    @After
    public void tearDown() {
        Luch.receiverGone("Living room TV");
        Luch.receiverGone("Kitchen TV");
        if (activity != null) activity.finish();
    }

    @Test
    public void rowsSayTheWayAndOtherWaysExplainIt() throws Exception {
        Luch.receiver("Living room TV", new Luch.Receiver("3f0c2a8e-9d1b-4c7e-8a55-0b6f2d9e1c47", "Living room TV",
                "", "192.168.1.10", 47800, "", 47802));
        Luch.receiver("Kitchen TV", new Luch.Receiver("web-6b1d", "Kitchen TV", "", "192.168.1.11", 47800, "", 0));
        Intent i = new Intent(instrumentation.getTargetContext(), StatusActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        activity = instrumentation.startActivitySync(i);
        instrumentation.runOnMainSync(() -> {
            try {
                onlyOurs();
                // A TV lists the receivers on its "Send" tab, a phone on its TVs page (the first).
                boolean tv = DeviceClass.tv(activity);
                Field at = StatusActivity.class.getDeclaredField(tv ? "tab" : "page");
                at.setAccessible(true);
                at.setInt(activity, tv ? 1 : 0);
                Method render = StatusActivity.class.getDeclaredMethod("render");
                render.setAccessible(true);
                render.invoke(activity);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        });
        SystemClock.sleep(1500);
        String luch = activity.getString(R.string.way_luch_name);
        String browser = activity.getString(R.string.way_browser_name);
        View root = activity.getWindow().getDecorView();
        assertNotNull("the Luch way is named", find(root, luch));
        assertNotNull("the browser way is named", find(root, browser));
        assertEquals("only the made-up receivers are listed", OURS.size(), Luch.receivers().size());
        shot("ways-row");
        TextView other = find(root, activity.getString(R.string.ways_other_ways));
        assertNotNull(other);
        instrumentation.runOnMainSync(other::performClick);
        SystemClock.sleep(1500);
        shot("ways-other");
    }

    /**
     * Drops every receiver the emulator found on the real network: the screenshots show only the two made-up ones,
     * no real names or addresses.
     */
    private static void onlyOurs() throws ReflectiveOperationException {
        Field f = Luch.class.getDeclaredField("RECEIVERS");
        f.setAccessible(true);
        List<String> others = new ArrayList<>();
        synchronized (Luch.class) {
            for (Object name : ((Map<?, ?>) f.get(null)).keySet()) {
                if (!OURS.contains(name)) others.add((String) name);
            }
        }
        for (String name : others) Luch.receiverGone(name);
    }

    private static TextView find(View v, String text) {
        if (v instanceof TextView && text.equals(((TextView) v).getText().toString())) return (TextView) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView t = find(g.getChildAt(i), text);
                if (t != null) return t;
            }
        }
        return null;
    }

    private void shot(String name) throws IOException {
        ParcelFileDescriptor pfd = instrumentation.getUiAutomation()
                .executeShellCommand("screencap -p /data/local/tmp/" + name + ".png");
        try (InputStream in = new FileInputStream(pfd.getFileDescriptor())) {
            byte[] buf = new byte[4096];
            while (in.read(buf) >= 0) {
                // drained: the command has finished
            }
        }
        pfd.close();
    }
}
