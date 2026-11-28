// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Redact's patterns on Android's own regex engine (ICU), which reads some classes differently from the JVM that runs
 * RedactTest: "[:-]" there starts a "[:property:]" and the class failed to load, so "Report a problem" crashed.
 */
@RunWith(AndroidJUnit4.class)
public class RedactOnDeviceTest {
    @Test
    public void macsAndAddressesOnIcu() {
        Redact r = new Redact();
        assertEquals("bt 02:00:00:00:00:01 then 02:00:00:00:00:02 and 02:00:00:00:00:01",
                r.apply("bt AA:BB:CC:DD:EE:FF then 11-22-33-44-55-66 and aa:bb:cc:dd:ee:ff"));
        assertEquals("a 192.0.2.1 b 192.0.2.2 c 192.0.2.3 d 192.0.2.4 e 192.0.2.5",
                r.apply("a fe80::1c2b:3aff:fe4d:5e6f%wlan0 b 2001:db8:0:0:1:2:3:4 c ::ffff:10.1.2.3 d 2a02:6b8::5"
                        + " e 192.168.1.20"));
        String keep = "127.0.0.1 ::1 at Foo.java:12 14:03:12";
        assertEquals(keep, r.apply(keep));
    }
}
