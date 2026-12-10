// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

public class GateTest {
    private long now = 1_700_000_000_000L;
    private String saved = "";
    private Gate gate;

    private final Gate.Store store = new Gate.Store() {
        @Override
        public String load() {
            return saved;
        }

        @Override
        public void save(String json) {
            saved = json;
        }
    };

    @Before
    public void setUp() {
        gate = new Gate(() -> now, store);
    }

    /** What check() gives, with the prompt (if any) ended at once. */
    private Gate.Verdict ask(String fp, String address) {
        Gate.Verdict v = gate.check(fp, address);
        if (v == Gate.Verdict.PROMPT) gate.promptEnded();
        return v;
    }

    @Test
    public void anUnknownSenderIsAskedAboutAndAPairedOneIsNot() {
        assertEquals(Gate.Verdict.PROMPT, ask("aa", "192.168.1.20"));
        gate.pair("aa", "laptop", "Linux Laptop");
        assertEquals(Gate.Verdict.PAIRED, ask("aa", "192.168.1.20"));
        assertEquals("a paired key works from another address", Gate.Verdict.PAIRED, ask("aa", "192.168.1.21"));
    }

    @Test
    public void oneQuestionAtATime() {
        assertEquals(Gate.Verdict.PROMPT, gate.check("aa", "192.168.1.20"));
        assertEquals(Gate.Verdict.BUSY, gate.check("bb", "192.168.1.30"));
        assertEquals(Gate.BUSY_RETRY_MS, gate.retryMs("bb", "192.168.1.30"));
        gate.promptEnded();
        assertEquals(Gate.Verdict.PROMPT, ask("bb", "192.168.1.30"));
    }

    /** "pair":true in the hello (the sender lost its pin): a paired key is asked about again and pairs anew. */
    @Test
    public void aPairedSenderThatAsksToPairAgainIsAskedAbout() {
        gate.pair("aa", "laptop", "Linux Laptop");
        assertEquals(Gate.Verdict.PROMPT, gate.check("aa", "192.168.1.20", true));
        assertEquals("one question at a time, as for a stranger", Gate.Verdict.BUSY,
                gate.check("aa", "192.168.1.20", true));
        gate.promptEnded();
        assertTrue("its pairing stays until the code is right", gate.isPaired("aa"));
        assertEquals(Gate.Verdict.PAIRED, ask("aa", "192.168.1.20"));

        now += 1_000;
        gate.pair("aa", "laptop", "Linux Laptop (new)");
        assertEquals("replaced, not added", 1, gate.paired().size());
        assertEquals("Linux Laptop (new)", gate.paired().get(0).name);
        assertEquals(now, gate.paired().get(0).pairedAt);
        assertEquals(Gate.Verdict.PAIRED, ask("aa", "192.168.1.20"));
    }

    @Test
    public void pairingAgainHasTheLimitsOfAStranger() {
        gate.pair("aa", "laptop", "Linux Laptop");
        for (int i = 0; i < Gate.STRIKES; i++) gate.strike("aa", "192.168.1.20", "Linux Laptop");
        assertEquals(Gate.Verdict.BANNED, gate.check("aa", "192.168.1.20", true));
        assertEquals("a plain connection of the paired key still goes in", Gate.Verdict.PAIRED,
                ask("aa", "192.168.1.20"));
    }

    /**
     * A ban counts a global IPv6 address by its /64 (PROTOCOL.md 2, 3a): a device changes addresses inside it (RFC
     * 4941), so a new temporary address is the same sender; another /64, and a link-local address, are not.
     */
    @Test
    public void anIpv6BanHoldsForItsSlash64() {
        for (int i = 0; i < Gate.STRIKES; i++) gate.strike(null, "2001:db8:0:1::a", "Linux Laptop");
        assertEquals(Gate.Verdict.BANNED, gate.check(null, "2001:db8:0:1:1c2b:3cff:fe4d:5e6f"));
        assertEquals(Gate.Verdict.PROMPT, ask(null, "2001:db8:0:2::a"));
        for (int i = 0; i < Gate.STRIKES; i++) gate.strike(null, "fe80::a%wlan0", "Linux Laptop");
        assertEquals(Gate.Verdict.BANNED, gate.check(null, "fe80::a%wlan0"));
        assertEquals(Gate.Verdict.PROMPT, ask(null, "fe80::b%wlan0"));
        assertEquals("one line per sender, not per address", 2, gate.blocked().size());
        gate.unblock(gate.blocked().get(1));
        assertEquals(1, gate.blocked().size());
    }

