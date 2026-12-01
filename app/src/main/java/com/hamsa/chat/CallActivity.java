package com.hamsa.chat;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/**
 * A ringing or answered call while the phone is locked. Android only lets a screen open over the lock screen
 * without asking to unlock when the screen says so in the manifest, so the call gets its own screen: the same
 * page (the chat engine is moved here for the call) over the lock screen. When the call ends it closes, and the
 * page goes back to the normal screen, which still needs the phone unlocked.
 * When the phone isn't locked, it just hands the call to the normal screen.
 */
public class CallActivity extends MainActivity {
    static CallActivity live;

    @Override boolean isCallScreen() { return true; }

    @Override
    protected void onCreate(Bundle b) {
        if (locked(this)) { live = this; Engine.overLock = true; }
        super.onCreate(b);
    }

    @Override
    boolean handOff(Intent i) {
        if (locked(this)) return false;
        forward(i); finish(); return true;
    }

    private void forward(Intent from) {
        Intent i = new Intent(this, MainActivity.class);
        if (from != null && from.getExtras() != null) i.putExtras(from.getExtras());
        i.putExtra(Notify.EXTRA_TOK, Notify.token(this));   // handed on by the app itself
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try { startActivity(i); } catch (Exception ignored) { }
    }

    static boolean locked(Context c) {
        try { KeyguardManager k = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE); return k != null && k.isKeyguardLocked(); }
        catch (Exception e) { return false; }
    }

    /** The call ended (or no longer needs the lock screen): close this screen. */
    static void close() { CallActivity a = live; if (a != null && !a.isFinishing()) a.finish(); }

    @Override
    protected void onDestroy() {
        if (live == this) live = null;
        super.onDestroy();
    }
}
