package com.stradaos.crv.companion;

import android.Manifest;
import android.app.Notification;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.util.Base64;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Reads what the phone is doing (Spotify's media session, the Google Maps / Waze navigation notification) and sends it to
 * StradaOS on the stereo, over Bluetooth (RFCOMM to the paired stereo) and/or Wi-Fi (only if the phone and the stereo share
 * a Wi-Fi network). The card buttons on the stereo come back here and go to that same Spotify session: no second session.
 */
final class Relay {
    static final UUID RFCOMM_UUID = UUID.fromString("6f0b4c2a-6a5e-4d8b-9a1e-5c7d2b8e4f31");
    static final int TCP_PORT = 47811, UDP_PORT = 47812;
    static final String SPOTIFY = "com.spotify.music", GMAPS = "com.google.android.apps.maps", WAZE = "com.waze";

    private static Relay inst;
    static synchronized Relay get(Context c) {
        if (inst == null) inst = new Relay(c.getApplicationContext());
        return inst;
    }

    final Context ctx;
    final SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean running;

    // ── status for the screen and the report ──
    volatile String btStatus = "not started", wifiStatus = "not started", mediaStatus = "—", navStatus = "—", lastErr;
    private final StringBuilder log = new StringBuilder();
    volatile int sentMedia, sentNav, cmds;

    private Relay(Context c) {
        ctx = c;
        prefs = c.getSharedPreferences("relay", 0);
    }

    synchronized void logLine(String s) {
        String l = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + " " + s;
        log.insert(0, l + "\n");
        if (log.length() > 6000) log.setLength(6000);
    }
    synchronized String logText() { return log.toString(); }

    boolean isRunning() { return running; }

    // ───────────────────────── links ─────────────────────────

    private final class Link {
        final String via;
        final OutputStream out;
        final Closeable sock;
        volatile boolean dead;
        Link(String via, OutputStream out, Closeable sock) { this.via = via; this.out = out; this.sock = sock; }
        synchronized boolean send(String line) {
            if (dead) return false;
            try { out.write((line + "\n").getBytes("UTF-8")); out.flush(); return true; }
            catch (Throwable e) { close(); return false; }
        }
        void close() { dead = true; try { sock.close(); } catch (Throwable ignored) { } }
    }

    private volatile Link bt, wifi;

    String via() {
        String a = bt != null && !bt.dead ? "Bluetooth" : null, b = wifi != null && !wifi.dead ? "Wi-Fi" : null;
        return a != null && b != null ? a + " + " + b : a != null ? a : b;
    }

    /** Network writes never on the main thread (Android forbids it): one background queue, in order. */
    private final java.util.concurrent.ExecutorService out = java.util.concurrent.Executors.newSingleThreadExecutor();

    private void sendAll(final String line) {
        final Link a = bt, b = wifi;
        if (a == null && b == null) return;
        out.execute(new Runnable() { public void run() {
            if (a != null) a.send(line);
            if (b != null) b.send(line);
        }});
    }

    synchronized void start() {
        if (running) return;
        running = true;
        logLine("relay started");
        listenerReady();
        ui.post(new Runnable() { public void run() { startGps(); } });
        Thread t = new Thread(new Runnable() { public void run() { loop(); } }, "relay");
        t.setDaemon(true);
        t.start();
    }

    synchronized void stop() {
        running = false;
        ui.post(new Runnable() { public void run() { stopGps(); } });
        if (bt != null) bt.close();
        if (wifi != null) wifi.close();
        bt = wifi = null;
        btStatus = wifiStatus = "stopped";
        logLine("relay stopped");
    }

    private static void nap(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) { } }

    // ── automatic reconnection: back off while the stereo isn't there (car off, StradaOS still starting), retry at once
    //    when something changes (the stereo's Bluetooth connects, Wi-Fi changes, «Reconnect now») ──
    private final Object wake = new Object();
    private long nextBt, nextWifi, btWait = 5000, wifiWait = 5000;
    private static final long MIN_WAIT = 5000, MAX_WAIT = 120000;
    volatile boolean stereoAcl;   // the saved stereo is connected over Bluetooth right now (from the system's broadcasts)

    /** Retry now (stereo's Bluetooth just connected, Wi-Fi changed, or the user pressed «Reconnect now»). */
    void kick(String why) {
        synchronized (wake) {
            nextBt = nextWifi = 0;
            btWait = wifiWait = MIN_WAIT;
            wake.notifyAll();
        }
        logLine("reconnect: " + why);
    }

    /** «Reconnect now»: drop the current links and connect again (resends song, cover and next turn). */
    void reconnect() {
        Link a = bt, b = wifi;
        if (a != null) a.close();
        if (b != null) b.close();
        kick("manual");
    }

    private void loop() {
        long lastBeat = 0;
        while (running) {
            long now = SystemClock.elapsedRealtime();
            if ((bt == null || bt.dead) && now >= nextBt) {
                bt = null;
                tryBluetooth();
                synchronized (wake) {
                    if (bt != null) btWait = MIN_WAIT;
                    else {
                        // stereo's Bluetooth is connected but StradaOS didn't answer yet (still starting): retry soon;
                        // car off / out of range: back off up to 2 min (no hammering, little battery)
                        btWait = stereoAcl ? Math.min(btWait * 2, 20000) : Math.min(btWait * 2, MAX_WAIT);
                        nextBt = SystemClock.elapsedRealtime() + btWait;
                    }
                }
            }
            if ((wifi == null || wifi.dead) && now >= nextWifi) {
                wifi = null;
                tryWifi();
                synchronized (wake) {
                    if (wifi != null) wifiWait = MIN_WAIT;
                    else { wifiWait = Math.min(wifiWait * 2, MAX_WAIT); nextWifi = SystemClock.elapsedRealtime() + wifiWait; }
                }
            }
            now = SystemClock.elapsedRealtime();
            if (now - lastBeat > 5000 && (bt != null || wifi != null)) {
                lastBeat = now;
                ui.post(new Runnable() { public void run() { sendMedia(false); } });
            }
            long sleep = bt != null || wifi != null ? 2000 : Math.max(1000, Math.min(nextBt, nextWifi) - now);
            synchronized (wake) { try { wake.wait(Math.min(sleep, 15000)); } catch (InterruptedException ignored) { } }
        }
    }

    private void onLinkUp(final Link l) {
        logLine("connected to the stereo via " + l.via + " — resending song, cover and next turn");
        l.send("{\"t\":\"hello\",\"v\":1,\"device\":" + JSONObject.quote(Build.MANUFACTURER + " " + Build.MODEL) + "}");
        ui.post(new Runnable() { public void run() {
            lastArtKey = null; sendMedia(true); resendNav();
            String pp = pendingPlace;
            if (pp != null) { pendingPlace = null; sendAll(pp); logLine("sent the place you shared earlier"); }
        }});
    }

    private void reader(final Link l, final InputStream in) {
        Thread t = new Thread(new Runnable() { public void run() {
            try {
                BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
                String line;
                while ((line = r.readLine()) != null) {
                    try {
                        JSONObject o = new JSONObject(line);
                        if ("cmd".equals(o.optString("t"))) {
                            final String c = o.optString("c");
                            ui.post(new Runnable() { public void run() { command(c); } });
                        } else if ("navto".equals(o.optString("t"))) {
                            final String app = o.optString("app"), q = o.optString("q"), label = o.optString("label");
                            ui.post(new Runnable() { public void run() { navTo(app, q, label); } });
                        }
                    } catch (Throwable ignored) { }
                }
            } catch (Throwable ignored) { }
            l.close();
            logLine("lost the stereo (" + l.via + ")");
            if (l == bt) btStatus = "disconnected, retrying"; else wifiStatus = "disconnected, retrying";
            // brief drop: try again right away (then back off if the stereo is really gone)
            synchronized (wake) { if (l == bt) { nextBt = 0; btWait = MIN_WAIT; } else { nextWifi = 0; wifiWait = MIN_WAIT; } wake.notifyAll(); }
        }}, "relay-read");
        t.setDaemon(true);
        t.start();
    }

    // ── Bluetooth: connect to the paired stereo's StradaOS (RFCOMM) ──
    private void tryBluetooth() {
        String addr = prefs.getString("bt_addr", null);
        if (addr == null) { btStatus = "pick your stereo first"; return; }
        if (Build.VERSION.SDK_INT >= 31 && ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            btStatus = "Bluetooth permission missing"; return;
        }
        try {
            BluetoothAdapter a = ((BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE)).getAdapter();
            if (a == null || !a.isEnabled()) { btStatus = "Bluetooth is off"; return; }
            BluetoothDevice d = a.getRemoteDevice(addr);
            btStatus = "connecting to " + safeName(d) + "…";
            BluetoothSocket s = d.createInsecureRfcommSocketToServiceRecord(RFCOMM_UUID);
            s.connect();
            Link l = new Link("Bluetooth", s.getOutputStream(), s);
            bt = l;
            btStatus = "connected to " + safeName(d);
            reader(l, s.getInputStream());
            onLinkUp(l);
        } catch (Throwable e) {
            btStatus = "can't reach StradaOS over Bluetooth (" + e.getMessage() + "), next try in " + (btWait * 2 / 1000) + " s";
        }
    }

    private String safeName(BluetoothDevice d) {
        try { String n = d.getName(); return n != null ? n : d.getAddress(); } catch (Throwable e) { return "stereo"; }
    }

    // ── Wi-Fi: find StradaOS on the Wi-Fi network the phone is on (if any), even while mobile data is the internet ──
    private void tryWifi() {
        // emulator tests only: phone and stereo app on the same test device. Set only with «run-as» on the test build
        // (relay prefs «test_host»); a normal install never has it.
        String th = prefs.getString("test_host", "");
        if (th.length() > 0) {
            try {
                Socket s = new Socket();
                s.connect(new InetSocketAddress(th, TCP_PORT), 3000);
                s.setTcpNoDelay(true);
                Link l = new Link("Wi-Fi", s.getOutputStream(), s);
                wifi = l;
                wifiStatus = "connected to " + th + " (test)";
                reader(l, s.getInputStream());
                onLinkUp(l);
            } catch (Throwable e) { wifiStatus = "test host " + th + ": " + e.getMessage(); }
            return;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network wn = null;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) { wn = n; break; }
            }
            if (wn == null) { wifiStatus = "phone is not on any Wi-Fi network"; return; }
            InetAddress gw = null;
            LinkProperties lp = cm.getLinkProperties(wn);
            if (lp != null) for (RouteInfo r : lp.getRoutes()) if (r.isDefaultRoute() && r.getGateway() != null) { gw = r.getGateway(); break; }
            InetAddress found = null;
            int port = TCP_PORT;
            DatagramSocket ds = new DatagramSocket();
            try {
                wn.bindSocket(ds);
                ds.setBroadcast(true);
                ds.setSoTimeout(1500);
                byte[] q = "STRADAOS-CRV?".getBytes("UTF-8");
                ds.send(new DatagramPacket(q, q.length, InetAddress.getByName("255.255.255.255"), UDP_PORT));
                if (gw != null) ds.send(new DatagramPacket(q, q.length, gw, UDP_PORT));
                byte[] buf = new byte[128];
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                ds.receive(p);
                String r = new String(p.getData(), 0, p.getLength(), "UTF-8");
                if (r.startsWith("STRADAOS-CRV!")) {
                    found = p.getAddress();
                    String[] parts = r.split("\n");
                    if (parts.length > 1) try { port = Integer.parseInt(parts[1].trim()); } catch (Throwable ignored) { }
                }
            } catch (Throwable ignored) {
            } finally { ds.close(); }
            if (found == null) found = gw;   // the stereo is often the Wi-Fi's gateway (wireless Android Auto)
            if (found == null) { wifiStatus = "on Wi-Fi, but StradaOS didn't answer"; return; }
            Socket s = wn.getSocketFactory().createSocket();
            try {
                s.connect(new InetSocketAddress(found, port), 3000);
            } catch (Throwable e) {
                try { s.close(); } catch (Throwable ignored) { }
                wifiStatus = "on Wi-Fi, StradaOS not reachable at " + found.getHostAddress() + " (" + e.getMessage() + ")";
                return;
            }
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            Link l = new Link("Wi-Fi", s.getOutputStream(), s);
            wifi = l;
            wifiStatus = "connected to " + found.getHostAddress();
            reader(l, s.getInputStream());
            onLinkUp(l);
        } catch (Throwable e) {
            wifiStatus = "Wi-Fi error: " + e.getMessage();
        }
    }

    // ───────────────────────── Spotify (media session) ─────────────────────────

    volatile int artSent;
    private long lastArtAt;
    private volatile String uriArtKey;
    private volatile Bitmap uriArt;
    private volatile String loadingKey;

    /** Cover from a content:// or https:// link (some apps send only that). Sent with its own song when ready. */
    private void loadArt(final String key, final String uri) {
        if (key.equals(loadingKey)) return;
        loadingKey = key;
        new Thread(new Runnable() { public void run() {
            Bitmap b = null;
            try {
                java.io.InputStream in;
                if (uri.startsWith("http")) {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(uri).openConnection();
                    c.setConnectTimeout(6000);
                    c.setReadTimeout(8000);
                    in = c.getInputStream();
                } else in = ctx.getContentResolver().openInputStream(android.net.Uri.parse(uri));
                try { b = android.graphics.BitmapFactory.decodeStream(in); } finally { in.close(); }
            } catch (Throwable e) { logLine("cover link failed: " + e.getMessage()); }
            final Bitmap fb = b;
            ui.post(new Runnable() { public void run() {
                loadingKey = null;
                if (fb == null) return;
                uriArtKey = key;
                uriArt = fb;
                sendMedia(false);   // goes out only if that song is still the one playing (the key includes the title)
            }});
        }}, "cover").start();
    }

    private MediaSessionManager msm;
    private MediaController ctl;
    private String lastArtKey;

    private final MediaSessionManager.OnActiveSessionsChangedListener sessions = new MediaSessionManager.OnActiveSessionsChangedListener() {
        public void onActiveSessionsChanged(List<MediaController> list) { pick(list); }
    };

    private final MediaController.Callback cb = new MediaController.Callback() {
        @Override public void onMetadataChanged(MediaMetadata m) { sendMedia(false); }
        @Override public void onPlaybackStateChanged(PlaybackState s) { sendMedia(false); }
        @Override public void onSessionDestroyed() { listenerReady(); }
    };

    /** Called when notification access is connected or the relay starts. */
    void listenerReady() {
        ui.post(new Runnable() { public void run() {
            try {
                msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
                ComponentName cn = new ComponentName(ctx, PhoneListener.class);
                msm.removeOnActiveSessionsChangedListener(sessions);
                msm.addOnActiveSessionsChangedListener(sessions, cn, ui);
                pick(msm.getActiveSessions(cn));
            } catch (Throwable e) {
                mediaStatus = "no notification access yet";
            }
        }});
    }

    private static boolean playing(MediaController m) {
        try {
            PlaybackState s = m.getPlaybackState();
            return s != null && (s.getState() == PlaybackState.STATE_PLAYING || s.getState() == PlaybackState.STATE_BUFFERING);
        } catch (Throwable e) { return false; }
    }

    // ── brief interruptions (Camera, the mic, leaving Spotify): hold the last song instead of «nothing playing» ──
    private static final long HOLD_MS = 60000;
    private long holdUntil;
    private String heldTitle, heldArtist, heldSource, heldArtB64;
    private long heldDur = -1, heldPos = -1;
    private final Runnable holdEnd = new Runnable() { public void run() {
        if (ctl == null && SystemClock.elapsedRealtime() >= holdUntil) { heldTitle = null; logLine("Spotify still gone after 60 s: card cleared"); sendMedia(true); }
    }};

    /** Spotify's session first (the one Android Auto plays); otherwise whatever is playing. */
    private void pick(List<MediaController> list) {
        MediaController best = null;
        if (list != null) {
            for (MediaController m : list) if (SPOTIFY.equals(m.getPackageName())) { best = m; break; }
            // Spotify's session just vanished (another app took the audio): keep its song for a while, don't jump to
            // whatever else is playing (a video, the camera…)
            boolean holding = best == null && heldTitle != null && SystemClock.elapsedRealtime() < holdUntil;
            if (best == null && !holding) for (MediaController m : list) if (playing(m)) { best = m; break; }
        }
        if (best == null && ctl != null && SPOTIFY.equals(ctl.getPackageName()) && heldTitle != null) {
            holdUntil = SystemClock.elapsedRealtime() + HOLD_MS;
            ui.removeCallbacks(holdEnd);
            ui.postDelayed(holdEnd, HOLD_MS + 500);
            logLine("Spotify's session disappeared (another app took the audio?): holding «" + heldTitle + "» for 60 s");
        }
        if (ctl != null && best != null && ctl.getSessionToken().equals(best.getSessionToken())) { sendMedia(false); return; }
        if (ctl != null) try { ctl.unregisterCallback(cb); } catch (Throwable ignored) { }
        ctl = best;
        lastArtKey = null;
        if (ctl != null) ctl.registerCallback(cb, ui);
        sendMedia(true);
    }

    private void sendMedia(boolean force) {
        try {
            JSONObject o = new JSONObject();
            o.put("t", "media");
            MediaController c = ctl;
            long now0 = SystemClock.elapsedRealtime();
            if (c == null && heldTitle != null && now0 < holdUntil) {
                // holding the last Spotify song through an interruption: shown as paused, same cover
                o.put("source", heldSource).put("title", heldTitle).put("artist", heldArtist).put("playing", false);
                if (heldDur > 0) o.put("dur", heldDur);
                if (heldPos >= 0) o.put("pos", heldPos);
                if (force || now0 - lastArtAt > 30000) { o.put("art", heldArtB64 != null ? heldArtB64 : ""); lastArtAt = now0; }
                mediaStatus = "holding «" + heldTitle + "» (Spotify interrupted)";
            } else if (c == null) {
                o.put("clear", true);
                mediaStatus = "no music session on the phone";
            } else {
                o.put("source", label(c.getPackageName()));
                MediaMetadata m = c.getMetadata();
                String title = null, artist = null;
                Bitmap art = null;
                if (m != null) {
                    title = m.getString(MediaMetadata.METADATA_KEY_TITLE);
                    if (title == null) title = m.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
                    artist = m.getString(MediaMetadata.METADATA_KEY_ARTIST);
                    if (artist == null) artist = m.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
                    o.put("album", m.getString(MediaMetadata.METADATA_KEY_ALBUM));
                    long d = m.getLong(MediaMetadata.METADATA_KEY_DURATION);
                    if (d > 0) o.put("dur", d);
                    art = m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                    if (art == null) art = m.getBitmap(MediaMetadata.METADATA_KEY_ART);
                    if (art == null) art = m.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                    // only a link to the cover (no picture yet): load it in the background, then send it
                    if (art == null) {
                        String uri = m.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI);
                        if (uri == null) uri = m.getString(MediaMetadata.METADATA_KEY_ART_URI);
                        if (uri == null) uri = m.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI);
                        String k = title + "|" + artist;
                        if (uri != null && k.equals(uriArtKey) && uriArt != null) art = uriArt;
                        else if (uri != null) loadArt(k, uri);
                    }
                }
                o.put("title", title);
                o.put("artist", artist);
                PlaybackState st = c.getPlaybackState();
                boolean pl = false;
                if (st != null) {
                    pl = st.getState() == PlaybackState.STATE_PLAYING || st.getState() == PlaybackState.STATE_BUFFERING;
                    long pos = st.getPosition();
                    if (pos >= 0 && pl && st.getLastPositionUpdateTime() > 0)
                        pos += (long) ((SystemClock.elapsedRealtime() - st.getLastPositionUpdateTime()) * st.getPlaybackSpeed());
                    if (pos >= 0) o.put("pos", pos);
                }
                o.put("playing", pl);
                // The cover is sent whenever the PICTURE changes for this song, not only when the title changes: Spotify
                // usually sends the title first and the artwork a moment later (that late artwork used to be dropped
                // until the relay restarted). The picture always travels in the same message as its title, so a late
                // cover can't land on the wrong song.
                String key = title + "|" + artist + "|" + (art == null ? "none" : artSig(art));
                boolean sameSong = (title + "|" + artist).equals(heldTitle + "|" + heldArtist);
                if (art == null && sameSong && heldArtB64 != null) {
                    // same song but Spotify stopped sending its picture for a moment: keep the last good one
                    if (force || now0 - lastArtAt > 30000) { o.put("art", heldArtB64); lastArtAt = now0; }
                } else if (!key.equals(lastArtKey) || now0 - lastArtAt > 30000) {
                    // new picture, or 30 s since the last one: send it (a lost cover comes back without restarting)
                    String b64 = art != null ? jpeg(art, 320) : "";
                    o.put("art", b64);
                    lastArtKey = key;
                    lastArtAt = now0;
                    artSent++;
                    if (art != null) heldArtB64 = b64;
                    else if (!sameSong) heldArtB64 = null;
                }
                if (pl || !sameSong) { holdUntil = 0; }
                heldTitle = title;
                heldArtist = artist;
                heldSource = label(c.getPackageName());
                if (m != null && m.getLong(MediaMetadata.METADATA_KEY_DURATION) > 0) heldDur = m.getLong(MediaMetadata.METADATA_KEY_DURATION);
                if (o.has("pos")) heldPos = o.optLong("pos", -1);
                mediaStatus = label(c.getPackageName()) + ": «" + title + "» — " + artist + (pl ? " · playing" : " · paused")
                    + (art != null ? " · has cover" : " · no cover");
            }
            if (bt != null || wifi != null) { sendAll(o.toString()); sentMedia++; }
        } catch (Throwable e) { lastErr = "media: " + e; }
    }

    private void command(String c) {
        cmds++;
        MediaController m = ctl;
        logLine("stereo pressed " + c + (m == null ? " (no session to control)" : ""));
        if (m == null) return;
        MediaController.TransportControls tc = m.getTransportControls();
        if ("next".equals(c)) tc.skipToNext();
        else if ("prev".equals(c)) tc.skipToPrevious();
        else if (playing(m)) tc.pause();
        else tc.play();
    }

    /**
     * The stereo's «Where to?» → start the route here on the phone. Android Auto (X-Car) shows it and the next-turn
     * banner goes back to StradaOS. Android only lets a background app open another app if «Appear on top» is allowed.
     */
    private void navTo(String app, String q, String label) {
        if (q == null || q.length() == 0) return;
        boolean coords = q.matches("-?\\d+(\\.\\d+)?,-?\\d+(\\.\\d+)?");
        String enc = android.net.Uri.encode(q);
        String[] tries = "waze".equals(app)
            ? new String[]{coords ? "https://waze.com/ul?ll=" + enc + "&navigate=yes" : "https://waze.com/ul?q=" + enc + "&navigate=yes"}
            : new String[]{"google.navigation:q=" + enc};
        String pkg = "waze".equals(app) ? WAZE : GMAPS;
        boolean overlay = Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(ctx);
        for (String u : tries) {
            try {
                ctx.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(u))
                    .setPackage(pkg).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
                logLine("stereo asked for a route to " + (label != null && label.length() > 0 ? label : q) + " in " + label(pkg)
                    + (overlay ? "" : " — «Appear on top» is OFF: Android may block it"));
                navStatus = "route requested: " + (label != null && label.length() > 0 ? label : q);
                return;
            } catch (Throwable e) {
                logLine("couldn't open " + label(pkg) + ": " + e.getMessage());
            }
        }
    }

    // ───────────────────────── place shared from Google Maps → stereo preview ─────────────────────────
    private volatile String pendingPlace;

    /** «The route started on the phone»: the stereo just shows a note (nothing to calculate there). */
    void sendPlaceNote(String name, String address, double lat, double lon) {
        try {
            JSONObject o = new JSONObject().put("t", "place").put("handled", "phone").put("name", name).put("address", address);
            if (!Double.isNaN(lat) && !Double.isNaN(lon)) o.put("lat", lat).put("lon", lon);
            sendAll(o.toString());
        } catch (Throwable ignored) { }
    }

    /** Sends now if the stereo is connected; otherwise keeps it and sends it when the stereo connects. */
    boolean sendPlace(String name, String address, double lat, double lon) {
        try {
            JSONObject o = new JSONObject().put("t", "place").put("name", name).put("address", address);
            if (!Double.isNaN(lat) && !Double.isNaN(lon)) o.put("lat", lat).put("lon", lon);
            if (bt == null && wifi == null) { pendingPlace = o.toString(); return false; }
            sendAll(o.toString());
            return true;
        } catch (Throwable e) { lastErr = "place: " + e; return false; }
    }

    // ───────────────────────── phone GPS → stereo (the stereo's own GPS is often weak) ─────────────────────────
    volatile int locSent;
    volatile String gpsStatus = "off";
    private android.location.LocationListener gps;

    void startGps() {
        if (gps != null) return;
        if (ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) { gpsStatus = "location permission missing"; return; }
        try {
            android.location.LocationManager lm = (android.location.LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            gps = new android.location.LocationListener() {
                @Override public void onLocationChanged(android.location.Location l) {
                    if (bt == null && wifi == null) { gpsStatus = "fix ok (not connected)"; return; }
                    try {
                        JSONObject o = new JSONObject().put("t", "loc").put("lat", l.getLatitude()).put("lon", l.getLongitude());
                        if (l.hasAccuracy()) o.put("acc", l.getAccuracy());
                        if (l.hasSpeed()) o.put("spd", l.getSpeed());
                        if (l.hasBearing()) o.put("brg", l.getBearing());
                        sendAll(o.toString());
                        locSent++;
                        gpsStatus = "sending (±" + Math.round(l.getAccuracy()) + " m)";
                    } catch (Throwable ignored) { }
                }
                @Override public void onStatusChanged(String p, int st, Bundle e) { }
                @Override public void onProviderEnabled(String p) { }
                @Override public void onProviderDisabled(String p) { gpsStatus = "phone location is off"; }
            };
            lm.requestLocationUpdates(android.location.LocationManager.GPS_PROVIDER, 1000, 0, gps, Looper.getMainLooper());
            gpsStatus = "waiting for a fix";
        } catch (Throwable e) { gps = null; gpsStatus = "error: " + e.getMessage(); }
    }

    void stopGps() {
        try { if (gps != null) ((android.location.LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE)).removeUpdates(gps); } catch (Throwable ignored) { }
        gps = null;
    }

    // ───────────────────────── Google Maps / Waze (navigation notification) ─────────────────────────

    private String navKey, navApp, navTitle, navText;
    private Bitmap navIcon;

    void onNotif(StatusBarNotification sbn) {
        String p = sbn.getPackageName();
        if (!GMAPS.equals(p) && !WAZE.equals(p)) return;
        Notification n = sbn.getNotification();
        if (n == null) return;
        Bundle x = n.extras;
        String title = cs(x, Notification.EXTRA_TITLE), text = cs(x, Notification.EXTRA_TEXT);
        String big = cs(x, Notification.EXTRA_BIG_TEXT), sub = cs(x, Notification.EXTRA_SUB_TEXT);
        boolean ongoing = (n.flags & Notification.FLAG_ONGOING_EVENT) != 0;
        boolean navCat = "navigation".equals(n.category) || Notification.CATEGORY_NAVIGATION.equals(n.category);
        // what the app actually posts (for the report): this is how we learn what Waze shares
        logLine(label(p) + " notification: ongoing=" + ongoing + " category=" + n.category + " title=«" + title + "» text=«" + text + "»"
            + (big != null ? " big=«" + big + "»" : "") + (sub != null ? " sub=«" + sub + "»" : ""));
        if (!ongoing && !navCat) return;
        if (title == null && text == null) return;
        navKey = sbn.getKey();
        navApp = p;
        navTitle = title;
        navText = text != null ? text : big != null ? big : sub;
        navIcon = largeIcon(n);
        navStatus = label(p) + ": " + navTitle + " · " + navText + (navIcon != null ? " · has turn icon" : " · no icon");
        resendNav();
    }

    void onNotifRemoved(StatusBarNotification sbn) {
        if (navKey == null || !navKey.equals(sbn.getKey())) return;
        navKey = null;
        navStatus = "route ended (" + label(navApp) + ")";
        try {
            JSONObject o = new JSONObject();
            o.put("t", "nav").put("end", true).put("app", navApp);
            sendAll(o.toString());
        } catch (Throwable ignored) { }
        navTitle = navText = null;
        navIcon = null;
    }

    private void resendNav() {
        if (navKey == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("t", "nav").put("app", navApp).put("title", navTitle).put("text", navText);
            if (navIcon != null) o.put("icon", png(navIcon, 96));
            sendAll(o.toString());
            sentNav++;
        } catch (Throwable e) { lastErr = "nav: " + e; }
    }

    private Bitmap largeIcon(Notification n) {
        try {
            Icon ic = n.getLargeIcon();
            if (ic == null) return null;
            Drawable d = ic.loadDrawable(ctx);
            if (d == null) return null;
            if (d instanceof BitmapDrawable) return ((BitmapDrawable) d).getBitmap();
            int w = Math.max(1, d.getIntrinsicWidth()), h = Math.max(1, d.getIntrinsicHeight());
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            d.setBounds(0, 0, w, h);
            d.draw(new Canvas(b));
            return b;
        } catch (Throwable e) { return null; }
    }

    // ───────────────────────── helpers ─────────────────────────

    private static String cs(Bundle x, String k) {
        if (x == null) return null;
        CharSequence c = x.getCharSequence(k);
        if (c == null) return null;
        String s = c.toString().trim();
        return s.length() == 0 ? null : s;
    }

    String label(String pkg) {
        if (pkg == null) return "?";
        try {
            PackageManager pm = ctx.getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Throwable e) { return pkg; }
    }

    /** Fingerprint of the picture itself (8×8 thumbnail): same cover = same value, even as a new Bitmap object. */
    private static String artSig(Bitmap b) {
        try {
            Bitmap t = Bitmap.createScaledBitmap(b, 8, 8, true);
            int[] px = new int[64];
            t.getPixels(px, 0, 8, 0, 0, 8, 8);
            return b.getWidth() + "x" + b.getHeight() + ":" + java.util.Arrays.hashCode(px);
        } catch (Throwable e) { return "?"; }
    }

    private static Bitmap scale(Bitmap b, int max) {
        int w = b.getWidth(), h = b.getHeight();
        if (w <= max && h <= max) return b;
        float k = max / (float) Math.max(w, h);
        return Bitmap.createScaledBitmap(b, Math.max(1, Math.round(w * k)), Math.max(1, Math.round(h * k)), true);
    }

    private static String jpeg(Bitmap b, int max) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        scale(b, max).compress(Bitmap.CompressFormat.JPEG, 82, o);
        return Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP);
    }

    private static String png(Bitmap b, int max) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        scale(b, max).compress(Bitmap.CompressFormat.PNG, 100, o);
        return Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP);
    }

    String shareModeName() {
        String m = prefs.getString("share_mode", "gmaps");
        return "waze".equals(m) ? "Waze on this phone" : "stereo".equals(m) ? "StradaOS on the stereo (needs the stereo online)" : "Google Maps on this phone";
    }

    boolean batteryFree() {
        try { return ((android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE)).isIgnoringBatteryOptimizations(ctx.getPackageName()); }
        catch (Throwable e) { return false; }
    }

    /** Text for the screen and the «Share report» button. */
    String report() {
        return "StradaOS Companion " + Build.MANUFACTURER + " " + Build.MODEL + " · Android " + Build.VERSION.RELEASE
            + "\nAutomatic: " + (prefs.getBoolean("auto_on", false) ? "ON (starts with the phone, reconnects by itself)" : "off")
            + " · battery: " + (batteryFree() ? "unrestricted" : "OPTIMIZED (Android may stop it)")
            + " · stereo Bluetooth: " + (stereoAcl ? "connected" : "not connected")
            + "\nRelay: " + (running ? "ON" : "off") + " · notification access: " + (PhoneListener.connected ? "connected" : "NOT connected")
            + " · appear on top: " + (Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(ctx) ? "allowed" : "NOT allowed")
            + "\nConnected to the stereo: " + (via() != null ? "YES via " + via() : "no")
            + "\n  Bluetooth: " + btStatus
            + "\n  Wi-Fi: " + wifiStatus
            + "\nSpotify: " + mediaStatus + " (" + sentMedia + " sent, " + artSent + " covers)"
            + "\nShared places open in: " + shareModeName()
            + "\nPhone GPS: " + gpsStatus + " (" + locSent + " sent)"
            + "\nDirections: " + navStatus + " (" + sentNav + " sent)"
            + "\nButtons pressed on the stereo: " + cmds
            + (lastErr != null ? "\nLast error: " + lastErr : "")
            + "\n\nLog:\n" + logText();
    }
}
