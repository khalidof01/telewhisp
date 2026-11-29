package com.hamsa.chat;

import android.app.Activity;
import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import java.util.List;

/**
 * Call audio routing: earpiece (or a connected headset) by default for voice calls, loudspeaker on request.
 * The WebView's own audio engine picks the loudspeaker for calls on its own, so the chosen route is
 * re-applied every second while a call is active. With the earpiece, the proximity sensor turns the
 * screen off when the phone is held to the ear.
 */
final class CallAudio {
    private CallAudio() { }

    private static final Handler H = new Handler(Looper.getMainLooper());
    private static boolean active = false, speaker = false, quiet = false;
    private static int savedVol = -1;
    private static boolean fallbackDone = false;   // "no earpiece listed" route already tried for this choice
    private static PowerManager.WakeLock prox;
    private static Context app;

    private static final Runnable LOOP = new Runnable() {
        @Override public void run() {
            if (!active) return;
            apply();
            H.postDelayed(this, 1000);
        }
    };

    static void set(Context c, Activity a, boolean on, boolean loud) {
        app = c.getApplicationContext();
        H.removeCallbacks(LOOP);
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (on) {
            if (speaker != loud) fallbackDone = false;
            active = true; speaker = loud;
            if (a != null) a.setVolumeControlStream(AudioManager.STREAM_VOICE_CALL);
            apply();
            proximity(!loud);
            H.postDelayed(LOOP, 300);
        } else {
            active = false;
            setQuiet(app, false);
            proximity(false);
            if (a != null) a.setVolumeControlStream(AudioManager.USE_DEFAULT_STREAM_TYPE);
            if (am == null) return;
            try {
                if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice();
                else setSpeaker(am, false);
                am.setMode(AudioManager.MODE_NORMAL);
            } catch (Exception ignored) { }
        }
    }

    /**
     * Devices without an earpiece (most tablets): "quiet" turns the call volume down to about a quarter, so the
     * loudspeaker can be used like a private call; turning it off puts the previous volume back.
     */
    /** Where call audio actually goes right now: "speaker", "earpiece", "headset" or "other". */
    @SuppressWarnings("deprecation")
    static String route(Context c) {
        try {
            AudioManager am = (AudioManager) c.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return "";
            if (Build.VERSION.SDK_INT >= 31) {
                AudioDeviceInfo d = am.getCommunicationDevice();
                if (d == null) return am.isSpeakerphoneOn() ? "speaker" : "other";
                int t = d.getType();
                if (t == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || t == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE) return "speaker";
                if (t == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) return "earpiece";
                if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        || t == AudioDeviceInfo.TYPE_USB_HEADSET || t == AudioDeviceInfo.TYPE_BLE_HEADSET) return "headset";
                return "other";
            }
            return am.isSpeakerphoneOn() ? "speaker" : "earpiece";
        } catch (Exception e) { return ""; }
    }

    static void setQuiet(Context c, boolean on) {
        if (c != null) app = c.getApplicationContext();
        if (app == null || on == quiet) return;
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        try {
            int s = AudioManager.STREAM_VOICE_CALL;
            if (on) {
                savedVol = am.getStreamVolume(s);
                int max = am.getStreamMaxVolume(s), low = Math.max(1, Math.round(max * 0.25f));
                if (savedVol > low) am.setStreamVolume(s, low, 0);
            } else if (savedVol >= 0) {
                am.setStreamVolume(s, savedVol, 0);
                savedVol = -1;
            }
            quiet = on;
        } catch (Exception ignored) { }
    }

    @SuppressWarnings("deprecation")
    private static void setSpeaker(AudioManager am, boolean on) { if (am.isSpeakerphoneOn() != on) am.setSpeakerphoneOn(on); }

    private static void apply() {
        if (app == null) return;
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        try {
            if (am.getMode() != AudioManager.MODE_IN_COMMUNICATION) am.setMode(AudioManager.MODE_IN_COMMUNICATION);
            if (Build.VERSION.SDK_INT >= 31) {
                AudioDeviceInfo want = pick(am.getAvailableCommunicationDevices(), speaker);
                AudioDeviceInfo cur = am.getCommunicationDevice();
                if (want != null) {
                    if (cur == null || cur.getId() != want.getId()) am.setCommunicationDevice(want);
                } else if (!speaker && !fallbackDone) {
                    // some tablets with calling don't list their earpiece: hand the choice back to the system
                    // and ask for "no loudspeaker" the old way, which their audio driver may still honour
                    fallbackDone = true;
                    am.clearCommunicationDevice();
                    setSpeaker(am, false);
                }
            } else {
                setSpeaker(am, speaker);
            }
        } catch (Exception ignored) { }
    }

    private static AudioDeviceInfo pick(List<AudioDeviceInfo> list, boolean loud) {
        int[] order = loud
                ? new int[]{AudioDeviceInfo.TYPE_BUILTIN_SPEAKER}
                : new int[]{AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADSET,
                            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE};
        for (int type : order) for (AudioDeviceInfo d : list) if (d.getType() == type) return d;
        if (!loud) for (AudioDeviceInfo d : list) {        // anything that isn't the loudspeaker (e.g. a hearing-aid or telephony route)
            int t = d.getType();
            if (t != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && t != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE && t != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return d;
        }
        return null;
    }

    private static void proximity(boolean on) {
        try {
            if (on) {
                if (prox == null) {
                    PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
                    if (pm == null || !pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return;
                    prox = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "hamsa:call");
                    prox.setReferenceCounted(false);
                }
                if (!prox.isHeld()) prox.acquire(3 * 60 * 60 * 1000L);
            } else if (prox != null && prox.isHeld()) {
                prox.release();
            }
        } catch (Exception ignored) { }
    }
}
