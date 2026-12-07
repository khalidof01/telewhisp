package com.hamsa.chat;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.webkit.JavascriptInterface;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Methods callable from the page as window.AndroidBridge.*. Works with or without the screen open. */
final class Bridge {
    private static final String DATA_FILE = "hamsa-data.json";
    /** Saves go to the disk on this thread, one after another; only the newest waiting copy is written. */
    static final java.util.concurrent.ExecutorService SAVER = java.util.concurrent.Executors.newSingleThreadExecutor();
    static final java.util.concurrent.atomic.AtomicReference<String> pendingSave = new java.util.concurrent.atomic.AtomicReference<>();
    private final Context app;

    Bridge(Context c) { app = c.getApplicationContext(); }

        /** True on weak or old phones (little memory, or Android 9 and older with their older graphics drivers):
         *  the page then drops its heavy blur effects, which crashed the graphics driver / ran out of memory on some of them. */
        @JavascriptInterface
        public boolean lite() {
            try {
                if (Build.VERSION.SDK_INT <= 28) return true;
                android.app.ActivityManager am = (android.app.ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
                if (am == null) return false;
                if (am.isLowRamDevice()) return true;
                android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                return mi.totalMem > 0 && mi.totalMem < 3200L * 1024 * 1024;
            } catch (Exception e) { return false; }
        }

        @JavascriptInterface
        public void saveData(String json) {
            // written on a thread of its own, newest copy only: the page goes on at once instead of waiting for the disk
            pendingSave.set(json);
            SAVER.execute(() -> {
                String s = pendingSave.getAndSet(null); if (s == null) return;   // a newer copy already went
                File target = new File(app.getFilesDir(), DATA_FILE);
                File tmp = new File(app.getFilesDir(), DATA_FILE + ".tmp");
                try (OutputStream out = new FileOutputStream(tmp)) {
                    out.write(s.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (Exception e) {
                    return;
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.renameTo(target);
            });
        }

        @JavascriptInterface
        public String loadData() {
            try { SAVER.submit(() -> { }).get(); } catch (Exception ignored) { }   // a save still being written finishes first
            File f = new File(app.getFilesDir(), DATA_FILE);
            if (!f.exists()) return "";
            try (InputStream in = new FileInputStream(f)) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) buf.write(b, 0, n);
                return buf.toString("UTF-8");
            } catch (Exception e) {
                return "";
            }
        }

        // ---- full backup (with photos and videos): written piece by piece, so any size fits ----
        private static final class Big { OutputStream out; Uri uri; File file; String path; }
        private final Map<String, Big> bigs = new HashMap<>();

        @JavascriptInterface
        public String bigOpen(String name) {
            try {
                Big b = new Big();
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
                    cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Hamsa");
                    cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
                    b.uri = app.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (b.uri == null) return "";
                    b.out = app.getContentResolver().openOutputStream(b.uri);
                    b.path = "Download/Hamsa/" + name;
                } else {
                    File dir = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    if (dir == null) return "";
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                    b.file = new File(dir, name);
                    b.out = new java.io.BufferedOutputStream(new FileOutputStream(b.file), 1 << 20);
                    b.path = b.file.getAbsolutePath();
                }
                if (b.out == null) return "";
                String h = Long.toHexString(System.nanoTime());
                synchronized (bigs) { bigs.put(h, b); }
                return h;
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public boolean bigWrite(String handle, String base64) {
            Big b;
            synchronized (bigs) { b = bigs.get(handle); }
            if (b == null) return false;
            try { b.out.write(Base64.decode(base64, Base64.NO_WRAP)); return true; }
            catch (Exception e) { return false; }
        }

        /** Finishes the file (ok) or throws it away; returns where it was saved. */
        @JavascriptInterface
        public String bigClose(String handle, boolean ok) {
            Big b;
            synchronized (bigs) { b = bigs.remove(handle); }
            if (b == null) return "";
            try { b.out.close(); } catch (Exception e) { ok = false; }
            try {
                if (b.uri != null) {
                    if (ok) { ContentValues cv = new ContentValues(); cv.put(MediaStore.MediaColumns.IS_PENDING, 0); app.getContentResolver().update(b.uri, cv, null, null); }
                    else app.getContentResolver().delete(b.uri, null, null);
                } else if (!ok && b.file != null) {
                    //noinspection ResultOfMethodCallIgnored
                    b.file.delete();
                }
            } catch (Exception e) { return ""; }
            return ok ? b.path : "";
        }

        @JavascriptInterface
        public String exportFile(String name, String content) {
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
                    cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Hamsa");
                    Uri uri = app.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) return "";
                    try (OutputStream out = app.getContentResolver().openOutputStream(uri)) {
                        if (out == null) return "";
                        out.write(bytes);
                    }
                    return "Download/Hamsa/" + name;
                } else {
                    File dir = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    if (dir == null) return "";
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                    File f = new File(dir, name);
                    try (OutputStream out = new FileOutputStream(f)) {
                        out.write(bytes);
                    }
                    return f.getAbsolutePath();
                }
            } catch (Exception e) {
                return "";
            }
        }

