package org.sibridge.reader;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** BLE client for the SPORTident Reader BT. */
@SuppressLint("MissingPermission")
public class BleClient {

    // Reader BT services / characteristics
    public static final UUID SVC_PRIMARY        = UUID.fromString("bd510001-6aec-4628-a146-f3e95bc49e62");
    public static final UUID CHR_READ_SETTINGS  = UUID.fromString("bd510002-6aec-4628-a146-f3e95bc49e62");
    public static final UUID CHR_WRITE_SETTINGS = UUID.fromString("bd510003-6aec-4628-a146-f3e95bc49e62");
    public static final UUID CHR_CARD_STATE     = UUID.fromString("bd510012-6aec-4628-a146-f3e95bc49e62");
    public static final UUID CHR_CARD_DATA      = UUID.fromString("bd510013-6aec-4628-a146-f3e95bc49e62");
    public static final UUID CCCD               = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    // Reader BT message ids
    public static final int MSG_CARD_STATE      = 0x1101;
    public static final int MSG_CARD_MINIMAL    = 0x1102;
    public static final int MSG_CARD_COMPLETE   = 0x1103;
    public static final int MSG_FEEDBACK        = 0x1110;
    public static final int MSG_READ_DEVINFO    = 0x010E;

    public interface Listener {
        void onLog(String line);
        void onState(String state);
        void onStationInfo(String info);
        void onCard(Card card);
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ReaderProtocol protocol;

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;
    private BluetoothDevice target;

    private BluetoothGattCharacteristic charCardState;
    private BluetoothGattCharacteristic charCardData;
    private BluetoothGattCharacteristic charWriteSettings;
    private volatile boolean verboseRaw = true;

    /** One queued GATT operation: Android allows a single outstanding op at a time. */
    private static class Op {
        final BluetoothGattCharacteristic ch;
        final BluetoothGattDescriptor desc;   // null for characteristic writes
        final byte[] data;
        Op(BluetoothGattCharacteristic ch, BluetoothGattDescriptor desc, byte[] data) {
            this.ch = ch; this.desc = desc; this.data = data;
        }
    }

    private final ArrayDeque<Op> opQueue = new ArrayDeque<>();
    private boolean opBusy = false;

    private volatile boolean wantConnection = false;
    private boolean scanTimeoutDone = false;

    public BleClient(Context ctx, Listener listener) {
        this.ctx = ctx;
        this.listener = listener;
        this.protocol = new ReaderProtocol(this::onMessage);
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = (bm == null) ? null : bm.getAdapter();
    }

    public boolean isReady() {
        try {
            return adapter != null && adapter.isEnabled();
        } catch (SecurityException e) {
            log("no Bluetooth permission: " + e.getMessage());
            return false;
        }
    }

    public boolean isConnected() {
        return gatt != null && charCardData != null;
    }

    // ---------------------------------------------------------------- scanning

    public void startScan() {
        if (!isReady()) {
            log("Bluetooth is off or this device has no BLE");
            return;
        }
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            log("BLE scanner not available");
            return;
        }
        List<ScanFilter> filters = new ArrayList<>();
        filters.add(new ScanFilter.Builder()
                .setServiceUuid(new ParcelUuid(SVC_PRIMARY))
                .build());
        // Also scan without filter as a fallback: some firmwares do not advertise the service UUID.
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();
        wantConnection = true;
        scanTimeoutDone = false;
        state("scanning...");
        log("Scanning for Reader BT for 20 s (hold a \"Service/OFF\" card on the station if it does not advertise)");
        try {
            scanner.startScan(null, settings, scanCallback);
        } catch (Exception e) {
            log("startScan error: " + e);
            return;
        }
        handler.postDelayed(() -> {
            if (!scanTimeoutDone) {
                scanTimeoutDone = true;
                if (!isConnected()) {
                    stopScan();
                    state("no station");
                    log("Scan timed out. Check that the station is in readout mode and refresh it with a \"Service/OFF\" card.");
                }
            }
        }, 20000);
    }

    public void stopScan() {
        try {
            if (scanner != null) scanner.stopScan(scanCallback);
        } catch (Exception ignored) { }
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            BluetoothDevice d = result.getDevice();
            String name = null;
            try { name = d.getName(); } catch (Exception ignored) { }
            String label = (name == null ? "(unnamed)" : name) + " " + d.getAddress()
                    + " rssi=" + result.getRssi();
            log("found: " + label);
            if (isConnected()) return;
            if (name != null && name.toLowerCase(Locale.ROOT).startsWith("reader")) {
                scanTimeoutDone = true;
                stopScan();
                connect(d);
            } else if (name == null && target == null) {
                // keep as a candidate, but prefer a named "Reader BT"
                target = d;
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            log("scan failed: " + errorCode);
            state("scan failed");
        }
    };

