package com.hamsa.chat;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.List;

/** The screen. It shows the chat engine (Engine.web), which keeps running after the screen is closed. */
public class MainActivity extends Activity {

    static final int FILE_REQ = 1;
    static final int SCAN_REQ = 2;
    static final int MEDIA_PERM = 3;
    static final int NOTIF_PERM = 4;
    static final int BT_PERM = 5;
    static final int CAM_PERM = 7;
    private File camFile;                    // where the phone's camera app writes the photo / video
    private boolean camVideo;
    private PermissionRequest pendingMedia;
    private ValueCallback<Uri[]> fileCallback;
    private FrameLayout host;               // holds the chat page; its padding keeps the page clear of the system bars
    private Object backCallback;

    /** The normal screen (not the call screen that shows over the lock screen). */
    static MainActivity mainScreen;
    /** The call screen (CallActivity) answers yes: it only holds the page while a call is on over the lock screen. */
    boolean isCallScreen() { return false; }
    boolean handOff(Intent i) { return false; }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (handOff(getIntent())) return;                    // the call screen, phone not locked: the normal screen takes it
        if (!isCallScreen()) mainScreen = this;
        if (!isCallScreen()) ChatHeads.closeForApp();            // a chat was open in a floating bubble window: the screen takes the page
        String openTag = savedInstanceState == null ? pullOpen(getIntent()) : null;   // opened from a notification
        String callWhat = savedInstanceState == null ? pullCall(getIntent()) : null;  // a ringing call: show over the lock screen at once
        host = new FrameLayout(this);
        if (Build.VERSION.SDK_INT >= 35) {
            // Android 15+ always draws apps edge to edge: keep the page out from under the status bar,
            // the navigation bar, the camera cutout and the keyboard ourselves.
            host.setOnApplyWindowInsetsListener((v, in) -> {
                android.graphics.Insets bars = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                android.graphics.Insets ime = in.getInsets(WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
                return WindowInsets.CONSUMED;
            });
        }
        setContentView(host);
        boolean wasRunning = Engine.web != null;            // the chat engine kept running after the screen was closed
        WebView web = Engine.get(this);
        Engine.attach(this);
        show(web);
        if (openTag != null) coverFor(1800);               // from a notification: nothing shows until the chat itself is ready
        // opened again after being closed completely: show the main list, not the last chat or page
        // (one step: back to the list and straight into the notification's chat, so the list never flashes up)
        String q = org.json.JSONObject.quote(openTag == null ? "" : openTag);
        if (wasRunning && savedInstanceState == null && !isCallScreen()) Engine.js("window.hamsaHome && hamsaHome(" + q + ")");
        else if (openTag != null) Engine.js("window.hamsaOpenTag && hamsaOpenTag(" + q + ")");
        if (callWhat != null) takeCall(callWhat);
        if (Build.VERSION.SDK_INT >= 33) {
            // Android 16 no longer calls onBackPressed for apps built for it: listen for "back" this way instead
            OnBackInvokedCallback cb = this::handleBack;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
            backCallback = cb;
        }
    }

