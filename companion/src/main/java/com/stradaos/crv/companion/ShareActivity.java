package com.stradaos.crv.companion;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Google Maps → Share → «StradaOS Companion»: sends that place to the stereo, which opens a preview with «Go».
 * Google Maps shares text like «Name\nAddress\nhttps://maps.app.goo.gl/…». The short link is followed here (on the
 * phone's own data) to get the exact coordinates. No Google account sync involved.
 */
public class ShareActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Intent i = getIntent();
        final String text = i != null ? i.getStringExtra(Intent.EXTRA_TEXT) : null;
        final String subject = i != null ? i.getStringExtra(Intent.EXTRA_SUBJECT) : null;
        final Uri data = i != null ? i.getData() : null;
        if (text == null && data == null) { finish(); return; }
        final Relay r = Relay.get(this);
        // emulator tests (debug builds only): «--es crv_share_mode stereo» picks where the share goes, like the menu does
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0 && i != null && i.hasExtra("crv_share_mode"))
            r.prefs.edit().putString("share_mode", i.getStringExtra("crv_share_mode")).commit();
        final Handler ui = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() { public void run() {
            final Place p = parse(text != null ? text : data.toString(), subject);
            ui.post(new Runnable() { public void run() {
                if (p == null) {
                    Toast.makeText(getApplicationContext(), "Couldn't read a place from that share", Toast.LENGTH_LONG).show();
                } else if (!"stereo".equals(r.prefs.getString("share_mode", "gmaps"))) {
                    // default: navigate right here on the phone (Android Auto shows it; mobile data, no hotspot);
                    // the stereo only gets a note, and the next-turn banner arrives on its own
                    String mode = r.prefs.getString("share_mode", "gmaps");
                    boolean ok = navigateHere(mode, p);
                    r.sendPlaceNote(p.name, p.address, p.lat, p.lon);
                    r.logLine("shared place: " + p.name + " → " + (ok ? "route started on the phone (" + mode + ")" : "couldn't open " + mode));
                    if (!ok) Toast.makeText(getApplicationContext(), "Couldn't open " + ("waze".equals(mode) ? "Waze" : "Google Maps"), Toast.LENGTH_LONG).show();
                } else {
                    boolean sent = r.sendPlace(p.name, p.address, p.lat, p.lon);
                    r.logLine("shared place: " + p.name + " · " + p.address + " · " + (Double.isNaN(p.lat) ? "no coordinates" : p.lat + "," + p.lon)
                        + (sent ? " → sent to the stereo" : " → stereo not connected, will send when it connects"));
                    Toast.makeText(getApplicationContext(), sent ? "Sent to the stereo: " + p.name
                        : "Stereo not connected yet. It'll be sent when it connects.", Toast.LENGTH_LONG).show();
                }
                finish();
            }});
        }}, "share").start();
    }

    static final class Place { String name, address; double lat = Double.NaN, lon = Double.NaN; }

    /** Start navigation on this phone in Google Maps or Waze (we're in the foreground, so Android allows it). */
    private boolean navigateHere(String mode, Place p) {
        boolean coords = !Double.isNaN(p.lat) && !Double.isNaN(p.lon);
        String q = coords ? p.lat + "," + p.lon : (p.address != null ? p.address : p.name);
        String enc = Uri.encode(q);
        String url = "waze".equals(mode)
            ? (coords ? "https://waze.com/ul?ll=" + enc + "&navigate=yes" : "https://waze.com/ul?q=" + enc + "&navigate=yes")
            : "google.navigation:q=" + enc;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .setPackage("waze".equals(mode) ? Relay.WAZE : Relay.GMAPS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (Throwable e) { return false; }
    }

    private static final Pattern URL_RE = Pattern.compile("https?://\\S+");
    private static final Pattern PLACE_RE = Pattern.compile("!3d(-?\\d+\\.\\d+)!4d(-?\\d+\\.\\d+)");
    private static final Pattern AT_RE = Pattern.compile("@(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)");
    private static final Pattern Q_RE = Pattern.compile("[?&](?:q|query|ll|daddr|destination)=(-?\\d+\\.\\d+),\\s*(-?\\d+\\.\\d+)");
    private static final Pattern GEO_RE = Pattern.compile("geo:(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)");
    private static final Pattern PLACE_NAME_RE = Pattern.compile("/maps/place/([^/@?]+)");

    static Place parse(String text, String subject) {
        Place p = new Place();
        String url = null;
        Matcher m = URL_RE.matcher(text);
        if (m.find()) url = m.group();
        String rest = (url != null ? text.replace(url, "") : text).trim();
        String[] lines = rest.split("\\r?\\n");
        java.util.List<String> parts = new java.util.ArrayList<String>();
        for (String l : lines) { l = l.trim(); if (l.length() > 0) parts.add(l); }
        if (parts.size() >= 2) { p.name = parts.get(0); p.address = parts.get(1); }
        else if (parts.size() == 1) {
            String one = parts.get(0);
            int c = one.indexOf(',');
            // «Name, 219 S Washington St, Easton…» → name + address; a bare address stays the address
            if (c > 0 && !Character.isDigit(one.charAt(0))) { p.name = one.substring(0, c).trim(); p.address = one.substring(c + 1).trim(); }
            else p.address = one;
        }
        if (subject != null && subject.trim().length() > 0 && p.name == null) p.name = subject.trim();
        String full = url != null ? resolve(url) : text;
        coords(p, full);
        if (Double.isNaN(p.lat)) coords(p, text);
        if (p.name == null && full != null) {
            Matcher n = PLACE_NAME_RE.matcher(full);
            if (n.find()) try { p.name = URLDecoder.decode(n.group(1).replace('+', ' '), "UTF-8"); } catch (Throwable ignored) { }
        }
        if (p.name == null) p.name = p.address;
        if (p.name == null && Double.isNaN(p.lat)) return null;
        return p;
    }

    private static void coords(Place p, String s) {
        if (s == null || !Double.isNaN(p.lat)) return;
        for (Pattern re : new Pattern[]{PLACE_RE, Q_RE, GEO_RE, AT_RE}) {   // exact place first, map view last
            Matcher m = re.matcher(s);
            if (m.find()) {
                try { p.lat = Double.parseDouble(m.group(1)); p.lon = Double.parseDouble(m.group(2)); return; }
                catch (Throwable ignored) { }
            }
        }
    }

    /** Follows a short link (maps.app.goo.gl, goo.gl/maps) to the full Google Maps address, without opening it. */
    static String resolve(String url) {
        String cur = url;
        for (int hop = 0; hop < 6; hop++) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(6000);
                c.setReadTimeout(6000);
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)");
                int code = c.getResponseCode();
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (code >= 300 && code < 400 && loc != null) { cur = new URL(new URL(cur), loc).toString(); continue; }
                return cur;
            } catch (Throwable e) { return cur; }
        }
        return cur;
    }
}
