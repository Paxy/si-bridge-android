package org.sibridge.reader;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Readout bridge: SPORTident Reader BT (BLE) -> MeOS online punch port (TCP).
 * Deliberately built without AndroidX so it compiles on a small machine and needs no runtime deps.
 */
public class MainActivity extends Activity implements BleClient.Listener, MeosSender.Listener {

    private static final int REQ_PERMS = 1001;
    private static final String VERSION = "1.0.4";

    private EditText hostField;
    private EditText portField;
    private TextView statusView;
    private TextView logView;

    private BleClient ble;
    private MeosSender sender;
    private PendingStore store;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Set<String> seenKeys = new HashSet<>();
    private final StringBuilder logBuf = new StringBuilder();
    private Button updateButton;
    private String updateTag;
    private String updateApkUrl;
    private String updateHtmlUrl;
    private long updateDownloadId = -1;

    private String bleState = "disconnected";
    private String meosState = "not checked";
    private int sentCount = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        installCrashHandler();

        store = new PendingStore(this);
        ble = new BleClient(this, this);
        sender = new MeosSender(this);
        sender.start();

        setContentView(buildUi());

        List<Card> restored = store.load();
        if (!restored.isEmpty()) {
            log("Loaded " + restored.size() + " unsent cards from the previous run");
            sender.enqueueAll(restored);
        }