    /** A takeover or "direct" question and a pairing prompt share the TV's one card. */
    @Test
    public void otherQuestionsShareTheOneCard() {
        assertTrue(gate.takeCard());
        assertFalse("a second question waits", gate.takeCard());
        assertEquals("so does a pairing", Gate.Verdict.BUSY, gate.check("aa", "192.168.1.20"));
        gate.promptEnded();
        assertEquals(Gate.Verdict.PROMPT, gate.check("aa", "192.168.1.20"));
        assertFalse("a pairing prompt holds the card too", gate.takeCard());
        gate.promptEnded();
        for (int i = 0; i < Gate.PROMPTS + 1; i++) {
            assertTrue("not counted against the prompt budget", gate.takeCard());
            gate.promptEnded();
        }
        assertEquals(Gate.Verdict.PROMPT, ask("aa", "192.168.1.20"));
    }

    @Test
    public void threeRefusalsBanForAnHour() {
        for (int i = 0; i < 2; i++) {
            assertEquals(Gate.Verdict.PROMPT, ask("aa", "192.168.1.20"));
            gate.strike("aa", "192.168.1.20", "Linux Laptop");
            now += 60_000;
        }
        assertEquals(Gate.Verdict.PROMPT, ask("aa", "192.168.1.20"));
        gate.strike("aa", "192.168.1.20", "Linux Laptop");
        assertEquals(Gate.Verdict.BANNED, ask("aa", "192.168.1.20"));
        assertEquals(Gate.BAN_MS, gate.retryMs("aa", "192.168.1.20"));
        now += Gate.BAN_MS - 1;
        assertEquals(Gate.Verdict.BANNED, ask("aa", "192.168.1.20"));
        now += 1;
        assertEquals(Gate.Verdict.PROMPT, ask("aa", "192.168.1.20"));
    }

    /** A sender picks its own key and id: a new key from the same address is still banned, and so is the old key. */
    @Test
    public void aBanHoldsForTheAddressAndForTheKey() {
        for (int i = 0; i < Gate.STRIKES; i++) gate.strike("aa", "192.168.1.20", "Linux Laptop");
        assertEquals(Gate.Verdict.BANNED, ask("fresh-key", "192.168.1.20"));
        assertEquals(Gate.Verdict.BANNED, ask("aa", "192.168.1.77"));
        assertEquals(Gate.Verdict.PROMPT, ask("other", "192.168.1.30"));
    }

    /** A ban is listed once for the screen, with who and how long, and the person at the TV may lift it. */
    @Test
    public void theTvListsABanAndUnblocksIt() {
        assertTrue(gate.blocked().isEmpty());
        for (int i = 0; i < Gate.STRIKES - 1; i++) gate.strike("aa", "192.168.1.20", "Linux Laptop");
        assertTrue("refusals short of a ban list nothing", gate.blocked().isEmpty());
        gate.strike("aa", "192.168.1.20", "Linux Laptop");
        now += 60_000;
        java.util.List<Gate.Blocked> blocked = gate.blocked();
        assertEquals("the key and the address are one entry", 1, blocked.size());
        Gate.Blocked b = blocked.get(0);
        assertEquals("Linux Laptop", b.name);
        assertEquals("192.168.1.20", b.address);
        assertEquals(Gate.BAN_MS - 60_000, b.leftMs);
        assertEquals(Gate.BAN_MS - 60_000, gate.banMs("aa", "192.168.1.20"));

        gate.unblock(b);
        assertTrue(gate.blocked().isEmpty());
        assertEquals(0, gate.banMs("aa", "192.168.1.20"));
        assertEquals("asked about again", Gate.Verdict.PROMPT, ask("aa", "192.168.1.20"));
        assertEquals("the key from elsewhere too", Gate.Verdict.PROMPT, ask("aa", "192.168.1.77"));
        gate.strike("aa", "192.168.1.20", "Linux Laptop");
        assertEquals("its count starts over", Gate.Verdict.PROMPT, ask("aa", "192.168.1.20"));
    }

