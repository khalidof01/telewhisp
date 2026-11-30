package com.hamsa.chat;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.MutableContextWrapper;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.util.ArrayList;
import java.util.List;

/**
 * The chat engine: one WebView running the app page. It belongs to the process, not to the screen, so the
 * connections and notifications keep working after the screen is closed (the foreground service keeps the
 * process alive). When the screen opens, it simply shows this same, already running page.
 */
final class Engine {
    private Engine() { }

    static WebView web;
    static MainActivity ui;                 // the screen, when open
    static boolean uiVisible;
    // what the person picked lately (gallery, files, camera): a story video is made smaller from the original file
    static final java.util.LinkedList<android.net.Uri> recentPicks = new java.util.LinkedList<>();
    static synchronized void rememberPicks(android.net.Uri[] uris) {
        if (uris == null) return;
        for (android.net.Uri u : uris) if (u != null) { recentPicks.remove(u); recentPicks.addFirst(u); }
        while (recentPicks.size() > 40) recentPicks.removeLast();
    }
    private static MutableContextWrapper ctx;
    private static Context app;
    private static LanBeacon lan;
    private static ConnectivityManager.NetworkCallback netCb;
    private static final Handler H = new Handler(Looper.getMainLooper());

    // window state requested by the page, re-applied whenever a screen attaches
    static String barColor = "#FFFFFF";
    static boolean barLight = true, secure = false, overLock = false;
    static volatile String pendingOpen = null;             // a chat to open (from a tapped notification)
    private static long rebuildAt; private static int rebuilds;   // the page's process ended: how often lately
    static volatile String pendingShare = null;            // things shared in from another app, waiting for the page

    static void main(Runnable r) { if (Looper.myLooper() == Looper.getMainLooper()) r.run(); else H.post(r); }

    static void js(String code) { main(() -> { if (web != null) web.evaluateJavascript(code, null); }); }

    static Context app() { return app; }

    static LanBeacon lan() { if (lan == null) lan = new LanBeacon(app, web); return lan; }