        private final Map<Integer, OutputStream> outs = new HashMap<>();
        private final Map<Integer, String[]> outInfo = new HashMap<>();
        private int nextHandle = 1;

        private String safeName(String name) {
            String n = name == null ? "file" : name.replaceAll("[\\/:*?\"<>|]", "_").trim();
            return n.isEmpty() ? "file" : n;
        }

        @JavascriptInterface
        public synchronized int saveBegin(String name, String mime) {
            try {
                String fname = safeName(name);
                OutputStream out; String path, uriStr;
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, fname);
                    cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                    cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Hamsa");
                    Uri uri = app.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) return -1;
                    out = app.getContentResolver().openOutputStream(uri);
                    path = "Download/Hamsa/" + fname; uriStr = uri.toString();
                } else {
                    File dir = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    if (dir == null) return -1;
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                    File f = new File(dir, fname);
                    out = new FileOutputStream(f);
                    path = f.getAbsolutePath(); uriStr = "";
                }
                if (out == null) return -1;
                int h = nextHandle++;
                outs.put(h, out); outInfo.put(h, new String[]{path, uriStr});
                return h;
            } catch (Exception e) {
                return -1;
            }
        }

        /** Sharing: the file is written to Hamsa's private cache (not Downloads, not the gallery) for the app picked. */
        private final Map<Integer, File> shareFiles = new HashMap<>();
        @JavascriptInterface
        public synchronized int shareBegin(String name, String mime) {
            try {
                File dir = new File(app.getCacheDir(), "cam");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File[] old = dir.listFiles();                 // earlier shares are cleared after an hour
                if (old != null) for (File o : old) if (o.getName().startsWith("sh") && System.currentTimeMillis() - o.lastModified() > 3600_000L) //noinspection ResultOfMethodCallIgnored
                    o.delete();
                String fname = safeName(name).replace(' ', '_');
                File f = new File(dir, "sh" + Long.toHexString(System.nanoTime()) + "_" + fname);
                int h = nextHandle++;
                outs.put(h, new FileOutputStream(f)); outInfo.put(h, new String[]{f.getAbsolutePath(), ""}); shareFiles.put(h, f);
                return h;
            } catch (Exception e) { return -1; }
        }

        @JavascriptInterface
        public synchronized boolean shareEnd(int h, String mime) {
            OutputStream out = outs.remove(h); outInfo.remove(h); File f = shareFiles.remove(h);
            if (out == null || f == null) return false;
            try {
                out.close();
                Uri uri = CamFiles.uriFor(app, f);
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType(mime == null || mime.isEmpty() ? "application/octet-stream" : mime);
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.setClipData(ClipData.newRawUri(f.getName(), uri));
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Engine.launch(Intent.createChooser(send, null));
                return true;
            } catch (Exception e) { return false; }
        }

        @JavascriptInterface
        public synchronized boolean saveChunk(int h, String b64) {
            OutputStream out = outs.get(h);
            if (out == null) return false;
            try { out.write(Base64.decode(b64, Base64.DEFAULT)); return true; }
            catch (Exception e) { return false; }
        }

        @JavascriptInterface
        public synchronized String saveEnd(int h) {
            OutputStream out = outs.remove(h);
            String[] info = outInfo.remove(h);
            if (out == null || info == null) return "{}";
            try {
                out.close();
                JSONObject o = new JSONObject();
                o.put("path", info[0]); o.put("uri", info[1]);
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void openUri(String uri, String mime) {
            Intent v = new Intent(Intent.ACTION_VIEW);
            v.setDataAndType(Uri.parse(uri), mime);
            v.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Engine.launch(v);
        }

        /** Automatic backup: one file in Download/Hamsa, replaced each time (no pile of copies). */
        @JavascriptInterface
        public String backupFile(String name, String content) {
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    android.content.ContentResolver cr = app.getContentResolver();
                    Uri uri = null;
                    try (android.database.Cursor c = cr.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, new String[]{MediaStore.MediaColumns._ID},
                            MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                            new String[]{name, Environment.DIRECTORY_DOWNLOADS + "/Hamsa/"}, null)) {
                        if (c != null && c.moveToFirst()) uri = android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0));
                    } catch (Exception ignored) { }
                    if (uri != null) {
                        try (OutputStream out = cr.openOutputStream(uri, "wt")) {
                            if (out != null) { out.write(bytes); return "Download/Hamsa/" + name; }
                        } catch (Exception e) { uri = null; }        // not ours any more (e.g. after reinstalling): make a new one
                    }
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
                    cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Hamsa");
                    uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) return "";
                    try (OutputStream out = cr.openOutputStream(uri)) { if (out == null) return ""; out.write(bytes); }
                    return "Download/Hamsa/" + name;
                } else {
                    File dir = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    if (dir == null) return "";
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                    File f = new File(dir, name);
                    try (OutputStream out = new FileOutputStream(f)) { out.write(bytes); }
                    return f.getAbsolutePath();
                }
            } catch (Exception e) {
                return "";
            }
        }

        // ---- calls ----
        @JavascriptInterface
        public void callAudio(boolean active, boolean speaker) { Engine.main(() -> CallAudio.set(app, Engine.ui, active, speaker)); }

        /** Where call audio actually goes now: speaker / earpiece / headset / other. */
        @JavascriptInterface
        public String callRouteNow() { return CallAudio.route(app); }

        /** No earpiece (tablets): quiet loudspeaker on / off. */
        @JavascriptInterface
        public void callQuiet(boolean on) { Engine.main(() -> CallAudio.setQuiet(app, on)); }

        @JavascriptInterface
        public void notifyCall(String title, String text) { Notify.call(app, title, text); }

        @JavascriptInterface
        public void cancelCall() { Notify.cancelCall(app); }

        @JavascriptInterface
        public void showOverLock(boolean on) { Engine.main(() -> { Engine.overLock = on; Engine.applyWindow(); if (!on) CallActivity.close(); }); }

        /** Which private outputs exist: tablets usually have no earpiece, so calls can only use the loudspeaker. */
        @JavascriptInterface
        public String audioRoutes() {
            boolean ear = false, head = false;
            try {
                android.media.AudioManager am = (android.media.AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
                if (am != null && Build.VERSION.SDK_INT >= 31) {
                    // what calls can actually use (includes Bluetooth headsets ready for calls)
                    for (android.media.AudioDeviceInfo d : am.getAvailableCommunicationDevices()) {
                        int t = d.getType();
                        if (t == android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) ear = true;
                        if (t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET || t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                                || t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO || t == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
                                || t == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET) head = true;
                    }
                } else if (am != null && Build.VERSION.SDK_INT >= 23) {
                    for (android.media.AudioDeviceInfo d : am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)) {
                        int t = d.getType();
                        if (t == android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) ear = true;
                        if (t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET || t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                                || t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO || t == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
                                || (Build.VERSION.SDK_INT >= 31 && t == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)) head = true;
                    }
                } else ear = true;
            } catch (Exception e) { ear = true; }
            return "{\"earpiece\":" + ear + ",\"headset\":" + head + "}";
        }

        // ---- look & privacy of the window ----
        @JavascriptInterface
        public void setBars(String color, boolean lightBackground) { Engine.main(() -> { Engine.barColor = color; Engine.barLight = lightBackground; Engine.applyWindow(); }); }

        /** "github" or "play": which edition this is. */
        @JavascriptInterface
        public String flavor() { return BuildConfig.FLAVOR; }

        @JavascriptInterface
        public void setSecure(boolean on) { Engine.main(() -> { Engine.secure = on; Engine.applyWindow(); }); }

        // ---- background ----
        @JavascriptInterface
        public boolean batteryExempt() {
            if (Build.VERSION.SDK_INT < 23) return true;
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(app.getPackageName());
        }

        @JavascriptInterface
        public void requestBatteryExempt() {
            if (Build.VERSION.SDK_INT < 23) return;
            Engine.main(() -> {
                if (!Engine.launch(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + app.getPackageName()))))
                    Engine.launch(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            });
        }

        @JavascriptInterface
        public boolean canFullScreen() { return Notify.canFullScreen(app); }

        @JavascriptInterface
        public void openFullScreenSettings() {
            if (Build.VERSION.SDK_INT >= 34 && Engine.launch(new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:" + app.getPackageName())))) return;
            openAppSettings();
        }

        /** The phone maker's own "start automatically / don't close in the background" page, where there is one. */
        @JavascriptInterface
        public boolean openAutostart() {
            String[][] pages = {
                {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
                {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
                {"com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"},
                {"com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"},
                {"com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"},
                {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
                {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"},
                {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
                {"com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"},
                {"com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
                {"com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"},
                {"com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"},
                {"com.asus.mobilemanager", "com.asus.mobilemanager.entry.FunctionActivity"},
                {"com.transsion.phonemaster", "com.cyin.himgr.autostart.AutoStartActivity"},
            };
            for (String[] pg : pages) {
                Intent i = new Intent().setComponent(new android.content.ComponentName(pg[0], pg[1])).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try { app.startActivity(i); return true; } catch (Exception ignored) { }      // not on this phone: try the next
            }
            openAppSettings();
            return false;
        }

        @JavascriptInterface
        public String maker() { return String.valueOf(Build.MANUFACTURER); }

        @JavascriptInterface
        public void openAppSettings() { Engine.launch(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + app.getPackageName()))); }

        /** Always-on mode: a foreground service keeps the chat engine running, also after a reboot. */
        @JavascriptInterface
        public void keepAlive(boolean on) {
            app.getSharedPreferences("hamsa", Context.MODE_PRIVATE).edit().putBoolean("bg", on).apply();
            Engine.main(() -> {
                Intent svc = new Intent(app, KeepAliveService.class);
                try {
                    if (!on) { KeepAliveJob.cancel(app); app.stopService(svc); return; }
                    if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(svc); else app.startService(svc);
                    KeepAliveJob.schedule(app);
                } catch (Exception ignored) { }
            });
        }

        /** The page has drawn the chat a notification opened: take the cover away. */
        @JavascriptInterface
        public void uiReady() { Engine.main(() -> { if (Engine.ui != null) Engine.ui.uncover(); }); }

        /** Opening a chat: show the keyboard for the text box the page has just focused. */
        @JavascriptInterface
        public void showKeyboard() {
            Engine.main(() -> {
                try {
                    if (Engine.web == null || Engine.ui == null) return;
                    Engine.web.requestFocus();
                    android.view.inputmethod.InputMethodManager im = (android.view.inputmethod.InputMethodManager) app.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (im != null) im.showSoftInput(Engine.web, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
                } catch (Exception ignored) { }
            });
        }

        /** The ntfy inbox, listened to from Java (see NtfyListen). */
        @JavascriptInterface
        public void ntListen(String json) { NtfyListen.set(json == null ? "" : json); }

        @JavascriptInterface
        public boolean screenOpen() { return (Engine.ui != null && Engine.uiVisible) || ChatHeads.expanded; }

        // ---- same-network meeting point ----
        @JavascriptInterface
        public void lanStart() { Engine.lan().start(); }

        @JavascriptInterface
        public void lanStop() { Engine.lan().stop(); }

        @JavascriptInterface
        public void lanSend(String text) { Engine.lan().send(text); }

        /** A note to nearby phones over Bluetooth (independent of the local-network setting). */
        @JavascriptInterface
        public void btSend(String text) { NearbyLink.send(text); }

        // ---- Bluetooth / nearby phones, for when there is no internet ----
        @JavascriptInterface
        public String btState() { return NearbyLink.state(app); }

        @JavascriptInterface
        public void btSet(boolean on) { NearbyLink.setEnabled(app, on); }

        @JavascriptInterface
        public void requestBtPermission() {
            Engine.main(() -> {
                MainActivity a = Engine.ui;
                if (a != null && Build.VERSION.SDK_INT >= 23 && !NearbyLink.permitted(app)) a.requestPermissions(NearbyLink.needed(), MainActivity.BT_PERM);
                else Engine.js("window.hamsaBtPerm && hamsaBtPerm(" + NearbyLink.permitted(app) + ")");
            });
        }

        // ---- notifications ----
        @JavascriptInterface
        public String notifPermission() { return Notify.permission(app); }

        @JavascriptInterface
        public void requestNotifPermission() {
            Engine.main(() -> {
                MainActivity a = Engine.ui;
                if (Build.VERSION.SDK_INT >= 33 && a != null && a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    Notify.markAsked(app);
                    a.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, MainActivity.NOTIF_PERM);
                } else {
                    Engine.js("window.hamsaNotifPerm && hamsaNotifPerm(" + JSONObject.quote(Notify.permission(app)) + ")");
                }
            });
        }

        @JavascriptInterface
        public void notify(String title, String text, String tag, boolean sound, boolean vibrate) { Notify.message(app, title, text, tag, sound, vibrate); }

        @JavascriptInterface
        public void notifyS(String title, String text, String tag, boolean sound, boolean vibrate, String tone, String label) { Notify.message(app, title, text, tag, sound, vibrate, tone, label); }

        @JavascriptInterface
        public void wakeAt(String ms) { try { KeepAliveService.wakeAt(app, Long.parseLong(ms)); } catch (Exception ignored) { } }

        @JavascriptInterface
        public void notifFace(String tag, String pic, String name, String color) { Notify.face(app, tag, pic, name, color); }

        @JavascriptInterface
        public void notifyQuiet(String title, String text, String tag) { Notify.quietUpdate(app, title, text, tag); }

        @JavascriptInterface
        public void cancelNotif(String tag) { Notify.cancel(app, tag); }

        // ---- chat bubbles (floating heads over other apps) ----
        @JavascriptInterface
        public boolean bubbleCan() { return ChatHeads.can(app); }

        @JavascriptInterface
        public void bubbleAsk() { ChatHeads.ask(app); }

        @JavascriptInterface
        public void bubbleShow(String tag, String name, String avatar, String color, int count) { ChatHeads.show(app, tag, name, avatar, color, count); }

        @JavascriptInterface
        public void bubbleClear(String tag) { ChatHeads.clear(app, tag); }

        @JavascriptInterface
        public void bubbleFocus(String tag, String name, String avatar, String color) { ChatHeads.focus(app, tag, name, avatar, color); }

        @JavascriptInterface
        public void bubbleClose() { ChatHeads.collapse(app); }

        @JavascriptInterface
        public boolean bubbleOpen() { return ChatHeads.expanded; }

        // ---- things shared in from another app ----
        @JavascriptInterface
        public String shareTake() { String s = Engine.pendingShare; Engine.pendingShare = null; return s == null ? "" : s; }

        /** A piece of a shared file, as base64. */
        @JavascriptInterface
        public String shareRead(String k, long offset, int len) {
            if (k == null || !k.matches("[0-9]{1,2}\\.bin") || len <= 0 || len > (4 << 20)) return "";
            try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(new File(ShareActivity.dir(app), k), "r")) {
                if (offset >= f.length()) return "";
                f.seek(offset);
                byte[] b = new byte[(int) Math.min(len, f.length() - offset)];
                f.readFully(b);
                return Base64.encodeToString(b, Base64.NO_WRAP);
            } catch (Exception e) { return ""; }
        }

        @JavascriptInterface
        public void shareDone() { File d = ShareActivity.dir(app); File[] l = d.listFiles(); if (l != null) for (File f : l) f.delete(); }

        @JavascriptInterface
        public void bubbleOpenNow(String tag, String name, String avatar, String color) { ChatHeads.openNow(app, tag, name, avatar, color); }

        @JavascriptInterface
        public boolean is24h() { return android.text.format.DateFormat.is24HourFormat(app); }   // the phone's 12/24-hour clock

        @JavascriptInterface
        public String takeOpen() { String t = Engine.pendingOpen; Engine.pendingOpen = null; return t == null ? "" : t; }

        // ---- disguise ----
        @JavascriptInterface
        public String getAppIcon() { return Disguise.current(app); }

        @JavascriptInterface
        public void setAppIcon(String key) { Disguise.set(app, key); }

        // ---- scanning, sharing, links, clipboard ----
        @JavascriptInterface
        public void scanQR() {
            Engine.main(() -> {
                MainActivity a = Engine.ui;
                try { a.startActivityForResult(new Intent(a, ScannerActivity.class), MainActivity.SCAN_REQ); }
                catch (Exception e) { Engine.js("window.hamsaScanResult && hamsaScanResult(null)"); }
            });
        }

        @JavascriptInterface
        public void share(String text) {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_TEXT, text);
            Engine.launch(Intent.createChooser(send, null));
        }

        @JavascriptInterface
        public boolean shareApk() {
            if (!"github".equals(BuildConfig.FLAVOR)) return false;   // Google Play edition: share the store link instead
            try {
                File dir = new File(app.getCacheDir(), "share");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File out = new File(dir, ApkProvider.NAME);
                try (InputStream in = new FileInputStream(app.getApplicationInfo().sourceDir); OutputStream o = new FileOutputStream(out)) {
                    byte[] b = new byte[65536];
                    int n;
                    while ((n = in.read(b)) > 0) o.write(b, 0, n);
                }
                Uri uri = ApkProvider.uri(app);
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType(ApkProvider.MIME);
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.setClipData(ClipData.newRawUri(ApkProvider.NAME, uri));
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Engine.launch(Intent.createChooser(send, null));
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public void openLink(String url) {
            Uri u = Uri.parse(url);
            if ("https".equals(u.getScheme()) || "http".equals(u.getScheme())) Engine.launch(new Intent(Intent.ACTION_VIEW, u));   // links in messages open in the browser
            else if ("mailto".equals(u.getScheme())) Engine.launch(new Intent(Intent.ACTION_SENDTO, u));
        }

        @JavascriptInterface
        public void copy(String text) {
            Engine.main(() -> {
                ClipboardManager cm = (ClipboardManager) app.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("hamsa", text));
            });
        }

        // ---- unlocking with the fingerprint or the phone's screen lock (see BioLock) ----
        /** The phone's font size setting (1.0 = normal), so the page can pick a matching text size itself. */
        @JavascriptInterface
        public float fontScale() { return app.getResources().getConfiguration().fontScale; }

        // --- story videos: made smaller with the phone's own video encoder ---
        private File stDir() { File d = new File(app.getCacheDir(), "st"); //noinspection ResultOfMethodCallIgnored
            d.mkdirs(); return d; }

        private Uri findPick(String name, long size) {
            java.util.List<Uri> list;
            synchronized (Engine.class) { list = new java.util.ArrayList<>(Engine.recentPicks); }
            for (Uri u : list) {
                try (android.database.Cursor c = app.getContentResolver().query(u, new String[]{android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE}, null, null, null)) {
                    if (c == null || !c.moveToFirst()) continue;
                    String n = c.isNull(0) ? "" : c.getString(0);
                    long sz = c.isNull(1) ? -1 : c.getLong(1);
                    if (name.equals(n) && (sz < 0 || size <= 0 || sz == size)) return u;
                } catch (Exception ignored) { }
            }
            return null;
        }

        /** Starts making the sizes; answers through window.hamsaSt(id, 'p'|'t'|'done'|'fail', data). False: not found. */
        @JavascriptInterface
        public boolean stPrep(String name, long size, String tiersJson, long maxMs, String id) {
            if (id == null || !id.matches("[0-9a-f]{24}")) return false;
            final Uri src = findPick(String.valueOf(name), size);
            if (src == null) return false;
            final org.json.JSONArray tiers;
            try { tiers = new org.json.JSONArray(tiersJson); } catch (Exception e) { return false; }
            final String q = JSONObject.quote(id);
            new Thread(() -> {
                try {
                    int n = tiers.length();
                    for (int i = 0; i < n; i++) {
                        JSONObject t = tiers.getJSONObject(i);
                        int side = t.getInt("q"), br = t.getInt("br");
                        File out = new File(stDir(), id + "-" + side + ".mp4");
                        final int k = i;
                        int[] d = StoryVideo.make(app, src, out, side, br, Math.max(1000, maxMs) * 1000L,
                                f -> Engine.js("window.hamsaSt && hamsaSt(" + q + ",'p'," + ((k + f) / n) + ")"));
                        JSONObject o = new JSONObject();
                        o.put("q", side); o.put("name", out.getName()); o.put("size", out.length()); o.put("w", d[0]); o.put("h", d[1]); o.put("dur", d[2]);
                        Engine.js("window.hamsaSt && hamsaSt(" + q + ",'t'," + JSONObject.quote(o.toString()) + ")");
                    }
                    Engine.js("window.hamsaSt && hamsaSt(" + q + ",'done')");
                } catch (Throwable e) {
                    Engine.js("window.hamsaSt && hamsaSt(" + q + ",'fail')");
                }
            }, "story-video").start();
            return true;
        }

        /** A piece of a finished size, as base64. */
        @JavascriptInterface
        public String stRead(String name, long offset, int len) {
            if (name == null || !name.matches("[0-9a-f]{24}-[0-9]{3,4}\\.mp4")) return "";
            try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(new File(stDir(), name), "r")) {
                if (offset >= f.length()) return "";
                f.seek(offset);
                byte[] b = new byte[(int) Math.min(len, f.length() - offset)];
                f.readFully(b);
                return Base64.encodeToString(b, Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void stDone(String id) {
            File[] fs = stDir().listFiles();
            if (fs != null) for (File f : fs) if (f.getName().startsWith(id + "-") || System.currentTimeMillis() - f.lastModified() > 86400000L) //noinspection ResultOfMethodCallIgnored
                f.delete();
        }

        // ---------- the public library: books from open sources (Project Gutenberg, Wikisource) ----------
        // Only these sites, only GET, at most 40 MB (the full list of Project Gutenberg is about 15 MB). The page reads the answer in pieces (base64) and then lets it go.
        private static final java.util.regex.Pattern NET_HOSTS = java.util.regex.Pattern.compile("^(gutendex\\.com|(www\\.)?gutenberg\\.org|(ar|en)\\.wikisource\\.org|(www\\.)?librivox\\.org|([a-z0-9-]+\\.)*archive\\.org)$");
        private final Map<String, byte[]> netBufs = new HashMap<>();

        // what the phone's own browser engine says, plus who we are and how to reach us (Wikimedia asks for that)
        private String netUa;
        private String netAgent() {
            if (netUa == null) {
                String base = "Mozilla/5.0 (Linux; Android " + Build.VERSION.RELEASE + ")";
                try { base = android.webkit.WebSettings.getDefaultUserAgent(app); } catch (Throwable ignored) { }
                netUa = base + " Telewhisp/1.0 (reading app; kerfalkhaled7@gmail.com)";
            }
            return netUa;
        }

        private static boolean netAllowed(String url) {
            try {
                Uri u = Uri.parse(url);
                return "https".equals(u.getScheme()) && u.getHost() != null && NET_HOSTS.matcher(u.getHost()).matches();
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public boolean netGet(String url, String id) {
            if (id == null || !id.matches("[0-9a-z]{6,32}") || url == null || !netAllowed(url)) return false;
            final String q = JSONObject.quote(id);
            new Thread(() -> {
                int status = 0;
                byte[] body = null;
                String err = "";
                try {
                    String at = url;
                    for (int hop = 0; hop < 5; hop++) {
                        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(at).openConnection();
                        c.setInstanceFollowRedirects(false);
                        c.setConnectTimeout(15000);
                        c.setReadTimeout(90000);
                        c.setRequestProperty("User-Agent", netAgent());
                        c.setRequestProperty("Accept-Encoding", "identity");
                        status = c.getResponseCode();
                        if (status >= 300 && status < 400) {
                            String loc = c.getHeaderField("Location");
                            c.disconnect();
                            if (loc == null) break;
                            at = new java.net.URL(new java.net.URL(at), loc).toString();
                            if (!netAllowed(at)) { status = 0; err = "redirect " + Uri.parse(at).getHost(); break; }
                            continue;
                        }
                        InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        if (in != null) {
                            byte[] buf = new byte[16384];
                            int n;
                            while ((n = in.read(buf)) > 0) {
                                out.write(buf, 0, n);
                                if (out.size() > 40 * 1024 * 1024) throw new java.io.IOException("too big");
                            }
                            in.close();
                        }
                        c.disconnect();
                        body = out.toByteArray();
                        break;
                    }
                } catch (Throwable e) {
                    status = 0;
                    err = e.getClass().getSimpleName();
                }
                int len = 0;
                if (body != null) {
                    synchronized (netBufs) { netBufs.put(id, body); }
                    len = body.length;
                }
                Engine.js("window.hamsaNetGot && hamsaNetGot(" + q + "," + status + "," + len + "," + JSONObject.quote(err) + ")");
            }, "net-get").start();
            return true;
        }

        // ---------- reading a book aloud (the phone's own voice) ----------
        @JavascriptInterface
        public void ttsSpeak(String json) { Speak.speak(app, json == null ? "{}" : json); }

        @JavascriptInterface
        public void ttsStop() { Speak.stop(); }

        @JavascriptInterface
        public String ttsLangs() { return Speak.langs(app); }

        @JavascriptInterface
        public void ttsSettings() { Speak.settings(app); }

        /** A piece of a finished download, as base64. */
        @JavascriptInterface
        public String netRead(String id, int offset, int len) {
            byte[] b;
            synchronized (netBufs) { b = netBufs.get(id); }
            if (b == null || offset < 0 || offset >= b.length) return "";
            return Base64.encodeToString(b, offset, Math.min(len, b.length - offset), Base64.NO_WRAP);
        }

        @JavascriptInterface
        public void netDone(String id) {
            synchronized (netBufs) { netBufs.remove(id); }
        }

        @JavascriptInterface
        public String bioState() { return BioLock.state(app) + (BioLock.hasBiometric(app) ? "+fp" : ""); }

        @JavascriptInterface
        public void bioSetup(String dataKey, String title, String sub, String id) { BioLock.start("setup", dataKey, title, sub, id); }

        @JavascriptInterface
        public void bioOpen(String blob, String title, String sub, String id) { BioLock.start("open", blob, title, sub, id); }

        @JavascriptInterface
        public void bioForget() { BioLock.forget(); }

        @JavascriptInterface
        public void bioCheck(String title, String sub, String id) { BioLock.start("check", "", title, sub, id); }
}
