// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What the gallery lists: this phone's photos and videos, newest first, and the albums (folders) they are in. Plain
 * Java, for JVM tests; GalleryStore reads them from MediaStore or from what the system picker returned.
 */
final class GalleryList {
    private GalleryList() {
    }

    /** One photo or video. {@code uri} is a content:// link to the file itself. */
    static final class Item {
        final String uri, mime, name, albumId, albumName;
        final boolean video;
        /** When it was taken (else added), ms since 1970; 0 when unknown. */
        final long takenMs;
        final long durationMs;
        /** MediaStore's id, -1 for a file that came from the picker. */
        final long id;
        /** A photo's turn (EXIF orientation as MediaStore keeps it: 0, 90, 180, 270), for the older thumbnails. */
        final int orientation;

        Item(String uri, long id, String mime, String name, long takenMs, String albumId, String albumName, long durationMs) {
            this(uri, id, mime, name, takenMs, albumId, albumName, durationMs, 0);
        }

        Item(String uri, long id, String mime, String name, long takenMs, String albumId, String albumName, long durationMs,
                int orientation) {
            this.uri = uri;
            this.id = id;
            this.mime = mime == null ? "" : mime;
            this.name = name == null ? "" : name;
            this.takenMs = takenMs;
            this.albumId = albumId == null ? "" : albumId;
            this.albumName = albumName == null ? "" : albumName;
            this.durationMs = durationMs;
            this.orientation = orientation;
            this.video = isVideo(this.mime);
        }
    }

    /** An album: its items' folder, how many there are, and the newest as its cover. */
    static final class Album {
        final String id, name;
        final int count;
        final Item cover;

        Album(String id, String name, int count, Item cover) {
            this.id = id;
            this.name = name;
            this.count = count;
            this.cover = cover;
        }
    }

    static boolean isVideo(String mime) {
        return mime != null && mime.startsWith("video/");
    }

    /** The raw formats MediaStore names, whatever camera they come from. */
    private static final Set<String> RAW = new HashSet<>(Arrays.asList("image/x-adobe-dng", "image/x-canon-cr2",
            "image/x-canon-cr3", "image/x-fuji-raf", "image/x-nikon-nef", "image/x-nikon-nrw", "image/x-olympus-orf",
            "image/x-panasonic-rw2", "image/x-pentax-pef", "image/x-samsung-srw", "image/x-sony-arw"));

    /**
     * A camera set to "raw + JPEG" keeps every shot twice, and both came up in the gallery and one after the other on
     * the TV. The raw one is left out where the same album has the shot as an ordinary photo; a raw photo on its own
     * stays, there is nothing else to show of it.
     */
    static List<Item> withoutRawTwins(List<Item> items) {
        Set<String> shots = new HashSet<>();
        for (Item it : items) if (!it.video && !isRaw(it)) shots.add(shot(it));
        List<Item> out = new ArrayList<>(items.size());
        for (Item it : items) if (!isRaw(it) || !shots.contains(shot(it))) out.add(it);
        return out;
    }

    private static boolean isRaw(Item it) {
        return RAW.contains(it.mime.toLowerCase(Locale.ROOT));
    }

    /** What the files of one shot share: PXL_1.RAW-01.COVER.jpg and PXL_1.RAW-02.ORIGINAL.dng, or 1.jpg and 1.dng. */
    private static String shot(Item it) {
        int dot = it.name.indexOf('.');
        return it.albumId + "/" + (dot > 0 ? it.name.substring(0, dot) : it.name);
    }

    /** Newest first; the same moment keeps the higher MediaStore id (added later) first, then the order given. */
    static List<Item> newestFirst(List<Item> items) {
        List<Item> out = new ArrayList<>(items);
        // a stable sort: the picker's own order stays for items with no date
        Collections.sort(out, (a, b) -> {
            if (a.takenMs != b.takenMs) return a.takenMs > b.takenMs ? -1 : 1;
            return Long.compare(b.id, a.id);
        });
        return out;
    }

