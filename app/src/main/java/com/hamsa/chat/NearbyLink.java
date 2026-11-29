package com.hamsa.chat;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;

import com.google.android.gms.nearby.Nearby;
import com.google.android.gms.nearby.connection.AdvertisingOptions;
import com.google.android.gms.nearby.connection.ConnectionInfo;
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback;
import com.google.android.gms.nearby.connection.ConnectionResolution;
import com.google.android.gms.nearby.connection.ConnectionsClient;
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo;
import com.google.android.gms.nearby.connection.DiscoveryOptions;
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback;
import com.google.android.gms.nearby.connection.Payload;
import com.google.android.gms.nearby.connection.PayloadCallback;
import com.google.android.gms.nearby.connection.PayloadTransferUpdate;
import com.google.android.gms.nearby.connection.Strategy;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Messages without internet: nearby Hamsa phones find each other over Bluetooth, with two links side by side:
 *  • plain Bluetooth Low Energy ({@link BleLink}) on every phone, so phones without Google Play services take part;
 *  • Google's Nearby Connections (Bluetooth and Wi-Fi, faster) on phones that have Google Play services.
 * No pairing needed. It carries exactly what the local network
 * beacon carries: small notes that are already encrypted and signed for one friend, so a phone that relays or
 * receives a note it isn't meant for learns nothing. It only runs when the user turned it on and either this
 * phone has no internet or Hamsa is open on the screen (to save battery the rest of the time).
 */
final class NearbyLink {
    private NearbyLink() { }

