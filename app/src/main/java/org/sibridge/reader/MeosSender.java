package org.sibridge.reader;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * TCP client that feeds complete cards into the MeOS "online punch" port.
 *
 * MeOS accepts a single client per port and never answers, so "sent" only means the bytes
 * left this device. Cards stay in a local queue until a write succeeds.
 */
public class MeosSender {

    public interface Listener {
        void onLog(String line);
        void onSent(Card card);
        void onSendFailed(Card card, String reason);
        void onSkipped(Card card, String reason);
        void onQueueChanged(List<Card> pending);
        void onConnection(String state);
    }

    private static final int MAX_QUEUE = 5000;

    private final Listener listener;
    private final ArrayDeque<Card> queue = new ArrayDeque<>();
    private final Object lock = new Object();

    private volatile boolean running = false;
    private volatile String host = "";
    private volatile int port = 10000;

    private Socket socket;
    private OutputStream out;
    private Thread worker;

    public MeosSender(Listener listener) {
        this.listener = listener;
    }

    public void configure(String host, int port) {
        this.host = host;
        this.port = port;
        closeSocket();
    }

    public void start() {
        if (running) return;
        running = true;
        worker = new Thread(this::loop, "meos-tcp");
        worker.start();
    }

    public void stop() {
        running = false;
        synchronized (lock) { lock.notifyAll(); }
        closeSocket();
    }

    public boolean enqueue(Card c) {
        synchronized (lock) {
            if (queue.size() >= MAX_QUEUE) {
                listener.onLog("TCP  queue is full (" + MAX_QUEUE + "), card dropped");
                return false;
            }
            queue.addLast(c);
            lock.notifyAll();
        }
        listener.onQueueChanged(snapshot());
        return true;
    }

    public void enqueueAll(List<Card> cards) {
        for (Card c : cards) enqueue(c);
    }

    /**
     * Opens the socket without sending anything, so the UI can say whether MeOS is listening.
     * Always runs on its own thread: a socket connect on Android's main thread throws
     * NetworkOnMainThreadException and takes the app down.
     */
    public void probe() {
        Thread t = new Thread(this::probeBlocking, "meos-probe");
        t.setDaemon(true);
        t.start();
    }

    private void probeBlocking() {
        try {
            probeOnWorker();
        } catch (Throwable e) {
            listener.onConnection("port check failed: " + e.getClass().getSimpleName());
        }
    }

    private synchronized void probeOnWorker() {
        String h = (host == null) ? "" : host.trim();
        if (h.isEmpty()) {
            listener.onConnection("no MeOS IP");
            return;
        }
        if (socket != null && socket.isConnected() && !socket.isClosed()) {
            listener.onConnection("connected to " + h + ":" + port);
            return;
        }
        try {
            closeSocket();
            Socket s = new Socket();
            s.connect(new InetSocketAddress(h, port), 3000);
            s.setTcpNoDelay(true);
            listener.onConnection("connected to " + h + ":" + port);
            s.close();          // do not hold MeOS's single client slot
            socket = null;
            out = null;
        } catch (IOException e) {
            closeSocket();
            listener.onConnection("no connection (" + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + e.getMessage()) + ")");
        }
    }

    /** Wakes the worker so it retries immediately instead of waiting for the backoff. */
    public void kick() {
        synchronized (lock) { lock.notifyAll(); }
        closeSocket();
    }

    public List<Card> snapshot() {
        synchronized (lock) { return new ArrayList<>(queue); }
    }

    public int pendingCount() {
        synchronized (lock) { return queue.size(); }
    }

    private void loop() {
        while (running) {
            try {
                iteration();
            } catch (Throwable t) {
                // Never let a listener (UI) exception kill the only TCP worker thread.
                try {
                    listener.onLog("TCP  queue error: " + t);
                } catch (Throwable ignored) { }
                sleep(1000);
            }
        }
    }

    /** One queue step. Called from loop() so a listener exception cannot kill the worker. */
    private void iteration() {
        Card card;
        synchronized (lock) {
            while (running && queue.isEmpty()) {
                try { lock.wait(1000); } catch (InterruptedException e) { return; }
            }
            if (!running) return;
            card = queue.peekFirst();
        }

        byte[] frame = MeosFrame.build(card);
        if (frame == null) {
            synchronized (lock) { queue.pollFirst(); }
            listener.onSkipped(card, MeosFrame.why(card));
            listener.onQueueChanged(snapshot());
            return;
        }

        String err = null;
        for (int attempt = 1; attempt <= 3 && running; attempt++) {
            err = sendOnce(frame);
            if (err == null) break;
            listener.onLog("TCP  attempt " + attempt + " failed: " + err);
            closeSocket();
            sleep(1500);
        }

        if (err == null) {
            synchronized (lock) { queue.pollFirst(); }
            listener.onSent(card);
            listener.onQueueChanged(snapshot());
        } else {
            listener.onSendFailed(card, err);
            listener.onConnection("no connection to MeOS, the card stays in the queue");
            sleep(3000);
        }
    }

    /**
     * Returns null on success, otherwise a short reason.
     *
     * One fresh connection per card: MeOS accepts a single client at a time and blocks reading it,
     * so a long-lived socket that the phone keeps open is exactly the state in which cards vanish.
     */
    private synchronized String sendOnce(byte[] frame) {
        String h = (host == null) ? "" : host.trim();
        if (h.isEmpty()) return "MeOS IP is not configured";
        try {
            closeSocket();
            socket = new Socket();
            socket.connect(new InetSocketAddress(h, port), 3000);
            socket.setTcpNoDelay(true);
            out = socket.getOutputStream();
            listener.onConnection("connected to " + h + ":" + port);

            // Header and punches in one single write: MeOS reads the punch block with one recv().
            out.write(frame);
            out.flush();
            listener.onLog("TX " + frame.length + " B -> " + h + ":" + port + ": " + hex(frame));

            // FIN, not RST. If the socket is closed while the RX buffer still holds data, the
            // kernel sends RST and MeOS (WINE) never sees the frame — which is exactly why a test
            // that waited 3 s before close() passed while this app failed. shutdownOutput() sends
            // FIN, so MeOS knows the message is complete; a short read() then drains any reply and
            // prevents the RST.
            try { socket.shutdownOutput(); } catch (Exception ignored) { }
            try {
                socket.setSoTimeout(500);
                int r = socket.getInputStream().read();
                listener.onLog(r < 0
                        ? "MeOS closed the connection (processed)"
                        : "MeOS returned " + r + " B");
            } catch (java.net.SocketTimeoutException te) {
                listener.onLog("MeOS does not answer (no ACK) — continuing, the card was sent");
            } catch (Exception ignored) { }

            closeSocket();
            return null;
        } catch (IOException e) {
            closeSocket();
            return e.getClass().getSimpleName() + (e.getMessage() == null ? "" : " " + e.getMessage());
        }
    }

    private void closeSocket() {
        try { if (out != null) out.close(); } catch (Exception ignored) { }
        try { if (socket != null) socket.close(); } catch (Exception ignored) { }
        out = null;
        socket = null;
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 3);
        for (int i = 0; i < b.length && i < 40; i++) sb.append(String.format("%02X ", b[i]));
        if (b.length > 40) sb.append("... (").append(b.length).append(" B)");
        return sb.toString().trim();
    }

    private void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}