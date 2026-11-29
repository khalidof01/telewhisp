package com.hamsa.chat;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import java.io.ByteArrayOutputStream;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Plain Bluetooth Low Energy link between nearby Hamsa phones. Unlike Google's Nearby Connections it needs no
 * Google Play services, so it works on every Android phone with Bluetooth (5.0+). Each phone advertises a Hamsa
 * service and scans for it; to pass a note it connects to the other phone, writes the note in small pieces to one
 * characteristic, and the other phone puts the pieces back together. No pairing: the notes are already encrypted
 * and signed for one friend, so a phone that relays one learns nothing. Hops and duplicates are handled by
 * {@link NearbyLink}, which runs both links side by side.
 */
@SuppressWarnings("MissingPermission")   // only started after NearbyLink.permitted() said yes
final class BleLink {
    private BleLink() { }

    static final UUID SVC = UUID.fromString("7a3c0001-5f2e-4d1b-9b8a-6c48a1d2e3f0");
    static final UUID RX = UUID.fromString("7a3c0002-5f2e-4d1b-9b8a-6c48a1d2e3f0");
    private static final int HEAD = 6;                     // 4-byte note id, piece number, number of pieces
    private static final long SEEN_FOR = 90_000;           // a phone we heard within this time counts as near
    private static final long IDLE = 20_000;               // close a link we have nothing more to send on
    private static final int MAX_LINKS = 4;

    private static final Handler H = new Handler(Looper.getMainLooper());
    private static Context app;
    private static BluetoothManager bm;
    private static BluetoothAdapter ad;
    private static BluetoothLeAdvertiser adv;
    private static BluetoothLeScanner scn;
    private static BluetoothGattServer server;
    static boolean running = false;
    static String advState = "-", scanState = "-", lastErr = "";
    static int found = 0, sentN = 0, recvN = 0;

