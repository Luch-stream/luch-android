// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/**
 * The phone's contacts and recent calls for the copy a computer in {@code voice} keeps (PROTOCOL.md 4r, "Contacts and
 * recent calls"): what {@code contacts} says, in parts that each fit a line. Plain logic, JVM-tested
 * ({@code CallsBookTest}); the reading is {@link PhoneBook}'s.
 *
 * <p>Nothing here is logged: a book is told in the log by its counts only.
 */
final class CallsBook {
    static final int MAX_CONTACTS = 5000, MAX_RECENT = 100, MAX_NUMBERS = 20;
    /** What a part may hold: the 64 KiB of a line, less room for the fields around the lists. */
    static final int PART_BYTES = 60 * 1024;

    static final class Number {
        final String n, kind;

        Number(String n, String kind) {
            this.n = n;
            this.kind = kind;
        }
    }

    static final class Contact {
        final String name;
        final List<Number> numbers = new ArrayList<>();
        final boolean star;

        Contact(String name, boolean star) {
            this.name = name;
            this.star = star;
        }
    }

    static final class Recent {
        /** Null when withheld. */
        final String number;
        /** {@code in} or {@code out}. */
        final String dir;
        /** {@code missed}, {@code declined} or {@code answered}. */
        final String end;
        /** Unix seconds. */
        final long at;
        final String line;

        Recent(String number, String dir, String end, long at, String line) {
            this.number = number;
            this.dir = dir;
            this.end = end;
            this.at = at;
            this.line = line;
        }
    }

    /** What the phone has: contacts with a number, and recent calls (null: the phone may not read its call log). */
    static final class Book {
        final List<Contact> contacts = new ArrayList<>();
        List<Recent> recent;
    }

    /** Where the book comes from: null when the phone may not read its contacts. */
    interface Source {
        Book read();
    }

    private CallsBook() {
    }

    private static String cut(String s, int max) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        return t.length() <= max ? t : t.substring(0, max);
    }

    static JSONObject contact(Contact c) throws JSONException {
        JSONArray numbers = new JSONArray();
        for (Number n : c.numbers) {
            String num = cut(n.n, 64);
            if (num == null) continue;
            JSONObject o = new JSONObject().put("n", num);
            String kind = cut(n.kind, 60);
            if (kind != null) o.put("kind", kind);
            numbers.put(o);
            if (numbers.length() == MAX_NUMBERS) break;
        }
        String name = cut(c.name, 200);
        if (numbers.length() == 0) return null;
        JSONObject o = new JSONObject().put("name", name != null ? name : numbers.getJSONObject(0).getString("n"))
                .put("numbers", numbers);
        if (c.star) o.put("star", true);
        return o;
    }

    static JSONObject recent(Recent r) throws JSONException {
        JSONObject o = new JSONObject().put("dir", r.dir).put("end", r.end).put("at", Math.max(0, r.at));
        String n = cut(r.number, 64);
        if (n != null) o.put("number", n);
        String line = cut(r.line, 100);
        if (line != null) o.put("line", line);
        return o;
    }

    private static int bytes(JSONObject o) {
        return o.toString().getBytes(StandardCharsets.UTF_8).length + 1;
    }

    /** The tag: the same content, the same tag (a hash of the lists as they go out). */
    static String tag(List<JSONObject> contacts, List<JSONObject> recent) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            for (JSONObject c : contacts) d.update((c.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            d.update(recent == null ? new byte[]{0} : new byte[]{1});
            if (recent != null) for (JSONObject r : recent) d.update((r.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            byte[] h = d.digest();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 12; i++) sb.append(String.format("%02x", h[i] & 0xff));
            return sb.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * The answer to a {@code get} whose copy has tag {@code have} (null: none): {@code same}, or the list in parts.
     * The recent calls go in the first part; the contacts fill the parts in order.
     */
    static List<JSONObject> answer(Book book, String have) throws JSONException {
        List<JSONObject> contacts = new ArrayList<>();
        for (Contact c : book.contacts) {
            JSONObject o = contact(c);
            if (o != null) contacts.add(o);
            if (contacts.size() == MAX_CONTACTS) break;
        }
        List<JSONObject> recent = null;
        if (book.recent != null) {
            recent = new ArrayList<>();
            for (Recent r : book.recent) {
                recent.add(recent(r));
                if (recent.size() == MAX_RECENT) break;
            }
        }
        String tag = tag(contacts, recent);
        List<JSONObject> out = new ArrayList<>();
        if (tag.equals(have)) {
            out.add(new JSONObject().put("t", "contacts").put("state", "same").put("tag", tag));
            return out;
        }
        List<JSONArray> parts = new ArrayList<>();
        JSONArray part = new JSONArray();
        int size = 0;
        if (recent != null) for (JSONObject r : recent) size += bytes(r);
        for (JSONObject c : contacts) {
            int b = bytes(c);
            if (part.length() > 0 && size + b > PART_BYTES) {
                parts.add(part);
                part = new JSONArray();
                size = 0;
            }
            part.put(c);
            size += b;
        }
        parts.add(part);
        for (int i = 0; i < parts.size(); i++) {
            JSONObject o = new JSONObject().put("t", "contacts").put("state", "list").put("tag", tag)
                    .put("part", i).put("parts", parts.size()).put("contacts", parts.get(i));
            if (i == 0 && recent != null) o.put("recent", new JSONArray(recent));
            out.add(o);
        }
        return out;
    }

    static JSONObject changed() {
        try {
            return new JSONObject().put("t", "contacts").put("state", "changed");
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** The tag a {@code get} says it has, or null. */
    static String have(JSONObject msg) {
        String h = msg.optString("have", "");
        return h.matches("[A-Za-z0-9_-]{1,64}") ? h : null;
    }
}
