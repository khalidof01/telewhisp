package com.hamsa.chat;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;

/** Local notifications only: shown by the app itself when a message arrives over a live connection. */
final class Notify {
    private Notify() { }

    static final String CH_KEEP = "hamsa_keep2";   // "low", not "min": phones are less quick to end a service whose notice shows
    private static final int KEEP_ID = 1;

    static String permission(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return c.getSharedPreferences("hamsa", Context.MODE_PRIVATE).getBoolean("askedNotif", false) ? "denied" : "default";
        }
        if (nm != null && Build.VERSION.SDK_INT >= 24 && !nm.areNotificationsEnabled()) return "denied";
        return "granted";
    }

    static void markAsked(Context c) {
        c.getSharedPreferences("hamsa", Context.MODE_PRIVATE).edit().putBoolean("askedNotif", true).apply();
    }

    /** One of Hamsa's own sounds (res/raw/snd_*.ogg), or null for the phone's default sound. */
    static Uri toneUri(Context c, String tone) {
        if (tone == null || !tone.matches("[a-z]{1,20}") || "default".equals(tone)) return null;
        int res = c.getResources().getIdentifier("snd_" + tone, "raw", c.getPackageName());
        return res == 0 ? null : Uri.parse("android.resource://" + c.getPackageName() + "/" + res);
    }

    /** One channel per sound/vibration choice, because a channel's sound can't be changed after it exists. */
    private static String channel(Context c, NotificationManager nm, boolean sound, boolean vibrate, String tone, String label) {
        Uri own = sound ? toneUri(c, tone) : null;
        String id = "hamsa_msg_" + (sound ? "s" : "") + (vibrate ? "v" : "") + (sound || vibrate ? "" : "q") + (own != null ? "_" + tone : "");
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(id) == null) {
            // the old channel for messages is replaced, so the phone's settings show only the one in use
            try {
                for (NotificationChannel old : nm.getNotificationChannels())
                    if (old.getId().startsWith("hamsa_msg_") && !old.getId().equals(id)) nm.deleteNotificationChannel(old.getId());
            } catch (Exception ignored) { }
            String name = c.getString(sound || vibrate ? R.string.ch_messages : R.string.ch_messages_quiet);
            if (own != null && label != null && !label.isEmpty()) name = name + " · " + label;
            NotificationChannel ch = new NotificationChannel(id, name,
                    sound || vibrate ? NotificationManager.IMPORTANCE_HIGH : NotificationManager.IMPORTANCE_DEFAULT);
            if (!sound) ch.setSound(null, null);
            else if (own != null) ch.setSound(own, new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            ch.enableVibration(vibrate);
            if (vibrate) ch.setVibrationPattern(new long[]{0, 220, 120, 220});
            ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
            nm.createNotificationChannel(ch);
        }
        return id;
    }

    private static PendingIntent openApp(Context c) { return openApp(c, null); }

    /** Opens the app; with a tag (a chat), straight into that chat. */
    static final String EXTRA_OPEN = "hamsaOpen", EXTRA_TOK = "hamsaTok";

    /** A secret kept by the app: only screens it opens itself carry it, so another app can't steer it into a chat. */
    static synchronized String token(Context c) {
        android.content.SharedPreferences sp = c.getSharedPreferences("hamsa", Context.MODE_PRIVATE);
        String t = sp.getString("openTok", null);
        if (t == null) {
            byte[] b = new byte[16]; new java.security.SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder(); for (byte x : b) sb.append(String.format("%02x", x));
            t = sb.toString(); sp.edit().putString("openTok", t).apply();
        }
        return t;
    }
    private static PendingIntent openApp(Context c, String tag) {
        Intent i = new Intent(c, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (tag != null) i.putExtra(EXTRA_OPEN, tag).putExtra(EXTRA_TOK, token(c));
        int f = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        return PendingIntent.getActivity(c, tag == null ? 0 : 1000 + (tag.hashCode() & 0xffff), i, f);   // one per chat
    }

    private static String lastChannel = null;              // the message channel in use (for silent updates)

    // The lines already shown in each chat's notification. The page sends every unread line, but if the app was
    // restarted in between it only knows the newest one: then the earlier lines still showing are kept here (or read
    // back from the notification itself), so the notification never shrinks to the last message only.
    private static final java.util.Map<String, java.util.List<String>> shown = new java.util.HashMap<>();
    private static final int MAX_LINES = 25;

    private static boolean isShowing(NotificationManager nm, String tag) {
        if (Build.VERSION.SDK_INT < 23) return shown.containsKey(tag);
        try { for (android.service.notification.StatusBarNotification n : nm.getActiveNotifications()) if (tag.equals(n.getTag()) && n.getId() == 2) return true; } catch (Exception ignored) { }
        return false;
    }

    /** The messages a notification that is still showing already lists (after the app was restarted). */
    private static java.util.List<String> readBack(NotificationManager nm, String tag) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT < 23) return out;
        try {
            for (android.service.notification.StatusBarNotification n : nm.getActiveNotifications()) {
                if (!tag.equals(n.getTag()) || n.getId() != 2) continue;
                android.os.Bundle ex = n.getNotification().extras;
                android.os.Parcelable[] ms = ex.getParcelableArray(Notification.EXTRA_MESSAGES);
                if (ms != null) for (android.os.Parcelable p : ms) if (p instanceof android.os.Bundle) { CharSequence tx = ((android.os.Bundle) p).getCharSequence("text"); if (tx != null) out.add(tx.toString()); }
                if (out.isEmpty()) { CharSequence[] tl = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES); if (tl != null) for (CharSequence l : tl) out.add(String.valueOf(l)); }
                if (out.isEmpty()) { CharSequence tx = ex.getCharSequence(Notification.EXTRA_TEXT); if (tx != null) out.add(tx.toString()); }
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** All the lines this chat's notification should list now. */
    private static String merged(NotificationManager nm, String tag, String text, boolean replace) {
        if (tag == null || text == null || "test".equals(tag) || "call".equals(tag)) return text;
        java.util.List<String> now = new java.util.ArrayList<>(java.util.Arrays.asList(text.split("\n")));
        java.util.List<String> had = shown.get(tag);
        boolean up = isShowing(nm, tag);
        if (!up) had = null;
        else if (had == null) had = readBack(nm, tag);
        java.util.List<String> all;
        if (replace || now.size() > 1 || had == null || had.isEmpty()) all = now;     // the page knows them all
        else { all = new java.util.ArrayList<>(had); all.addAll(now); }               // the page only knows the newest
        while (all.size() > MAX_LINES) all.remove(0);
        shown.put(tag, all);
        return android.text.TextUtils.join("\n", all);
    }

    /** Several messages: each on its own line (the newest last). */
    @SuppressWarnings("deprecation")
    private static void lines(Notification.Builder b, String text) { lines(b, text, null); }
    /** Several messages: shown as a conversation (each message on its own line, the newest last). Phones that
     *  shrink plain lists to one line (MIUI, One UI, ColorOS…) all show the conversation style in full. */
    @SuppressWarnings("deprecation")
    private static void lines(Notification.Builder b, String text, String who) {
        if (text == null || text.indexOf('\n') < 0) return;
        String[] ls = text.split("\n");
        long now = System.currentTimeMillis();
        try {
            Notification.MessagingStyle st;
            if (Build.VERSION.SDK_INT >= 28) {
                android.app.Person me = new android.app.Person.Builder().setName(" ").build();
                android.app.Person them = new android.app.Person.Builder().setName(who == null || who.isEmpty() ? " " : who).build();
                st = new Notification.MessagingStyle(me);
                for (int i = 0; i < ls.length; i++) if (!ls[i].isEmpty()) st.addMessage(ls[i], now - (ls.length - i) * 1000L, them);
            } else {
                st = new Notification.MessagingStyle(" ");
                for (int i = 0; i < ls.length; i++) if (!ls[i].isEmpty()) st.addMessage(ls[i], now - (ls.length - i) * 1000L, who == null ? " " : who);
            }
            b.setStyle(st);
        } catch (Throwable e) {                             // very old phones: a plain list
            Notification.InboxStyle st = new Notification.InboxStyle();
            for (String l : ls) if (!l.isEmpty()) st.addLine(l);
            b.setStyle(st);
        }
        b.setContentText(ls[ls.length - 1]).setNumber(ls.length);
    }

    /** The same notification changed without a sound (a message in it was erased). */
    @SuppressWarnings("deprecation")
    /** The friend's (or group's) round picture for each chat's notification, set by the page just before it notifies. */
    private static final java.util.Map<String, android.graphics.Bitmap> faces = new java.util.LinkedHashMap<String, android.graphics.Bitmap>(16, .75f, true) {
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, android.graphics.Bitmap> e) { return size() > 40; }
    };

    static void face(Context c, String tag, String pic, String name, String color) {
        if (tag == null) return;
        synchronized (faces) {
            if ((pic == null || pic.isEmpty()) && (name == null || name.isEmpty())) { faces.remove(tag); return; }
            try { faces.put(tag, ChatHeads.picture(c, pic, name, color)); } catch (Throwable e) { faces.remove(tag); }
        }
    }

    private static void withFace(Notification.Builder b, String tag) {
        if (tag == null) return;
        android.graphics.Bitmap f; synchronized (faces) { f = faces.get(tag); }
        if (f != null) try { b.setLargeIcon(f); } catch (Exception ignored) { }
    }

    static void quietUpdate(Context c, String title, String text, String tag) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || !"granted".equals(permission(c)) || tag == null) return;
        if (Build.VERSION.SDK_INT >= 23) {                  // only if it is still showing
            boolean shown = false;
            try { for (android.service.notification.StatusBarNotification n : nm.getActiveNotifications()) if (tag.equals(n.getTag()) && n.getId() == 2) shown = true; } catch (Exception ignored) { }
            if (!shown) return;
        }
        text = merged(nm, tag, text, true);
        String ch = lastChannel != null ? lastChannel : channel(c, nm, false, false, "default", "");
        Notification.Builder b = builder(c, ch).setSmallIcon(statIcon(c)).setContentTitle(title).setContentText(text)
                .setAutoCancel(true).setOnlyAlertOnce(true).setContentIntent(openApp(c, tag))
                .setVisibility(Notification.VISIBILITY_PRIVATE).setCategory(Notification.CATEGORY_MESSAGE);
        lines(b, text, title);
        withFace(b, tag);
        if (Build.VERSION.SDK_INT < 26) b.setDefaults(0);
        try { nm.notify(tag, 2, b.build()); } catch (Exception ignored) { }
    }

    static void cancel(Context c, String tag) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (tag != null) shown.remove(tag);
        if (nm != null && tag != null) try { nm.cancel(tag, 2); } catch (Exception ignored) { }
    }

    @SuppressWarnings("deprecation")
    /** The status-bar icon: the app's own lock-and-bubble; a neutral dot when the app wears another icon (calculator, notes…). */
    static int statIcon(Context c) {
        try { return Disguise.index(c) == 0 ? R.drawable.ic_stat_app : R.drawable.ic_stat; } catch (Exception e) { return R.drawable.ic_stat_app; }
    }

    private static Notification.Builder builder(Context c, String channel) {
        return Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, channel) : new Notification.Builder(c);
    }

    @SuppressWarnings("deprecation")
    static void message(Context c, String title, String text, String tag, boolean sound, boolean vibrate) {
        message(c, title, text, tag, sound, vibrate, "default", "");
    }

    @SuppressWarnings("deprecation")
    static void message(Context c, String title, String text, String tag, boolean sound, boolean vibrate, String tone, String label) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || !"granted".equals(permission(c))) return;
        String chId = channel(c, nm, sound, vibrate, tone, label); lastChannel = chId;
        boolean chat = tag != null && !tag.equals("test") && !tag.equals("msg") && !tag.equals("group");
        if (chat) text = merged(nm, tag, text, false);
        Notification.Builder b = builder(c, chId)
                .setSmallIcon(statIcon(c))
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(openApp(c, chat ? tag : null))
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setCategory(Notification.CATEGORY_MESSAGE);
        if (Build.VERSION.SDK_INT < 26) {
            Uri own = sound ? toneUri(c, tone) : null;
            if (own != null) b.setSound(own);
            int d = (sound && own == null ? Notification.DEFAULT_SOUND : 0) | (vibrate ? Notification.DEFAULT_VIBRATE : 0);
            b.setDefaults(d).setPriority(sound || vibrate ? Notification.PRIORITY_HIGH : Notification.PRIORITY_DEFAULT);
        }
        lines(b, text, title);
        if (chat) withFace(b, tag);
        try { nm.notify(tag == null ? "hamsa" : tag, 2, b.build()); } catch (Exception ignored) { }
    }

    static void clearMessages(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        // the "stay connected" notification belongs to the running service and is not removed by this
        shown.clear();
        try { nm.cancelAll(); } catch (Exception ignored) { }
    }

    @SuppressWarnings("deprecation")
    static Notification keepAlive(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        // the channel is (re)made every time, right before use: a service notice whose channel is missing at that
        // moment is refused by Android ("bad notification for startForeground") and that ends the whole app.
        // Making a channel that already exists changes nothing the person set for it.
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            try {
                if (nm.getNotificationChannel("hamsa_keep") != null) nm.deleteNotificationChannel("hamsa_keep");
                NotificationChannel ch = new NotificationChannel(CH_KEEP, c.getString(R.string.ch_keep), NotificationManager.IMPORTANCE_LOW);
                ch.setSound(null, null);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            } catch (Exception ignored) { }
        }
        Notification.Builder b = builder(c, CH_KEEP)
                .setSmallIcon(statIcon(c))
                .setContentTitle(Disguise.label(c))
                .setContentText(c.getString(R.string.keep_text))
                .setOngoing(true)
                .setContentIntent(openApp(c));
        if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_LOW);
        return b.build();
    }

    static int keepId() { return KEEP_ID; }

    private static final String CH_CALL = "hamsa_calls";
    private static final int CALL_ID = 3;

    @SuppressWarnings("deprecation")
    static void call(Context c, String title, String text) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || !"granted".equals(permission(c))) return;
        Uri ring = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH_CALL) == null) {
            NotificationChannel ch = new NotificationChannel(CH_CALL, c.getString(R.string.ch_calls), NotificationManager.IMPORTANCE_HIGH);
            ch.setSound(ring, new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            ch.enableVibration(true);
            ch.setVibrationPattern(new long[]{0, 800, 600, 800, 600, 800});
            ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
            nm.createNotificationChannel(ch);
        }
        // the screen opens on the ringing call, also when the phone is locked (the activity shows over the lock screen)
        PendingIntent open = callIntent(c, "ring", 31), answer = callIntent(c, "accept", 32);
        Intent no = new Intent(c, CallAction.class).setAction("decline");
        PendingIntent decline = PendingIntent.getBroadcast(c, 33, no, PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
        Notification.Builder b = builder(c, CH_CALL)
                .setSmallIcon(statIcon(c))
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_CALL)
                .setContentIntent(open)
                .setFullScreenIntent(open, true)
                .setVisibility(Notification.VISIBILITY_PRIVATE);
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                android.app.Person who = new android.app.Person.Builder().setName(title).setImportant(true).build();
                b.setStyle(Notification.CallStyle.forIncomingCall(who, decline, answer));
            } catch (Exception e) { addCallActions(c, b, answer, decline); }
        } else addCallActions(c, b, answer, decline);
        wakeScreen(c);
        if (Build.VERSION.SDK_INT >= 26) b.setTimeoutAfter(45000);
        else b.setSound(ring).setPriority(Notification.PRIORITY_MAX).setVibrate(new long[]{0, 800, 600, 800});
        Notification n = b.build();
        n.flags |= Notification.FLAG_INSISTENT;   // keep ringing until answered or dismissed
        try { nm.notify("call", CALL_ID, n); } catch (Exception ignored) { }
    }

    static void cancelCall(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) try { nm.cancel("call", CALL_ID); } catch (Exception ignored) { }
        try { if (screenLock != null && screenLock.isHeld()) screenLock.release(); } catch (Exception ignored) { }
    }

    static final String EXTRA_CALL = "hamsaCall";
    private static PendingIntent callIntent(Context c, String what, int code) {
        Intent i = new Intent(c, CallActivity.class).putExtra(EXTRA_CALL, what);   // a screen allowed over the lock screen
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(c, code, i, PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
    }

    @SuppressWarnings("deprecation")
    private static void addCallActions(Context c, Notification.Builder b, PendingIntent answer, PendingIntent decline) {
        b.addAction(new Notification.Action.Builder(null, c.getString(R.string.call_decline), decline).build());
        b.addAction(new Notification.Action.Builder(null, c.getString(R.string.call_answer), answer).build());
    }

    // a ringing call lights the screen up, even where the phone doesn't open the call screen by itself
    private static android.os.PowerManager.WakeLock screenLock;
    @SuppressWarnings("deprecation")
    private static void wakeScreen(Context c) {
        try {
            android.os.PowerManager pm = (android.os.PowerManager) c.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            if (screenLock == null) { screenLock = pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP | android.os.PowerManager.ON_AFTER_RELEASE, "hamsa:ring"); screenLock.setReferenceCounted(false); }
            screenLock.acquire(45000);
        } catch (Exception ignored) { }
    }

    /** Android 14+: may this app open a ringing call over the lock screen (a setting the person can turn on)? */
    static boolean canFullScreen(Context c) {
        if (Build.VERSION.SDK_INT < 34) return true;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        try { return nm == null || nm.canUseFullScreenIntent(); } catch (Exception e) { return true; }
    }
}
