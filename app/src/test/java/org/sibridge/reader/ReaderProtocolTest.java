package org.sibridge.reader;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

public class ReaderProtocolTest {

    private static byte[] cardPayload(long cardNo, int family, int[][] punches) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        write32(o, cardNo);
        o.write(family);
        write16(o, punches.length);
        for (int[] p : punches) {          // {type, code, timeMs}
            o.write(0x00);                 // control info
            o.write(p[0]);
            write16(o, p[1]);
            write32(o, p[2]);
        }
        return o.toByteArray();
    }

    private static void write16(ByteArrayOutputStream o, int v) {
        o.write(v & 0xFF);
        o.write((v >> 8) & 0xFF);
    }

    private static void write32(ByteArrayOutputStream o, long v) {
        o.write((int) (v & 0xFF));
        o.write((int) ((v >> 8) & 0xFF));
        o.write((int) ((v >> 16) & 0xFF));
        o.write((int) ((v >> 24) & 0xFF));
    }

    private static byte[] frame(int id, byte[] payload) {
        return ReaderProtocol.frame(id, payload);
    }

    @Test
    public void decodesSingleCompleteCardMessage() {
        List<int[]> got = new ArrayList<>();
        ReaderProtocol proto = new ReaderProtocol((id, payload) -> {
            assertEquals(BleClientConstants.MSG_CARD_COMPLETE, id);
            got.add(new int[]{(int) payload.length});
        });
        int[][] punches = {
                {Card.TYPE_START, 1, 36000_000},
                {Card.TYPE_CONTROL, 31, 36480_000},
                {Card.TYPE_FINISH, 2, 37000_500},
        };
        proto.feed(frame(0x1103, cardPayload(812345, Card.FAMILY_SI8, punches)));
        assertEquals(1, got.size());
    }

    @Test
    public void splitsMessagesAcrossNotifications() {
        final Card[] out = new Card[1];
        ReaderProtocol proto = new ReaderProtocol((id, payload) -> {
            if (id == 0x1103) out[0] = Card.decode(payload);
        });
        int[][] punches = {{Card.TYPE_START, 1, 36000_000}, {Card.TYPE_FINISH, 2, 37999_990}};
        byte[] full = frame(0x1103, cardPayload(4242, Card.FAMILY_SI9, punches));
        // feed byte by byte, worst case fragmentation
        for (byte b : full) proto.feed(new byte[]{b});

        assertNotNull(out[0]);
        assertEquals(4242, out[0].cardNumber);
        assertEquals(2, out[0].punches.size());
        assertEquals(37999_990L, out[0].punches.get(1).timeMs);
    }

    @Test
    public void reassemblesSegmentedWrapper() {
        final List<Integer> ids = new ArrayList<>();
        final Card[] out = new Card[1];
        ReaderProtocol proto = new ReaderProtocol((id, payload) -> {
            ids.add(id);
            if (id == 0x1103) out[0] = Card.decode(payload);
        });

        int[][] punches = new int[40][];
        punches[0] = new int[]{Card.TYPE_START, 1, 36000_000};
        for (int k = 1; k < 39; k++) punches[k] = new int[]{Card.TYPE_CONTROL, 31 + k, 36000_000 + k * 20000};
        punches[39] = new int[]{Card.TYPE_FINISH, 2, 37300_000};

        byte[] inner = frame(0x1103, cardPayload(777, Card.FAMILY_SI8, punches));
        // split inner into 3 chunks and wrap them
        int cut1 = 100, cut2 = 200;
        ByteArrayOutputStream first = new ByteArrayOutputStream();
        first.write(0x01);
        write32(first, inner.length);
        first.write(inner, 0, cut1);

        ByteArrayOutputStream mid = new ByteArrayOutputStream();
        mid.write(0x00);
        mid.write(inner, cut1, cut2 - cut1);

        ByteArrayOutputStream last = new ByteArrayOutputStream();
        last.write(0x02);
        last.write(inner, cut2, inner.length - cut2);

        proto.feed(frame(ReaderProtocol.MSG_SEGMENT, first.toByteArray()));
        proto.feed(frame(ReaderProtocol.MSG_SEGMENT, mid.toByteArray()));
        proto.feed(frame(ReaderProtocol.MSG_SEGMENT, last.toByteArray()));

        assertNotNull(out[0]);
        assertEquals(777, out[0].cardNumber);
        assertEquals(40, out[0].punches.size());
        assertEquals(Card.TYPE_FINISH, out[0].punches.get(39).type);
    }

    @Test
    public void ignoresIncompleteTailUntilRestArrives() {
        final List<Integer> ids = new ArrayList<>();
        ReaderProtocol proto = new ReaderProtocol((id, payload) -> ids.add(id));
        byte[] f = frame(0x010E, new byte[]{1, 2, 3, 4});
        proto.feed(new byte[]{f[0], f[1], f[2]});
        assertTrue(ids.isEmpty());
        proto.feed(new byte[]{f[3], f[4], f[5]});
        assertTrue(ids.isEmpty());
        proto.feed(new byte[]{f[6], f[7]});
        assertEquals(1, ids.size());
    }
}
