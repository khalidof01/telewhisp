package com.hamsa.chat;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.animation.Interpolator;
import android.view.animation.OvershootInterpolator;
import android.view.animation.PathInterpolator;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Chat bubbles, like Messenger's chat heads. When a friend (or a group) writes while the app is in the background, a
 * round bubble with their picture floats over the other apps, near the top on one side; several bubbles sit in one
 * pile, the newest on top, the others tucked behind it. Drag the pile anywhere (it settles on the nearest side), or
 * onto the × to put it away.
 *
 * Tap the pile and the bubbles fly out into a row along the top (the app's round logo first) and the chat grows out
 * of its bubble, right there over the other app; tap another bubble to switch, tap the open one again (or outside,
 * or back) and everything folds back into the pile. The logo shows the app's main list, to pick a friend or a group.
 *
 * The whole pile is one small window (so dragging and settling move one thing, smoothly). The chat window shows the
 * very same running page (Engine.web) the app screen shows: it is moved here while the window is open and moved back
 * when it closes, like the call screen does. Needs "display over other apps".
 */
final class ChatHeads {
    private ChatHeads() { }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<String, Head> heads = new LinkedHashMap<>();   // in order: the last one is on top of the pile
    private static View closer;                             // the × target shown while dragging
    private static WindowManager.LayoutParams closerLp;
    private static final int MAX = 6;
    static final String HOME = "";                         // the logo's "tag": the app's main list

    // motion: one family of curves for everything
    private static Interpolator easeOut() { return new PathInterpolator(.2f, 0f, 0f, 1f); }       // quick start, long soft landing
    private static Interpolator easeIn() { return new PathInterpolator(.3f, 0f, .8f, .15f); }     // gathers speed, for leaving
    private static Interpolator spring(float t) { return new OvershootInterpolator(t); }

    /** The open chat window, while it shows. */
    static volatile boolean expanded;
    private static boolean busy;                           // folding or unfolding right now
    private static Panel panel;
    private static String sel = null;                      // the bubble whose chat shows in the window

    // the pile: one window holding every bubble
    private static FrameLayout pile;
    private static WindowManager.LayoutParams pileLp;
    private static boolean onRight = true;
    private static final int[] pileCentre = new int[2];    // the top bubble's centre on the screen, where the row unfolds from

    private static final class Head {
        String tag; int count;
        FrameLayout view; ImageView pic; TextView badge;               // in the pile
        FrameLayout rowView; ImageView rowPic; TextView rowBadge;      // the same bubble in the window's top row
        Bitmap bmp;
    }

    static boolean can(Context c) { return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(c); }

    static void ask(Context c) {
        if (Build.VERSION.SDK_INT < 23) return;
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + c.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); c.startActivity(i);
        } catch (Exception e) {
            try { Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION); i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); c.startActivity(i); } catch (Exception ignored) { }
        }
    }

    private static int dp(Context c, float v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }
    private static int type() { return Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY : WindowManager.LayoutParams.TYPE_PHONE; }
    private static WindowManager wm(Context c) { return (WindowManager) c.getSystemService(Context.WINDOW_SERVICE); }
    private static int screenW(Context c) { return c.getResources().getDisplayMetrics().widthPixels; }
    private static int screenH(Context c) { return c.getResources().getDisplayMetrics().heightPixels; }

    /** A round picture: the photo, or the first letter on their colour. */
    static Bitmap picture(Context c, String avatar, String name, String color) {
        int s = dp(c, 56);
        Bitmap out = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Bitmap src = null;
        try {
            if (avatar != null && avatar.startsWith("data:image")) {
                int k = avatar.indexOf(',');
                byte[] b = Base64.decode(avatar.substring(k + 1), Base64.DEFAULT);
                src = BitmapFactory.decodeByteArray(b, 0, b.length);
            }
        } catch (Exception ignored) { }
        if (src != null) {
            int m = Math.min(src.getWidth(), src.getHeight());
            Bitmap sq = Bitmap.createBitmap(src, (src.getWidth() - m) / 2, (src.getHeight() - m) / 2, m, m);
            Bitmap sc = Bitmap.createScaledBitmap(sq, s, s, true);
            Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG); bg.setColor(Color.WHITE); cv.drawCircle(s / 2f, s / 2f, s / 2f, bg);   // drawn pictures may be see-through
            p.setShader(new BitmapShader(sc, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
            cv.drawCircle(s / 2f, s / 2f, s / 2f, p);
        } else {
            int col = 0xff5b4cf5;
            try { if (color != null && color.startsWith("#")) col = Color.parseColor(color); } catch (Exception ignored) { }
            p.setColor(col); cv.drawCircle(s / 2f, s / 2f, s / 2f, p);
            String ch = name == null || name.isEmpty() ? "?" : name.substring(0, name.offsetByCodePoints(0, 1));
            Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG); tp.setColor(Color.WHITE); tp.setTextSize(s * .42f); tp.setTypeface(Typeface.DEFAULT_BOLD); tp.setTextAlign(Paint.Align.CENTER);
            cv.drawText(ch, s / 2f, s / 2f - (tp.descent() + tp.ascent()) / 2f, tp);
        }
        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG); ring.setStyle(Paint.Style.STROKE); ring.setStrokeWidth(dp(c, 2)); ring.setColor(Color.WHITE);
        cv.drawCircle(s / 2f, s / 2f, s / 2f - dp(c, 1), ring);
        return out;
    }

    /** The app's own icon, round: the first bubble in the window. */
    private static Bitmap logo(Context c) {
        int s = dp(c, 56);
        Bitmap out = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out);
        Path clip = new Path(); clip.addCircle(s / 2f, s / 2f, s / 2f, Path.Direction.CW);
        cv.save(); cv.clipPath(clip);
        try {
            Drawable d = c.getDrawable(R.drawable.ic_launcher);
            if (d != null) { int pad = -s / 6; d.setBounds(pad, pad, s - pad, s - pad); d.draw(cv); }   // adaptive icons have a safe zone: fill the circle
        } catch (Exception e) { Paint p = new Paint(Paint.ANTI_ALIAS_FLAG); p.setColor(0xff141414); cv.drawCircle(s / 2f, s / 2f, s / 2f, p); }
        cv.restore();
        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG); ring.setStyle(Paint.Style.STROKE); ring.setStrokeWidth(dp(c, 2)); ring.setColor(Color.WHITE);
        cv.drawCircle(s / 2f, s / 2f, s / 2f - dp(c, 1), ring);
        return out;
    }

    private static TextView badge(Context c) {
        TextView t = new TextView(c);
        t.setTextColor(Color.WHITE); t.setTextSize(11); t.setTypeface(Typeface.DEFAULT_BOLD); t.setGravity(Gravity.CENTER);
        t.setMinWidth(dp(c, 20)); t.setPadding(dp(c, 5), 0, dp(c, 5), 0);
        GradientDrawable bg = new GradientDrawable(); bg.setColor(0xffe5374f); bg.setCornerRadius(dp(c, 10)); bg.setStroke(dp(c, 2), Color.WHITE);
        t.setBackground(bg);
        t.setElevation(dp(c, 6));
        return t;
    }

    private static void paintBadge(TextView b, int count) {
        if (b == null) return;
        b.setText(count > 99 ? "99+" : String.valueOf(Math.max(1, count)));
        b.setVisibility(count > 0 ? View.VISIBLE : View.GONE);
    }

    /** Someone wrote: their bubble appears on top of the pile (or its number grows). */
    static void show(Context ctx, String tag, String name, String avatar, String color, int count) {
        final Context c = ctx.getApplicationContext();
        MAIN.post(() -> put(c, tag, name, avatar, color, expanded && tag != null && tag.equals(sel) ? 0 : count, false));
    }

    /** A chat opened inside the window (picked from the list there): lift it into the bubbles and mark it. */
    static void focus(Context ctx, String tag, String name, String avatar, String color) {
        final Context c = ctx.getApplicationContext();
        MAIN.post(() -> {
            if (!expanded) return;
            put(c, tag, name, avatar, color, 0, true);
            sel = tag; markSelected(c);
        });
    }

    // ================= the pile =================

    private static final int PAD = 8, STEP = 4, SIZE = 64;             // dp: room for shadows, how far each bubble behind peeks out

    private static int pileW(Context c) { return dp(c, SIZE + 2 * PAD + 3 * STEP); }
    private static int pileH(Context c) { return dp(c, SIZE + 2 * PAD + 3 * STEP); }

    /** The pile's window, made when the first bubble arrives: near the top, on the side it was last left on. */
    private static boolean ensurePile(Context c) {
        if (pile != null) return true;
        WindowManager wm = wm(c);
        if (wm == null) return false;
        pile = new FrameLayout(c);
        pile.setClipChildren(false); pile.setClipToPadding(false); pile.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        pileLp = new WindowManager.LayoutParams(pileW(c), pileH(c), type(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT);
        pileLp.gravity = Gravity.TOP | Gravity.START;
        pileLp.x = onRight ? screenW(c) - pileW(c) + dp(c, PAD - 4) : -dp(c, PAD - 4);
        pileLp.y = dp(c, 96);
        if (Build.VERSION.SDK_INT >= 30) pileLp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;   // the bubbles may sit beside the camera cutout
        else if (Build.VERSION.SDK_INT >= 28) pileLp.layoutInDisplayCutoutMode = 1;   // "short edges" on older phones
        touch(c);
        try { wm.addView(pile, pileLp); } catch (Exception e) { pile = null; pileLp = null; return false; }
        return true;
    }

    private static void removePile(Context c) {
        if (pile == null) return;
        WindowManager wm = wm(c);
        try { if (wm != null) wm.removeView(pile); } catch (Exception ignored) { }
        pile = null; pileLp = null;
    }

    private static void put(Context c, String tag, String name, String avatar, String color, int count, boolean quiet) {
        if (!can(c) || tag == null || tag.isEmpty()) return;
        if (!ensurePile(c)) return;
        Head h = heads.get(tag);
        try {
            boolean fresh = h == null;
            if (fresh) {
                if (heads.size() >= MAX) { String first = null; for (String k : heads.keySet()) if (!k.equals(sel)) { first = k; break; } if (first != null) remove(c, first); }
                h = make(c, tag);
                heads.put(tag, h);
                pile.addView(h.view, new FrameLayout.LayoutParams(dp(c, SIZE), dp(c, SIZE), Gravity.TOP | Gravity.LEFT));
                if (panel != null) panel.addHead(c, h, true);
            } else if (!expanded && !quiet && count > 0) toTop(tag);       // a new message: that bubble comes to the top of the pile
            h.count = count;
            h.bmp = picture(c, avatar, name, color);
            h.pic.setImageBitmap(h.bmp); h.view.setContentDescription(name);
            if (h.rowPic != null) { h.rowPic.setImageBitmap(h.bmp); h.rowView.setContentDescription(name); paintBadge(h.rowBadge, count); }
            if (!expanded) {
                layoutPile(c, !fresh);
                if (fresh) pop(h.view);                                       // a new bubble pops in with a little bounce
                else if (!quiet && count > 0) nudge(top().view);
            } else if (!quiet && h.rowView != null && !fresh) nudge(h.rowView);
        } catch (Exception e) { heads.remove(tag); }
    }

    private static void pop(View v) {
        v.setScaleX(.3f); v.setScaleY(.3f); v.setAlpha(0f);
        v.animate().scaleX(1f).scaleY(1f).alpha(1f).setStartDelay(0).setDuration(420).setInterpolator(spring(1.8f)).withLayer().start();
    }

    private static void nudge(View v) {
        v.animate().cancel();
        v.animate().scaleX(1.14f).scaleY(1.14f).setStartDelay(0).setDuration(120).setInterpolator(easeOut()).withLayer()
                .withEndAction(() -> v.animate().scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(spring(2.4f)).withLayer().start()).start();
    }

    private static Head make(Context c, String tag) {
        Head h = new Head(); h.tag = tag;
        h.view = new FrameLayout(c);
        h.view.setClipChildren(false); h.view.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        h.pic = new ImageView(c);
        h.view.addView(h.pic, new FrameLayout.LayoutParams(dp(c, 56), dp(c, 56), Gravity.CENTER));
        h.pic.setElevation(dp(c, 4));
        h.badge = badge(c);
        h.view.addView(h.badge, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(c, 20), Gravity.TOP | Gravity.END));
        return h;
    }

    /** That bubble moves to the top of the pile. */
    private static void toTop(String tag) {
        Head h = heads.remove(tag); if (h == null) return;
        heads.put(tag, h);
        h.view.bringToFront();
        if (pile != null) pile.invalidate();
    }

    private static Head top() { Head t = null; for (Head h : heads.values()) t = h; return t; }

    /** The bubbles as one pile: the top one in front, the others just behind it, a little smaller, peeking toward the edge. */
    private static void layoutPile(Context c, boolean animate) {
        if (pile == null || heads.isEmpty()) return;
        List<Head> all = new ArrayList<>(heads.values());
        int n = all.size(), total = 0;
        for (Head h : all) total += h.count;
        int baseX = onRight ? dp(c, PAD) : dp(c, PAD + 3 * STEP), baseY = dp(c, PAD);
        for (int i = 0; i < n; i++) {
            Head h = all.get(i); int k = Math.min(n - 1 - i, 3);             // 0: the top bubble
            float tx = baseX + (onRight ? 1 : -1) * k * dp(c, STEP), ty = baseY + k * dp(c, 3), sc = 1f - k * .07f;
            float al = n - 1 - i > 3 ? 0f : 1f;
            if (animate) h.view.animate().translationX(tx).translationY(ty).scaleX(sc).scaleY(sc).alpha(al).setStartDelay(0).setDuration(260).setInterpolator(easeOut()).start();
            else { h.view.setTranslationX(tx); h.view.setTranslationY(ty); h.view.setScaleX(sc); h.view.setScaleY(sc); h.view.setAlpha(al); }
            paintBadge(h.badge, k == 0 ? total : 0);                          // the top bubble shows how many wait in all
        }
    }

    private static void movePile(Context c, int x, int y) {
        WindowManager wm = wm(c);
        if (wm == null || pile == null) return;
        pileLp.x = x; pileLp.y = y;
        try { wm.updateViewLayout(pile, pileLp); } catch (Exception ignored) { }
    }

    private static void touch(Context c) {
        final int slop = ViewConfiguration.get(c).getScaledTouchSlop();
        final float[] st = new float[4];
        final boolean[] moved = {false};
        pile.setOnTouchListener((v, e) -> {
            WindowManager wm = wm(c);
            Head t = top();
            if (wm == null || expanded || busy || t == null) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    st[0] = e.getRawX(); st[1] = e.getRawY(); st[2] = pileLp.x; st[3] = pileLp.y; moved[0] = false;
                    t.pic.animate().scaleX(.9f).scaleY(.9f).setStartDelay(0).setDuration(90).setInterpolator(easeOut()).start();
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getRawX() - st[0], dy = e.getRawY() - st[1];
                    if (!moved[0] && Math.abs(dx) + Math.abs(dy) < slop) return true;
                    if (!moved[0]) { moved[0] = true; showCloser(c, wm); }
                    movePile(c, (int) (st[2] + dx), (int) (st[3] + dy));     // one window: the whole pile follows the finger
                    if (closer != null) { boolean over = overCloser(c); float k = over ? 1.25f : 1f; if (closer.getScaleX() != k) closer.animate().scaleX(k).scaleY(k).setDuration(120).setInterpolator(easeOut()).start(); }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    t.pic.animate().scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(spring(3f)).start();
                    boolean drop = moved[0] && overCloser(c);
                    hideCloser(wm);
                    if (drop) { dropAll(c); return true; }
                    if (!moved[0]) { if (e.getActionMasked() == MotionEvent.ACTION_UP) expand(c, t.tag); return true; }
                    snap(c);
                    return true;
                }
            }
            return false;
        });
    }

    private static int[] topCentreGuess(Context c) {                      // where the top bubble's centre is, from the window's position
        int x = pileLp.x + (onRight ? dp(c, PAD) : dp(c, PAD + 3 * STEP)) + dp(c, SIZE) / 2, y = pileLp.y + dp(c, PAD) + dp(c, SIZE) / 2;
        return new int[]{x, y};
    }

    private static boolean overCloser(Context c) {
        if (closerLp == null || pileLp == null) return false;
        int[] m = topCentreGuess(c);
        return Math.hypot(m[0] - screenW(c) / 2.0, m[1] - (screenH(c) - dp(c, 110))) < dp(c, 70);
    }

    private static void showCloser(Context c, WindowManager wm) {
        if (closer != null) return;
        TextView x = new TextView(c);
        x.setText("✕"); x.setTextColor(Color.WHITE); x.setTextSize(24); x.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable(); bg.setShape(GradientDrawable.OVAL); bg.setColor(0xcc1e1e1e); bg.setStroke(dp(c, 2), 0x66ffffff);
        x.setBackground(bg);
        int s = dp(c, 64);
        closerLp = new WindowManager.LayoutParams(s, s, type(), WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT);
        closerLp.gravity = Gravity.TOP | Gravity.START;
        closerLp.x = screenW(c) / 2 - s / 2;
        closerLp.y = screenH(c) - dp(c, 110) - s / 2;
        closer = x;
        try { wm.addView(x, closerLp); x.setAlpha(0f); x.setTranslationY(dp(c, 48)); x.animate().alpha(1f).translationY(0).setDuration(240).setInterpolator(easeOut()).start(); } catch (Exception e) { closer = null; closerLp = null; }
    }

    private static void hideCloser(WindowManager wm) {
        if (closer == null) return;
        final View x = closer; closer = null; closerLp = null;
        x.animate().alpha(0f).translationY(x.getHeight() / 2f).setDuration(160).setInterpolator(easeIn()).withEndAction(() -> { try { wm.removeView(x); } catch (Exception ignored) { } }).start();
    }

    /** Settles on the nearest side, with a little spring (and turns the pile to peek toward that edge). */
    private static void snap(Context c) {
        int w = screenW(c), hgt = screenH(c), pw = pileW(c);
        int[] m = topCentreGuess(c);
        boolean right = m[0] > w / 2;
        if (right != onRight) { onRight = right; layoutPile(c, true); }
        int toX = right ? w - pw + dp(c, PAD - 4) : -dp(c, PAD - 4);
        int toY = Math.max(dp(c, 24), Math.min(hgt - pileH(c) - dp(c, 80), pileLp.y));
        final int fx = pileLp.x, fy = pileLp.y;
        ValueAnimator a = ValueAnimator.ofFloat(0f, 1f); a.setDuration(380); a.setInterpolator(spring(.9f));
        a.addUpdateListener(an -> { float k = (float) an.getAnimatedValue(); movePile(c, Math.round(fx + (toX - fx) * k), Math.round(fy + (toY - fy) * k)); });
        a.start();
    }

    // ================= the floating chat window =================

    /** The window's root: the back key goes to the page first; when the page has nothing to go back to, the window folds. */
    private static final class Root extends FrameLayout {
        Root(Context c) { super(c); }
        @Override public boolean dispatchKeyEvent(KeyEvent e) {
            if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                if (e.getAction() == KeyEvent.ACTION_UP) {
                    final Context c = getContext().getApplicationContext();
                    WebView w = Engine.web;
                    if (w == null) collapse(c);
                    else w.evaluateJavascript("(window.hamsaBack && window.hamsaBack()) ? '1' : '0'", v -> { if (!"\"1\"".equals(v)) collapse(c); });
                }
                return true;
            }
            return super.dispatchKeyEvent(e);
        }
    }

    private static final class Panel {
        Root root; View dim; LinearLayout row; FrameLayout card; WindowManager.LayoutParams lp; FrameLayout logo; View full;

        void addHead(Context c, Head h, boolean animate) {
            int s = dp(c, 52);
            h.rowView = new FrameLayout(c);
            h.rowView.setClipChildren(false);
            h.rowPic = new ImageView(c);
            if (h.bmp != null) h.rowPic.setImageBitmap(h.bmp);
            h.rowView.addView(h.rowPic, new FrameLayout.LayoutParams(s, s, Gravity.CENTER));
            h.rowPic.setElevation(dp(c, 3));
            h.rowBadge = badge(c); paintBadge(h.rowBadge, h.count);
            h.rowView.addView(h.rowBadge, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(c, 20), Gravity.TOP | Gravity.END));
            LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(dp(c, 60), dp(c, 60)); l.setMarginStart(dp(c, 4));
            row.addView(h.rowView, l);
            rowTouch(c, h);
            if (animate) pop(h.rowView);
        }
    }

    private static Panel build(Context c) {
        Panel p = new Panel();
        p.root = new Root(c);
        p.root.setFocusable(true); p.root.setFocusableInTouchMode(true);
        p.root.setClipChildren(false);
        p.dim = new View(c); p.dim.setBackgroundColor(0x99000000);           // the shade behind, faded on its own (cheap)
        p.dim.setOnClickListener(v -> collapse(c));                       // a tap outside the chat folds it away
        p.root.addView(p.dim, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        LinearLayout col = new LinearLayout(c); col.setOrientation(LinearLayout.VERTICAL); col.setClipChildren(false);
        p.root.addView(col, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // the top row: "open in the app" on one side, the bubbles on the other (the logo first)
        LinearLayout top = new LinearLayout(c); top.setOrientation(LinearLayout.HORIZONTAL); top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(c, 10), dp(c, 6), dp(c, 6), dp(c, 6)); top.setClipChildren(false);
        TextView full = new TextView(c);
        full.setText("⤢"); full.setTextColor(Color.WHITE); full.setTextSize(20); full.setGravity(Gravity.CENTER);
        GradientDrawable fb = new GradientDrawable(); fb.setShape(GradientDrawable.OVAL); fb.setColor(0x33ffffff); full.setBackground(fb);
        full.setContentDescription("Telewhisp");
        full.setOnClickListener(v -> openApp(c));
        top.addView(full, new LinearLayout.LayoutParams(dp(c, 40), dp(c, 40)));
        p.full = full;
        View gap = new View(c); top.addView(gap, new LinearLayout.LayoutParams(0, 1, 1f));
        gap.setOnClickListener(v -> collapse(c));
        HorizontalScrollView hs = new HorizontalScrollView(c); hs.setHorizontalScrollBarEnabled(false); hs.setClipChildren(false); hs.setClipToPadding(false);
        p.row = new LinearLayout(c); p.row.setOrientation(LinearLayout.HORIZONTAL); p.row.setGravity(Gravity.CENTER_VERTICAL); p.row.setClipChildren(false);
        hs.addView(p.row, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        top.addView(hs, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        col.addView(top, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        // the logo bubble: the app's main list
        p.logo = new FrameLayout(c);
        ImageView li = new ImageView(c); li.setImageBitmap(logo(c));
        p.logo.addView(li, new FrameLayout.LayoutParams(dp(c, 52), dp(c, 52), Gravity.CENTER));
        li.setElevation(dp(c, 3));
        p.logo.setContentDescription("Telewhisp");
        p.logo.setOnClickListener(v -> pick(c, HOME));
        p.row.addView(p.logo, new LinearLayout.LayoutParams(dp(c, 60), dp(c, 60)));

        // the chat itself, on a rounded card (on a tablet, a phone-wide card on the bubbles' side)
        p.card = new FrameLayout(c);
        GradientDrawable cb = new GradientDrawable(); cb.setCornerRadius(dp(c, 22));
        int bg = 0xffffffff; try { bg = Color.parseColor(Engine.barColor); } catch (Exception ignored) { }
        cb.setColor(bg); p.card.setBackground(cb);
        final int r = dp(c, 22);
        p.card.setOutlineProvider(new ViewOutlineProvider() { @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), r); } });
        p.card.setClipToOutline(true); p.card.setElevation(dp(c, 8));
        p.card.setClickable(true);                                    // taps on the chat stay in the chat
        int maxW = dp(c, 520), w = screenW(c) - dp(c, 16);
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(Math.min(w, maxW), 0, 1f);
        cl.gravity = onRight ? Gravity.RIGHT : Gravity.LEFT;
        cl.setMargins(dp(c, 8), dp(c, 2), dp(c, 8), dp(c, 10));
        col.addView(p.card, cl);

        p.lp = new WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, type(),
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, PixelFormat.TRANSLUCENT);
        p.lp.gravity = Gravity.TOP | Gravity.START;
        p.lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN;
        if (Engine.secure) p.lp.flags |= WindowManager.LayoutParams.FLAG_SECURE;
        // stay clear of the status bar, the navigation bar and the keyboard (the shade still covers everything)
        if (Build.VERSION.SDK_INT >= 30) {
            col.setOnApplyWindowInsetsListener((v, in) -> {
                android.graphics.Insets bars = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                android.graphics.Insets ime = in.getInsets(WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
                return WindowInsets.CONSUMED;
            });
        } else col.setPadding(0, dp(c, 26), 0, 0);
        return p;
    }

    /** A bubble in the open window's row: a tap shows its chat; a drag lifts it out, and dropped on the × it is put away. */
    private static void rowTouch(Context c, Head h) {
        final int slop = ViewConfiguration.get(c).getScaledTouchSlop();
        final float[] st = new float[4];                   // finger start, ghost start
        final boolean[] moved = {false};
        final ImageView[] ghost = {null};
        h.rowView.setOnTouchListener((v, e) -> {
            WindowManager wm = wm(c);
            if (wm == null || panel == null || !expanded || busy) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    st[0] = e.getRawX(); st[1] = e.getRawY(); moved[0] = false;
                    h.rowPic.animate().scaleX(.9f).scaleY(.9f).setStartDelay(0).setDuration(90).setInterpolator(easeOut()).start();
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getRawX() - st[0], dy = e.getRawY() - st[1];
                    if (!moved[0]) {
                        if (Math.abs(dx) + Math.abs(dy) < slop * 1.5f) return true;
                        moved[0] = true;
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);   // the row must not scroll instead
                        int[] at = new int[2]; h.rowPic.getLocationOnScreen(at);
                        int[] rt = new int[2]; panel.root.getLocationOnScreen(rt);
                        ImageView g = new ImageView(c); g.setImageBitmap(h.bmp); g.setElevation(dp(c, 12));
                        int s = h.rowPic.getWidth() > 0 ? h.rowPic.getWidth() : dp(c, 52);
                        panel.root.addView(g, new FrameLayout.LayoutParams(s, s, Gravity.TOP | Gravity.LEFT));
                        st[2] = at[0] - rt[0]; st[3] = at[1] - rt[1];
                        g.setTranslationX(st[2]); g.setTranslationY(st[3]);
                        ghost[0] = g; h.rowView.setAlpha(0f);
                        showCloser(c, wm);
                    }
                    ImageView g = ghost[0];
                    if (g != null) {
                        g.setTranslationX(st[2] + dx); g.setTranslationY(st[3] + dy);
                        if (closer != null) { boolean over = overCloserAt(c, g); float k = over ? 1.25f : 1f; if (closer.getScaleX() != k) closer.animate().scaleX(k).scaleY(k).setDuration(120).setInterpolator(easeOut()).start(); }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    h.rowPic.animate().scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(spring(3f)).start();
                    ImageView g = ghost[0]; ghost[0] = null;
                    if (!moved[0]) { if (e.getActionMasked() == MotionEvent.ACTION_UP) pick(c, h.tag); return true; }
                    boolean drop = g != null && overCloserAt(c, g);
                    hideCloser(wm);
                    if (g == null) { h.rowView.setAlpha(1f); return true; }
                    if (drop) {
                        g.animate().scaleX(0f).scaleY(0f).alpha(0f).setStartDelay(0).setDuration(200).setInterpolator(easeIn()).withEndAction(() -> {
                            if (panel != null) panel.root.removeView(g);
                            dropOne(c, h.tag);
                        }).start();
                    } else {                                                  // not on the ×: it flies back into its place
                        g.animate().translationX(st[2]).translationY(st[3]).setStartDelay(0).setDuration(260).setInterpolator(easeOut()).withEndAction(() -> {
                            h.rowView.setAlpha(HOME.equals(sel) || h.tag.equals(sel) ? 1f : .6f);
                            if (panel != null) panel.root.removeView(g);
                        }).start();
                    }
                    return true;
                }
            }
            return false;
        });
    }

    private static boolean overCloserAt(Context c, View g) {
        if (closerLp == null || panel == null) return false;
        int[] rt = new int[2]; panel.root.getLocationOnScreen(rt);
        float x = rt[0] + g.getTranslationX() + g.getWidth() / 2f, y = rt[1] + g.getTranslationY() + g.getHeight() / 2f;
        return Math.hypot(x - screenW(c) / 2.0, y - (screenH(c) - dp(c, 110))) < dp(c, 80);
    }

    /** One bubble dropped on the × from the open window: it goes; if its chat was showing, the window folds (or closes, when it was the last). */
    private static void dropOne(Context c, String tag) {
        boolean wasOpen = tag.equals(sel);
        remove(c, tag);
        if (heads.isEmpty()) { busy = false; close(c, true); removePile(c); return; }
        if (wasOpen) { sel = null; busy = false; fold(c); }
    }

    /** "Open as a bubble" from the app: the app steps back and the chat opens at once in the floating window. */
    static void openNow(Context ctx, String tag, String name, String avatar, String color) {
        final Context c = ctx.getApplicationContext();
        if (!can(c) || tag == null || tag.isEmpty()) return;
        MAIN.post(() -> {
            MainActivity a = Engine.ui;
            if (a != null && !a.isFinishing()) try { a.moveTaskToBack(true); } catch (Exception ignored) { }
            MAIN.postDelayed(() -> {
                put(c, tag, name, avatar, color, 0, true);
                if (!expanded) expand(c, tag); else if (!tag.equals(sel)) pick(c, tag);
            }, 420);
        });
    }

    private static void markSelected(Context c) {
        if (panel == null) return;
        styleRow(c, panel.logo, HOME.equals(sel));
        for (Head h : heads.values()) if (h.rowView != null) styleRow(c, h.rowView, h.tag.equals(sel));
    }

    private static void styleRow(Context c, View v, boolean on) {
        if (!busy) v.animate().alpha(on ? 1f : .6f).setStartDelay(0).setDuration(180).setInterpolator(easeOut()).start();
        if (on) { GradientDrawable g = new GradientDrawable(); g.setShape(GradientDrawable.OVAL); g.setStroke(dp(c, 3), Color.WHITE); g.setColor(0x00000000); v.setForeground(g); }
        else v.setForeground(null);
    }

    /** A bubble in the window's row was tapped: show that chat (or the main list, for the logo); the open one again folds it all away. */
    private static void pick(Context c, String tag) {
        if (!expanded || busy) return;
        if (tag != null && tag.equals(sel)) { collapse(c); return; }
        sel = tag; markSelected(c);
        Head h = heads.get(tag); if (h != null) { h.count = 0; paintBadge(h.rowBadge, 0); }
        Engine.js("window.hamsaBubbleOpen && hamsaBubbleOpen(" + org.json.JSONObject.quote(tag) + ")");
        if (panel != null) {                                          // the chat swaps with a soft dip, not a jump
            panel.card.animate().cancel();
            panel.card.setAlpha(.6f); panel.card.setScaleX(.985f); panel.card.setScaleY(.985f);
            panel.card.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(60).setDuration(220).setInterpolator(easeOut()).start();
        }
    }

    private static void centre(View v, int[] out) { v.getLocationOnScreen(out); out[0] += v.getWidth() / 2; out[1] += v.getHeight() / 2; }

    /** Opens the floating chat window on this bubble's chat: the pile unfolds into the row and the chat grows out of it. */
    static void expand(Context ctx, String tag) {
        final Context c = ctx.getApplicationContext();
        MAIN.post(() -> {
            WebView web = Engine.get(c);
            WindowManager wm = wm(c);
            if (web == null || wm == null) { openApp(c); return; }
            if (expanded) { pick(c, tag); return; }
            if (busy) return;
            try {
                Head t = top();
                if (t != null && t.pic.isAttachedToWindow()) centre(t.pic, pileCentre);
                else if (pileLp != null) { int[] m = topCentreGuess(c); pileCentre[0] = m[0]; pileCentre[1] = m[1]; }
                else { pileCentre[0] = screenW(c) - dp(c, 40); pileCentre[1] = dp(c, 130); }
                if (panel == null) panel = build(c);
                for (Head h : heads.values()) if (h.rowView == null) panel.addHead(c, h, false);
                if (web.getParent() instanceof ViewGroup) ((ViewGroup) web.getParent()).removeView(web);
                panel.card.addView(web, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
                expanded = true; busy = false;
                Engine.uiVisible = true;
                sel = null; pick(c, tag); busy = true;            // no taps until the window has unfolded
                final Panel p = panel;
                // everything starts hidden; it moves only once it is laid out (so nothing jumps)
                p.dim.setAlpha(0f); p.card.setAlpha(0f); p.full.setAlpha(0f);
                for (int k = 0; k < p.row.getChildCount(); k++) p.row.getChildAt(k).setAlpha(0f);
                p.root.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                    @Override public boolean onPreDraw() {
                        p.root.getViewTreeObserver().removeOnPreDrawListener(this);
                        unfold(c, p);
                        return true;
                    }
                });
                wm.addView(p.root, p.lp);
            } catch (Exception e) {
                expanded = false; busy = false; Engine.uiVisible = false;
                try { if (panel != null && panel.root.getParent() != null) wm.removeView(panel.root); } catch (Exception ignored) { }
                panel = null;
                if (Engine.ui != null && Engine.web != null && Engine.web.getParent() == null) Engine.ui.show(Engine.web);
                openApp(c);
            }
        });
    }

    private static void unfold(Context c, Panel p) {
        p.dim.animate().alpha(1f).setStartDelay(0).setDuration(260).setInterpolator(easeOut()).withLayer().start();
        // the row: every bubble flies out of the pile to its place, one after another
        int[] at = new int[2]; int i = 0;
        for (int k = p.row.getChildCount() - 1; k >= 0; k--) {          // the nearest to the pile first
            View v = p.row.getChildAt(k);
            centre(v, at);
            v.setTranslationX(pileCentre[0] - at[0]); v.setTranslationY(pileCentre[1] - at[1]);
            v.setScaleX(.9f); v.setScaleY(.9f);
            boolean on = v.getForeground() != null;
            v.setAlpha(v == p.logo ? 0f : 1f);
            v.animate().translationX(0).translationY(0).scaleX(1f).scaleY(1f).alpha(on ? 1f : .6f)
                    .setStartDelay(i * 34L).setDuration(420).setInterpolator(spring(1.05f)).withLayer().start();
            i++;
        }
        if (pile != null) pile.animate().alpha(0f).setStartDelay(0).setDuration(90).start();   // the pile has become the row
        p.full.animate().alpha(1f).setStartDelay(200).setDuration(220).setInterpolator(easeOut()).start();
        // the chat grows out of the open bubble, a beat after the row starts (the page has a moment to settle)
        View s = selView(p);
        int[] cs = new int[2]; p.card.getLocationOnScreen(cs);
        if (s != null) { centre(s, at); p.card.setPivotX(Math.max(0, Math.min(p.card.getWidth(), at[0] - cs[0]))); } else p.card.setPivotX(onRight ? p.card.getWidth() : 0);
        p.card.setPivotY(0);
        p.card.setScaleX(.2f); p.card.setScaleY(.2f); p.card.setTranslationY(-dp(c, 12));
        p.card.animate().scaleX(1f).scaleY(1f).alpha(1f).translationY(0).setStartDelay(90).setDuration(360).setInterpolator(easeOut())
                .setListener(new AnimatorListenerAdapter() { @Override public void onAnimationEnd(Animator a) { p.card.animate().setListener(null); busy = false; } }).start();
    }

    private static View selView(Panel p) {
        if (HOME.equals(sel)) return p.logo;
        Head h = sel == null ? null : heads.get(sel);
        return h == null ? null : h.rowView;
    }

    /** Folds the floating window away: the chat shrinks into its bubble and the row flies back into one pile. */
    static void collapse(Context ctx) { final Context c = ctx.getApplicationContext(); MAIN.post(() -> fold(c)); }

    private static void fold(Context c) {
        if (!expanded || panel == null || busy) return;
        busy = true;
        final Panel p = panel;
        final String was = sel;
        if (was != null && !was.isEmpty() && heads.containsKey(was)) toTop(was);   // the open chat ends on top of the pile
        layoutPile(c, false);
        Engine.js("window.hamsaBubbleClose && hamsaBubbleClose()");
        int[] at = new int[2];
        View s = selView(p);
        int[] cs = new int[2]; p.card.getLocationOnScreen(cs);
        if (s != null) { centre(s, at); p.card.setPivotX(Math.max(0, Math.min(p.card.getWidth(), at[0] - cs[0]))); p.card.setPivotY(0); }
        p.card.animate().cancel();
        p.card.animate().scaleX(.2f).scaleY(.2f).alpha(0f).translationY(-dp(c, 12)).setStartDelay(0).setDuration(240).setInterpolator(easeIn()).start();
        p.full.animate().alpha(0f).setStartDelay(0).setDuration(120).start();
        // the row gathers back into the pile, the open one last (it lands on top)
        View last = s;
        int i = 0;
        for (int k = 0; k < p.row.getChildCount(); k++) {
            View v = p.row.getChildAt(k);
            if (v == last) continue;
            centre(v, at);
            v.animate().cancel();
            v.animate().translationX(v.getTranslationX() + pileCentre[0] - at[0]).translationY(v.getTranslationY() + pileCentre[1] - at[1]).scaleX(.9f).scaleY(.9f)
                    .alpha(v == p.logo ? 0f : 1f).setStartDelay(40 + i * 24L).setDuration(300).setInterpolator(easeIn()).withLayer().start();
            i++;
        }
        long end = 40 + i * 24L + 300;
        if (last != null) {
            centre(last, at);
            last.animate().cancel();
            last.animate().translationX(last.getTranslationX() + pileCentre[0] - at[0]).translationY(last.getTranslationY() + pileCentre[1] - at[1]).scaleX(1f).scaleY(1f).alpha(last == p.logo ? 0f : 1f)
                    .setStartDelay(60).setDuration(Math.max(300, end - 60)).setInterpolator(easeIn()).withLayer().start();
        }
        p.dim.animate().alpha(0f).setStartDelay(Math.max(0, end - 260)).setDuration(260).setInterpolator(easeOut()).withLayer().start();
        // the pile shows again exactly as the row lands on it, then the window goes
        if (pile != null) { pile.setAlpha(0f); pile.animate().alpha(1f).setStartDelay(Math.max(0, end - 70)).setDuration(70).start(); }
        MAIN.postDelayed(() -> { busy = false; close(c, true); }, end + 10);
    }

    /** The app screen opens: the window steps aside at once (the screen takes the page itself). */
    static void closeForApp() {
        if (Looper.myLooper() != Looper.getMainLooper() || !expanded || panel == null) return;
        Context c = panel.root.getContext().getApplicationContext();
        busy = false;
        close(c, false);
    }

    private static void close(Context c, boolean giveBack) {
        if (!expanded || panel == null) return;
        expanded = false;
        Engine.uiVisible = false;
        Engine.js("window.hamsaBubbleClose && hamsaBubbleClose()");
        WebView web = Engine.web;
        if (web != null && web.getParent() == panel.card) panel.card.removeView(web);
        WindowManager wm = wm(c);
        try { if (wm != null) wm.removeView(panel.root); } catch (Exception ignored) { }
        for (Head h : heads.values()) { h.rowView = null; h.rowPic = null; h.rowBadge = null; }
        panel = null; sel = null;
        if (pile != null) { pile.animate().cancel(); pile.setAlpha(1f); }
        layoutPile(c, false);
        if (heads.isEmpty()) removePile(c);
        if (giveBack && Engine.ui != null && !Engine.ui.isDestroyed() && Engine.web != null && Engine.web.getParent() == null) Engine.ui.show(Engine.web);
    }

    /** Opens the full app on the chat that shows (or the list). */
    private static void openApp(Context c) {
        String tag = sel;
        busy = false;
        close(c, false);
        Intent i = new Intent(c, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (tag != null && !tag.isEmpty()) i.putExtra(Notify.EXTRA_OPEN, tag).putExtra(Notify.EXTRA_TOK, Notify.token(c));
        try { c.startActivity(i); } catch (Exception ignored) { }
        clear(c, null);
    }

    private static void remove(Context c, String tag) {
        Head h = heads.remove(tag); if (h == null) return;
        if (pile != null) pile.removeView(h.view);
        if (h.rowView != null && panel != null) panel.row.removeView(h.rowView);
    }

    /** The pile was dropped on the ×: it shrinks away; the next bubble appears at the top again. */
    private static void dropAll(Context c) {
        if (pile == null) return;
        final View pv = pile;
        busy = true;
        pv.animate().scaleX(0f).scaleY(0f).alpha(0f).setStartDelay(0).setDuration(200).setInterpolator(easeIn()).withLayer().withEndAction(() -> {
            List<String> all = new ArrayList<>(heads.keySet());
            for (String t : all) remove(c, t);
            removePile(c); busy = false;
        }).start();
    }

    /** Puts away one bubble (a tag) or all of them (null / empty). */
    static void clear(Context ctx, String tag) {
        final Context c = ctx.getApplicationContext();
        MAIN.post(() -> {
            if (tag == null || tag.isEmpty()) {
                if (expanded) { busy = false; close(c, true); }
                List<String> all = new ArrayList<>(heads.keySet());
                for (String t : all) remove(c, t);
                removePile(c);
                WindowManager wm = wm(c);
                if (wm != null) hideCloser(wm);
            } else if (!(expanded && tag.equals(sel))) {
                remove(c, tag);
                if (!expanded) { if (heads.isEmpty()) removePile(c); else layoutPile(c, true); }
            }
        });
    }
}
