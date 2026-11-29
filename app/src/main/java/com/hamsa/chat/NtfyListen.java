package com.hamsa.chat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Listens to the ntfy inbox from Java, outside the page: a plain HTTPS stream (one JSON line per message) that keeps
 * working while the screen is off, when the page's own timers and sockets are slowed down by Android. Every note that
 * arrives is handed to the page (window.hamsaNt), which checks, decrypts and shows it. Nothing is read here.
 */
final class NtfyListen {
    private static final Map<String, String> since = new HashMap<>();     // server -> last message id seen
    private static final List<HttpURLConnection> open = new ArrayList<>();
    private static String key = "";
    private static int gen = 0;

    private NtfyListen() { }

    static synchronized void set(String json) {
        List<String> servers = new ArrayList<>(), topics = new ArrayList<>();
        try {
            JSONObject o = new JSONObject(json);
            JSONArray s = o.optJSONArray("servers"), t = o.optJSONArray("topics");
            if (s != null) for (int i = 0; i < s.length(); i++) { String u = s.getString(i); if (u.matches("https?://[A-Za-z0-9.:-]+")) servers.add(u); }
            if (t != null) for (int i = 0; i < t.length(); i++) { String x = t.getString(i); if (x.matches("[-_A-Za-z0-9]{1,64}")) topics.add(x); }
        } catch (Exception ignored) { }
        java.util.Collections.sort(topics);
        String k = servers + "|" + topics;
        if (k.equals(key)) return;
        key = k;
        final int g = ++gen;
        for (HttpURLConnection c : open) try { c.disconnect(); } catch (Exception ignored) { }
        open.clear();
        if (servers.isEmpty() || topics.isEmpty()) return;
        final String list = android.text.TextUtils.join(",", topics);
        for (final String base : servers) new Thread(() -> loop(base, list, g), "ntfy-" + base).start();
    }

    private static boolean current(int g) { synchronized (NtfyListen.class) { return g == gen; } }

    private static void loop(String base, String topics, int g) {
        long backoff = 3000;
        while (current(g)) {
            HttpURLConnection c = null;
            try {
                String s;
                synchronized (NtfyListen.class) { s = since.get(base); }
                if (s == null) s = String.valueOf(System.currentTimeMillis() / 1000 - 12 * 3600);   // what waited for us
                c = (HttpURLConnection) new URL(base + "/" + topics + "/json?since=" + s).openConnection();
                c.setConnectTimeout(20000);
                c.setReadTimeout(120000);                 // ntfy sends a keep-alive line about every 45 s
                synchronized (NtfyListen.class) { if (!current(g)) return; open.add(c); }
                BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
                state(base, true);
                backoff = 3000;
                String line;
                while (current(g) && (line = r.readLine()) != null) {
                    if (line.isEmpty()) continue;
                    JSONObject o = new JSONObject(line);
                    if (!"message".equals(o.optString("event"))) continue;
                    String id = o.optString("id");
                    if (!id.isEmpty()) synchronized (NtfyListen.class) { since.put(base, id.replaceAll("[^A-Za-z0-9]", "")); }
                    if (Engine.app() != null) KeepAliveService.wake(Engine.app(), 10000);   // a few seconds awake to handle it
                    Engine.js("window.hamsaNt && hamsaNt(" + JSONObject.quote(o.optString("message")) + ")");
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Exception ignored) { } synchronized (NtfyListen.class) { open.remove(c); } }
            }
            state(base, false);
            if (!current(g)) return;
            try { Thread.sleep(backoff); } catch (InterruptedException e) { return; }
            backoff = Math.min(backoff * 2, 60000);
        }
    }

    private static void state(String base, boolean ok) {
        Engine.js("window.hamsaNtState && hamsaNtState(" + JSONObject.quote(base) + "," + ok + ")");
    }
}
