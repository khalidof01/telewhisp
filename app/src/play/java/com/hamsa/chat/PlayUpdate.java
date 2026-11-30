package com.hamsa.chat;

import android.app.Activity;

import com.google.android.play.core.appupdate.AppUpdateInfo;
import com.google.android.play.core.appupdate.AppUpdateManager;
import com.google.android.play.core.appupdate.AppUpdateManagerFactory;
import com.google.android.play.core.appupdate.AppUpdateOptions;
import com.google.android.play.core.install.InstallStateUpdatedListener;
import com.google.android.play.core.install.model.AppUpdateType;
import com.google.android.play.core.install.model.InstallStatus;
import com.google.android.play.core.install.model.UpdateAvailability;

/**
 * Google Play edition: when the app comes to the screen (checked at most every few hours) and Play has a newer version of Hamsa,
 * Play's own update window opens (full screen when Play allows it, otherwise a download in the background
 * that installs when it is ready). Nothing happens for an app that was not installed from Play.
 */
final class PlayUpdate {
    static final int REQ = 46;
    private static long askedAt;                       // not again right after the window was closed
    private static AppUpdateManager manager;
    private static InstallStateUpdatedListener listener;

    private static long checkedAt;                     // asking Play is not free: at most every few hours
    private static final android.os.Handler H = new android.os.Handler(android.os.Looper.getMainLooper());

    static void check(Activity a) {
        long now = System.currentTimeMillis();
        if (now - askedAt < 90_000 || now - checkedAt < 6 * 3600_000L) return;
        checkedAt = now;
        // a few seconds after the screen opens, not during it: talking to the Play Store at start-up
        // could hold the screen long enough for Android to report "app not responding"
        final java.lang.ref.WeakReference<Activity> ref = new java.lang.ref.WeakReference<>(a);
        H.postDelayed(() -> {
            Activity x = ref.get();
            if (x == null || x.isFinishing() || x.isDestroyed()) { checkedAt = 0; return; }
            try {
                if (manager == null) manager = AppUpdateManagerFactory.create(x.getApplicationContext());
                final AppUpdateManager m = manager;
                if (listener == null) {
                    listener = state -> { if (state.installStatus() == InstallStatus.DOWNLOADED) { try { m.completeUpdate(); } catch (Exception ignored) { } } };
                    m.registerListener(listener);
                }
                m.getAppUpdateInfo().addOnSuccessListener(info -> show(x, m, info)).addOnFailureListener(e -> { });
            } catch (Throwable ignored) { }
        }, 4000);
    }

    private static void show(Activity a, AppUpdateManager m, AppUpdateInfo info) {
        if (a.isFinishing() || a.isDestroyed()) return;
        if (info.installStatus() == InstallStatus.DOWNLOADED) { try { m.completeUpdate(); } catch (Exception ignored) { } return; }
        int av = info.updateAvailability();
        if (av != UpdateAvailability.UPDATE_AVAILABLE && av != UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS) return;
        int type = info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE) ? AppUpdateType.IMMEDIATE
                : info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE) ? AppUpdateType.FLEXIBLE : -1;
        if (type < 0) return;
        askedAt = System.currentTimeMillis();
        try { m.startUpdateFlowForResult(info, a, AppUpdateOptions.newBuilder(type).build(), REQ); } catch (Exception ignored) { }
    }
}
