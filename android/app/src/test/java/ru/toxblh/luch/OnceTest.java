// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** The welcome's codec part is read once, however many probes and threads ask for it. */
public class OnceTest {
    @Test
    public void madeOnceForEveryAsk() {
        AtomicInteger made = new AtomicInteger();
        Once<String> once = new Once<>(() -> "decoders " + made.incrementAndGet());
        for (int i = 0; i < 5; i++) assertEquals("decoders 1", once.get());
        assertEquals(1, made.get());
    }

    @Test
    public void manyThreadsAtOnceMakeItOnce() throws Exception {
        AtomicInteger made = new AtomicInteger();
        Once<Object> once = new Once<>(() -> {
            made.incrementAndGet();
            try {
                Thread.sleep(20);
            } catch (InterruptedException ignored) {
            }
            return new Object();
        });
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        Object[] seen = new Object[8];
        for (int i = 0; i < seen.length; i++) {
            int n = i;
            Thread t = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException ignored) {
                }
                seen[n] = once.get();
            });
            t.start();
            threads.add(t);
        }
        go.countDown();
        for (Thread t : threads) t.join();
        assertEquals(1, made.get());
        for (Object o : seen) assertSame(seen[0], o);
    }
}
