// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Quit Luch stops everything, the quit mark set before anything is stopped. */
public class QuitReceiverTest {
    @Test
    public void quitMarksFirstThenStopsEverythingAndClosesTheScreens() {
        List<String> done = new ArrayList<>();
        QuitReceiver.run(new QuitReceiver.Steps() {
            @Override
            public void markQuit() {
                done.add("mark");
            }

            @Override
            public void stopSender() {
                done.add("sender");
            }

            @Override
            public void cancelCast() {
                done.add("cast");
            }

            @Override
            public void stopReceiver() {
                done.add("receiver");
            }

            @Override
            public void closeScreens() {
                done.add("screens");
            }

            @Override
            public void changed() {
                done.add("changed");
            }
        });
        assertEquals(Arrays.asList("mark", "sender", "cast", "receiver", "screens", "changed"), done);
    }
}