    // A plain cover over the page while it switches to a notification's chat, so the list never flashes by.
    private View cover;
    private final Runnable uncoverNow = () -> { if (cover != null && cover.getParent() != null) host.removeView(cover); };
    void coverFor(long maxMs) {
        if (cover == null) cover = new View(this);
        try { cover.setBackgroundColor(android.graphics.Color.parseColor(Engine.barColor)); } catch (Exception e) { cover.setBackgroundColor(0xFF141414); }
        if (cover.getParent() == null) host.addView(cover, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        host.removeCallbacks(uncoverNow); host.postDelayed(uncoverNow, maxMs);
    }
    void uncover() { host.removeCallbacks(uncoverNow); host.postDelayed(uncoverNow, 40); }

    /** Puts the engine's page on this screen. */
    void show(WebView web) {
        if (web.getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup) web.getParent()).removeView(web);
        host.removeAllViews();
        host.addView(web, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        if (Build.VERSION.SDK_INT >= 35) host.requestApplyInsets();
    }

    /** The colour behind the status and navigation bars (on Android 15+ the bars are see-through). */
    void paintBars(int color) { if (host != null) host.setBackgroundColor(color); }

    void mediaPermission(PermissionRequest request) {
        List<String> need = Engine.missing(this, request);
        if (need.isEmpty()) { request.grant(request.getResources()); return; }
        if (pendingMedia != null) pendingMedia.deny();
        pendingMedia = request;
        requestPermissions(need.toArray(new String[0]), MEDIA_PERM);
    }

    /** Is Android's photo picker here? Built in from Android 13; on 11 and 12 it comes with a system update. */
    static boolean photoPicker() {
        if (Build.VERSION.SDK_INT >= 33) return true;
        if (Build.VERSION.SDK_INT >= 30) { try { return android.os.ext.SdkExtensions.getExtensionVersion(Build.VERSION_CODES.R) >= 2; } catch (Throwable e) { return false; } }
        return false;
    }

    boolean chooseFiles(ValueCallback<Uri[]> callback, boolean multiple, String[] accept, boolean capture) {
        if (fileCallback != null) fileCallback.onReceiveValue(null);
        fileCallback = callback;
        camFile = null;
        // "take a photo" / "record a video": the phone's own camera app, at full quality
        if (capture && accept != null && accept.length == 1 && accept[0] != null
                && (accept[0].trim().equals("image/*") || accept[0].trim().equals("video/*"))) {
            camVideo = accept[0].trim().equals("video/*");
            if (!Engine.granted(this, Manifest.permission.CAMERA)) {
                requestPermissions(new String[]{Manifest.permission.CAMERA}, CAM_PERM);
                return true;
            }
            return openCamera();
        }
        // photos and videos only (the "Gallery" choice): open the phone's photo picker straight away
        List<String> types = new ArrayList<>();
        if (accept != null) for (String a : accept) if (a != null) for (String t : a.split(",")) { t = t.trim(); if (!t.isEmpty()) types.add(t); }
        boolean media = !types.isEmpty();
        for (String t : types) if (!t.startsWith("image/") && !t.startsWith("video/")) media = false;
        if (media && (types.size() > 1 || multiple)) {
            boolean imagesOnly = true, videosOnly = true;
            for (String t : types) { if (!t.startsWith("image/")) imagesOnly = false; if (!t.startsWith("video/")) videosOnly = false; }
            // Android's own photo picker (Android 13+, and 11–12 where it was added by a system update): many photos at once, on every phone
            if (photoPicker()) {
                try {
                    Intent p = new Intent(android.provider.MediaStore.ACTION_PICK_IMAGES);
                    if (imagesOnly) p.setType("image/*"); else if (videosOnly) p.setType("video/*");
                    if (multiple) { int max = 30; try { max = Math.min(30, android.provider.MediaStore.getPickImagesMaxLimit()); } catch (Throwable ignored) { } if (max > 1) p.putExtra(android.provider.MediaStore.EXTRA_PICK_IMAGES_MAX, max); }
                    startActivityForResult(p, FILE_REQ);
                    return true;
                } catch (Exception ignored) { }
            }
            // older phones: the system's file picker. (Some phones' own gallery apps, reached through the usual "open with",
            // only let you pick one picture, so for several pictures we go to the system picker, which always allows many.)
            try {
                Intent p = new Intent(multiple ? Intent.ACTION_OPEN_DOCUMENT : Intent.ACTION_GET_CONTENT);
                p.addCategory(Intent.CATEGORY_OPENABLE);
                p.setType(imagesOnly ? "image/*" : videosOnly ? "video/*" : "*/*");
                if (!imagesOnly && !videosOnly) p.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
                if (multiple) p.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                startActivityForResult(p, FILE_REQ);
                return true;
            } catch (Exception ignored) { }      // nothing could open it: fall through to the normal chooser
        }
        if (multiple && !media) {                     // several files of any kind: the system file picker allows many
            try {
                Intent p = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                p.addCategory(Intent.CATEGORY_OPENABLE);
                p.setType("*/*");
                p.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                startActivityForResult(p, FILE_REQ);
                return true;
            } catch (Exception ignored) { }
        }
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        // "image/*" opens the gallery straight away; anything else shows all files
        String type = (types.size() == 1 && types.get(0).matches("[a-z]+/[a-z0-9.+*-]+")) ? types.get(0) : "*/*";
        i.setType(type);
        if (media && types.size() > 1) i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
        if (multiple) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(Intent.createChooser(i, null), FILE_REQ);
            return true;
        } catch (Exception e) {
            fileCallback = null;
            return false;
        }
    }

