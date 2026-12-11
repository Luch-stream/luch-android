// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * TLV8, the format of HomeKit's pairing messages (AirPlay 2's {@code /pair-setup} and {@code /pair-verify} bodies): a
 * type byte, a length byte and up to 255 bytes; a longer value is split into items of the same type one after another,
 * joined again when read. As luch-linux's airplay/tlv.rs. Plain Java.
 */
final class Tlv8 {
    static final int METHOD = 0x00, IDENTIFIER = 0x01, SALT = 0x02, PUBLIC_KEY = 0x03, PROOF = 0x04,
            ENCRYPTED_DATA = 0x05, STATE = 0x06, ERROR = 0x07, RETRY_DELAY = 0x08, SIGNATURE = 0x0a, FLAGS = 0x13;
    // RETRY_DELAY: with ERR_BACKOFF, how many seconds the device refuses new tries (an integer, little endian)

    /** {@code FLAGS}: pair for this session only, with the fixed code 3939 (no code shown, nothing kept). */
    static final int TRANSIENT = 0x10;

    /** The device's {@code ERROR} codes. */
    static final int ERR_AUTHENTICATION = 2, ERR_BACKOFF = 3, ERR_MAX_PEERS = 4, ERR_MAX_TRIES = 5,
            ERR_UNAVAILABLE = 6, ERR_BUSY = 7;

    private Tlv8() {
    }

    /** One item: its type and value. */
    static final class Item {
        final int type;
        final byte[] value;

        Item(int type, byte[] value) {
            this.type = type;
            this.value = value;
        }
    }

    static Item item(int type, byte[] value) {
        return new Item(type, value);
    }

    static Item item(int type, int oneByte) {
        return new Item(type, new byte[]{(byte) oneByte});
    }

    static byte[] write(Item... items) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Item it : items) {
            if (it.value.length == 0) {
                out.write(it.type);
                out.write(0);
            }
            for (int at = 0; at < it.value.length; at += 255) {
                int n = Math.min(255, it.value.length - at);
                out.write(it.type);
                out.write(n);
                out.write(it.value, at, n);
            }
        }
        return out.toByteArray();
    }

    /** The items of a message in order, the parts of a long value joined. */
    static List<Item> read(byte[] b) throws IOException {
        List<Item> out = new ArrayList<>();
        boolean lastFull = false;
        for (int i = 0; i < b.length; ) {
            if (i + 2 > b.length) throw new IOException("pairing message cut short");
            int t = b[i] & 0xFF, n = b[i + 1] & 0xFF;
            if (i + 2 + n > b.length) throw new IOException("pairing message cut short");
            byte[] v = Arrays.copyOfRange(b, i + 2, i + 2 + n);
            Item last = out.isEmpty() ? null : out.get(out.size() - 1);
            if (last != null && last.type == t && lastFull) {
                byte[] joined = Arrays.copyOf(last.value, last.value.length + n);
                System.arraycopy(v, 0, joined, last.value.length, n);
                out.set(out.size() - 1, new Item(t, joined));
            } else {
                out.add(new Item(t, v));
            }
            lastFull = n == 255;
            i += 2 + n;
        }
        return out;
    }

    /** The value of type {@code t}, null when there is none. */
    static byte[] get(List<Item> items, int t) {
        for (Item it : items) if (it.type == t) return it.value;
        return null;
    }
}
