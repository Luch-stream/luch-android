// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Stopping the receiver with a sender connected over TLS (LUCH-27, LUCH-1V, LUCH-L): the service's onDestroy runs on
 * the main thread, where closing a TLS socket was network work (NetworkOnMainThreadException, the app gone).
 */
@RunWith(AndroidJUnit4.class)
public class ServiceStopTest {
    private TestSender sender;

    @After
    public void tearDown() {
        if (sender != null) sender.close();
        LuchService.start(InstrumentationRegistry.getInstrumentation().getTargetContext());
    }

    @Test
    public void stoppingWithATlsSenderConnectedDoesNotCrash() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        LuchService.start(context);
        sender = TestSender.connect(10_000);
        assertEquals("welcome", sender.hello("mirror").getString("t"));
        InstrumentationRegistry.getInstrumentation().runOnMainSync(
                () -> context.stopService(new Intent(context, LuchService.class)));
        assertTrue("the sender's connection is closed", sender.closedWithin(5_000));
        SystemClock.sleep(500);   // a crash on the main thread would end this process by now
    }
}