    // ------------------------------------------------------------ connection

    public void connect(BluetoothDevice d) {
        target = d;
        wantConnection = true;
        stopScan();
        if (gatt != null) {
            try { gatt.close(); } catch (Exception ignored) { }
            gatt = null;
        }
        state("connecting " + d.getAddress());
        log("connectGatt " + d.getAddress());
        try {
            gatt = d.connectGatt(ctx, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        } catch (SecurityException e) {
            log("connectGatt refused (permission): " + e.getMessage());
            state("no permission");
        }
    }

    public void disconnect() {
        wantConnection = false;
        stopScan();
        if (gatt != null) {
            try { gatt.disconnect(); } catch (Exception ignored) { }
            try { gatt.close(); } catch (Exception ignored) { }
            gatt = null;
        }
        charCardData = null;
        charCardState = null;
        state("disconnected");
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {

        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            log("connection state=" + newState + " status=" + status);
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                protocol.reset();
                state("connected, discovering services");
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    g.requestMtu(517);
                    handler.postDelayed(g::discoverServices, 700);
                } else {
                    g.discoverServices();
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                charCardData = null;
                charCardState = null;
                state("disconnected");
                try { g.close(); } catch (Exception ignored) { }
                if (wantConnection) {
                    handler.postDelayed(() -> {
                        if (wantConnection && !isConnected() && target != null) {
                            log("reconnecting...");
                            gatt = target.connectGatt(ctx, false, BleClient.this.gattCallback, BluetoothDevice.TRANSPORT_LE);
                        }
                    }, 2500);
                }
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            log("MTU=" + mtu + " status=" + status);
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("service discovery status=" + status);
                return;
            }
            charCardState = findChar(g, CHR_CARD_STATE);
            charCardData = findChar(g, CHR_CARD_DATA);
            BluetoothGattCharacteristic readSettings = findChar(g, CHR_READ_SETTINGS);
            BluetoothGattCharacteristic writeSettings = findChar(g, CHR_WRITE_SETTINGS);
            charWriteSettings = writeSettings;
            for (BluetoothGattService s : g.getServices()) {
                StringBuilder sb = new StringBuilder();
                for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                    sb.append(c.getUuid().toString().substring(4, 8)).append(' ');
                }
                log("service " + s.getUuid().toString().substring(4, 8) + ": " + sb);
            }

            log("card state char: " + (charCardState == null ? "MISSING" : "ok")
                    + ", card data char: " + (charCardData == null ? "MISSING" : "ok"));
            if (charCardData == null) {
                state("readout service NOT found");
                log("characteristic bd510013 is MISSING — the station may be in another mode or the firmware is older");
                return;
            }
            enableNotify(g, charCardState);
            enableNotify(g, charCardData);
            enableNotify(g, readSettings);
            if (writeSettings != null) {
                write(g, writeSettings, ReaderProtocol.frame(MSG_READ_DEVINFO, new byte[0]));
            }
            state("ready");
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
            if (verboseRaw) {
                String u = ch.getUuid().toString();
                log("notify " + u.substring(4, 8) + " " + value.length + " B: " + hex(value, 24));
            }
            protocol.feed(value);
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            // API < 33 path; on 33+ the byte[] overload above is used instead.
            if (Build.VERSION.SDK_INT >= 33) return;
            byte[] v = ch.getValue();
            if (v == null) return;
            if (verboseRaw) log("notify " + ch.getUuid().toString().substring(4, 8) + " " + v.length + " B: " + hex(v, 24));
            protocol.feed(v);
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            opBusy = false;
            if (status != BluetoothGatt.GATT_SUCCESS) log("descriptor write status=" + status);
            pumpOps();
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
            opBusy = false;
            if (status != BluetoothGatt.GATT_SUCCESS) log("write status=" + status);
            pumpOps();
        }
    };

    private BluetoothGattCharacteristic findChar(BluetoothGatt g, UUID uuid) {
        for (BluetoothGattService s : g.getServices()) {
            BluetoothGattCharacteristic c = s.getCharacteristic(uuid);
            if (c != null) return c;
        }
        return null;
    }

    private void enableNotify(BluetoothGatt g, BluetoothGattCharacteristic ch) {
        if (ch == null) return;
        try {
            g.setCharacteristicNotification(ch, true);
        } catch (SecurityException e) {
            log("notify without permission: " + e.getMessage());
            return;
        }
        BluetoothGattDescriptor d = ch.getDescriptor(CCCD);
        if (d == null) return;
        byte[] val = ((ch.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0)
                ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
        enqueue(new Op(null, d, val));
    }

    // ------------------------------------------------------------ messaging

    private void onMessage(int id, byte[] payload) {
        if (id == MSG_CARD_STATE) {
            if (payload.length < 7) return;
            long cardNo = ReaderProtocol.le32(payload, 0);
            int st = payload[4] & 0xFF;
            int code = ReaderProtocol.le16(payload, 5);
            log("card state: card=" + cardNo + (st == 1 ? " IN" : " OUT") + " code=" + code);
            if (st == 1 && charCardData != null) {
                // minimal readout request
                write(gatt, charCardData, ReaderProtocol.frame(MSG_CARD_MINIMAL, new byte[0]));
            }
        } else if (id == MSG_CARD_MINIMAL || id == MSG_CARD_COMPLETE) {
            Card c = Card.decode(payload);
            if (c == null) {
                log("card: cannot decode " + payload.length + " B: " + hex(payload));
                return;
            }
            log("card " + c.describe());
            listener.onCard(c);
        } else if (id == MSG_READ_DEVINFO) {
            String s = "device info: " + hex(payload);
            log(s);
            listener.onStationInfo(s);
        } else {
            log("msg 0x" + Integer.toHexString(id) + " " + payload.length + " B: " + hex(payload, 48));
        }
    }

    /** Ask the station for a minimal readout of the inserted card. */
    public void requestReadout() {
        if (gatt == null || charCardData == null) {
            log("readout request not possible: the station is not connected");
            return;
        }
        log("sending readout request 0x1102");
        write(gatt, charCardData, ReaderProtocol.frame(MSG_CARD_MINIMAL, new byte[0]));
    }

    /** Autosend is per connection: the station then reads out cards by itself. */
    public void setAutosend(boolean on) {
        if (gatt == null || charWriteSettings == null) {
            log("autosend not possible: no write-settings characteristic");
            return;
        }
        log("autosend -> " + on);
        write(gatt, charWriteSettings, ReaderProtocol.frame(0x010F, new byte[]{(byte) (on ? 1 : 0)}));
    }

    public void setVerboseRaw(boolean on) {
        verboseRaw = on;
        log("raw notify log: " + (on ? "on" : "off"));
    }

    /** Buzz the station: 1 = two short beeps (ok), 2 = four short beeps (error). */
    public void sendFeedback(boolean ok) {
        if (gatt == null || charCardData == null) return;
        write(gatt, charCardData, ReaderProtocol.frame(MSG_FEEDBACK, new byte[]{(byte) (ok ? 1 : 2)}));
    }

    private void write(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] data) {
        if (g == null || ch == null) return;
        enqueue(new Op(ch, null, data));
    }

    private void enqueue(Op op) {
        synchronized (opQueue) {
            opQueue.add(op);
            if (opBusy) return;
            opBusy = true;
        }
        pumpOps();
    }

    private void pumpOps() {
        Op op;
        synchronized (opQueue) {
            op = opQueue.peek();
            if (op == null) {
                opBusy = false;
                return;
            }
            opQueue.poll();
        }
        if (gatt == null) {
            opBusy = false;
            return;
        }
        boolean ok;
        try {
            if (op.desc != null) {
                op.desc.setValue(op.data);
                ok = gatt.writeDescriptor(op.desc);
            } else {
                op.ch.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                op.ch.setValue(op.data);
                ok = gatt.writeCharacteristic(op.ch);
            }
        } catch (SecurityException e) {
            opBusy = false;
            log("GATT op without permission: " + e.getMessage());
            return;
        }
        if (!ok) {
            opBusy = false;
            String target = (op.desc != null)
                    ? op.desc.getCharacteristic().getUuid().toString().substring(4, 8) + "/desc"
                    : op.ch.getUuid().toString().substring(4, 8);
            log("GATT op refused: " + target + " " + op.data.length + " B");
            // try the next one so the queue cannot wedge
            pumpOps();
        }
    }

    // ---------------------------------------------------------------- helpers

    private static String hex(byte[] b) { return hex(b, b.length); }

    private static String hex(byte[] b, int max) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.length && i < max; i++) sb.append(String.format("%02X ", b[i]));
        if (b.length > max) sb.append("...");
        return sb.toString().trim();
    }

    private void log(String s) {
        handler.post(() -> listener.onLog("BLE  " + s));
    }

    private void state(String s) {
        handler.post(() -> listener.onState(s));
    }
}