    /** Opens another app/screen, from the chat screen when it is open, otherwise as a new task. */
    static boolean launch(Intent i) {
        final boolean[] ok = {true};
        Runnable r = () -> {
            try {
                if (ui != null) ui.startActivity(i);
                else { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); app.startActivity(i); }
            } catch (Exception e) { ok[0] = false; }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) r.run(); else { H.post(r); }
        return ok[0];
    }

    static synchronized WebView get(Context c) {
        if (web == null) create(c.getApplicationContext());
        return web;
    }

    private static void create(Context appCtx) {
        app = appCtx;
        ctx = new MutableContextWrapper(app);
        web = new WebView(ctx);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        // the page has its own text-size setting: don't let the phone's font scaling enlarge the text
        // (it made words big and icons small and could break the layout), and no pinch / double-tap zoom
        s.setTextZoom(100);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        if (Build.VERSION.SDK_INT >= 26) web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        web.setBackgroundColor(Color.parseColor(barColor));
        web.addJavascriptInterface(new Bridge(app), "AndroidBridge");
        web.setWebChromeClient(new Chrome());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if ("file".equals(u.getScheme())) return false;
                launch(new Intent(Intent.ACTION_VIEW, u));
                return true;
            }

            // if Android ends the page's process, start a fresh engine instead of crashing the app
            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // not inside this call: building a new engine here held the screen long enough for "app not responding".
                // A moment later instead, and not over and over if the page keeps failing (a weak phone running out of memory)
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - rebuildAt > 60_000) rebuilds = 0;
                rebuildAt = now;
                if (++rebuilds <= 3) H.postDelayed(Engine::rebuild, 400L * rebuilds);
                else {   // give up for now: drop the dead page; it is built again when the app is opened
                    H.post(() -> {
                        WebView old = web;
                        if (old == null) return;
                        if (old.getParent() instanceof ViewGroup) ((ViewGroup) old.getParent()).removeView(old);
                        try { old.destroy(); } catch (Exception ignored) { }
                        if (lan != null) lan.stop();
                        web = null; lan = null;
                        if (ui != null && uiVisible) H.postDelayed(() -> { if (web == null) rebuild(); }, 30_000);   // the screen is open: one more try a little later
                    });
                }
                return true;
            }
        });
        web.loadUrl("file:///android_asset/index.html");
        NearbyLink.update(app);
        lan = new LanBeacon(app, web);
        if (Build.VERSION.SDK_INT >= 24 && netCb == null) {
            ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                netCb = new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(Network n) { js("window.hamsaNet && hamsaNet()"); NearbyLink.update(app); }
                    @Override public void onLost(Network n) { NearbyLink.update(app); }
                    @Override public void onCapabilitiesChanged(Network n, android.net.NetworkCapabilities nc) { NearbyLink.update(app); }
                };
                try { cm.registerDefaultNetworkCallback(netCb); } catch (Exception ignored) { }
            }
        }
    }

    private static void rebuild() {
        MainActivity a = ui;
        WebView old = web;
        if (old != null) {
            if (old.getParent() instanceof ViewGroup) ((ViewGroup) old.getParent()).removeView(old);
            try { old.destroy(); } catch (Exception ignored) { }
        }
        if (lan != null) lan.stop();
        web = null; lan = null;
        create(app);
        if (a != null) { attach(a); a.show(web); }
    }

    static void attach(MainActivity a) {
        ui = a;
        if (ctx != null) ctx.setBaseContext(a);
        if (web != null && web.getParent() instanceof ViewGroup) ((ViewGroup) web.getParent()).removeView(web);
        applyWindow();
    }

    static void detach(MainActivity a) {
        if (ui != a) return;
        ui = null; uiVisible = false;
        if (web != null && web.getParent() instanceof ViewGroup) ((ViewGroup) web.getParent()).removeView(web);
        if (ctx != null) ctx.setBaseContext(app);
    }

    /** Ends the engine a moment later, so the page can finish what it does on closing (and save it). */
    static void shutdownSoon() { H.postDelayed(Engine::shutdown, 1800); }

    /** Ends the engine completely (always-on mode off and the screen closed). */
    static void shutdown() {
        if (ui != null) return;
        if (lan != null) lan.stop();
        if (netCb != null && Build.VERSION.SDK_INT >= 24) {
            ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) try { cm.unregisterNetworkCallback(netCb); } catch (Exception ignored) { }
            netCb = null;
        }
        if (web != null) { try { web.destroy(); } catch (Exception ignored) { } web = null; }
        lan = null;
    }

    static boolean alwaysOn(Context c) { return c.getSharedPreferences("hamsa", Context.MODE_PRIVATE).getBoolean("bg", false); }

    /** Colours a system bar on phones before Android 15 (these calls were retired there: the app draws behind the bars itself). */
    private static void legacyBar(android.view.Window w, String what, int color) {
        try { android.view.Window.class.getMethod(what, int.class).invoke(w, color); } catch (Exception ignored) { }
    }

    @SuppressWarnings("deprecation")
    static void applyWindow() {
        MainActivity a = ui;
        if (a == null) return;
        try {
            int c = Color.parseColor(barColor);
            if (Build.VERSION.SDK_INT < 35) { legacyBar(a.getWindow(), "setStatusBarColor", c); legacyBar(a.getWindow(), "setNavigationBarColor", c); }   // Android 15+: the bars are see-through, the page's own colour shows behind them
            a.paintBars(c);
            if (Build.VERSION.SDK_INT >= 30) {
                android.view.WindowInsetsController wic = a.getWindow().getInsetsController();
                if (wic != null) {
                    int m = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    wic.setSystemBarsAppearance(barLight ? m : 0, m);
                }
            } else if (Build.VERSION.SDK_INT >= 23) {
                int f = 0;
                if (barLight) { f |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR; if (Build.VERSION.SDK_INT >= 26) f |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR; }
                a.getWindow().getDecorView().setSystemUiVisibility(f);
            }
            if (web != null) web.setBackgroundColor(c);
            a.getTheme().applyStyle(barLight ? R.style.HandleOnLight : R.style.HandleOnDark, true);   // cursor handle visible on the page's colours
        } catch (Exception ignored) { }
        if (secure) a.getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE);
        else a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        if (Build.VERSION.SDK_INT >= 27) { a.setShowWhenLocked(overLock); a.setTurnScreenOn(overLock); }
        else if (overLock) a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        else a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
    }

    /** Things the page asks for that need the screen: camera/mic permission, file picker, dialogs. */
    private static final class Chrome extends WebChromeClient {
        @Override
        public void onPermissionRequest(final PermissionRequest request) {
            main(() -> {
                MainActivity a = ui;
                if (a == null) { request.deny(); return; }
                a.mediaPermission(request);
            });
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            MainActivity a = ui;
            if (a == null) return false;
            return a.chooseFiles(callback, params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE, params.getAcceptTypes(), params.isCaptureEnabled());
        }

        // without the screen there is nowhere to show a dialog: answer "cancel" instead of crashing
        @Override public boolean onJsAlert(WebView v, String url, String msg, JsResult r) { if (ui == null) { r.cancel(); return true; } return false; }
        @Override public boolean onJsConfirm(WebView v, String url, String msg, JsResult r) { if (ui == null) { r.cancel(); return true; } return false; }
        @Override public boolean onJsPrompt(WebView v, String url, String msg, String def, JsPromptResult r) { if (ui == null) { r.cancel(); return true; } return false; }
    }

    static boolean granted(Context c, String perm) {
        return Build.VERSION.SDK_INT < 23 || c.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    static List<String> missing(Context c, PermissionRequest request) {
        List<String> need = new ArrayList<>();
        for (String r : request.getResources()) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r) && !granted(c, Manifest.permission.RECORD_AUDIO)) need.add(Manifest.permission.RECORD_AUDIO);
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r) && !granted(c, Manifest.permission.CAMERA)) need.add(Manifest.permission.CAMERA);
        }
        return need;
    }
}
