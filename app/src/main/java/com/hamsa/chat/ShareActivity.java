package com.hamsa.chat;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;

/**
 * "Share" from another app (a video, a picture, a file, a link or some text) into Telewhisp. It shows nothing: the
 * shared items are copied into the app's own folder (the other app's permission to read them ends soon), and the
 * app opens on a list of chats to send them to.
 */
public class ShareActivity extends Activity {
    static final long MAX_ONE = 512L * 1024 * 1024;       // one shared file at most 512 MB
    static final int MAX_FILES = 20;

    static File dir(android.content.Context c) { return new File(c.getFilesDir(), "share-in"); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        final Intent in = getIntent();
        final android.content.Context app = getApplicationContext();
        final ArrayList<Uri> uris = new ArrayList<>();
        try {
            if (Intent.ACTION_SEND_MULTIPLE.equals(in.getAction())) {
                ArrayList<Uri> l = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (l != null) uris.addAll(l);
            } else {
                Uri u = in.getParcelableExtra(Intent.EXTRA_STREAM);
                if (u != null) uris.add(u);
            }
        } catch (Exception ignored) { }
        CharSequence tx = in.getCharSequenceExtra(Intent.EXTRA_TEXT);
        final String text = tx == null ? "" : tx.toString();
        final String type = in.getType() == null ? "" : in.getType();
        // the reading permission belongs to this screen: copy right here, then hand over to the app
        new Thread(() -> {
            JSONObject out = new JSONObject();
            JSONArray files = new JSONArray();
            File d = dir(app);
            if (d.exists()) { File[] old = d.listFiles(); if (old != null) for (File f : old) f.delete(); }
            d.mkdirs();
            ContentResolver cr = app.getContentResolver();
            int n = 0;
            for (Uri u : uris) {
                if (n >= MAX_FILES || u == null) break;
                try {
                    if ("file".equals(u.getScheme())) continue;               // only content shared through Android, never a raw path
                    if (u.getAuthority() != null && u.getAuthority().startsWith(getPackageName())) continue;   // never our own private files, even if another app points at them
                    String name = "file", mime = cr.getType(u);
                    long size = -1;
                    try (Cursor cu = cr.query(u, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                        if (cu != null && cu.moveToFirst()) {
                            int a = cu.getColumnIndex(OpenableColumns.DISPLAY_NAME), s = cu.getColumnIndex(OpenableColumns.SIZE);
                            if (a >= 0 && cu.getString(a) != null) name = cu.getString(a);
                            if (s >= 0 && !cu.isNull(s)) size = cu.getLong(s);
                        }
                    } catch (Exception ignored) { }
                    if (size > MAX_ONE) continue;
                    String keep = n + ".bin";
                    File f = new File(d, keep);
                    long got = 0;
                    try (InputStream is = cr.openInputStream(u); OutputStream os = new FileOutputStream(f)) {
                        if (is == null) continue;
                        byte[] buf = new byte[256 * 1024]; int r;
                        while ((r = is.read(buf)) > 0) { os.write(buf, 0, r); got += r; if (got > MAX_ONE) break; }
                    }
                    if (got > MAX_ONE) { f.delete(); continue; }
                    JSONObject o = new JSONObject();
                    o.put("k", keep); o.put("name", name.replaceAll("[\\\\/\\u0000-\\u001f]", "_")); o.put("size", got);
                    o.put("mime", mime != null ? mime : (type.contains("*") ? "application/octet-stream" : type));
                    files.put(o); n++;
                } catch (Exception ignored) { }
            }
            try {
                out.put("files", files);
                out.put("text", text.length() > 20000 ? text.substring(0, 20000) : text);
            } catch (Exception ignored) { }
            if (files.length() > 0 || !text.isEmpty()) {
                Engine.pendingShare = out.toString();
                Engine.js("window.hamsaShare && hamsaShare()");
            }
            runOnUiThread(() -> {
                Intent i = new Intent(app, MainActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                try { startActivity(i); } catch (Exception ignored) { }
                finish();
            });
        }, "share-in").start();
    }
}
