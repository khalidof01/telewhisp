package com.hamsa.chat;

import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

/**
 * Always-on mode: a foreground service that keeps the chat engine (and with it the direct connections and
 * notifications) running when the screen is closed, after the app is swiped away, and after a reboot.
 */
public class KeepAliveService extends Service {
    static volatile boolean running = false;

    static void start(Context c) {
        Intent svc = new Intent(c, KeepAliveService.class);
        try { if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(svc); else c.startService(svc); } catch (Exception ignored) { }
    }

    /** Some phones end the app when it is swiped away, service and all: ask Android to start it again a moment later. */
    static void restartSoon(Context c, long ms) {
        try {
            android.app.AlarmManager am = (android.app.AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent svc = new Intent(c, KeepAliveService.class);
            int fl = android.app.PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? android.app.PendingIntent.FLAG_IMMUTABLE : 0);
            android.app.PendingIntent pi = Build.VERSION.SDK_INT >= 26 ? android.app.PendingIntent.getForegroundService(c, 77, svc, fl) : android.app.PendingIntent.getService(c, 77, svc, fl);
            long at = android.os.SystemClock.elapsedRealtime() + ms;
            if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
            else am.set(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
        } catch (Exception ignored) { }
    }

    /** Wake the app at a given wall-clock time (a scheduled message to show), even in deep sleep; Android may be a few minutes late. */
    static void wakeAt(Context c, long wallMs) {
        try {
            android.app.AlarmManager am = (android.app.AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null || wallMs <= System.currentTimeMillis()) return;
            Intent svc = new Intent(c, KeepAliveService.class).setAction(PULSE);
            int fl = android.app.PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? android.app.PendingIntent.FLAG_IMMUTABLE : 0);
            android.app.PendingIntent pi = Build.VERSION.SDK_INT >= 26 ? android.app.PendingIntent.getForegroundService(c, 79, svc, fl) : android.app.PendingIntent.getService(c, 79, svc, fl);
            if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, wallMs, pi);
            else am.set(android.app.AlarmManager.RTC_WAKEUP, wallMs, pi);
        } catch (Exception ignored) { }
    }

    // With the screen off, Android lets the processor sleep. Keeping it awake all the time drains the battery (and Google
    // Play counts it against the app), so it is only woken for short moments: when something arrives (a message, a
    // call), and every few minutes for a heartbeat that keeps the links and relays alive. Wi-Fi stays out of power
    // saving, so what arrives wakes the phone at once.
    static final long PULSE_MS = 5 * 60 * 1000L, PULSE_AWAKE = 15000L;
    static final String PULSE = "com.hamsa.chat.PULSE";
    private static PowerManager.WakeLock brief;
    private WifiManager.WifiLock wifi;

    /** Keeps the processor awake for a short moment (never more than ms), e.g. to handle a message that just came in. */
    static synchronized void wake(Context c, long ms) {
        try {
            if (brief == null) {
                PowerManager pm = (PowerManager) c.getApplicationContext().getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                brief = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hamsa:brief"); brief.setReferenceCounted(false);
            }
            brief.acquire(Math.min(ms, 30000L));
        } catch (Exception ignored) { }
    }

    /** The next heartbeat, a few minutes from now, even in deep sleep (Android may space them out a little more). */
    private void schedulePulse() {
        try {
            android.app.AlarmManager am = (android.app.AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent svc = new Intent(this, KeepAliveService.class).setAction(PULSE);
            int fl = android.app.PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? android.app.PendingIntent.FLAG_IMMUTABLE : 0);
            android.app.PendingIntent pi = Build.VERSION.SDK_INT >= 26 ? android.app.PendingIntent.getForegroundService(this, 78, svc, fl) : android.app.PendingIntent.getService(this, 78, svc, fl);
            long at = android.os.SystemClock.elapsedRealtime() + PULSE_MS;
            if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
            else am.set(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
        } catch (Exception ignored) { }
    }

    private void cancelPulse() {
        try {
            android.app.AlarmManager am = (android.app.AlarmManager) getSystemService(Context.ALARM_SERVICE);
            Intent svc = new Intent(this, KeepAliveService.class).setAction(PULSE);
            int fl = android.app.PendingIntent.FLAG_NO_CREATE | (Build.VERSION.SDK_INT >= 23 ? android.app.PendingIntent.FLAG_IMMUTABLE : 0);
            android.app.PendingIntent pi = Build.VERSION.SDK_INT >= 26 ? android.app.PendingIntent.getForegroundService(this, 78, svc, fl) : android.app.PendingIntent.getService(this, 78, svc, fl);
            if (am != null && pi != null) am.cancel(pi);
        } catch (Exception ignored) { }
    }
    private final Handler tick = new Handler(Looper.getMainLooper());
    private final Runnable beat = new Runnable() {
        @Override public void run() {
            Engine.js("window.hamsaTick && hamsaTick()");
            tick.postDelayed(this, 30000);
        }
    };

    @SuppressWarnings("deprecation")
    private void hold() {
        try {
            if (wifi == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) { wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "hamsa:alive"); wifi.setReferenceCounted(false); }
            }
            if (wifi != null && !wifi.isHeld()) wifi.acquire();
        } catch (Exception ignored) { }
        tick.removeCallbacks(beat);
        tick.postDelayed(beat, 30000);
        schedulePulse();
    }

    private void letGo() {
        tick.removeCallbacks(beat);
        cancelPulse();
        try { if (brief != null && brief.isHeld()) brief.release(); } catch (Exception ignored) { }
        try { if (wifi != null && wifi.isHeld()) wifi.release(); } catch (Exception ignored) { }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(Notify.keepId(), Notify.keepAlive(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING);
            } else {
                startForeground(Notify.keepId(), Notify.keepAlive(this));
            }
        } catch (Exception e) {
            stopSelf();
            return START_NOT_STICKY;
        }
        // start the engine if the screen isn't open (e.g. after a reboot) - right after this returns, not inside it:
        // building the page engine can take seconds on a weak phone, and Android reports a service that takes
        // that long to start as "app not responding"
        final boolean pulse = intent != null && PULSE.equals(intent.getAction());
        if (pulse) wake(this, PULSE_AWAKE);   // the heartbeat: a short moment awake for the links and relays
        tick.post(() -> {
            Engine.get(this);
            if (pulse) Engine.js("window.hamsaTick && hamsaTick()");
        });
        running = true;
        KeepAliveJob.schedule(this);  // and a check every 15 minutes, in case the phone ends it anyway
        hold();
        return START_STICKY;        // if Android stops it for memory, bring it back
    }

    // swiped away from the recent apps while always-on keeps the engine running
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        Engine.js("window.hamsaClosed && hamsaClosed()");
        if (Engine.alwaysOn(this)) restartSoon(this, 1500);
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = false;
        letGo();
        if (Engine.alwaysOn(this)) restartSoon(this, 3000);   // stopped by the phone, not by the person: come back
        if (!Engine.alwaysOn(this)) Engine.shutdown();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
