package com.hamsa.chat;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.webkit.WebView;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Same-network meeting point: small, already encrypted notes are broadcast on the local network (UDP) so
 * two friends' phones on the same Wi-Fi find each other again without anything leaving the network.
 * This class only carries bytes; it cannot read them.
 */
final class LanBeacon {
    private static final int PORT = 47474;
    private final Context app;
    private final WebView web;
    private DatagramSocket socket;
    private Thread reader;
    private WifiManager.MulticastLock lock;

    LanBeacon(Context c, WebView w) { app = c.getApplicationContext(); web = w; }

    synchronized void start() {
        if (socket != null) return;
        try {
            DatagramSocket s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.setBroadcast(true);
            s.bind(new java.net.InetSocketAddress(PORT));
            socket = s;
            WifiManager wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) { lock = wm.createMulticastLock("hamsa-lan"); lock.setReferenceCounted(false); lock.acquire(); }
            reader = new Thread(this::readLoop, "hamsa-lan");
            reader.setDaemon(true);
            reader.start();
        } catch (Exception e) {
            stop();
        }
    }

    synchronized void stop() {
        if (socket != null) { socket.close(); socket = null; }
        if (lock != null && lock.isHeld()) lock.release();
        lock = null;
    }

    private void readLoop() {
        byte[] buf = new byte[4096];
        DatagramSocket s = socket;
        while (s != null && !s.isClosed()) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                String text = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                if (text.length() > 3500 || !text.startsWith("{")) continue;
                final String js = "window.hamsaLan && hamsaLan(" + JSONObject.quote(text) + ")";
                web.post(() -> web.evaluateJavascript(js, null));
            } catch (Exception e) {
                if (s.isClosed()) break;
            }
        }
    }

    void send(String text) {
        final byte[] data = text.getBytes(StandardCharsets.UTF_8);
        if (data.length > 3500) return;
        new Thread(() -> {
            try {
                DatagramSocket s = socket;
                if (s == null) { start(); s = socket; }
                if (s == null) return;
                for (InetAddress a : targets()) {
                    try { s.send(new DatagramPacket(data, data.length, a, PORT)); } catch (Exception ignored) { }
                }
            } catch (Exception ignored) { }
        }).start();
    }

    private static Set<InetAddress> targets() {
        Set<InetAddress> out = new LinkedHashSet<>();
        try {
            out.add(InetAddress.getByName("255.255.255.255"));
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) if (ia.getBroadcast() != null) out.add(ia.getBroadcast());
            }
        } catch (Exception ignored) { }
        return out;
    }
}
