package com.stradaos.launcher;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.media.session.MediaSession;
import android.os.Bundle;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;

/**
 * CR-V (Android 5+): what's playing on the PHONE through X-Car / Android Auto, read from the projection app's notification.
 *
 * 1) If the notification carries a media session token, MediaWatcher attaches to that session (song, cover, progress
 *    and controls of the same Spotify DJ session that plays on the phone), even when Android doesn't list it as active.
 * 2) If it only has text, StradaOS shows its title / text / picture (placeholder art if none) and the card buttons press
 *    the notification's own buttons. Nothing starts a second Spotify session.
 */
final class PhoneNotif {
    private PhoneNotif() { }

    interface Listener { void onPhoneTrack(NowPlaying.Track t); }
    static volatile Listener listener;

    static volatile String pkg, title, text;
    static volatile Bitmap art;
    static volatile MediaSession.Token token;
    static volatile Notification.Action[] actions;
    static volatile long at;
    static volatile int seen;

    /** X-Car, Open Headunit, ZLink… (the phone plays through them). */
    static boolean isPhoneApp(Context c, String p) {
        if (p == null) return false;
        if (Projection.isProjection(p)) return true;
        try {
            PackageManager pm = c.getPackageManager();
            return Projection.isXcar(p, String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(p, 0))));
        } catch (Throwable e) { return false; }
    }

    private static boolean mediaLike(Notification n) {
        Bundle x = n.extras;
        if (x == null) return false;
        if (x.containsKey(Notification.EXTRA_MEDIA_SESSION)) return true;
        String tpl = x.getString("android.template");
        return tpl != null && tpl.contains("MediaStyle");
    }

    private static String str(Bundle x, String k) {
        CharSequence cs = x.getCharSequence(k);
        if (cs == null) return null;
        String s = cs.toString().trim();
        return s.length() == 0 ? null : s;
    }

    private static Bitmap bitmap(Context c, Notification n) {
        Bundle x = n.extras;
        try {
            Object o = x.get(Notification.EXTRA_LARGE_ICON_BIG);
            if (o == null) o = x.get(Notification.EXTRA_LARGE_ICON);
            if (o == null) o = x.get("android.picture");
            if (o instanceof Bitmap) return (Bitmap) o;
            if (android.os.Build.VERSION.SDK_INT >= 23 && o instanceof android.graphics.drawable.Icon) {
                Drawable d = ((android.graphics.drawable.Icon) o).loadDrawable(c);
                if (d instanceof BitmapDrawable) return ((BitmapDrawable) d).getBitmap();
                if (d != null && d.getIntrinsicWidth() > 0) {
                    Bitmap b = Bitmap.createBitmap(d.getIntrinsicWidth(), d.getIntrinsicHeight(), Bitmap.Config.ARGB_8888);
                    d.setBounds(0, 0, b.getWidth(), b.getHeight());
                    d.draw(new Canvas(b));
                    return b;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /** From MediaListener: a notification of a phone/projection app was posted or updated. */
    static void posted(Context c, StatusBarNotification sbn) {
        String p = sbn.getPackageName();
        if (!isPhoneApp(c, p)) return;
        Notification n = sbn.getNotification();
        if (n == null || !mediaLike(n)) return;
        Bundle x = n.extras;
        MediaSession.Token tk = null;
        try {
            Object o = x.get(Notification.EXTRA_MEDIA_SESSION);
            if (o instanceof MediaSession.Token) tk = (MediaSession.Token) o;
        } catch (Throwable ignored) { }
        pkg = p;
        title = str(x, Notification.EXTRA_TITLE);
        text = str(x, Notification.EXTRA_TEXT);
        if (text == null) text = str(x, Notification.EXTRA_SUB_TEXT);
        art = bitmap(c, n);
        actions = n.actions;
        at = SystemClock.elapsedRealtime();
        seen++;
        MediaSession.Token old = token;
        token = tk;
        if (tk != null) {
            // the session path gives everything: let MediaWatcher pick it up
            if (old == null || !old.equals(tk)) MediaWatcher.kick(c);
            return;
        }
        // CR-V: the app's own name («X-Car», «Android Auto», «Connected») isn't a song: ignore it (phone audio interrupted)
        String lab = label(c, p);
        if (title != null && (title.equalsIgnoreCase(lab) || title.equalsIgnoreCase("Android Auto") || title.toLowerCase(java.util.Locale.US).startsWith("connected"))) return;
        Listener l = listener;
        if (l == null || (title == null && text == null)) return;
        NowPlaying.Track t = new NowPlaying.Track();
        t.origin = "xn";
        t.pkg = p;
        t.source = label(c, p);
        t.title = title;
        t.artist = text != null ? text : "";
        t.art = art;           // null = placeholder art
        t.artSet = true;
        l.onPhoneTrack(t);
    }

    /** From MediaListener: that notification is gone. */
    static void removed(Context c, String p) {
        if (p == null || !p.equals(pkg)) return;
        boolean hadToken = token != null;
        pkg = null; title = null; text = null; art = null; token = null; actions = null;
        if (hadToken) { MediaWatcher.kick(c); return; }
        Listener l = listener;
        if (l == null) return;
        NowPlaying.Track t = new NowPlaying.Track();
        t.origin = "xn";
        t.clear = true;
        t.artSet = true;
        l.onPhoneTrack(t);
    }

    static String label(Context c, String p) {
        try {
            PackageManager pm = c.getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(p, 0)));
        } catch (Throwable e) { return p; }
    }

    /**
     * Card buttons on a text-only notification: press the notification's own button. 1 next, -1 previous, 0 play/pause.
     * Matched by the button's name; if the names don't say, the usual order of media buttons (⏮ ⏯ ⏭).
     */
    static boolean press(int which) {
        Notification.Action[] a = actions;
        if (a == null || a.length == 0) return false;
        int idx = -1;
        for (int i = 0; i < a.length; i++) {
            String t = a[i].title == null ? "" : a[i].title.toString().toLowerCase(java.util.Locale.US);
            boolean next = t.contains("next") || t.contains("skip") || t.contains("siguiente") || t.contains("forward");
            boolean prev = t.contains("prev") || t.contains("back") || t.contains("anterior") || t.contains("rewind");
            boolean pp = t.contains("pause") || t.contains("play") || t.contains("pausa") || t.contains("reproducir");
            if ((which == 1 && next) || (which == -1 && prev) || (which == 0 && pp)) { idx = i; break; }
        }
        if (idx < 0) {
            if (a.length >= 3) idx = which == -1 ? 0 : which == 0 ? 1 : 2;
            else if (a.length == 2) idx = which == 1 ? 1 : which == 0 ? 0 : -1;
            else idx = which == 0 ? 0 : -1;
        }
        if (idx < 0 || idx >= a.length || a[idx].actionIntent == null) return false;
        try { a[idx].actionIntent.send(); return true; } catch (PendingIntent.CanceledException e) { return false; }
    }

    /** For «Check music sources». */
    static String describe() {
        if (seen == 0 || pkg == null) return null;
        int na = actions == null ? 0 : actions.length;
        return pkg + ": " + (token != null ? "session token: YES" : "session token: no")
            + " · title: " + (title != null ? "«" + title + "» — " + text : "no")
            + " · picture: " + (art != null ? "yes" : "no") + " · buttons: " + na
            + " · " + ((SystemClock.elapsedRealtime() - at) / 1000) + " s ago";
    }
}