    /** Opens the phone's camera app; it writes straight into a private file of ours (never into the gallery). */
    private boolean openCamera() {
        try {
            File dir = new File(getCacheDir(), "cam");
            if (!dir.isDirectory() && !dir.mkdirs()) throw new Exception("dir");
            long old = System.currentTimeMillis() - 24L * 3600 * 1000;   // tidy up earlier shots (already sent or dropped)
            File[] prev = dir.listFiles();
            if (prev != null) for (File f : prev) if (f.lastModified() < old) //noinspection ResultOfMethodCallIgnored
                f.delete();
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            camFile = new File(dir, (camVideo ? "video-" : "photo-") + stamp + (camVideo ? ".mp4" : ".jpg"));
            Uri out = CamFiles.uriFor(this, camFile);
            Intent i = new Intent(camVideo ? android.provider.MediaStore.ACTION_VIDEO_CAPTURE : android.provider.MediaStore.ACTION_IMAGE_CAPTURE);
            i.putExtra(android.provider.MediaStore.EXTRA_OUTPUT, out);
            if (camVideo) i.putExtra(android.provider.MediaStore.EXTRA_VIDEO_QUALITY, 1);
            i.setClipData(android.content.ClipData.newRawUri("", out));
            i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(i, FILE_REQ);
            return true;
        } catch (Exception e) {
            camFile = null;
            if (fileCallback != null) { fileCallback.onReceiveValue(null); fileCallback = null; }
            Engine.js("window.toast && toast(t('camNo'))");
            return true;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == BioLock.REQ) { BioLock.onResult(resultCode); return; }
        if (requestCode == SCAN_REQ) {
            String text = (resultCode == RESULT_OK && data != null) ? data.getStringExtra("text") : null;
            Engine.js("window.hamsaScanResult && hamsaScanResult(" + (text == null ? "null" : JSONObject.quote(text)) + ")");
            return;
        }
        if (requestCode != FILE_REQ || fileCallback == null) return;
        Uri[] result = null;
        if (camFile != null) {                          // back from the camera app
            File f = camFile; camFile = null;
            if (resultCode == RESULT_OK && f.length() > 0) result = new Uri[]{CamFiles.uriFor(this, f)};
            else if (resultCode == RESULT_OK && data != null && data.getData() != null) result = new Uri[]{data.getData()};  // some camera apps save elsewhere
            else //noinspection ResultOfMethodCallIgnored
                f.delete();
            Engine.rememberPicks(result);
            fileCallback.onReceiveValue(result);
            fileCallback = null;
            return;
        }
        if (resultCode == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                int n = data.getClipData().getItemCount();
                result = new Uri[n];
                for (int k = 0; k < n; k++) result[k] = data.getClipData().getItemAt(k).getUri();
            } else if (data.getData() != null) {
                result = new Uri[]{data.getData()};
            }
        }
        Engine.rememberPicks(result);
        fileCallback.onReceiveValue(result);
        fileCallback = null;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (requestCode == BT_PERM) {
            NearbyLink.update(this);
            Engine.js("window.hamsaBtPerm && hamsaBtPerm(" + NearbyLink.permitted(this) + ")");
            return;
        }
        if (requestCode == CAM_PERM) {
            if (Engine.granted(this, Manifest.permission.CAMERA)) openCamera();
            else if (fileCallback != null) { fileCallback.onReceiveValue(null); fileCallback = null; }
            return;
        }
        if (requestCode == NOTIF_PERM) {
            Engine.js("window.hamsaNotifPerm && hamsaNotifPerm(" + JSONObject.quote(Notify.permission(this)) + ")");
            return;
        }
        if (requestCode != MEDIA_PERM || pendingMedia == null) return;
        PermissionRequest req = pendingMedia; pendingMedia = null;
        List<String> ok = new ArrayList<>();
        for (String r : req.getResources()) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r) && Engine.granted(this, Manifest.permission.RECORD_AUDIO)) ok.add(r);
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r) && Engine.granted(this, Manifest.permission.CAMERA)) ok.add(r);
        }
        if (ok.isEmpty()) req.deny(); else req.grant(ok.toArray(new String[0]));
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() { handleBack(); }

    private void handleBack() {
        if (Engine.web == null) { moveTaskToBack(true); return; }
        Engine.web.evaluateJavascript("(window.hamsaBack && window.hamsaBack()) ? '1' : '0'", value -> {
            if (!"\"1\"".equals(value)) moveTaskToBack(true);   // leave the app; the engine keeps running
        });
    }

    // tell the page when the screen leaves / returns (auto-lock, cover screen, notifications)
    @Override
    protected void onStop() {
        super.onStop();
        Engine.uiVisible = false;
        NearbyLink.update(this);
        Engine.js("window.hamsaHidden && hamsaHidden()");
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!isCallScreen()) {
            ChatHeads.closeForApp();
            if (Engine.ui == this && Engine.web != null && Engine.web.getParent() == null) show(Engine.web);   // back from the bubble window
        }
        // the page engine was dropped after failing several times in a row: build it again now the screen is back
        if (!isCallScreen() && Engine.web == null) { WebView w = Engine.get(this); Engine.attach(this); show(w); }
        // back on the normal screen while the page was on the call screen: take it back
        if (!isCallScreen() && Engine.ui != this && Engine.web != null) {
            Engine.attach(this); show(Engine.web);
            if (CallActivity.live != null) CallActivity.live.finish();
        }
        Engine.uiVisible = true;
        NearbyLink.update(this);
        Notify.clearMessages(this);
        Engine.js("window.hamsaVisible && hamsaVisible()");
        if (!isCallScreen()) PlayUpdate.check(this);           // Google Play edition: an older version shows Play's "update" window
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (handOff(intent)) return;   // opened from a notification: the running app comes to the front…
        takeOpen(intent);            // …and goes straight into the chat it was about
    }

    private String pullCall(Intent i) {
        String w = i == null ? null : i.getStringExtra(Notify.EXTRA_CALL);
        if (w == null) return null;
        i.removeExtra(Notify.EXTRA_CALL);
        // only the call screen (which other apps can't open) acts on a call: the normal screen can be opened by any
        // app, and must never answer a ringing call because some other app asked it to
        if (!isCallScreen() && !Notify.token(this).equals(i.getStringExtra(Notify.EXTRA_TOK))) return null;
        Engine.overLock = true;                       // over the lock screen, screen on
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true); }
        else getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        return w;
    }

    private void takeCall(String what) {
        if ("accept".equals(what)) { Notify.cancelCall(this); Engine.js("window.hamsaCallAct && hamsaCallAct('accept')"); }
        else Engine.js("window.hamsaCallAct && hamsaCallAct('show')");
    }

    private void takeOpen(Intent i) {
        String w = pullCall(i); if (w != null) takeCall(w);
        String tag = pullOpen(i); if (tag == null) return;
        coverFor(1800);
        Engine.js("window.hamsaOpenTag && hamsaOpenTag(" + org.json.JSONObject.quote(tag) + ")");   // …or opens it now
    }

    /** The chat a tapped notification is about (kept for the page in case it isn't ready yet). */
    private String pullOpen(Intent i) {
        String tag = i == null ? null : i.getStringExtra(Notify.EXTRA_OPEN);
        if (tag == null || !tag.matches("[A-Za-z0-9~_-]{1,64}")) return null;
        String tok = i.getStringExtra(Notify.EXTRA_TOK);
        i.removeExtra(Notify.EXTRA_OPEN); i.removeExtra(Notify.EXTRA_TOK);
        if (tok == null || !tok.equals(Notify.token(this))) return null;   // not opened by this app itself: ignore
        Engine.pendingOpen = tag;                          // the page asks for it when it is ready…
        return tag;
    }

    @Override
    protected void onDestroy() {
        if (isCallScreen()) {                                // the call is over: the page goes back to the normal screen
            if (pendingMedia != null) { pendingMedia.deny(); pendingMedia = null; }
            if (fileCallback != null) { fileCallback.onReceiveValue(null); fileCallback = null; }
            if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
                try { getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) backCallback); } catch (Exception ignored) { }
            }
            boolean had = Engine.ui == this; Engine.detach(this);
            MainActivity m = mainScreen;
            if (had && m != null && !m.isDestroyed() && Engine.web != null) { Engine.attach(m); m.show(Engine.web); }
            else if (had && m == null && !Engine.alwaysOn(this)) Engine.shutdownSoon();
            super.onDestroy();
            return;
        }
        if (mainScreen == this) mainScreen = null;
        // closed completely (back out of the app, or swiped away): the page may wipe other people's stories
        if (isFinishing()) Engine.js("window.hamsaClosed && hamsaClosed()");
        if (pendingMedia != null) { pendingMedia.deny(); pendingMedia = null; }
        if (fileCallback != null) { fileCallback.onReceiveValue(null); fileCallback = null; }
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            try { getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) backCallback); } catch (Exception ignored) { }
        }
        Engine.detach(this);
        // without always-on mode the engine ends with the screen, as before
        if (!Engine.alwaysOn(this)) {
            stopService(new Intent(this, KeepAliveService.class));
            // the closing step runs in the page and saves asynchronously: give it a moment before the page ends
            if (isFinishing()) Engine.shutdownSoon(); else Engine.shutdown();
        }
        super.onDestroy();
    }
}