    /** New keys from one address (a sender picks its own) are one entry, and Unblock lifts the bans of them all. */
    @Test
    public void unblockingAnAddressLiftsTheKeysRefusedThere() {
        for (int i = 0; i < Gate.STRIKES; i++) gate.strike("aa", "192.168.1.20", "Linux Laptop");
        for (int i = 0; i < Gate.STRIKES; i++) gate.strike("bb", "192.168.1.20", "Other name");
        assertEquals(1, gate.blocked().size());
        assertEquals("the last name refused there", "Other name", gate.blocked().get(0).name);
        gate.unblock(gate.blocked().get(0));
        assertEquals(Gate.Verdict.PROMPT, ask("aa", "192.168.1.30"));
        assertEquals(Gate.Verdict.PROMPT, ask("bb", "192.168.1.31"));
        assertEquals(Gate.Verdict.PROMPT, ask("cc", "192.168.1.20"));
    }

    /** The refusals that led to a ban also filled the prompt budget: Unblock lets the next request be asked now. */
    @Test
    public void anUnblockedSenderIsAskedAtOnceDespiteRecentPrompts() {
        for (int i = 0; i < Gate.STRIKES; i++) {
            assertEquals(Gate.Verdict.PROMPT, ask(null, "192.168.1.40"));
            gate.strike(null, "192.168.1.40", "Old laptop");
        }
        for (int i = Gate.STRIKES; i < Gate.PROMPTS; i++) assertEquals(Gate.Verdict.PROMPT, ask("k" + i, "192.168.1." + i));
        assertEquals("the budget is spent", Gate.Verdict.BUSY, ask("other", "192.168.1.99"));
        assertEquals(Gate.Verdict.BANNED, ask(null, "192.168.1.40"));
        gate.unblock(gate.blocked().get(0));
        assertFalse(gate.prompting());
        assertEquals(Gate.Verdict.PROMPT, gate.check(null, "192.168.1.40"));
        assertTrue(gate.prompting());
    }

    @Test
    public void anOlderSendersBanIsListedByAddress() {
        for (int i = 0; i < Gate.STRIKES; i++) gate.strike(null, "192.168.1.40", "Old laptop");
        Gate.Blocked b = gate.blocked().get(0);
        assertEquals("192.168.1.40", b.address);
        assertEquals(null, b.fp);
        gate.unblock(b);
        assertEquals(Gate.Verdict.PROMPT, ask(null, "192.168.1.40"));
    }

    @Test
    public void anEndedBanIsNotListed() {
        for (int i = 0; i < Gate.STRIKES; i++) gate.strike("aa", "192.168.1.20", "Linux Laptop");
        now += Gate.BAN_MS;
        assertTrue(gate.blocked().isEmpty());
    }

    @Test
    public void refusalsSpreadOverMoreThanAnHourDoNotAddUp() {
        gate.strike("aa", "192.168.1.20", "Linux Laptop");
        gate.strike("aa", "192.168.1.20", "Linux Laptop");
        now += Gate.BAN_MS;
        gate.strike("aa", "192.168.1.20", "Linux Laptop");
        assertEquals(Gate.Verdict.PROMPT, ask("aa", "192.168.1.20"));
    }