    private static final Map<String, Long> near = new HashMap<>();            // address -> last seen
    private static final Map<String, Long> badUntil = new HashMap<>();        // address -> don't try before
    private static final Map<String, Link> links = new HashMap<>();           // address -> our outgoing link
    private static final Map<String, Parts> parts = new HashMap<>();          // address|id -> pieces arriving
    private static final java.util.LinkedHashMap<String, Boolean> done = new java.util.LinkedHashMap<String, Boolean>(64, 0.75f, false) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) { return size() > 500; }
    };                                                                         // notes already put together (a piece sent twice)

    private static final class Link {
        final String addr; BluetoothGatt gatt; BluetoothGattCharacteristic ch; int mtu = 23;
        boolean ready = false, busy = false; long last = System.currentTimeMillis();
        final ArrayDeque<byte[]> q = new ArrayDeque<>();
        Link(String a) { addr = a; }
    }
    private static final class Parts { final byte[][] p; int got = 0; final long at = System.currentTimeMillis(); Parts(int n) { p = new byte[n][]; } }

    static int peers() { synchronized (links) { int n = 0; for (Link l : links.values()) if (l.ready) n++; return n; } }
    static int nearCount() { long now = System.currentTimeMillis(); synchronized (near) { int n = 0; for (long t : near.values()) if (now - t < SEEN_FOR) n++; return n; } }

    static boolean supported(Context c) {
        try {
            BluetoothManager m = (BluetoothManager) c.getSystemService(Context.BLUETOOTH_SERVICE);
            return Build.VERSION.SDK_INT >= 21 && m != null && m.getAdapter() != null
                    && c.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_BLUETOOTH_LE);
        } catch (Exception e) { return false; }
    }

    static void start(Context c) {
        if (running) return;
        app = c.getApplicationContext();
        try {
            bm = (BluetoothManager) app.getSystemService(Context.BLUETOOTH_SERVICE);
            ad = bm == null ? null : bm.getAdapter();
            if (ad == null || !ad.isEnabled()) { advState = "off"; scanState = "off"; lastErr = "ble: bluetooth off"; return; }
            running = true; lastErr = "";
            openServer();
            startAdvertising();
            startScan();
            H.removeCallbacks(tick); H.postDelayed(tick, 15_000);
        } catch (Exception e) { lastErr = "ble start: " + msg(e); stop(); }
    }

    static void stop() {
        running = false;
        H.removeCallbacks(tick);
        try { if (adv != null) adv.stopAdvertising(advCb); } catch (Exception ignored) { }
        try { if (scn != null) scn.stopScan(scanCb); } catch (Exception ignored) { }
        synchronized (links) { for (Link l : links.values()) closeLink(l); links.clear(); }
        try { if (server != null) server.close(); } catch (Exception ignored) { }
        server = null; adv = null; scn = null;
        synchronized (parts) { parts.clear(); }
        synchronized (near) { near.clear(); }
        advState = "-"; scanState = "-";
    }

    // --- being found, and receiving ---
    private static void openServer() {
        server = bm.openGattServer(app, serverCb);
        if (server == null) { lastErr = "ble: no gatt server"; return; }
        BluetoothGattService s = new BluetoothGattService(SVC, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        BluetoothGattCharacteristic rx = new BluetoothGattCharacteristic(RX,
                BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE);
        s.addCharacteristic(rx);
        server.addService(s);
    }

    private static void startAdvertising() {
        adv = ad.getBluetoothLeAdvertiser();
        if (adv == null) { advState = "unsupported"; return; }       // this phone can only scan; others still reach it when it connects out
        AdvertiseSettings st = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                .setConnectable(true).setTimeout(0).build();
        AdvertiseData data = new AdvertiseData.Builder().addServiceUuid(new ParcelUuid(SVC)).setIncludeDeviceName(false).build();
        advState = "…";
        try { adv.startAdvertising(st, data, advCb); } catch (Exception e) { advState = "fail"; lastErr = "ble adv: " + msg(e); }
    }

    private static final AdvertiseCallback advCb = new AdvertiseCallback() {
        @Override public void onStartSuccess(AdvertiseSettings s) { advState = "ok"; }
        @Override public void onStartFailure(int code) {
            if (code == ADVERTISE_FAILED_ALREADY_STARTED) { advState = "ok"; return; }
            advState = "fail"; lastErr = "ble adv: " + code;
        }
    };

    private static final BluetoothGattServerCallback serverCb = new BluetoothGattServerCallback() {
        @Override public void onCharacteristicWriteRequest(BluetoothDevice d, int reqId, BluetoothGattCharacteristic c, boolean prepared,
                                                           boolean needResp, int offset, byte[] v) {
            boolean ok = c != null && RX.equals(c.getUuid()) && v != null && v.length > HEAD && offset == 0 && !prepared;
            if (needResp) try { server.sendResponse(d, reqId, ok ? BluetoothGatt.GATT_SUCCESS : BluetoothGatt.GATT_FAILURE, 0, null); } catch (Exception ignored) { }
            if (!ok) return;
            synchronized (near) { near.put(d.getAddress(), System.currentTimeMillis()); }
            piece(d.getAddress(), v);
        }
    };

    private static void piece(String from, byte[] v) {
        int idx = v[4] & 0xff, n = v[5] & 0xff;
        if (n == 0 || idx >= n) return;
        String key = from + "|" + (v[0] & 0xff) + "." + (v[1] & 0xff) + "." + (v[2] & 0xff) + "." + (v[3] & 0xff);
        byte[] whole = null;
        synchronized (parts) {
            if (done.containsKey(key)) return;
            Parts p = parts.get(key);
            if (p == null || p.p.length != n) { p = new Parts(n); parts.put(key, p); }
            if (p.p[idx] == null) { p.p[idx] = java.util.Arrays.copyOfRange(v, HEAD, v.length); p.got++; }
            if (p.got == n) {
                parts.remove(key); done.put(key, Boolean.TRUE);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                for (byte[] b : p.p) out.write(b, 0, b.length);
                whole = out.toByteArray();
            }
        }
        if (whole != null) { recvN++; NearbyLink.incoming(whole, "ble:" + from); }
    }

    // --- finding the others ---
    private static void startScan() {
        scn = ad.getBluetoothLeScanner();
        if (scn == null) { scanState = "unsupported"; return; }
        List<ScanFilter> f = Collections.singletonList(new ScanFilter.Builder().setServiceUuid(new ParcelUuid(SVC)).build());
        ScanSettings st = new ScanSettings.Builder()
                .setScanMode(Engine.uiVisible ? ScanSettings.SCAN_MODE_LOW_LATENCY : ScanSettings.SCAN_MODE_BALANCED).build();
        scanState = "…";
        try { scn.startScan(f, st, scanCb); scanState = "ok"; } catch (Exception e) { scanState = "fail"; lastErr = "ble scan: " + msg(e); }
    }

    private static final ScanCallback scanCb = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult r) {
            if (r == null || r.getDevice() == null) return;
            String a = r.getDevice().getAddress();
            boolean fresh;
            synchronized (near) { Long t = near.put(a, System.currentTimeMillis()); fresh = t == null || System.currentTimeMillis() - t > SEEN_FOR; }
            if (fresh) { found++; Engine.js("window.hamsaNet && hamsaNet()"); }   // a friend may be in reach: knock and send what waits
        }
        @Override public void onBatchScanResults(List<ScanResult> rs) { if (rs != null) for (ScanResult r : rs) onScanResult(0, r); }
        @Override public void onScanFailed(int code) { scanState = "fail"; lastErr = "ble scan: " + code; }
    };

    // every 15 s: forget phones gone quiet, close idle links, restart what failed
    private static final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            long now = System.currentTimeMillis();
            synchronized (near) { near.values().removeIf(t -> now - t > 5 * SEEN_FOR); }
            synchronized (parts) { parts.values().removeIf(p -> now - p.at > 60_000); }
            synchronized (links) {
                Iterator<Link> it = links.values().iterator();
                while (it.hasNext()) { Link l = it.next(); if (l.q.isEmpty() && !l.busy && now - l.last > IDLE) { closeLink(l); it.remove(); } }
            }
            try {
                if ("fail".equals(advState)) { try { adv.stopAdvertising(advCb); } catch (Exception ignored) { } startAdvertising(); }
                if ("fail".equals(scanState)) { try { scn.stopScan(scanCb); } catch (Exception ignored) { } startScan(); }
            } catch (Exception ignored) { }
            H.postDelayed(this, 15_000);
        }
    };

    // --- sending ---
    /** Sends one note (an envelope from NearbyLink) to every Hamsa phone seen nearby, except the one it came from. */
    static void send(byte[] note, String exceptAddr) {
        if (Looper.myLooper() != Looper.getMainLooper()) { H.post(() -> send(note, exceptAddr)); return; }   // all link work on one thread
        if (!running) return;
        long now = System.currentTimeMillis();
        List<String> to = new ArrayList<>();
        synchronized (near) { for (Map.Entry<String, Long> e : near.entrySet()) if (now - e.getValue() < SEEN_FOR && !e.getKey().equals(exceptAddr)) to.add(e.getKey()); }
        for (String a : to) {
            Long bad = badUntil.get(a); if (bad != null && bad > now) continue;
            enqueue(a, note);
        }
    }

    private static void enqueue(String addr, byte[] note) {
        H.post(() -> {
            if (!running) return;
            Link l;
            synchronized (links) {
                l = links.get(addr);
                if (l == null) {
                    if (links.size() >= MAX_LINKS) return;
                    l = new Link(addr); links.put(addr, l);
                    try {
                        BluetoothDevice d = ad.getRemoteDevice(addr);
                        l.gatt = Build.VERSION.SDK_INT >= 23 ? d.connectGatt(app, false, clientCb, BluetoothDevice.TRANSPORT_LE) : d.connectGatt(app, false, clientCb);
                    } catch (Exception e) { links.remove(addr); lastErr = "ble connect: " + msg(e); return; }
                    if (l.gatt == null) { links.remove(addr); return; }
                    final Link fl = l;
                    H.postDelayed(() -> { if (!fl.ready) fail(fl, "timeout"); }, 15_000);
                }
            }
            l.q.add(note);
            l.last = System.currentTimeMillis();
            pump(l);
        });
    }

    // the note goes in pieces that fit the link; the next piece leaves when the last one was taken
    private static final Map<BluetoothGatt, ArrayDeque<byte[]>> pieces = new HashMap<>();
    private static void pump(Link l) {
        if (!l.ready || l.busy) return;
        ArrayDeque<byte[]> ps = pieces.get(l.gatt);
        if (ps == null || ps.isEmpty()) {
            byte[] note = l.q.poll(); if (note == null) return;
            ps = split(note, Math.max(20, l.mtu - 3 - HEAD)); if (ps == null) { pump(l); return; }
            pieces.put(l.gatt, ps);
        }
        byte[] next = ps.peek();
        l.busy = true; l.last = System.currentTimeMillis();
        boolean ok;
        try {
            l.ch.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            if (Build.VERSION.SDK_INT >= 33) ok = l.gatt.writeCharacteristic(l.ch, next, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == 0;
            else { l.ch.setValue(next); ok = l.gatt.writeCharacteristic(l.ch); }
        } catch (Exception e) { ok = false; lastErr = "ble write: " + msg(e); }
        if (!ok) { l.busy = false; H.postDelayed(() -> pump(l), 200); }
    }

    private static ArrayDeque<byte[]> split(byte[] note, int size) {
        int n = (note.length + size - 1) / size;
        if (n == 0 || n > 255) return null;                  // too big for this link
        byte[] id = new byte[4]; new SecureRandom().nextBytes(id);
        ArrayDeque<byte[]> out = new ArrayDeque<>();
        for (int i = 0; i < n; i++) {
            int from = i * size, len = Math.min(size, note.length - from);
            byte[] b = new byte[HEAD + len];
            System.arraycopy(id, 0, b, 0, 4); b[4] = (byte) i; b[5] = (byte) n;
            System.arraycopy(note, from, b, HEAD, len);
            out.add(b);
        }
        return out;
    }

    private static Link linkOf(BluetoothGatt g) { synchronized (links) { for (Link l : links.values()) if (l.gatt == g) return l; } return null; }

    private static final BluetoothGattCallback clientCb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
            H.post(() -> {
                Link l = linkOf(g); if (l == null) { try { g.close(); } catch (Exception ignored) { } return; }
                if (state == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    boolean asked = false;
                    try { asked = g.requestMtu(517); } catch (Exception ignored) { }
                    if (!asked) try { g.discoverServices(); } catch (Exception e) { fail(l, "discover"); }
                } else fail(l, "state " + status);
            });
        }
        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            H.post(() -> {
                Link l = linkOf(g); if (l == null) return;
                if (status == BluetoothGatt.GATT_SUCCESS) l.mtu = mtu;
                try { if (!g.discoverServices()) fail(l, "discover"); } catch (Exception e) { fail(l, "discover"); }
            });
        }
        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            H.post(() -> {
                Link l = linkOf(g); if (l == null) return;
                BluetoothGattService s = status == BluetoothGatt.GATT_SUCCESS ? g.getService(SVC) : null;
                BluetoothGattCharacteristic c = s == null ? null : s.getCharacteristic(RX);
                if (c == null) { fail(l, "no hamsa service"); return; }
                l.ch = c; l.ready = true; l.last = System.currentTimeMillis();
                pump(l);
            });
        }
        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            H.post(() -> {
                Link l = linkOf(g); if (l == null) return;
                l.busy = false; l.last = System.currentTimeMillis();
                ArrayDeque<byte[]> ps = pieces.get(g);
                if (status != BluetoothGatt.GATT_SUCCESS) { fail(l, "write " + status); return; }
                if (ps != null) { ps.poll(); if (ps.isEmpty()) { pieces.remove(g); sentN++; } }
                pump(l);
            });
        }
    };

    private static void fail(Link l, String why) {
        lastErr = "ble " + why;
        synchronized (links) { if (links.get(l.addr) == l) links.remove(l.addr); }
        badUntil.put(l.addr, System.currentTimeMillis() + 20_000);    // try that phone again a little later
        closeLink(l);
    }

    private static void closeLink(Link l) {
        if (l.gatt != null) { pieces.remove(l.gatt); try { l.gatt.disconnect(); } catch (Exception ignored) { } try { l.gatt.close(); } catch (Exception ignored) { } }
        l.ready = false; l.busy = false; l.q.clear();
    }

    private static String msg(Exception e) { String m = String.valueOf(e.getMessage()); return m.length() > 80 ? m.substring(0, 80) : m; }
}
