package org.sibridge.reader;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class MeosFrameTest {

    private static Card card(long no, int[][] punches) {
        Card c = new Card();
        c.cardNumber = no;
        c.family = Card.FAMILY_SI8;
        for (int[] p : punches) {
            Card.Punch pu = new Card.Punch();
            pu.type = p[0];
            pu.code = p[1];
            pu.timeMs = p[2];
            c.punches.add(pu);
        }
        return c;
    }

    private static int u16(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    private static long u32(byte[] b, int o) {
        return ((long) (b[o] & 0xFF)) | ((long) (b[o + 1] & 0xFF) << 8)
                | ((long) (b[o + 2] & 0xFF) << 16) | ((long) (b[o + 3] & 0xFF) << 24);
    }

    @Test
    public void buildsMeosCompleteCardRecord() {
        Card c = card(999001, new int[][]{
                {Card.TYPE_START, 1, 36000_000},     // 10:00:00.000
                {Card.TYPE_CONTROL, 31, 36480_150},  // 10:08:00.150
                {Card.TYPE_FINISH, 2, 37392_500},    // 10:23:12.500
                {Card.TYPE_CLEAR, 0, 35999_000},     // must be dropped
        });
        byte[] b = MeosFrame.build(c);
        assertNotNull(b);

        assertEquals(64, b[0] & 0xFF);
        assertEquals(3, u16(b, 1));                 // punch count after filtering
        assertEquals(999001, u32(b, 3));
        assertEquals(0, u32(b, 7));
        assertEquals(0, u32(b, 11));
        assertEquals(15 + 3 * 8, b.length);

        // punch 1: start -> code 1, 1/100 s of day
        assertEquals(1, u32(b, 15));
        assertEquals(36000_000 / 10, u32(b, 19));
        // punch 2: control code 31
        assertEquals(31, u32(b, 23));
        assertEquals(36480_150 / 10, u32(b, 27));
        // punch 3: finish -> code 2
        assertEquals(2, u32(b, 31));
        assertEquals(37392_500 / 10, u32(b, 35));
    }

    @Test
    public void checkPunchMapsToCode3() {
        Card c = card(5, new int[][]{
                {Card.TYPE_START, 1, 36000_000},
                {Card.TYPE_CHECK, 0, 36010_000},
                {Card.TYPE_FINISH, 2, 36200_000},
        });
        byte[] b = MeosFrame.build(c);
        assertNotNull(b);
        assertEquals(3, u16(b, 1));
        assertEquals(3, u32(b, 15 + 8));   // check punch is the second record
    }

    @Test
    public void rejectsSinglePunchCard() {
        Card c = card(7, new int[][]{{Card.TYPE_FINISH, 2, 36000_000}});
        assertNull(MeosFrame.build(c));
        assertEquals("samo 1 upotrebljiv punč (MeOS traži najmanje 2)", MeosFrame.why(c));
    }

    @Test
    public void wrapsTimePastMidnightIntoDay() {
        // 25 h into the week would be wrong here, but a time beyond 24 h in the day rolls over
        Card c = card(8, new int[][]{
                {Card.TYPE_START, 1, 36000_000},
                {Card.TYPE_FINISH, 2, 86400_000 + 5000},
        });
        byte[] b = MeosFrame.build(c);
        assertNotNull(b);
        assertEquals(5000 / 10, u32(b, 15 + 8 + 4));   // second record's time
    }
}
