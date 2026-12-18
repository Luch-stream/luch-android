// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The contacts and recent calls of 4r: what the phone says is the protocol's examples, a big book comes in parts that
 * each fit a line, the same book is {@code same}, only a computer in voice is answered, and a change is told at most
 * once a minute.
 */
public class CallsBookTest {
    private static final String FP = "aa11";

    private static boolean valid(JSONObject o) throws Exception {
        return ProtocolSchema.errors("contacts", o.toString()).isEmpty();
    }

    /** The book of the examples: Alice (a favourite, two numbers) and Bob, and two recent calls. */
    static CallsBook.Book examples() {
        CallsBook.Book b = new CallsBook.Book();
        CallsBook.Contact a = new CallsBook.Contact("Alice", true);
        a.numbers.add(new CallsBook.Number("+15550100", "mobile"));
        a.numbers.add(new CallsBook.Number("+15550101", "work"));
        CallsBook.Contact bob = new CallsBook.Contact("Bob", false);
        bob.numbers.add(new CallsBook.Number("+15550102", null));
        b.contacts.add(a);
        b.contacts.add(bob);
        b.recent = new ArrayList<>();
        b.recent.add(new CallsBook.Recent("+15550100", "in", "missed", 1766070000, "SIM 1"));
        b.recent.add(new CallsBook.Recent(null, "in", "answered", 1766060000, null));
        return b;
    }

    @Test
    public void everyExampleIsValidAndTheListIsTheExamplesOwn() throws Exception {
        for (String n : CallsFakes.examples("contacts")) {
            assertTrue(n, valid(CallsFakes.example("contacts", n)));
        }
        List<JSONObject> got = CallsBook.answer(examples(), null);
        assertEquals(1, got.size());
        JSONObject one = got.get(0);
        assertTrue(valid(one));
        JSONObject want = CallsFakes.example("contacts", "list");
        assertTrue(CallsFakes.same(want.getJSONArray("contacts").getJSONObject(0),
                one.getJSONArray("contacts").getJSONObject(0)));
        assertTrue(CallsFakes.same(new JSONObject().put("r", want.getJSONArray("recent")),
                new JSONObject().put("r", one.getJSONArray("recent"))));
        // The same book again is the same tag; with it, `same`.
        String tag = one.getString("tag");
        assertEquals(tag, CallsBook.answer(examples(), null).get(0).getString("tag"));
        JSONObject same = CallsBook.answer(examples(), tag).get(0);
        assertEquals("same", same.getString("state"));
        assertTrue(valid(same));
        // A change is another tag.
        CallsBook.Book other = examples();
        other.contacts.remove(1);
        assertFalse(tag.equals(CallsBook.answer(other, null).get(0).getString("tag")));
        // No call log: `recent` is left out, not empty, and that too is another tag.
        other = examples();
        other.recent = null;
        JSONObject noLog = CallsBook.answer(other, null).get(0);
        assertFalse(noLog.has("recent"));
        assertFalse(tag.equals(noLog.getString("tag")));
    }

    @Test
    public void aBigBookComesInPartsThatEachFitALine() throws Exception {
        CallsBook.Book b = new CallsBook.Book();
        for (int i = 0; i < 6000; i++) {
            CallsBook.Contact c = new CallsBook.Contact("Контакт с длинным именем номер " + i, i % 50 == 0);
            c.numbers.add(new CallsBook.Number("+7901" + String.format("%07d", i), "mobile"));
            c.numbers.add(new CallsBook.Number("+7495" + String.format("%07d", i), "work"));
            b.contacts.add(c);
        }
        List<JSONObject> parts = CallsBook.answer(b, null);
        assertTrue(parts.size() > 1);
        int total = 0;
        String tag = parts.get(0).getString("tag");
        for (int i = 0; i < parts.size(); i++) {
            JSONObject p = parts.get(i);
            assertTrue(valid(p));
            assertTrue(p.toString().getBytes(StandardCharsets.UTF_8).length < 64 * 1024);
            assertEquals(i, p.getInt("part"));
            assertEquals(parts.size(), p.getInt("parts"));
            assertEquals(tag, p.getString("tag"));
            total += p.getJSONArray("contacts").length();
        }
        assertEquals(CallsBook.MAX_CONTACTS, total);
    }

    @Test
    public void aContactWithoutANumberIsLeftOutAndOneWithoutANameIsItsNumber() throws Exception {
        CallsBook.Book b = new CallsBook.Book();
        b.contacts.add(new CallsBook.Contact("Nobody", false));
        CallsBook.Contact n = new CallsBook.Contact("  ", false);
        n.numbers.add(new CallsBook.Number(" +15550199 ", "other"));
        b.contacts.add(n);
        JSONArray got = CallsBook.answer(b, null).get(0).getJSONArray("contacts");
        assertEquals(1, got.length());
        assertEquals("+15550199", got.getJSONObject(0).getString("name"));
    }

    @Test
    public void onlyAComputerInVoiceGetsTheBookAndAChangeIsToldOnceAMinute() throws Exception {
        CallsFakes.Rig r = new CallsFakes.Rig();
        r.paired.add(FP);
        List<JSONObject> heard = new ArrayList<>();
        Object conn = new Object();
        r.hub.book(CallsBookTest::examples);
        assertTrue(r.hub.joined(conn, FP, true, heard::add));
        JSONObject get = CallsFakes.example("contacts", "get");
        // off, then notify: refused.
        assertEquals("not_allowed", r.hub.contacts(conn, FP, true, get).getString("code"));
        r.hub.set(FP, "notify");
        assertEquals("not_allowed", r.hub.contacts(conn, FP, true, get).getString("code"));
        assertEquals("not_allowed", r.hub.contacts(conn, FP, false, get).getString("code"));
        r.hub.set(FP, "voice");
        // "Show who is calling" off: nobody's name leaves the phone, the book neither.
        assertEquals("not_allowed", r.hub.contacts(conn, FP, true, get).getString("code"));
        r.consent.setWho(true);
        heard.clear();
        assertNull(r.hub.contacts(conn, FP, true, get));
        assertEquals(1, heard.size());
        assertEquals("list", heard.get(0).getString("state"));
        // Nothing of the book in the log: counts only.
        for (String line : r.lines) {
            assertFalse(line, line.contains("Alice") || line.contains("5550"));
        }
        // Without the permission: no_permission.
        r.hub.book(() -> null);
        assertEquals("no_permission", r.hub.contacts(conn, FP, true, get).getString("code"));
        // A change: told at once, the next within the minute only when it is up.
        heard.clear();
        r.hub.bookChanged();
        assertEquals(1, heard.size());
        assertTrue(CallsFakes.same(CallsFakes.example("contacts", "changed"), heard.get(0)));
        r.now += 10_000;
        r.hub.bookChanged();
        assertEquals(1, heard.size());
        r.now += CallsHub.BOOK_EVERY_MS;
        r.hub.bookDue();
        assertEquals(2, heard.size());
        r.hub.bookDue();
        assertEquals(2, heard.size());
    }
}