    @Test
    public void promptsAreLimitedWhoeverAsks() {
        for (int i = 0; i < Gate.PROMPTS; i++) {
            assertEquals(Gate.Verdict.PROMPT, ask("key" + i, "192.168.1." + (10 + i)));
            now += 1000;
        }
        assertEquals(Gate.Verdict.BUSY, ask("key-new", "192.168.1.99"));
        long wait = gate.retryMs("key-new", "192.168.1.99");
        assertTrue(wait > 0 && wait <= Gate.PROMPT_WINDOW_MS);
        now += wait;
        assertEquals(Gate.Verdict.PROMPT, ask("key-new", "192.168.1.99"));
        assertEquals("the window is full again", Gate.Verdict.BUSY, gate.check("key-other", "192.168.1.98"));
        // A paired sender is never held back by the limit.
        gate.pair("key-new", "id-new", "Linux Laptop");
        assertEquals(Gate.Verdict.PAIRED, ask("key-new", "192.168.1.99"));
    }

    @Test
    public void twentyPairedAtMostTheLeastRecentlyUsedGoes() {
        for (int i = 0; i < Gate.MAX_PAIRED; i++) {
            gate.pair("key" + i, "id" + i, "Sender " + i);
            now += 1000;
        }
        assertEquals(Gate.Verdict.PAIRED, ask("key0", "192.168.1.20"));   // used: now the most recent
        now += 1000;
        gate.pair("key20", "id20", "Sender 20");
        assertEquals(Gate.MAX_PAIRED, gate.paired().size());
        assertTrue(gate.isPaired("key0"));
        assertFalse("key1 was the least recently used", gate.isPaired("key1"));
        assertEquals("key20", gate.paired().get(0).fp);
    }

    @Test
    public void aSenderThatPairsAgainWithANewKeyKeepsOneEntry() {
        gate.pair("old", "laptop", "Linux Laptop");
        gate.pair("new", "laptop", "Linux Laptop");
        assertFalse(gate.isPaired("old"));
        assertTrue(gate.isPaired("new"));
        assertEquals(1, gate.paired().size());
    }

    @Test
    public void pairingsSurviveARestart() {
        gate.pair("aa", "laptop", "Linux Laptop");
        gate.setGuest(true);
        Gate again = new Gate(() -> now, store);
        assertTrue(again.isPaired("aa"));
        assertTrue(again.guest());
        assertEquals("Linux Laptop", again.paired().get(0).name);
    }

    @Test
    public void homeKeepsPairingsThroughStandbyAndDays() {
        gate.pair("aa", "laptop", "Linux Laptop");
        gate.standby();
        now += 30L * 24 * 60 * 60_000;
        assertEquals(Gate.Verdict.PAIRED, ask("aa", "192.168.1.20"));
    }

    @Test
    public void guestForgetsAtStandby() {
        gate.setGuest(true);
        gate.pair("aa", "phone", "Guest phone");
        assertEquals(Gate.Verdict.PAIRED, ask("aa", "192.168.1.20"));
        gate.standby();
        assertEquals(Gate.Verdict.PROMPT, ask("aa", "192.168.1.20"));
    }

    @Test
    public void guestForgetsAfterADayEvenWhenUsed() {
        gate.setGuest(true);
        gate.pair("aa", "phone", "Guest phone");
        now += Gate.GUEST_MS - 1;
        assertEquals(Gate.Verdict.PAIRED, ask("aa", "192.168.1.20"));
        now += 1;
        assertEquals(Gate.Verdict.PROMPT, ask("aa", "192.168.1.20"));
        assertEquals(0, gate.paired().size());
    }

    @Test
    public void aDamagedListTrustsNobody() {
        saved = "{\"paired\":[{\"fp\":";
        Gate g = new Gate(() -> now, store);
        assertEquals(0, g.paired().size());
    }

    @Test
    public void olderSendersWithoutAKeyAreJudgedByAddress() {
        for (int i = 0; i < Gate.STRIKES; i++) {
            assertEquals(Gate.Verdict.PROMPT, ask(null, "192.168.1.40"));
            gate.strike(null, "192.168.1.40", "Linux Laptop");
        }
        assertEquals(Gate.Verdict.BANNED, ask(null, "192.168.1.40"));
        assertEquals(Gate.Verdict.PROMPT, ask(null, "192.168.1.41"));
    }
}