    private static final String SERVICE = "com.hamsa.chat.notes.v1";
    private static final int MAX = 32 * 1024;            // Nearby's limit for a single bytes payload
    private static ConnectionsClient client;
    private static Context app;
    private static boolean running = false;
    private static String myName;
    private static final Set<String> peers = new HashSet<>();
    private static final Set<String> pending = new HashSet<>();
    // what happened, for "Connection check"
    private static String advState = "-", discState = "-", lastErr = "";
    private static int found = 0, sentN = 0, recvN = 0;
    private static String err(Exception e) {
        String m = e == null ? "" : String.valueOf(e.getMessage());
        return m.length() > 80 ? m.substring(0, 80) : m;
    }
    // hopping: every note travels with an id and a hop count; each phone passes a note on once to its other
    // neighbours (up to HOPS times in total), so a message can cross a chain of Hamsa phones
    private static final int HOPS = 6;
    private static final java.util.LinkedHashMap<String, Boolean> seen = new java.util.LinkedHashMap<String, Boolean>(256, 0.75f, false) {
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> e) { return size() > 2000; }
    };

    private static final android.os.Handler H = new android.os.Handler(android.os.Looper.getMainLooper());
    private static boolean nearbyOn = false;               // this phone has Google Play services: Nearby runs too
    private static final java.util.Map<String, Integer> tries = new java.util.HashMap<>();

    static boolean hasPlay(Context c) {
        try {
            return com.google.android.gms.common.GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(c)
                    == com.google.android.gms.common.ConnectionResult.SUCCESS;
        } catch (Throwable t) { return false; }
    }

    static boolean enabled(Context c) { return prefs(c).getBoolean("bt", false); }
    static void setEnabled(Context c, boolean on) { prefs(c).edit().putBoolean("bt", on).apply(); update(c); }
    private static SharedPreferences prefs(Context c) { return c.getApplicationContext().getSharedPreferences("hamsa", Context.MODE_PRIVATE); }

    /** The permissions Nearby needs on this Android version. */
    static String[] needed() {
        List<String> p = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            p.add(Manifest.permission.BLUETOOTH_SCAN);
            p.add(Manifest.permission.BLUETOOTH_ADVERTISE);
            p.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        // Nearby's discovery still asks for location on every Android version (seen on Android 16:
        // MISSING_PERMISSION_ACCESS_COARSE_LOCATION); it is only used to find nearby phones, never read
        p.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        p.add(Manifest.permission.ACCESS_FINE_LOCATION);
        return p.toArray(new String[0]);
    }

    static boolean permitted(Context c) {
        if (Build.VERSION.SDK_INT < 23) return true;
        for (String p : needed()) {
            if (p.equals(Manifest.permission.ACCESS_FINE_LOCATION)) continue;     // "approximate" location is enough
            if (c.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    static boolean hasInternet(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network n = cm.getActiveNetwork();
            NetworkCapabilities nc = n == null ? null : cm.getNetworkCapabilities(n);
            return nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        } catch (Exception e) {
            return true;
        }
    }

    /** Start or stop according to the setting, the permissions, the internet and whether Hamsa is on screen. */
    static void update(Context c) {
        Engine.main(() -> {
            app = c.getApplicationContext();
            boolean want = enabled(app) && permitted(app) && (!hasInternet(app) || Engine.uiVisible);
            if (want && !running) start();
            else if (!want && running) stop();
        });
    }

    static String state(Context c) {
        try {
            JSONObject o = new JSONObject();
            o.put("on", enabled(c)); o.put("permitted", permitted(c)); o.put("running", running); o.put("peers", peers.size() + BleLink.peers());
            o.put("internet", hasInternet(c));
            o.put("adv", advState); o.put("disc", discState); o.put("err", lastErr);
            o.put("found", found); o.put("sent", sentN); o.put("recv", recvN);
            o.put("play", nearbyOn); o.put("ble", BleLink.running); o.put("bleAdv", BleLink.advState); o.put("bleScan", BleLink.scanState);
            o.put("bleNear", BleLink.nearCount()); o.put("blePeers", BleLink.peers()); o.put("bleSent", BleLink.sentN); o.put("bleRecv", BleLink.recvN);
            if (lastErr.isEmpty() && !BleLink.lastErr.isEmpty()) o.put("err", BleLink.lastErr);
            try {
                android.bluetooth.BluetoothManager bm = (android.bluetooth.BluetoothManager) c.getSystemService(Context.BLUETOOTH_SERVICE);
                o.put("bt", bm != null && bm.getAdapter() != null && bm.getAdapter().isEnabled());
            } catch (Exception e) { o.put("bt", "?"); }
            try {
                android.location.LocationManager lm = (android.location.LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
                o.put("loc", Build.VERSION.SDK_INT < 28 || (lm != null && lm.isLocationEnabled()));
            } catch (Exception e) { o.put("loc", "?"); }
            o.put("sdk", Build.VERSION.SDK_INT);
            return o.toString();
        } catch (Exception e) { return "{}"; }
    }

    private static void start() {
        running = true; lastErr = "";
        if (BleLink.supported(app)) BleLink.start(app);
        nearbyOn = hasPlay(app);
        if (nearbyOn) startNearby(); else { advState = "no-play"; discState = "no-play"; }
        H.removeCallbacks(watch); H.postDelayed(watch, 30_000);
    }

    // every 30 s: whatever failed is tried again, and a search that found nobody is restarted
    private static final Runnable watch = new Runnable() {
        @Override public void run() {
            if (!running) return;
            if (!BleLink.running && BleLink.supported(app)) BleLink.start(app);    // e.g. Bluetooth was switched on meanwhile
            if (nearbyOn && client != null) {
                if ("fail".equals(advState)) {
                    try { client.stopAdvertising(); } catch (Exception ignored) { }
                    advertise();
                }
                boolean alone; synchronized (peers) { alone = peers.isEmpty() && pending.isEmpty(); }
                if ("fail".equals(discState) || alone) {
                    try { client.stopDiscovery(); } catch (Exception ignored) { }
                    discover();
                }
            }
            H.postDelayed(this, 30_000);
        }
    };

    private static void advertise() {
        advState = "…";
        client.startAdvertising(myName, SERVICE, lifecycle, new AdvertiseOptions().build())
                .addOnSuccessListener(v -> advState = "ok")
                .addOnFailureListener(e -> { if (already(e)) advState = "ok"; else { advState = "fail"; lastErr = "adv: " + err(e); } });
    }
    private static void discover() {
        discState = "…";
        client.startDiscovery(SERVICE, discovery, new DiscoverOptions().build())
                .addOnSuccessListener(v -> discState = "ok")
                .addOnFailureListener(e -> { if (already(e)) discState = "ok"; else { discState = "fail"; lastErr = "disc: " + err(e); } });
    }
    // "already advertising / discovering / connected" are not failures
    private static boolean already(Exception e) {
        String m = String.valueOf(e == null ? "" : e.getMessage());
        return m.startsWith("8001") || m.startsWith("8002") || m.startsWith("8003") || m.contains("ALREADY");
    }
    private static final class AdvertiseOptions { AdvertisingOptions build() { return new AdvertisingOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build(); } }
    private static final class DiscoverOptions { DiscoveryOptions build() { return new DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build(); } }

    private static void startNearby() {
        try {
            client = Nearby.getConnectionsClient(app);
            byte[] r = new byte[6]; new SecureRandom().nextBytes(r);
            StringBuilder sb = new StringBuilder("h");
            for (byte b : r) sb.append(String.format("%02x", b));
            myName = sb.toString();                      // random each time: says nothing about who you are
            advertise(); discover();
        } catch (Exception e) {
            nearbyOn = false; advState = "fail"; lastErr = "start: " + err(e);
        }
    }

    private static void stop() {
        running = false; advState = "-"; discState = "-"; H.removeCallbacks(watch);
        try {
            if (client != null) { client.stopAdvertising(); client.stopDiscovery(); client.stopAllEndpoints(); }
        } catch (Exception ignored) { }
        synchronized (peers) { peers.clear(); pending.clear(); }
        tries.clear();
        BleLink.stop();
    }

    /** Sends a note to every nearby Hamsa phone (who pass it on). */
    static void send(String text) {
        if (text == null) return;
        byte[] r = new byte[8]; new SecureRandom().nextBytes(r);
        StringBuilder id = new StringBuilder();
        for (byte x : r) id.append(String.format("%02x", x));
        synchronized (seen) { seen.put(id.toString(), Boolean.TRUE); }
        relay(HOPS, id.toString(), text, null);
    }

    /** Envelope: "H1|hops|id|note". Goes out on both links; "except" is where it came from. */
    private static void relay(int hops, String id, String text, String except) {
        if (!running || hops <= 0) return;
        byte[] b = ("H1|" + hops + "|" + id + "|" + text).getBytes(StandardCharsets.UTF_8);
        if (b.length > MAX) return;
        BleLink.send(b, except != null && except.startsWith("ble:") ? except.substring(4) : null);
        if (client == null || !nearbyOn) return;
        List<String> to = new ArrayList<>();
        synchronized (peers) { for (String p : peers) if (!p.equals(except)) to.add(p); }
        if (to.isEmpty()) return;
        sentN++;
        try { client.sendPayload(to, Payload.fromBytes(b)).addOnFailureListener(e -> lastErr = "send: " + err(e)); } catch (Exception e) { lastErr = "send: " + err(e); }
    }

    private static final EndpointDiscoveryCallback discovery = new EndpointDiscoveryCallback() {
        @Override public void onEndpointFound(String id, DiscoveredEndpointInfo info) {
            if (!running || client == null || !SERVICE.equals(info.getServiceId())) return;
            found++;
            synchronized (peers) { if (peers.contains(id) || pending.contains(id)) return; }
            // one of the two phones asks first, so they don't both request at the same moment; if that doesn't
            // happen within a few seconds (it failed, or that phone can't), the other one asks
            boolean first = myName.compareTo(info.getEndpointName()) < 0;
            H.postDelayed(() -> ask(id, 0), first ? 0 : 6000);
        }
        @Override public void onEndpointLost(String id) { synchronized (peers) { pending.remove(id); } }
    };

    private static void ask(String id, int attempt) {
        if (!running || client == null) return;
        synchronized (peers) { if (peers.contains(id) || pending.contains(id)) return; pending.add(id); }
        client.requestConnection(myName, id, lifecycle)
                .addOnFailureListener(e -> {
                    synchronized (peers) { pending.remove(id); }
                    if (already(e)) { synchronized (peers) { peers.add(id); } return; }
                    lastErr = "connect: " + err(e);
                    if (attempt < 3) H.postDelayed(() -> ask(id, attempt + 1), 4000L * (attempt + 1));   // try again a little later
                });
    }

    private static final ConnectionLifecycleCallback lifecycle = new ConnectionLifecycleCallback() {
        @Override public void onConnectionInitiated(String id, ConnectionInfo info) {
            if (!running || client == null) return;
            client.acceptConnection(id, payloads);       // notes are encrypted and signed; nothing to confirm by hand
        }
        @Override public void onConnectionResult(String id, ConnectionResolution result) {
            int code = result.getStatus().getStatusCode();
            boolean ok = result.getStatus().isSuccess() || code == 8003;      // 8003: already connected to it
            if (!ok) lastErr = "result: " + code;
            synchronized (peers) { pending.remove(id); if (ok) peers.add(id); }
            if (ok) Engine.js("window.hamsaNet && hamsaNet()");   // a friend may be in reach: knock and send what's waiting
        }
        @Override public void onDisconnected(String id) {
            synchronized (peers) { peers.remove(id); pending.remove(id); }
            if (running) H.postDelayed(() -> ask(id, 1), 3000);                 // the phone may still be there: link again
        }
    };

    private static final PayloadCallback payloads = new PayloadCallback() {
        @Override public void onPayloadReceived(String id, Payload p) {
            if (p.getType() != Payload.Type.BYTES || p.asBytes() == null) return;
            recvN++;
            incoming(p.asBytes(), id);
        }
        @Override public void onPayloadTransferUpdate(String id, PayloadTransferUpdate u) { }
    };

    /** A note from either link: delivered to the page once, then passed on to the other phones nearby. */
    static void incoming(byte[] b, String id) {
        Engine.main(() -> {
            if (b == null || b.length > MAX) return;
            String s = new String(b, StandardCharsets.UTF_8);
            String text; int hops = 0; String nid = null;
            if (s.startsWith("H1|")) {
                int a = s.indexOf('|', 3), c = a < 0 ? -1 : s.indexOf('|', a + 1);
                if (a < 0 || c < 0) return;
                try { hops = Integer.parseInt(s.substring(3, a)); } catch (Exception e) { return; }
                nid = s.substring(a + 1, c); text = s.substring(c + 1);
                if (nid.isEmpty() || nid.length() > 40 || hops > HOPS) return;
                synchronized (seen) { if (seen.containsKey(nid)) return; seen.put(nid, Boolean.TRUE); }   // each note once
            } else text = s;                               // from an older version: deliver, don't pass on
            if (!text.startsWith("{")) return;
            Engine.js("window.hamsaLan && hamsaLan(" + JSONObject.quote(text) + ")");
            if (nid != null) relay(hops - 1, nid, text, id);  // pass it on to the other phones nearby
        });
    }
}
