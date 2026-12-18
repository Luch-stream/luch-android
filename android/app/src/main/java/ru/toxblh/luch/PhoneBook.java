// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.database.Cursor;
import android.os.Handler;
import android.os.Looper;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.util.Log;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The phone's own contacts and call log, read for {@link CallsBook} (PROTOCOL.md 4r, "Contacts and recent calls"): the
 * contacts only with {@code READ_CONTACTS}, the call log only with {@code READ_CALL_LOG}, which Google Play's build
 * does not declare. Its counts are all that is logged.
 */
final class PhoneBook implements CallsBook.Source {
    private final Context c;

    PhoneBook(Context c) {
        this.c = c.getApplicationContext();
    }

    @Override
    public CallsBook.Book read() {
        if (!Calls.granted(c, Calls.CONTACTS)) return null;
        CallsBook.Book book = new CallsBook.Book();
        ContentResolver r = c.getContentResolver();
        Map<Long, CallsBook.Contact> byId = new LinkedHashMap<>();
        String[] cols = {Phone.CONTACT_ID, Phone.DISPLAY_NAME_PRIMARY, Phone.NUMBER, Phone.TYPE, Phone.LABEL,
                Phone.STARRED};
        try (Cursor q = r.query(Phone.CONTENT_URI, cols, null, null,
                Phone.DISPLAY_NAME_PRIMARY + " COLLATE LOCALIZED ASC")) {
            while (q != null && q.moveToNext()) {
                long id = q.getLong(0);
                CallsBook.Contact one = byId.get(id);
                if (one == null) {
                    if (byId.size() == CallsBook.MAX_CONTACTS) continue;
                    one = new CallsBook.Contact(q.getString(1), q.getInt(5) != 0);
                    byId.put(id, one);
                }
                String n = q.getString(2);
                if (n == null || n.trim().isEmpty()) continue;
                boolean again = false;
                for (CallsBook.Number m : one.numbers) again |= m.n.replaceAll("[^0-9+]", "")
                        .equals(n.replaceAll("[^0-9+]", ""));
                if (!again) one.numbers.add(new CallsBook.Number(n, kind(q.getInt(3), q.getString(4))));
            }
        } catch (RuntimeException e) {   // a provider that refuses: no contacts rather than a crash
            Log.w(LuchService.TAG, "calls: the contacts could not be read: " + e.getClass().getSimpleName());
            return null;
        }
        book.contacts.addAll(byId.values());
        if (Calls.granted(c, Calls.CALL_LOG)) book.recent = recent(r);
        Log.i(LuchService.TAG, "calls: the book read: " + book.contacts.size() + " contacts, "
                + (book.recent == null ? "no call log" : book.recent.size() + " recent calls"));
        return book;
    }

    static String kind(int type, String label) {
        switch (type) {
            case Phone.TYPE_MOBILE: return "mobile";
            case Phone.TYPE_HOME: return "home";
            case Phone.TYPE_WORK:
            case Phone.TYPE_WORK_MOBILE: return "work";
            case Phone.TYPE_MAIN: return "main";
            case Phone.TYPE_CUSTOM: return label != null && !label.trim().isEmpty() ? label : "other";
            default: return "other";
        }
    }

    private static java.util.List<CallsBook.Recent> recent(ContentResolver r) {
        java.util.List<CallsBook.Recent> out = new java.util.ArrayList<>();
        String[] cols = {CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION,
                CallLog.Calls.NUMBER_PRESENTATION};
        try (Cursor q = r.query(CallLog.Calls.CONTENT_URI, cols, null, null, CallLog.Calls.DATE + " DESC")) {
            while (q != null && q.moveToNext() && out.size() < CallsBook.MAX_RECENT) {
                String dir, end;
                switch (q.getInt(1)) {
                    case CallLog.Calls.INCOMING_TYPE: dir = "in"; end = "answered"; break;
                    case CallLog.Calls.OUTGOING_TYPE: dir = "out"; end = q.getLong(3) > 0 ? "answered" : "missed"; break;
                    case CallLog.Calls.MISSED_TYPE:
                    case CallLog.Calls.VOICEMAIL_TYPE: dir = "in"; end = "missed"; break;
                    case CallLog.Calls.REJECTED_TYPE:
                    case CallLog.Calls.BLOCKED_TYPE: dir = "in"; end = "declined"; break;
                    default: continue;
                }
                String n = q.getInt(4) == CallLog.Calls.PRESENTATION_ALLOWED ? q.getString(0) : null;
                out.add(new CallsBook.Recent(n, dir, end, q.getLong(2) / 1000, null));
            }
        } catch (RuntimeException e) {
            Log.w(LuchService.TAG, "calls: the call log could not be read: " + e.getClass().getSimpleName());
            return null;
        }
        return out;
    }

    /** Tells {@code changed} whenever the contacts or the call log change (the hub keeps it to once a minute). */
    void watch(Runnable changed) {
        ContentObserver o = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override
            public void onChange(boolean self) {
                changed.run();
            }
        };
        ContentResolver r = c.getContentResolver();
        try {
            r.registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true, o);
            r.registerContentObserver(CallLog.Calls.CONTENT_URI, true, o);
        } catch (RuntimeException e) {   // SecurityException without the permission on some firmwares
            Log.i(LuchService.TAG, "calls: the book is not watched: " + e.getClass().getSimpleName());
        }
    }
}
