// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import android.content.res.Configuration;

import org.junit.Test;

public class DeviceClassTest {
    private static final int NORMAL = Configuration.UI_MODE_TYPE_NORMAL, TV = Configuration.UI_MODE_TYPE_TELEVISION;

    @Test
    public void aTvThatSaysSo() {
        assertEquals(DeviceClass.Kind.TV, DeviceClass.of(TV, true, false, 540));
        // a TV with a touch screen of its own (or one that claims one) is still read from the sofa
        assertEquals(DeviceClass.Kind.TV, DeviceClass.of(TV, false, true, 540));
    }

    @Test
    public void aProjectorWithAndroidTvsLauncherThatDoesNotSayItIsATv() {
        assertEquals(DeviceClass.Kind.TV, DeviceClass.of(NORMAL, true, false, 540));
    }

    @Test
    public void aPhoneWithLeanbackKeepsItsTouchScreen() {
        assertEquals(DeviceClass.Kind.PHONE, DeviceClass.of(NORMAL, true, true, 411));
    }

    @Test
    public void phonesAndTablets() {
        assertEquals(DeviceClass.Kind.PHONE, DeviceClass.of(NORMAL, false, true, 360));
        assertEquals(DeviceClass.Kind.PHONE, DeviceClass.of(NORMAL, false, true, 599));
        assertEquals(DeviceClass.Kind.TABLET, DeviceClass.of(NORMAL, false, true, 600));
        assertEquals(DeviceClass.Kind.TABLET, DeviceClass.of(NORMAL, false, true, 800));
        // no touch screen and no leanback (a desktop, a car): a big screen with a mouse, laid out as a tablet
        assertEquals(DeviceClass.Kind.TABLET, DeviceClass.of(NORMAL, false, false, 720));
    }
}