    /** The albums of {@code sorted} (newest first): the one with the newest item first, each with its newest as cover. */
    static List<Album> albums(List<Item> sorted) {
        Map<String, List<Item>> by = new LinkedHashMap<>();
        for (Item i : sorted) {
            if (i.albumId.isEmpty()) continue;
            List<Item> l = by.get(i.albumId);
            if (l == null) by.put(i.albumId, l = new ArrayList<>());
            l.add(i);
        }
        List<Album> out = new ArrayList<>();
        for (List<Item> l : by.values()) {
            Item first = l.get(0);
            out.add(new Album(first.albumId, first.albumName.isEmpty() ? first.albumId : first.albumName, l.size(), first));
        }
        return out;
    }

    /** The items of one album; all of them for a null or empty {@code albumId}. */
    static List<Item> in(List<Item> sorted, String albumId) {
        if (albumId == null || albumId.isEmpty()) return sorted;
        List<Item> out = new ArrayList<>();
        for (Item i : sorted) if (albumId.equals(i.albumId)) out.add(i);
        return out;
    }

    /** Whether screenshots are in the gallery's list of everything. On unless switched off. */
    static final String SCREENSHOTS = "gallery_screenshots";

    /** The folder screenshots go to is called so on every phone, whatever its language. */
    static boolean isScreenshots(String albumName) {
        return "Screenshots".equalsIgnoreCase(albumName);
    }

    static List<Item> withoutScreenshots(List<Item> items) {
        List<Item> out = new ArrayList<>(items.size());
        for (Item i : items) if (!isScreenshots(i.albumName)) out.add(i);
        return out;
    }

    /** Where the item with link {@code uri} is in {@code items}, -1 when it is not there. */
    static int find(List<Item> items, String uri) {
        if (uri == null) return -1;
        for (int i = 0; i < items.size(); i++) if (uri.equals(items.get(i).uri)) return i;
        return -1;
    }

    /** Whether two lists hold the same files in the same order (a list read again, unchanged). */
    static boolean sameFiles(List<Item> a, List<Item> b) {
        if (a == b) return true;
        if (a == null || b == null || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (!a.get(i).uri.equals(b.get(i).uri)) return false;
        return true;
    }

    /** The links picked before and not now: their kept grants are given back (Android keeps only so many). */
    static List<String> dropped(List<String> before, List<String> now) {
        List<String> out = new ArrayList<>();
        for (String u : before) if (!u.isEmpty() && !now.contains(u) && !out.contains(u)) out.add(u);
        return out;
    }

    /**
     * One line of the grid: a day's heading ({@code header}, {@code day} its first moment) or up to a row's worth of
     * that day's items, positions {@code start} to {@code end} (exclusive) in the list.
     */
    static final class Row {
        final boolean header;
        final long day;
        final int start, end;

        Row(boolean header, long day, int start, int end) {
            this.header = header;
            this.day = day;
            this.start = start;
            this.end = end;
        }
    }

    /**
     * The grid's lines for {@code sorted} (newest first) in rows of {@code columns}: each day under its heading, a
     * day's row never shared with the next day. Items with no date (some picked files) come under no heading.
     */
    static List<Row> rows(List<Item> sorted, int columns, java.util.TimeZone zone) {
        List<Row> out = new ArrayList<>();
        java.util.Calendar cal = java.util.Calendar.getInstance(zone, Locale.ROOT);
        int i = 0;
        while (i < sorted.size()) {
            long day = dayOf(sorted.get(i).takenMs, cal);
            int end = i;
            while (end < sorted.size() && dayOf(sorted.get(end).takenMs, cal) == day) end++;
            if (day != 0) out.add(new Row(true, day, i, i));
            for (int r = i; r < end; r += columns) out.add(new Row(false, day, r, Math.min(end, r + columns)));
            i = end;
        }
        return out;
    }

    /** The first moment of {@code ms}'s day in {@code cal}'s zone; 0 for no date. */
    static long dayOf(long ms, java.util.Calendar cal) {
        if (ms <= 0) return 0;
        cal.setTimeInMillis(ms);
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    /** Which row of {@code rows} holds position {@code p}; -1 when none. */
    static int rowOf(List<Row> rows, int p) {
        for (int r = 0; r < rows.size(); r++) {
            Row row = rows.get(r);
            if (!row.header && p >= row.start && p < row.end) return r;
        }
        return -1;
    }

    /** A video's length on its thumbnail: "0:07", "12:30", "1:02:03". */
    static String duration(long ms) {
        long s = Math.max(0, ms) / 1000;
        if (s >= 3600) return String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60);
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }
}
