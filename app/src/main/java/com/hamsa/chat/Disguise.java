package com.hamsa.chat;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;

/** The launcher entry (icon + name) is one of several activity aliases; exactly one is enabled. */
final class Disguise {
    private Disguise() { }

    static final String[] KEYS = {"hamsa", "calc", "notes", "weather", "clock"};
    private static final String[] ALIASES = {".LauncherHamsa", ".LauncherCalc", ".LauncherNotes", ".LauncherWeather", ".LauncherClock"};
    private static final int[] LABELS = {R.string.app_name, R.string.alias_calc, R.string.alias_notes, R.string.alias_weather, R.string.alias_clock};

    private static ComponentName cn(Context c, int i) { return new ComponentName(c.getPackageName(), "com.hamsa.chat" + ALIASES[i]); }

    private static boolean enabled(Context c, int i) {
        int st = c.getPackageManager().getComponentEnabledSetting(cn(c, i));
        if (st == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) return i == 0;   // the manifest enables only Hamsa
        return st == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
    }

    static int index(Context c) {
        for (int i = 0; i < KEYS.length; i++) if (enabled(c, i)) return i;
        return 0;
    }

    static String current(Context c) { return KEYS[index(c)]; }

    static String label(Context c) { return c.getString(LABELS[index(c)]); }

    static void set(Context c, String key) {
        int want = 0;
        for (int i = 0; i < KEYS.length; i++) if (KEYS[i].equals(key)) want = i;
        PackageManager pm = c.getPackageManager();
        // turn the new entry on first, so there is never a moment without a launcher icon
        pm.setComponentEnabledSetting(cn(c, want), PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP);
        // a disguised app doesn't show up as "Telewhisp" in other apps' share lists
        try { pm.setComponentEnabledSetting(new ComponentName(c.getPackageName(), "com.hamsa.chat.ShareActivity"), want == 0 ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP); } catch (Exception ignored) { }
        for (int i = 0; i < KEYS.length; i++) {
            if (i != want) pm.setComponentEnabledSetting(cn(c, i), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
        }
    }
}