        showPreviousCrash();
        android.content.SharedPreferences prefs = getSharedPreferences("sibridge", MODE_PRIVATE);
        String savedHost = prefs.getString("host", "");
        if (!savedHost.isEmpty()) hostField.setText(savedHost);
        portField.setText(String.valueOf(prefs.getInt("port", 10000)));
        log("MeOS side: SI window → pick TCP in the port list → Starta → type the port → Starta."
                + " Without that MeOS is not listening and a card has nowhere to go.");
        requestNeededPermissions();
        refreshStatus();
        checkForUpdates(false);
    }

    private LinearLayout buildUi() {
        int pad = dp(8);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        // Brand header: control flag + Bluetooth mark, same artwork as the launcher icon.
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_logo);
        logo.setContentDescription("SI Bridge");
        header.addView(logo, new LinearLayout.LayoutParams(dp(46), dp(46)));
        TextView title = new TextView(this);
        title.setText("SI Bridge");
        title.setTextSize(21);
        title.setPadding(dp(10), 0, 0, 0);
        header.addView(title);
        root.addView(header);

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        hostField = new EditText(this);
        hostField.setHint("MeOS IP");
        hostField.setInputType(InputType.TYPE_CLASS_TEXT);
        row1.addView(hostField, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f));
        portField = new EditText(this);
        portField.setHint("port");
        portField.setText("10000");
        portField.setInputType(InputType.TYPE_CLASS_NUMBER);
        row1.addView(portField, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(row1);

        Button connectMeos = new Button(this);
        connectMeos.setText("Connect MeOS (TCP)");
        connectMeos.setOnClickListener(v -> guard("connecting to MeOS", () -> {
            String host = hostField.getText().toString().trim();
            int port;
            try {
                port = Integer.parseInt(portField.getText().toString().trim());
            } catch (Exception e) {
                log("Port is not a number");
                return;
            }
            if (host.isEmpty()) {
                log("MeOS IP is empty");
                return;
            }
            getSharedPreferences("sibridge", MODE_PRIVATE).edit()
                    .putString("host", host).putInt("port", port).apply();
            sender.configure(host, port);
            sender.probe();
            log("MeOS: " + host + ":" + port);
            refreshStatus();
        }));
        LinearLayout rowMeos = new LinearLayout(this);
        rowMeos.setOrientation(LinearLayout.HORIZONTAL);
        rowMeos.addView(connectMeos, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f));
        Button find = new Button(this);
        find.setText("Find MeOS");
        find.setOnClickListener(v -> guard("MeOS discovery", this::findMeos));
        rowMeos.addView(find, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(rowMeos);

        Button scan = new Button(this);
        scan.setText("Scan for station (Reader BT)");
        scan.setOnClickListener(v -> guard("scanning", () -> {
            if (!hasPermissions()) {
                requestNeededPermissions();
                return;
            }
            if (!ble.isReady()) {
                log("Turn Bluetooth on, on the phone");
                return;
            }
            ble.startScan();
        }));
        root.addView(scan, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        Button stop = new Button(this);
        stop.setText("Disconnect");
        stop.setOnClickListener(v -> guard("BLE disconnect", () -> {
            ble.disconnect();
            log("BLE disconnected");
        }));
        row2.addView(stop, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button resend = new Button(this);
        resend.setText("Resend");
        resend.setOnClickListener(v -> guard("resend", () -> {
            sender.kick();
            log("Requesting a resend, queued: " + sender.pendingCount());
        }));
        row2.addView(resend, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(row2);

        LinearLayout rowDiag = new LinearLayout(this);
        rowDiag.setOrientation(LinearLayout.HORIZONTAL);
        Button readout = new Button(this);
        readout.setText("Read card");
        readout.setOnClickListener(v -> guard("readout", () -> ble.requestReadout()));
        rowDiag.addView(readout, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button autoOn = new Button(this);
        autoOn.setText("Autosend ON");
        autoOn.setOnClickListener(v -> guard("autosend ON", () -> ble.setAutosend(true)));
        rowDiag.addView(autoOn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button autoOff = new Button(this);
        autoOff.setText("OFF");
        autoOff.setOnClickListener(v -> guard("autosend OFF", () -> ble.setAutosend(false)));
        rowDiag.addView(autoOff, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(rowDiag);

        LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);
        Button test = new Button(this);
        test.setText("Test card");
        test.setOnClickListener(v -> guard("test card", () -> {
            Card c = testCard();
            log("TEST " + c.describe());
            sender.enqueue(c);
            refreshStatus();
        }));
        row3.addView(test, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button clear = new Button(this);
        clear.setText("Clear log");
        clear.setOnClickListener(v -> guard("clearing the log", () -> {
            logBuf.setLength(0);
            logView.setText("");
        }));
        Button share = new Button(this);
        share.setText("Share log");
        share.setOnClickListener(v -> guard("sharing the log", this::shareCrashLog));
        row3.addView(share, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row3.addView(clear, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(row3);

        updateButton = new Button(this);
        updateButton.setText("Check for updates");
        updateButton.setOnClickListener(v -> guard("update check", () -> {
            if (updateApkUrl != null) showUpdateDialog();
            else checkForUpdates(true);
        }));
        root.addView(updateButton, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        statusView = new TextView(this);
        statusView.setTextSize(15);
        statusView.setPadding(0, dp(6), 0, dp(6));
        root.addView(statusView);

        ScrollView scroll = new ScrollView(this);
        logView = new TextView(this);
        logView.setTextSize(11);
        logView.setHorizontallyScrolling(false);
        scroll.addView(logView);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        return root;
    }

    /**
     * Finds the MeOS TCP port in the phone's own /24. Needed because the same machine can answer on
     * several addresses and only the one in the phone's subnet survives the return path.
     */
    private void findMeos() {
        int port = portOf();
        log("looking for MeOS on port " + port + " on my own network...");
        new Thread(() -> {
            java.util.List<String> mine = new java.util.ArrayList<>();
            try {
                for (java.util.Enumeration<java.net.NetworkInterface> en =
                     java.net.NetworkInterface.getNetworkInterfaces(); en.hasMoreElements(); ) {
                    java.net.NetworkInterface ni = en.nextElement();
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        java.net.InetAddress a = ia.getAddress();
                        if (a == null || a.getAddress().length != 4) continue;
                        String ip = a.getHostAddress();
                        int slash = ip.lastIndexOf('.');
                        if (slash > 0) mine.add(ip.substring(0, slash + 1));
                    }
                }
            } catch (Exception e) {
                ui.post(() -> log("cannot read the network interfaces: " + e));
                return;
            }
            if (mine.isEmpty()) {
                ui.post(() -> log("no IPv4 address — are you on WiFi?"));
                return;
            }
            final String prefix = mine.get(0);
            ui.post(() -> log("my network: " + prefix + "0/24"));
            java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newFixedThreadPool(64);
            java.util.List<java.util.concurrent.Future<String>> fs = new java.util.ArrayList<>();
            for (int i = 1; i < 255; i++) {
                final String host = prefix + i;
                fs.add(ex.submit(() -> {
                    java.net.Socket s = new java.net.Socket();
                    try {
                        s.connect(new java.net.InetSocketAddress(host, port), 250);
                        return host;
                    } catch (Exception e) {
                        return null;
                    } finally {
                        try { s.close(); } catch (Exception ignored) { }
                    }
                }));
            }
            final String[] found = {null};
            for (java.util.concurrent.Future<String> f : fs) {
                try {
                    String r = f.get();
                    if (r != null && !r.equals(prefix + "1")) found[0] = r;
                } catch (Exception ignored) { }
            }
            ex.shutdownNow();
            ui.post(() -> {
                if (found[0] == null) {
                    log("no host in " + prefix + "0/24 is listening on " + port
                            + " — check that MeOS TCP is started and that you are on the same network");
                } else {
                    hostField.setText(found[0]);
                    log("found MeOS at " + found[0] + ":" + port + " — written into the field");
                    sender.configure(found[0], port);
                    sender.probe();
                    refreshStatus();
                }
            });
        }, "meos-find").start();
    }

    /** Runs a UI action so a bug reports itself in the log instead of killing the app mid-event. */
    private void guard(String what, Runnable action) {
        try {
            action.run();
        } catch (Throwable t) {
            log("ERROR (" + what + "): " + t);
            t.printStackTrace();
        }
    }

    /** Share sheet for the crash log: no adb needed, the user just sends it to Telegram. */
    private void shareCrashLog() {
        StringBuilder sb = new StringBuilder();
        sb.append("SI Bridge ").append(VERSION).append(" log\n");
        sb.append("MeOS: ").append(meosState).append("\n");
        sb.append("station: ").append(bleState).append("\n\n");
        try {
            java.io.File f = new java.io.File(getFilesDir(), "crash.txt");
            if (f.exists()) {
                byte[] b = new byte[(int) Math.min(f.length(), 20000)];
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                int n = in.read(b);
                in.close();
                sb.append("--- crash.txt ---\n").append(new String(b, 0, Math.max(n, 0), "UTF-8")).append('\n');
            }
        } catch (Throwable ignored) { }
        sb.append("--- log ---\n").append(logBuf);
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_SEND);
        i.setType("text/plain");
        i.putExtra(android.content.Intent.EXTRA_SUBJECT, "SI Bridge " + VERSION + " log");
        i.putExtra(android.content.Intent.EXTRA_TEXT, sb.toString());
        startActivity(android.content.Intent.createChooser(i, "Share log"));
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    // ------------------------------------------------------------- permissions

    private String[] neededPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private boolean hasPermissions() {
        for (String p : neededPermissions()) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private void requestNeededPermissions() {
        if (hasPermissions()) return;
        requestPermissions(neededPermissions(), REQ_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMS) return;
        boolean ok = grantResults.length > 0;
        for (int g : grantResults) if (g != PackageManager.PERMISSION_GRANTED) ok = false;
        log(ok ? "Permissions granted" : "Permissions not granted — scanning will not work");
    }

    // -------------------------------------------------------- BleClient.Listener

    @Override
    public void onLog(String line) {
        log(line);
    }

    @Override
    public void onState(String state) {
        bleState = state;
        refreshStatus();
    }

    @Override
    public void onStationInfo(String info) {
        log(info);
    }

    @Override
    public void onCard(Card card) {
        String key = card.key();
        if (seenKeys.contains(key)) {
            log("duplicate card " + card.cardNumber + " — skipping");
            ble.sendFeedback(true);
            return;
        }
        seenKeys.add(key);

        String host = hostField.getText().toString().trim();
        if (host.isEmpty()) {
            log("MeOS IP is not set — the card stays in the queue, not trying to send");
        } else {
            sender.configure(host, portOf());
        }
        boolean queued = sender.enqueue(card);
        ble.sendFeedback(queued);
        log("card #" + card.cardNumber + " -> queue (" + sender.pendingCount() + ")");
        refreshStatus();
    }

    // ------------------------------------------------------- MeosSender.Listener

    @Override
    public void onSent(Card card) {
        sentCount++;
        meosState = "sent, no ACK";
        log("MeOS  SENT #" + card.cardNumber + " (" + card.punches.size()
                + " punches). MeOS does not acknowledge receipt — if it does not show up in MeOS, the problem is on the MeOS side.");
        refreshStatus();
    }

    @Override
    public void onSendFailed(Card card, String reason) {
        meosState = "NOT sent: " + reason;
        log("MeOS  NOT SENT #" + card.cardNumber + ": " + reason + " — the card stays in the queue");
        refreshStatus();
    }

    @Override
    public void onSkipped(Card card, String reason) {
        log("MeOS  skipped #" + card.cardNumber + ": " + reason);
        refreshStatus();
    }

    @Override
    public void onQueueChanged(List<Card> pending) {
        store.save(pending);
        refreshStatus();
    }

    @Override
    public void onConnection(String state) {
        meosState = state;
        log("TCP  " + state);
        refreshStatus();
    }

    // ------------------------------------------------------------------ helpers

    private int portOf() {
        try {
            return Integer.parseInt(portField.getText().toString().trim());
        } catch (Exception e) {
            return 10000;
        }
    }

    private void refreshStatus() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            ui.post(this::refreshStatus);
            return;
        }
        if (statusView == null) return;
        statusView.setText("SI Bridge " + VERSION + "\nstation: " + bleState
                + "\nMeOS: " + meosState + "   (" + hostField.getText().toString().trim()
                + ":" + portOf() + ")"
                + "\nqueued: " + sender.pendingCount() + "    sent: " + sentCount);
    }

    private void log(String line) {
        // BLE callbacks arrive on binder threads, the TCP worker has its own thread: views are main-only.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            ui.post(() -> log(line));
            return;
        }
        String stamped = String.format("%tH:%tM:%tS  ", System.currentTimeMillis(),
                System.currentTimeMillis(), System.currentTimeMillis()) + line;
        logBuf.append(stamped).append('\n');
        if (logBuf.length() > 40000) logBuf.delete(0, 8000);
        if (logView != null) logView.setText(logBuf);
    }

    /** Synthetic card for testing the MeOS side without the station. */
    private Card testCard() {
        Card c = new Card();
        c.cardNumber = 999001;
        c.family = Card.FAMILY_SI8;
        long base = 10L * 3600 * 1000;      // 10:00:00
        c.punches.add(punch(Card.TYPE_START, 1, base));
        c.punches.add(punch(Card.TYPE_CONTROL, 31, base + 8L * 60 * 1000 + 15000));
        c.punches.add(punch(Card.TYPE_CONTROL, 32, base + 17L * 60 * 1000 + 40000));
        c.punches.add(punch(Card.TYPE_CONTROL, 33, base + 26L * 60 * 1000));
        c.punches.add(punch(Card.TYPE_FINISH, 2, base + 37L * 60 * 1000 + 12500));
        return c;
    }

    private Card.Punch punch(int type, int code, long ms) {
        Card.Punch p = new Card.Punch();
        p.type = type;
        p.code = code;
        p.timeMs = ms;
        return p;
    }

    // ------------------------------------------------------------- updates

    /** Asks GitHub for the newest release; with `interactive` every outcome is reported to the user. */
    private void checkForUpdates(boolean interactive) {
        if (interactive) log("checking GitHub for a newer release...");
        UpdateChecker.check(VERSION, (release, error) -> ui.post(() -> {
            if (error != null) {
                log("update check failed: " + error);
                if (interactive) toast("Update check failed: " + error);
                return;
            }
            if (release == null || release.apkUrl == null) {
                log("update check: the latest release carries no APK");
                if (interactive) toast("No APK in the latest release");
                return;
            }
            updateTag = release.tag;
            updateApkUrl = release.apkUrl;
            updateHtmlUrl = release.htmlUrl;
            if (UpdateChecker.isNewer(release.tag, VERSION)) {
                if (updateButton != null) updateButton.setText("Update to " + release.tag);
                log("update available: " + release.tag + " (installed: " + VERSION + ")");
                String dismissed = prefs().getString("dismissedUpdate", "");
                if (interactive || !release.tag.equals(dismissed)) showUpdateDialog();
            } else {
                updateApkUrl = null;
                if (updateButton != null) updateButton.setText("Check for updates");
                log("up to date (" + VERSION + ")");
                if (interactive) toast("You are on the latest version (" + VERSION + ")");
            }
        }));
    }

    private void showUpdateDialog() {
        if (updateApkUrl == null) return;
        new AlertDialog.Builder(this)
                .setTitle("Update available")
                .setMessage("Version " + updateTag + " is published on GitHub; this phone has " + VERSION + "."
                        + "\n\nDownload it now? The APK installs over this app; settings and unsent cards are kept.")
                .setPositiveButton("Download", (d, w) -> startUpdateDownload())
                .setNeutralButton("Release page", (d, w) -> openUrl(updateHtmlUrl))
                .setNegativeButton("Later", (d, w) -> prefs().edit()
                        .putString("dismissedUpdate", updateTag).apply())
                .show();
    }

    private android.content.SharedPreferences prefs() {
        return getSharedPreferences("sibridge", MODE_PRIVATE);
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private void openUrl(String url) {
        if (url == null) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            log("cannot open " + url + ": " + e);
        }
    }

    private boolean canInstallApks() {
        return Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls();
    }

    /** Downloads the release APK with the system DownloadManager and installs it when it lands. */
    private void startUpdateDownload() {
        if (updateApkUrl == null) return;
        if (!canInstallApks()) {
            log("allow \"install unknown apps\" for SI Bridge, then tap Update again");
            toast("Allow installing unknown apps for SI Bridge");
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                log("cannot open the unknown-sources screen: " + e);
            }
            return;
        }
        try {
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(updateApkUrl));
            req.setTitle("SI Bridge " + updateTag);
            req.setDescription("Downloading the update");
            req.setMimeType("application/vnd.android.package-archive");
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalFilesDir(this, null, "si-bridge-" + updateTag + ".apk");
            updateDownloadId = dm.enqueue(req);
            prefs().edit().putLong("updateDownloadId", updateDownloadId).apply();
            log("downloading " + updateTag + " — the installer opens when the download finishes");
        } catch (Exception e) {
            log("download could not start: " + e);
        }
    }

    private final BroadcastReceiver downloadReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
            long expected = prefs().getLong("updateDownloadId", -1);
            if (id != expected && id != updateDownloadId) return;
            installDownloaded(id);
        }
    };

    private void installDownloaded(long id) {
        DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
        Uri uri = null;
        try {
            uri = dm.getUriForDownloadedFile(id);
        } catch (Exception e) {
            log("cannot read the finished download: " + e);
        }
        if (uri == null) {
            log("download finished — open the notification to install");
            return;
        }
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(uri, "application/vnd.android.package-archive");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(i);
            log("installer opened — confirm the install");
        } catch (Exception e) {
            log("cannot open the installer: " + e + " (open the notification instead)");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter filter = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(downloadReceiver, filter, Context.RECEIVER_EXPORTED);
        else registerReceiver(downloadReceiver, filter);
    }

    @Override
    protected void onPause() {
        super.onPause();
        try {
            unregisterReceiver(downloadReceiver);
        } catch (Exception ignored) { }
    }

    /** Writes uncaught exceptions to files/crash.txt so a field crash can be diagnosed later. */
    private void installCrashHandler() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        final java.io.File dir = getFilesDir();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                java.io.StringWriter sw = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(sw));
                java.io.File f = new java.io.File(dir, "crash.txt");
                java.io.FileOutputStream out = new java.io.FileOutputStream(f, true);
                out.write((new java.util.Date().toString() + "  thread=" + t.getName() + "\n"
                        + sw.toString() + "\n----\n").getBytes("UTF-8"));
                out.close();
            } catch (Throwable ignored) { }
            if (previous != null) previous.uncaughtException(t, e);
        });
    }

    private void showPreviousCrash() {
        try {
            java.io.File f = new java.io.File(getFilesDir(), "crash.txt");
            if (!f.exists()) return;
            long len = f.length();
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
                long start = Math.max(0, len - 2500);
                raf.seek(start);
                byte[] buf = new byte[(int) (len - start)];
                raf.readFully(buf);
                log("PREVIOUS crash (files/crash.txt):\n" + new String(buf, "UTF-8"));
            }
        } catch (Throwable ignored) { }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try { ble.disconnect(); } catch (Exception ignored) { }
        try { sender.stop(); } catch (Exception ignored) { }
    }
}
