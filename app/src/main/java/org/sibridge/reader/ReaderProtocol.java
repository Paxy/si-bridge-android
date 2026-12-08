package org.sibridge.reader;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Reassembly of the SPORTident Reader BT BLE message stream.
 *
 * Wire format: 4-byte header (uint16 message_id, uint16 payload_length, little endian)
 * followed by the payload. Long messages are wrapped in message 0xA101 whose payload is
 *   byte packet_flag (0x01 first, 0x00 continuation, 0x02 last)
 *   [uint32 total_message_length]   only when flag has the "first" bit
 *   ... rest of the inner message bytes (header included) ...
 */
public class ReaderProtocol {

    public interface MessageSink {
        void onMessage(int messageId, byte[] payload);
    }

    public static final int MSG_SEGMENT = 0xA101;

    private final MessageSink sink;
    private byte[] buf = new byte[0];

    private ByteArrayOutputStream seg = null;
    private long segTotal = -1;

    public ReaderProtocol(MessageSink sink) {
        this.sink = sink;
    }

    public void reset() {
        buf = new byte[0];
        seg = null;
        segTotal = -1;
    }

    public void feed(byte[] data) {
        if (data == null || data.length == 0) return;
        byte[] merged = new byte[buf.length + data.length];
        System.arraycopy(buf, 0, merged, 0, buf.length);
        System.arraycopy(data, 0, merged, buf.length, data.length);

        int pos = 0;
        while (merged.length - pos >= 4) {
            int id = le16(merged, pos);
            int len = le16(merged, pos + 2);
            if (merged.length - pos - 4 < len) break;   // wait for the rest
            byte[] payload = Arrays.copyOfRange(merged, pos + 4, pos + 4 + len);
            pos += 4 + len;
            dispatch(id, payload);
        }
        buf = Arrays.copyOfRange(merged, pos, merged.length);
    }

    private void dispatch(int id, byte[] payload) {
        if (id == MSG_SEGMENT) {
            handleSegment(payload);
        } else {
            sink.onMessage(id, payload);
        }
    }

    private void handleSegment(byte[] p) {
        if (p.length < 1) return;
        int flag = p[0] & 0xFF;
        boolean first = (flag & 0x01) != 0;
        boolean last = (flag & 0x02) != 0;

        if (first) {
            seg = new ByteArrayOutputStream();
            segTotal = (p.length >= 5) ? le32(p, 1) : -1;
            seg.write(p, 5, p.length - 5);
        } else if (seg != null) {
            seg.write(p, 1, p.length - 1);
        } else {
            return; // continuation without a start: drop
        }

        if (last) {
            byte[] whole = seg.toByteArray();
            seg = null;
            emitReassembled(whole);
        }
    }

    private void emitReassembled(byte[] whole) {
        if (whole.length >= 4) {
            int innerId = le16(whole, 0);
            int innerLen = le16(whole, 2);
            if (4 + innerLen == whole.length) {
                dispatch(innerId, Arrays.copyOfRange(whole, 4, whole.length));
                return;
            }
        }
        // Unknown layout: hand the raw bytes to the sink with id 0 so they get logged.
        sink.onMessage(0, whole);
    }

    public static int le16(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    public static long le32(byte[] b, int o) {
        return ((long) (b[o] & 0xFF))
                | ((long) (b[o + 1] & 0xFF) << 8)
                | ((long) (b[o + 2] & 0xFF) << 16)
                | ((long) (b[o + 3] & 0xFF) << 24);
    }

    public static byte[] frame(int messageId, byte[] payload) {
        int n = (payload == null) ? 0 : payload.length;
        byte[] out = new byte[4 + n];
        out[0] = (byte) (messageId & 0xFF);
        out[1] = (byte) ((messageId >> 8) & 0xFF);
        out[2] = (byte) (n & 0xFF);
        out[3] = (byte) ((n >> 8) & 0xFF);
        if (n > 0) System.arraycopy(payload, 0, out, 4, n);
        return out;
    }
}
