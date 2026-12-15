package com.stradaos.launcher;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * CR-V: receives the «StradaOS Companion» app on the Samsung. The phone sends what Spotify is playing (the same session
 * that plays through Android Auto / X-Car) and the next turn of Google Maps / Waze; the card buttons go back to it.
 *
 * Two ways in, both always listening (no hotspot needed):
 *  - Bluetooth (RFCOMM, the phone is already paired with the stereo), works with wired or wireless Android Auto.
 *  - Wi-Fi (TCP + UDP discovery), only if the phone and the stereo share a Wi-Fi network (e.g. wireless Android Auto's).
 * Protocol: one JSON object per line. Phone → stereo: hello / media / nav. Stereo → phone: cmd.
 */
final class CompanionLink {
    private CompanionLink() { }

    static final UUID RFCOMM_UUID = UUID.fromString("6f0b4c2a-6a5e-4d8b-9a1e-5c7d2b8e4f31");
    static final int TCP_PORT = 47811, UDP_PORT = 47812;
    static final String PKG = "companion";

    interface Listener {
        void onPhoneMedia(NowPlaying.Track t);
        void onPhoneNav(String app, String title, String text, Bitmap icon, boolean end);
        void onPhoneLoc(android.location.Location l);
        /** A place shared from Google Maps on the phone (lat/lon NaN if the link had no coordinates). */
        void onPhonePlace(String name, String address, double lat, double lon, boolean onPhone);
    }
    static volatile long locAt;
    static volatile int locCount;
    static volatile Listener listener;

    // ── diagnostics («Check music sources») ──
    static volatile String btState = "off", tcpState = "off", udpState = "off", lastErr;
    static volatile String lastMedia = "—", lastNav = "—", phoneName;
    static volatile long mediaAt, navAt, helloAt;
    static volatile int mediaCount, navCount;

    private static volatile boolean running;
    private static final List<Conn> conns = new ArrayList<Conn>();

    private static final class Conn {
        final String via;
        final OutputStream out;
        final java.io.Closeable sock;
        Conn(String via, OutputStream out, java.io.Closeable sock) { this.via = via; this.out = out; this.sock = sock; }
        synchronized boolean send(String line) {
            try { out.write((line + "\n").getBytes("UTF-8")); out.flush(); return true; }
            catch (Throwable e) { try { sock.close(); } catch (Throwable ignored) { } return false; }
        }
    }

    static boolean connected() { synchronized (conns) { return !conns.isEmpty(); } }

    static String via() {
        StringBuilder b = new StringBuilder();
        synchronized (conns) { for (Conn c : conns) { if (b.length() > 0) b.append(" + "); b.append(c.via); } }
        return b.length() == 0 ? null : b.toString();
    }

    static synchronized void start(Context c) {
        if (running) return;
        running = true;
        startThread(new Runnable() { public void run() { btLoop(); } }, "comp-bt");
        startThread(new Runnable() { public void run() { tcpLoop(); } }, "comp-tcp");
        startThread(new Runnable() { public void run() { udpLoop(); } }, "comp-udp");
    }

    private static void startThread(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    private static void nap(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) { } }

    // ── Bluetooth: RFCOMM server ──
    private static void btLoop() {
        while (running) {
            BluetoothServerSocket ss = null;
            try {
                BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
                if (a == null) { btState = "no Bluetooth on this screen"; return; }
                if (!a.isEnabled()) { btState = "Bluetooth is off"; nap(10000); continue; }
                ss = a.listenUsingInsecureRfcommWithServiceRecord("StradaOS CR-V", RFCOMM_UUID);
                btState = "waiting for the phone";
                while (running) {
                    final BluetoothSocket s = ss.accept();
                    btState = "connected";
                    startThread(new Runnable() { public void run() {
                        try { serve("Bluetooth", s.getInputStream(), s.getOutputStream(), s); } catch (Throwable e) { lastErr = "BT: " + e; }
                        btState = "waiting for the phone";
                    }}, "comp-bt-conn");
                }
            } catch (Throwable e) {
                btState = "error: " + e.getClass().getSimpleName() + " " + e.getMessage();
                lastErr = "BT: " + e;
                nap(8000);
            } finally {
                if (ss != null) try { ss.close(); } catch (Throwable ignored) { }
            }
        }
    }

    // ── Wi-Fi: TCP server ──
    private static void tcpLoop() {
        while (running) {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(TCP_PORT));
                tcpState = "listening on port " + TCP_PORT;
                while (running) {
                    final Socket s = ss.accept();
                    s.setTcpNoDelay(true);
                    s.setKeepAlive(true);
                    tcpState = "connected from " + s.getInetAddress().getHostAddress();
                    startThread(new Runnable() { public void run() {
                        try { serve("Wi-Fi", s.getInputStream(), s.getOutputStream(), s); } catch (Throwable e) { lastErr = "TCP: " + e; }
                        tcpState = "listening on port " + TCP_PORT;
                    }}, "comp-tcp-conn");
                }
            } catch (Throwable e) {
                tcpState = "error: " + e.getMessage();
                nap(8000);
            } finally {
                if (ss != null) try { ss.close(); } catch (Throwable ignored) { }
            }
        }
    }

    // ── Wi-Fi: answer the phone's broadcast «STRADAOS-CRV?» ──
    private static void udpLoop() {
        while (running) {
            DatagramSocket ds = null;
            try {
                ds = new DatagramSocket(null);
                ds.setReuseAddress(true);
                ds.setBroadcast(true);
                ds.bind(new InetSocketAddress(UDP_PORT));
                udpState = "listening";
                byte[] buf = new byte[256];
                while (running) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    ds.receive(p);
                    String q = new String(p.getData(), 0, p.getLength(), "UTF-8");
                    if (!q.startsWith("STRADAOS-CRV?")) continue;
                    udpState = "answered " + p.getAddress().getHostAddress();
                    byte[] r = ("STRADAOS-CRV!\n" + TCP_PORT).getBytes("UTF-8");
                    ds.send(new DatagramPacket(r, r.length, p.getAddress(), p.getPort()));
                }
            } catch (Throwable e) {
                udpState = "error: " + e.getMessage();
                nap(8000);
            } finally {
                if (ds != null) try { ds.close(); } catch (Throwable ignored) { }
            }
        }
    }

    // ── one connection ──
    private static void serve(String via, InputStream in, OutputStream out, java.io.Closeable sock) throws Exception {
        Conn c = new Conn(via, out, sock);
        synchronized (conns) { conns.add(c); }
        try {
            c.send("{\"t\":\"hello\",\"v\":1,\"app\":\"StradaOS\"}");
            BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"), 1 << 16);
            String line;
            while ((line = r.readLine()) != null) {
                if (line.length() == 0) continue;
                try { handle(new JSONObject(line)); } catch (Throwable e) { lastErr = "bad message: " + e.getMessage(); }
            }
        } finally {
            synchronized (conns) { conns.remove(c); }
            try { sock.close(); } catch (Throwable ignored) { }
        }
    }

    private static String s(JSONObject o, String k) {
        String v = o.optString(k, null);
        return v == null || v.length() == 0 || "null".equals(v) ? null : v;
    }

    private static Bitmap img(JSONObject o, String k) {
        String b = o.optString(k, "");
        if (b.length() == 0) return null;
        try {
            byte[] d = Base64.decode(b, Base64.DEFAULT);
            return BitmapFactory.decodeByteArray(d, 0, d.length);
        } catch (Throwable e) { return null; }
    }

    private static void handle(JSONObject o) {
        String t = o.optString("t");
        if ("hello".equals(t)) { helloAt = SystemClock.elapsedRealtime(); phoneName = s(o, "device"); return; }
        if ("media".equals(t)) {
            NowPlaying.Track tr = new NowPlaying.Track();
            tr.origin = "ph";
            tr.pkg = PKG;
            if (o.optBoolean("clear", false)) {
                tr.clear = true;
                tr.artSet = true;
                lastMedia = "nothing playing on the phone";
            } else {
                tr.source = s(o, "source");
                if (tr.source == null) tr.source = "Spotify";
                tr.title = s(o, "title");
                tr.artist = s(o, "artist");
                tr.album = s(o, "album");
                long dur = o.optLong("dur", -1), pos = o.optLong("pos", -1);
                if (dur > 0) tr.durationMs = dur;
                if (pos >= 0) tr.positionMs = pos;
                if (o.has("playing")) tr.playing = o.optBoolean("playing");
                if (o.has("art")) { tr.art = img(o, "art"); tr.artSet = true; }
                lastMedia = "«" + tr.title + "» — " + tr.artist + (Boolean.TRUE.equals(tr.playing) ? " · playing" : " · paused")
                    + (o.has("art") ? (tr.art != null ? " · cover" : " · no cover") : "");
            }
            mediaAt = SystemClock.elapsedRealtime();
            mediaCount++;
            Listener l = listener;
            if (l != null) l.onPhoneMedia(tr);
            return;
        }
        if ("place".equals(t)) {
            String name = s(o, "name"), addr = s(o, "address");
            double lat = o.has("lat") ? o.optDouble("lat") : Double.NaN, lon = o.has("lon") ? o.optDouble("lon") : Double.NaN;
            lastNav = "place shared from the phone: " + name + " · " + addr + (Double.isNaN(lat) ? " (no coordinates)" : "");
            Listener li = listener;
            boolean onPhone = "phone".equals(o.optString("handled"));
            if (onPhone) lastNav = "route started on the phone: " + name;
            if (li != null) li.onPhonePlace(name, addr, lat, lon, onPhone);
            return;
        }
        if ("loc".equals(t)) {
            android.location.Location l = new android.location.Location("phone");
            l.setLatitude(o.optDouble("lat"));
            l.setLongitude(o.optDouble("lon"));
            if (o.has("acc")) l.setAccuracy((float) o.optDouble("acc"));
            if (o.has("spd")) l.setSpeed((float) o.optDouble("spd"));
            if (o.has("brg")) l.setBearing((float) o.optDouble("brg"));
            l.setTime(System.currentTimeMillis());
            if (android.os.Build.VERSION.SDK_INT >= 17) l.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
            locAt = SystemClock.elapsedRealtime();
            locCount++;
            Listener li = listener;
            if (li != null) li.onPhoneLoc(l);
            return;
        }
        if ("nav".equals(t)) {
            boolean end = o.optBoolean("end", false);
            String app = s(o, "app"), title = s(o, "title"), text = s(o, "text");
            Bitmap icon = o.has("icon") ? img(o, "icon") : null;
            navAt = SystemClock.elapsedRealtime();
            navCount++;
            lastNav = end ? "route ended (" + app + ")" : app + ": " + title + " · " + text;
            Listener l = listener;
            if (l != null) l.onPhoneNav(app, title, text, icon, end);
        }
    }

    /** Card buttons → the phone's Spotify session. 1 next, -1 previous, 0 play/pause. */
    static boolean command(int which) {
        final String line = "{\"t\":\"cmd\",\"c\":\"" + (which == 1 ? "next" : which == -1 ? "prev" : "playpause") + "\"}";
        final List<Conn> copy;
        synchronized (conns) { copy = new ArrayList<Conn>(conns); }
        if (copy.isEmpty()) return false;
        // no network writes on the main thread (Android closes the socket otherwise)
        startThread(new Runnable() { public void run() { for (Conn k : copy) k.send(line); } }, "comp-cmd");
        return true;
    }

    /** CR-V: start a route ON THE PHONE (Google Maps or Waze), so Android Auto shows it and the turn banner comes back here. */
    static boolean navTo(String app, String query, String label) {
        final List<Conn> copy;
        synchronized (conns) { copy = new ArrayList<Conn>(conns); }
        if (copy.isEmpty()) return false;
        final String line;
        try {
            line = new JSONObject().put("t", "navto").put("app", app).put("q", query).put("label", label == null ? "" : label).toString();
        } catch (Throwable e) { return false; }
        startThread(new Runnable() { public void run() { for (Conn k : copy) k.send(line); } }, "comp-navto");
        lastNav = "asked the phone to navigate to " + (label != null && label.length() > 0 ? label : query) + " (" + app + ")";
        return true;
    }

    private static String age(long at) {
        return at == 0 ? "never" : ((SystemClock.elapsedRealtime() - at) / 1000) + " s ago";
    }

    /** For «Check music sources» (English: it's for the CR-V test). */
    static String report() {
        return "Connected: " + (via() != null ? "YES via " + via() : "no") + (phoneName != null ? " (" + phoneName + ")" : "")
            + "\n  Bluetooth: " + btState
            + "\n  Wi-Fi: " + tcpState + " · discovery: " + udpState
            + "\n  Song from phone: " + lastMedia + " (" + mediaCount + " updates, last " + age(mediaAt) + ")"
            + "\n  Phone GPS: " + locCount + " fixes, last " + age(locAt)
            + "\n  Next turn from phone: " + lastNav + " (" + navCount + " updates, last " + age(navAt) + ")"
            + (lastErr != null ? "\n  Last error: " + lastErr : "");
    }
}
