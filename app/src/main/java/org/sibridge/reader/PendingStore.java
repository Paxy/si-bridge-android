package org.sibridge.reader;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Keeps cards that have not reached MeOS yet. Plain text, one card per line:
 *   cardNumber;family;type:code:timeMs;type:code:timeMs;...
 */
public class PendingStore {

    private final File file;

    public PendingStore(Context ctx) {
        this.file = new File(ctx.getFilesDir(), "pending.txt");
    }

    public synchronized void save(List<Card> cards) {
        try (OutputStreamWriter w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            for (Card c : cards) {
                StringBuilder sb = new StringBuilder();
                sb.append(c.cardNumber).append(';').append(c.family).append(';');
                boolean first = true;
                for (Card.Punch p : c.punches) {
                    if (!first) sb.append(';');
                    sb.append(p.type).append(':').append(p.code).append(':').append(p.timeMs);
                    first = false;
                }
                w.write(sb.toString());
                w.write('\n');
            }
        } catch (Exception ignored) { }
    }

    public synchronized List<Card> load() {
        List<Card> out = new ArrayList<>();
        if (!file.exists()) return out;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                Card c = parse(line);
                if (c != null) out.add(c);
            }
        } catch (Exception ignored) { }
        return out;
    }

    private static Card parse(String line) {
        try {
            String[] parts = line.split(";", -1);
            if (parts.length < 2) return null;
            Card c = new Card();
            c.cardNumber = Long.parseLong(parts[0]);
            c.family = Integer.parseInt(parts[1]);
            for (int i = 2; i < parts.length; i++) {
                if (parts[i].isEmpty()) continue;
                String[] t = parts[i].split(":");
                if (t.length != 3) continue;
                Card.Punch p = new Card.Punch();
                p.type = Integer.parseInt(t[0]);
                p.code = Integer.parseInt(t[1]);
                p.timeMs = Long.parseLong(t[2]);
                c.punches.add(p);
            }
            return c;
        } catch (Exception e) {
            return null;
        }
    }
}
