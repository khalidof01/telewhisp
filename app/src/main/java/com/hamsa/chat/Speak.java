package com.hamsa.chat;

import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Reading a book aloud with the phone's own voice (Android's text-to-speech): nothing leaves the phone.
 * The page sends a chapter as sentences; each one reports when it starts and ends, so the page can follow along
 * (highlight, turn pages, go on to the next chapter) even when the screen is off.
 */
final class Speak {
    private static TextToSpeech tts;
    private static boolean ready = false;
    private static String pending;                       // what was asked before the engine was ready

    private Speak() { }

    private static void js(String kind, String id) {
        Engine.js("window.hamsaTts && hamsaTts(" + JSONObject.quote(kind) + "," + JSONObject.quote(id == null ? "" : id) + ")");
    }

    private static void init(Context c, Runnable then) {
        if (tts != null) { if (ready) then.run(); return; }
        tts = new TextToSpeech(c.getApplicationContext(), status -> {
            ready = status == TextToSpeech.SUCCESS;
            if (!ready) { js("fail", "init"); tts = null; return; }
            tts.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) { js("s", id); }
                @Override public void onDone(String id) { js("d", id); }
                @Override public void onError(String id) { js("e", id); }
                @Override public void onStop(String id, boolean interrupted) { js("x", id); }
            });
            then.run();
            if (pending != null) { String p = pending; pending = null; say(p); }
        });
    }

    /** {lang:"ar", rate:1.0, items:[{id, text}]} — replaces whatever is being read. */
    static void speak(Context c, String json) {
        if (tts == null || !ready) { pending = json; init(c, () -> { }); return; }
        say(json);
    }

    private static void say(String json) {
        try {
            JSONObject o = new JSONObject(json);
            String lang = o.optString("lang", "en");
            Locale loc = "ar".equals(lang) ? new Locale("ar") : Locale.ENGLISH;
            int ok = tts.setLanguage(loc);
            if (ok == TextToSpeech.LANG_MISSING_DATA || ok == TextToSpeech.LANG_NOT_SUPPORTED) { js("nolang", lang); return; }
            tts.setSpeechRate((float) Math.max(.5, Math.min(2.5, o.optDouble("rate", 1))));
            JSONArray items = o.getJSONArray("items");
            int max = TextToSpeech.getMaxSpeechInputLength();
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                String t = it.optString("text", "");
                if (t.length() > max) t = t.substring(0, max);
                tts.speak(t, i == 0 ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD, new Bundle(), it.optString("id"));
            }
        } catch (Exception e) {
            js("fail", "speak");
        }
    }

    static void stop() { pending = null; if (tts != null) try { tts.stop(); } catch (Exception ignored) { } }

    /** Which of the book languages this phone can speak: "ar,en" (empty: none, or not ready yet). */
    static String langs(Context c) {
        if (tts == null || !ready) { init(c, () -> { }); return "?"; }
        StringBuilder b = new StringBuilder();
        try {
            if (tts.isLanguageAvailable(new Locale("ar")) >= TextToSpeech.LANG_AVAILABLE) b.append("ar");
            if (tts.isLanguageAvailable(Locale.ENGLISH) >= TextToSpeech.LANG_AVAILABLE) b.append(b.length() > 0 ? "," : "").append("en");
        } catch (Exception ignored) { }
        return b.toString();
    }

    /** The phone's speech settings, where a missing voice (Arabic, say) can be downloaded. */
    static void settings(Context c) {
        try {
            Intent i = new Intent("com.android.settings.TTS_SETTINGS");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Exception e) {
            try {
                Intent i = new Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(i);
            } catch (Exception ignored) { }
        }
    }
}
