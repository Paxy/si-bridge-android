package org.sibridge.reader;

import java.util.ArrayList;
import java.util.List;

/**
 * Encodes a read card into the MeOS "online punch" TCP record:
 *
 *   15 byte header, little endian
 *     byte  0  Type    = 0x40 (64)  -> record carries a complete card
 *     uint16   CodeNo  = number of punches (2..192)
 *     uint32   SICardNo
 *     uint32   CodeDay  = 0 (ignored on this path)
 *     uint32   CodeTime = 0 (must be 0)
 *   then CodeNo * 8 bytes: { uint32 Code; uint32 Time }   Time in 1/100 s of day
 *
 * Punch code convention of MeOS: 1 = start, 2 = finish, 3 = check, otherwise control code.
 */
public class MeosFrame {

    public static final int MSG_COMPLETE_CARD = 64;
    public static final long MS_PER_DAY = 86400000L;

    private MeosFrame() {}

    /** Returns null when the card cannot be represented on this protocol. */
    public static byte[] build(Card c) {
        if (c == null || c.cardNumber <= 0) return null;
        if (c.cardNumber > 0xFFFFFFFFL) return null;

        List<int[]> mapped = new ArrayList<>();  // {code, time100}
        for (Card.Punch p : c.punches) {
            int code;
            switch (p.type) {
                case Card.TYPE_START:   code = 1; break;
                case Card.TYPE_FINISH:  code = 2; break;
                case Card.TYPE_CHECK:   code = 3; break;
                case Card.TYPE_CONTROL: code = p.code; break;
                default: continue;      // clear, reserves, undefined
            }
            long msDay = p.timeMs % MS_PER_DAY;
            int t = (int) (msDay / 10L);
            mapped.add(new int[]{code, t});
        }
        // MeOS only accepts 2..192 punches on a complete-card record.
        if (mapped.size() < 2 || mapped.size() > 192) return null;

        byte[] out = new byte[15 + 8 * mapped.size()];
        out[0] = (byte) MSG_COMPLETE_CARD;
        put16(out, 1, mapped.size());
        put32(out, 3, c.cardNumber);
        put32(out, 7, 0);
        put32(out, 11, 0);
        int o = 15;
        for (int[] m : mapped) {
            put32(out, o, m[0]);
            put32(out, o + 4, m[1]);
            o += 8;
        }
        return out;
    }

    /** Human readable explanation why build() returned null. */
    public static String why(Card c) {
        if (c == null) return "card was not read";
        if (c.cardNumber <= 0) return "card number is 0";
        int usable = 0;
        for (Card.Punch p : c.punches) {
            if (p.type == Card.TYPE_START || p.type == Card.TYPE_FINISH
                    || p.type == Card.TYPE_CHECK || p.type == Card.TYPE_CONTROL) usable++;
        }
        if (usable < 2) return "usable punches: " + usable + " (MeOS requires at least 2)";
        if (usable > 192) return "usable punches: " + usable + " (MeOS accepts at most 192)";
        return "unknown reason";
    }

    public static void put16(byte[] b, int o, int v) {
        b[o] = (byte) (v & 0xFF);
        b[o + 1] = (byte) ((v >> 8) & 0xFF);
    }

    public static void put32(byte[] b, int o, long v) {
        b[o] = (byte) (v & 0xFF);
        b[o + 1] = (byte) ((v >> 8) & 0xFF);
        b[o + 2] = (byte) ((v >> 16) & 0xFF);
        b[o + 3] = (byte) ((v >> 24) & 0xFF);
    }
}
