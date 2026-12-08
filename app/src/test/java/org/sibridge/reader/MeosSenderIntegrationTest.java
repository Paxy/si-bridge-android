package org.sibridge.reader;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.DataInputStream;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs the real MeosSender against a socket that parses exactly like MeOS's MonitorTCPSI:
 * 15-byte header, and for Type 64 one additional read of 8 * CodeNo bytes.
 */
public class MeosSenderIntegrationTest {

    private static class Parsed {
        int type, codeNo;
        long cardNo;
        long[] codes = new long[0];
        long[] times = new long[0];
        byte[] raw;
    }

    private static Parsed parseLikeMeos(InputStream in) throws Exception {
        DataInputStream d = new DataInputStream(in);
        byte[] head = new byte[15];
        d.readFully(head);
        Parsed p = new Parsed();
        p.type = head[0] & 0xFF;
        p.codeNo = (head[1] & 0xFF) | ((head[2] & 0xFF) << 8);
        p.cardNo = ((long) (head[3] & 0xFF)) | ((long) (head[4] & 0xFF) << 8)
                | ((long) (head[5] & 0xFF) << 16) | ((long) (head[6] & 0xFF) << 24);
        p.codes = new long[p.codeNo];
        p.times = new long[p.codeNo];
        byte[] block = new byte[8 * p.codeNo];
        d.readFully(block);   // MeOS does a single recv(); readFully proves the bytes arrive as one stream
        for (int k = 0; k < p.codeNo; k++) {
            int o = k * 8;
            p.codes[k] = ((long) (block[o] & 0xFF)) | ((long) (block[o + 1] & 0xFF) << 8)
                    | ((long) (block[o + 2] & 0xFF) << 16) | ((long) (block[o + 3] & 0xFF) << 24);
            p.times[k] = ((long) (block[o + 4] & 0xFF)) | ((long) (block[o + 5] & 0xFF) << 8)
                    | ((long) (block[o + 6] & 0xFF) << 16) | ((long) (block[o + 7] & 0xFF) << 24);
        }
        p.raw = block;
        return p;
    }

    @Test
    public void sendsCardThatMeosStyleParserAccepts() throws Exception {
        ServerSocket server = new ServerSocket(0);
        final int port = server.getLocalPort();
        final AtomicReference<Parsed> got = new AtomicReference<>();
        final AtomicReference<Exception> failure = new AtomicReference<>();

        Thread acceptor = new Thread(() -> {
            try (Socket s = server.accept()) {
                s.setSoTimeout(5000);
                got.set(parseLikeMeos(s.getInputStream()));
            } catch (Exception e) {
                failure.set(e);
            }
        });
        acceptor.start();

        final CountDownLatch sent = new CountDownLatch(1);
        final List<String> log = new ArrayList<>();
        MeosSender sender = new MeosSender(new MeosSender.Listener() {
            public void onLog(String line) { log.add(line); }
            public void onSent(Card card) { sent.countDown(); }
            public void onSendFailed(Card card, String reason) { log.add("FAIL " + reason); }
            public void onSkipped(Card card, String reason) { log.add("SKIP " + reason); }
            public void onQueueChanged(List<Card> pending) { }
            public void onConnection(String state) { log.add("CONN " + state); }
        });
        sender.configure("127.0.0.1", port);
        sender.start();

        Card c = new Card();
        c.cardNumber = 912345;
        c.family = Card.FAMILY_SIAC;
        c.punches.add(punch(Card.TYPE_CLEAR, 0, 35000_000));
        c.punches.add(punch(Card.TYPE_CHECK, 0, 35200_000));
        c.punches.add(punch(Card.TYPE_START, 1, 36000_000));
        c.punches.add(punch(Card.TYPE_CONTROL, 45, 36420_330));
        c.punches.add(punch(Card.TYPE_CONTROL, 46, 36990_120));
        c.punches.add(punch(Card.TYPE_FINISH, 2, 37392_500));
        assertTrue(sender.enqueue(c));

        assertTrue("card was not sent: " + log, sent.await(8, TimeUnit.SECONDS));
        acceptor.join(3000);
        sender.stop();

        if (failure.get() != null) throw failure.get();
        Parsed p = got.get();
        assertTrue("the server received nothing", p != null);
        assertEquals(64, p.type);
        assertEquals(5, p.codeNo);              // only Clear is dropped, Check maps to code 3
        assertEquals(912345, p.cardNo);
        assertArrayEquals(new long[]{3, 1, 45, 46, 2}, p.codes);
        assertArrayEquals(new long[]{3_520_000, 3_600_000, 3_642_033, 3_699_012, 3_739_250}, p.times);
        server.close();
    }


