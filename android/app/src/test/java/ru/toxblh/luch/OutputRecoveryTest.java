// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

public class OutputRecoveryTest {
    private static final long MS = 1_000_000L;

    /** An output that takes everything until it is told to fail, as a disconnected AAudio stream does. */
    private static final class FakeSink {
        final boolean aaudio;
        int failWith;
        int error;

        FakeSink(boolean aaudio) {
            this.aaudio = aaudio;
        }

        /** As AudioOut.writeTrack: a negative result is kept as the output's error and nothing is taken. */
        int write(int frames) {
            int n = failWith != 0 ? failWith : frames;
            if (n < 0) {
                if (error == 0) error = n;
                n = 0;
            }
            return n;
        }
    }

    /** The sound loop's part of it (MirrorSession.SoundLoop.turn, reopen, aaudioOut), on fake outputs. */
    private static final class Loop {
        final OutputRecovery recovery = new OutputRecovery();
        final List<FakeSink> opened = new ArrayList<>();
        FakeSink out;
        long nowNs;

        Loop() {
            open();
        }

        void open() {
            out = new FakeSink(recovery.aaudio());
            opened.add(out);
        }

        int turn(long atNs) {
            nowNs = atNs;
            out.write(96);
            int what = recovery.check(out.error, out.aaudio, nowNs);
            if (what == OutputRecovery.REOPEN) {
                recovery.reopened(nowNs);
                open();
            }
            return what;
        }
    }

    @Test
    public void anOutputThatPlaysIsLeftAlone() {
        Loop l = new Loop();
        for (int i = 0; i < 1000; i++) assertEquals(OutputRecovery.OK, l.turn(i * 2 * MS));
        assertEquals(1, l.opened.size());
        assertEquals(0, l.recovery.failures());
        assertTrue(l.recovery.aaudio());
    }

    @Test
    public void aDisconnectedStreamIsOpenedAgainAtOnce() {
        Loop l = new Loop();
        l.turn(0);
        l.out.failWith = AAudioSink.ERROR_DISCONNECTED;
        assertEquals(OutputRecovery.REOPEN, l.turn(2 * MS));
        assertEquals(2, l.opened.size());
        assertTrue("the new output is AAudio again", l.out.aaudio);
        assertEquals(OutputRecovery.OK, l.turn(4 * MS));
        assertEquals(1, l.recovery.failures());
        assertEquals(1, l.recovery.reopens());
    }

    @Test
    public void aFailureIsCountedOnceWhileItWaits() {
        OutputRecovery r = new OutputRecovery();
        assertEquals(OutputRecovery.REOPEN, r.check(-899, true, 0));
        r.reopened(0);
        for (int i = 1; i < 100; i++) assertEquals(OutputRecovery.WAIT, r.check(-899, true, i * MS));
        assertEquals(2, r.failures());
        assertTrue(r.aaudio());
    }

    @Test
    public void reopensWaitLongerEachTime() {
        Loop l = new Loop();
        l.out.failWith = -899;
        assertEquals(OutputRecovery.REOPEN, l.turn(0));
        l.out.failWith = -899;   // the route is still changing
        assertEquals(OutputRecovery.WAIT, l.turn(100 * MS));
        assertEquals(OutputRecovery.WAIT, l.turn(249 * MS));
        assertEquals(OutputRecovery.REOPEN, l.turn(250 * MS));
        assertEquals(3, l.opened.size());
        assertTrue("two AAudio failures: AAudio again", l.out.aaudio);
        l.out.failWith = -899;
        assertEquals(OutputRecovery.WAIT, l.turn(700 * MS));
        assertEquals(OutputRecovery.REOPEN, l.turn(750 * MS));
        assertFalse("AAudio failed three times: the AudioTrack now", l.out.aaudio);
        l.out.failWith = AudioTrackDead.ERROR;
        assertEquals(OutputRecovery.WAIT, l.turn(1749 * MS));
        assertEquals(OutputRecovery.REOPEN, l.turn(1750 * MS));
        assertFalse(l.out.aaudio);
        assertEquals(5, l.opened.size());
    }

    @Test
    public void afterThreeAAudioFailuresTheAudioTrackForTheRestOfTheSession() {
        Loop l = new Loop();
        long t = 0;
        for (int i = 0; i < OutputRecovery.AAUDIO_FAILURES; i++) {
            assertTrue(l.out.aaudio);
            l.out.failWith = AAudioSink.ERROR_DISCONNECTED;
            t += 10_000 * MS;
            assertEquals(OutputRecovery.REOPEN, l.turn(t));
        }
        assertFalse(l.recovery.aaudio());
        assertFalse(l.out.aaudio);
        for (int i = 0; i < 1000; i++) assertEquals(OutputRecovery.OK, l.turn(t + i * 2 * MS));
        assertEquals(OutputRecovery.AAUDIO_FAILURES + 1, l.opened.size());
    }

    @Test
    public void aDeadTrackDoesNotCountAgainstAAudio() {
        OutputRecovery r = new OutputRecovery();
        long t = 0;
        for (int i = 0; i < 10; i++) {
            t += 10_000 * MS;
            assertEquals(OutputRecovery.REOPEN, r.check(AudioTrackDead.ERROR, false, t));
            r.reopened(t);
        }
        assertTrue(r.aaudio());
        assertEquals(10, r.failures());
    }

    @Test
    public void theWaitStopsGrowingAtItsMost() {
        OutputRecovery r = new OutputRecovery();
        long t = 0;
        for (int i = 0; i < 40; i++) {
            t += 60_000 * MS;
            r.check(-899, false, t);
            r.reopened(t);
        }
        assertFalse(r.mayOpen(t + OutputRecovery.MAX_WAIT_NS - 1));
        assertTrue(r.mayOpen(t + OutputRecovery.MAX_WAIT_NS));
    }

    @Test
    public void anOutputMayOpenAtTheStart() {
        OutputRecovery r = new OutputRecovery();
        assertTrue(r.mayOpen(Long.MIN_VALUE + 1));
        assertTrue(r.mayOpen(0));
        assertTrue(r.mayOpen(Long.MAX_VALUE));
    }

    /** AudioTrack.ERROR_DEAD_OBJECT, not readable from the JVM's stub of android.jar. */
    private static final class AudioTrackDead {
        static final int ERROR = -6;
    }
}
