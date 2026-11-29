package com.hamsa.chat;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** "Decline" on a ringing call's notification: the page ends the call, and the ringing stops. */
public class CallAction extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        Notify.cancelCall(c);
        Engine.js("window.hamsaCallAct && hamsaCallAct('decline')");
    }
}