    /** No server configured: the card must stay queued, no exception, no crash. */
    @Test
    public void emptyHostKeepsCardQueuedWithoutThrowing() throws Exception {
        final List<String> events = new ArrayList<>();
        final CountDownLatch failed = new CountDownLatch(1);
        MeosSender sender = new MeosSender(new MeosSender.Listener() {
            public void onLog(String line) { events.add("LOG " + line); }
            public void onSent(Card card) { events.add("SENT"); }
            public void onSendFailed(Card card, String reason) { events.add("FAIL " + reason); failed.countDown(); }
            public void onSkipped(Card card, String reason) { events.add("SKIP"); }
            public void onQueueChanged(List<Card> pending) { }
            public void onConnection(String state) { events.add("CONN " + state); }
        });
        sender.configure("", 10000);
        sender.start();
        sender.enqueue(cardWithTwoPunches());

        assertTrue("no failure was reported: " + events, failed.await(8, TimeUnit.SECONDS));
        assertTrue("reason: " + events, events.toString().contains("MeOS IP is not configured"));
        assertEquals(1, sender.pendingCount());
        sender.stop();
    }

    /** A listener that throws (e.g. an Android view touched off the UI thread) must not kill the worker. */
    @Test
    public void listenerExceptionDoesNotKillWorker() throws Exception {
        int freePort;
        try (ServerSocket probe = new ServerSocket(0)) { freePort = probe.getLocalPort(); }

        final CountDownLatch sent = new CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger thrown = new java.util.concurrent.atomic.AtomicInteger();
        MeosSender sender = new MeosSender(new MeosSender.Listener() {
            public void onLog(String line) {
                if (thrown.incrementAndGet() <= 3) throw new IllegalStateException("simulirani UI crash");
            }
            public void onSent(Card card) { sent.countDown(); }
            public void onSendFailed(Card card, String reason) { }
            public void onSkipped(Card card, String reason) { }
            public void onQueueChanged(List<Card> pending) { }
            public void onConnection(String state) { }
        });
        sender.configure("127.0.0.1", freePort);
        sender.start();
        sender.enqueue(cardWithTwoPunches());

        Thread.sleep(700);                       // worker fails, listener throws, worker must survive
        final ServerSocket server = new ServerSocket(freePort);
        Thread acceptor = new Thread(() -> {
            try (Socket s = server.accept()) {
                parseLikeMeos(s.getInputStream());
            } catch (Exception ignored) { }
        });
        acceptor.start();
        sender.kick();

        assertTrue("the worker died after a listener exception", sent.await(20, TimeUnit.SECONDS));
        sender.stop();
        server.close();
    }


    /** probe() must never touch the network on the caller's thread (Android: NetworkOnMainThreadException). */
    @Test
    public void probeRunsOffTheCallingThread() throws Exception {
        final CountDownLatch answered = new CountDownLatch(1);
        final String[] threadName = new String[1];
        final String[] state = new String[1];
        MeosSender sender = new MeosSender(new MeosSender.Listener() {
            public void onLog(String line) { }
            public void onSent(Card card) { }
            public void onSendFailed(Card card, String reason) { }
            public void onSkipped(Card card, String reason) { }
            public void onQueueChanged(List<Card> pending) { }
            public void onConnection(String s) {
                threadName[0] = Thread.currentThread().getName();
                state[0] = s;
                answered.countDown();
            }
        });
        sender.configure("10.255.255.1", 65000);   // unroutable on purpose
        long t0 = System.nanoTime();
        sender.probe();
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        assertTrue("probe() je blokirao pozivaoca " + ms + " ms", ms < 500);
        assertTrue("nema odgovora", answered.await(12, TimeUnit.SECONDS));
        assertEquals("meos-probe", threadName[0]);
        assertTrue("stanje: " + state[0], state[0] != null && !state[0].isEmpty());
        sender.stop();
    }

    private static Card cardWithTwoPunches() {
        Card c = new Card();
        c.cardNumber = 424242;
        c.punches.add(punch(Card.TYPE_START, 1, 36_000_000L));
        c.punches.add(punch(Card.TYPE_FINISH, 2, 37_000_000L));
        return c;
    }

    private static Card.Punch punch(int type, int code, long ms) {
        Card.Punch p = new Card.Punch();
        p.type = type;
        p.code = code;
        p.timeMs = ms;
        return p;
    }
}