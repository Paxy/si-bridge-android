package org.sibridge.reader;

import java.util.ArrayList;
import java.util.List;

/** One SI-Card as read out by the Reader BT. */
public class Card {

    public static final int FAMILY_SI9 = 1;
    public static final int FAMILY_SI8 = 2;
    public static final int FAMILY_PCARD = 4;
    public static final int FAMILY_SIAC = 15;

    public static final int TYPE_UNDEFINED = 0;
    public static final int TYPE_CLEAR = 1;
    public static final int TYPE_CHECK = 2;
    public static final int TYPE_START = 3;
    public static final int TYPE_START_RESERVE = 4;
    public static final int TYPE_FINISH = 5;
    public static final int TYPE_FINISH_RESERVE = 6;
    public static final int TYPE_CONTROL = 7;

    public static class Punch {
        public int controlInfo;   // bit5 punching mode, bits6..7 radio mode
        public int type;
        public int code;
        public long timeMs;       // ms since Sunday 00:00:00
    }

    public long cardNumber;
    public int family;
    public final List<Punch> punches = new ArrayList<>();

    public static Card decode(byte[] p) {
        if (p == null || p.length < 7) return null;
        Card c = new Card();
        c.cardNumber = ReaderProtocol.le32(p, 0);
        c.family = p[4] & 0xFF;
        int n = ReaderProtocol.le16(p, 5);
        int off = 7;
        if (p.length < off + n * 8) {
            // truncated payload: decode what we can, caller logs the mismatch
            n = Math.max(0, (p.length - off) / 8);
        }
        for (int k = 0; k < n; k++) {
            Punch pu = new Punch();
            pu.controlInfo = p[off] & 0xFF;
            pu.type = p[off + 1] & 0xFF;
            pu.code = ReaderProtocol.le16(p, off + 2);
            pu.timeMs = ReaderProtocol.le32(p, off + 4);
            c.punches.add(pu);
            off += 8;
        }
        return c;
    }

    public static String familyName(int f) {
        switch (f) {
            case FAMILY_SI9: return "SI-Card9";
            case FAMILY_SI8: return "SI-Card8";
            case FAMILY_PCARD: return "SI-pCard";
            case FAMILY_SIAC: return "SIAC";
            default: return "fam " + f;
        }
    }

    public String describe() {
        StringBuilder sb = new StringBuilder();
        sb.append('#').append(cardNumber).append(' ').append(familyName(family))
          .append(" punches=").append(punches.size());
        for (Punch pu : punches) {
            sb.append("\n   type=").append(pu.type).append(" code=").append(pu.code)
              .append(" t=").append(fmt(pu.timeMs));
        }
        return sb.toString();
    }

    private static String fmt(long ms) {
        long msDay = ms % 86400000L;
        long s = msDay / 1000L;
        return String.format("%02d:%02d:%02d.%03d", s / 3600, (s % 3600) / 60, s % 60, msDay % 1000);
    }

    /** Identity used for duplicate suppression. */
    public String key() {
        long last = punches.isEmpty() ? 0 : punches.get(punches.size() - 1).timeMs;
        return cardNumber + "/" + punches.size() + "/" + last;
    }
}
