package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SettingsPagesTest {
    @Test
    public void anEmptyActivityIsNoSettingsPage() {
        assertTrue(SettingsPages.stub("com.android.tv.frameworkpackagestubs", "com.android.tv.frameworkpackagestubs.Stubs$AccessibilitySettingsStub"));
        assertTrue(SettingsPages.stub("com.android.frameworkpackagestubs", "com.android.frameworkpackagestubs.Stubs$SettingsStub"));
        assertTrue(SettingsPages.stub("com.android.tv.settings", "com.android.tv.settings.EmptyStubActivity"));
    }

    @Test
    public void realPagesStay() {
        assertFalse(SettingsPages.stub("com.android.tv.settings", "com.android.tv.settings.MainSettings"));
        assertFalse(SettingsPages.stub("com.android.settings", "com.android.settings.Settings$AccessibilitySettingsActivity"));
    }
}
