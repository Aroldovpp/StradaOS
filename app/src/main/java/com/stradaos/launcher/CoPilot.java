package com.stradaos.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * CR-V co-pilot voice. An original soldier-style voice (a blend of two Kokoro voices, Apache-2.0) that runs offline on
 * the stereo, so it sounds the same everywhere and needs no hotspot. Fixed lines (start, reroute, arrival, samples)
 * come pre-rendered in the APK and play at once; street names are made on the stereo, ahead of time when possible.
 * Same treatment as the samples: synthesized 1/0.86 faster and played at 0.86 of the rate (deeper, same timing), then
 * EQ, compression and either a helmet-radio band or a clean sound.
 * Instructions stay plain and clear; personality only at the start, on reroutes, on arrival and now and then.
 */
final class CoPilot {
    static final float DEPTH = 0.86f, SPEED_SAY = 0.86f, SPEED_NAV = 0.95f, GAP = 0.42f;

    // ── our lines (original) ──
    static final String[] START = {"Route locked. Moving out.", "Course set. Eyes forward.", "Systems green. Let's go."};
    static final String[] REROUTE = {"Missed it. New route plotted.", "Change of plans. I've got another way.", "Detour. Adjusting course."};
    static final String[] ARRIVE = {"Objective reached. Good work.", "We're here. Stand down.", "Destination secured."};
    static final String TRAFFIC = "Contact ahead. Slow traffic.", SPEED_ZONE = "Ease off. Speed zone.";
    static final String HOLDING = "Holding course.", LONG = "Long stretch ahead. I'll call the next turn.";
    static final String COPY = "Copy that.", SHARP = "Stay sharp.";
    /** «Probar voz»: the three samples you approved. */
    static final String[][] SAMPLE_TURN = {{START[0], "s"}, {"In a quarter mile, turn right onto North Washington Street.", "n"}};
    static final String[][] SAMPLE_REROUTE = {{REROUTE[0], "s"}, {"In five hundred feet, turn left onto Dover Street.", "n"}};
    static final String[][] SAMPLE_ARRIVAL = {{"Talbot Health Center, on your right.", "n"}, {ARRIVE[0], "s"}};

    private static final ExecutorService SYN = Executors.newSingleThreadExecutor();
    private static final ExecutorService OUT = Executors.newSingleThreadExecutor();
    private static volatile VoiceEngine engine;
    /** 0 not started · 1 loading · 2 ready · 3 not available (system voice is used) */
    static volatile int state;
    static volatile String status = "";
    static volatile long loadMs;
    private static Map<String, short[]> bank;
    private static int bankRate = 24000;
    private static final Map<String, float[]> cache = new LinkedHashMap<String, float[]>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, float[]> e) { return size() > 48; }
    };
    private static int counter;

    static boolean wanted(Context c) {
        SharedPreferences p = c.getSharedPreferences("launcher", 0);
        return p.getBoolean("nav_voice", true) && "copilot".equals(p.getString("nav_voice_style", "normal"));
    }

    /** The bundled voice can be used (or is still loading). Otherwise the system voice speaks. */
    static boolean usable(Context c) {
        if (Main.SDK < 21 || state == 3) return false;
        if (state == 0) warm(c);
        return state != 3;
    }

    /** Starts loading in the background (first time: unpacks the voice to the app's storage, ~10 s). */
    static synchronized void warm(final Context ctx) {
        if (state != 0 || Main.SDK < 21) return;
        state = 1;
        status = "loading";
        final Context app = ctx.getApplicationContext();
        SYN.execute(new Runnable() { public void run() {
            long t0 = SystemClock.elapsedRealtime();
            try {
                Map<String, String> cfg = readConfig(app.getAssets());
                if (cfg == null) throw new Exception("this build has no co-pilot voice");
                VoiceEngine e = VoiceEngine.create();
                if (e == null) throw new Exception("voice engine missing");
                File dir = new File(app.getFilesDir(), "copilot-" + cfg.get("version"));
                File done = new File(dir, ".ok");
                if (!done.exists()) {
                    if (app.getFilesDir().getUsableSpace() < 450L * 1024 * 1024) throw new Exception("not enough free space");
                    File[] old = app.getFilesDir().listFiles();
                    if (old != null) for (File f : old) if (f.getName().startsWith("copilot-") && f.isDirectory()) deleteTree(f);
                    copyAssets(app.getAssets(), "copilot/model", dir);
                    new FileOutputStream(done).close();
                }
                int cores = Runtime.getRuntime().availableProcessors();
                e.load(dir.getAbsolutePath(), str(cfg.get("lexicon")), str(cfg.get("dict")), str(cfg.get("lang")), cores >= 8 ? 4 : 2);
                loadBank(app.getAssets());
                engine = e;
                loadMs = SystemClock.elapsedRealtime() - t0;
                state = 2;
                status = "ready";
                Guard.log("PRUEBA copiloto listo: ms=" + loadMs + " hilos=" + (cores >= 8 ? 4 : 2));
            } catch (Throwable e) {
                state = 3;
                status = String.valueOf(e.getMessage());
                Guard.log("PRUEBA copiloto no disponible: " + e);
                try { loadBank(app.getAssets()); } catch (Throwable ignored) { }
            }
        }});
    }

    // ── speaking ──

    /** Built-in navigation: turns its sentence into co-pilot lines (personality only on reroute / arrival). */
    static void sayNav(Context c, String text) {
        String low = text.toLowerCase(Locale.US);
        List<String[]> lines = new ArrayList<String[]>();
        if (REROUTE_RX.matcher(low).find()) lines.add(new String[]{REROUTE[counter++ % REROUTE.length], "s"});
        else if (ARRIVE_RX.matcher(low).find()) {
            lines.add(new String[]{speakable(text), "n"});
            lines.add(new String[]{ARRIVE[counter++ % ARRIVE.length], "s"});
        } else lines.add(new String[]{speakable(text), "n"});
        say(c, lines, null);
    }

    /** Plays the lines in order. «record» (tests) also saves the final audio as files/«record».wav. */
    static void say(final Context ctx, final List<String[]> lines, final String record) { say(ctx, lines, record, false); }

    private static final java.util.concurrent.atomic.AtomicLong turnGen = new java.util.concurrent.atomic.AtomicLong();

    /** «turnCall»: a distance call for the current turn; if a newer one comes while it waits, only the newer is said. */
    static void say(final Context ctx, final List<String[]> lines, final String record, final boolean turnCall) {
        final Context app = ctx.getApplicationContext();
        if (state == 0) warm(app);
        final long asked = SystemClock.elapsedRealtime();
        final long gen = turnCall ? turnGen.incrementAndGet() : -1;
        SYN.execute(new Runnable() { public void run() {
            if (turnCall && gen != turnGen.get()) { Guard.log("PRUEBA copiloto: reemplazado por uno más nuevo"); return; }
            long t0 = SystemClock.elapsedRealtime();
            List<float[]> parts = new ArrayList<float[]>();
            int sr = 24000;
            StringBuilder said = new StringBuilder();
            for (String[] l : lines) {
                float[] a = render(l[0], "s".equals(l[1]) ? SPEED_SAY : SPEED_NAV);
                if (a == null) {   // the bundled voice isn't available: the system voice says the whole thing
                    StringBuilder all = new StringBuilder();
                    for (String[] x : lines) all.append(x[0]).append(x[0].matches(".*[.!?]$") ? " " : ". ");
                    Nav.speakSystem(app, all.toString().trim());
                    Guard.log("PRUEBA copiloto (voz del sistema): " + all.toString().trim());
                    return;
                }
                sr = engine != null ? engine.sampleRate() : bankRate;
                parts.add(a);
                parts.add(new float[(int) (sr * GAP * DEPTH)]);
                said.append(l[0]).append(' ');
            }
            if (parts.isEmpty()) return;
            parts.remove(parts.size() - 1);
            int n = 0;
            for (float[] p : parts) n += p.length;
            float[] all = new float[n];
            int o = 0;
            for (float[] p : parts) { System.arraycopy(p, 0, all, o, p.length); o += p.length; }
            final int fs = Math.round(sr * DEPTH);
            boolean radio = !"clean".equals(app.getSharedPreferences("launcher", 0).getString("copilot_sound", "radio"));
            final short[] pcm = Fx.process(all, fs, radio);
            final long synthMs = SystemClock.elapsedRealtime() - t0;
            final String text = said.toString().trim();
            Guard.log("PRUEBA copiloto dijo: " + text + " | ms=" + synthMs + " seg=" + String.format(Locale.US, "%.2f", pcm.length / (float) fs)
                + " sonido=" + (radio ? "radio" : "limpio"));
            if (record != null) writeWav(new File(app.getFilesDir(), record + ".wav"), pcm, fs);
            logSaid(app, text + " | ms=" + synthMs);
            // an instruction that waited too long (slow first load) is stale: drop it instead of saying an old distance
            if (SystemClock.elapsedRealtime() - asked > 15000 && record == null) { Guard.log("PRUEBA copiloto: tarde, no se dice"); return; }
            OUT.execute(new Runnable() { public void run() { play(app, pcm, fs); } });
        }});
    }

    /** Pre-makes a line (street names) so it plays at once when the turn comes. */
    static void prepare(Context c, final String text) {
        if (!usable(c)) return;
        SYN.execute(new Runnable() { public void run() { render(text, SPEED_NAV); } });
    }

    private static float[] render(String text, float speed) {
        Map<String, short[]> b0 = bank;
        int cm = text.indexOf(", ");
        if (text.startsWith("In ") && cm > 3 && cm < 40 && (b0 == null || !b0.containsKey(norm(text)))) {
            float[] pre = render1(text.substring(0, cm + 1), speed), rest = render1(text.substring(cm + 2), speed);
            if (pre == null || rest == null) return null;
            int sr = engine != null ? engine.sampleRate() : bankRate;
            float[] o = new float[pre.length + (int) (sr * 0.10f * DEPTH) + rest.length];
            System.arraycopy(pre, 0, o, 0, pre.length);
            System.arraycopy(rest, 0, o, o.length - rest.length, rest.length);
            return o;
        }
        return render1(text, speed);
    }

    private static float[] render1(String text, float speed) {
        String key = norm(text);
        Map<String, short[]> b = bank;
        if (b != null && b.containsKey(key)) {
            short[] s = b.get(key);
            float[] f = new float[s.length];
            for (int i = 0; i < s.length; i++) f[i] = s[i] / 32768f;
            return f;
        }
        synchronized (cache) { float[] f = cache.get(key + speed); if (f != null) return f; }
        VoiceEngine e = engine;
        if (e == null) return null;
        try {
            float[] a = trim(e.synth(text, speed / DEPTH));
            synchronized (cache) { cache.put(key + speed, a); }
            return a;
        } catch (Throwable t) {
            Guard.log("PRUEBA copiloto error: " + t);
            return null;
        }
    }

    private static float[] trim(float[] a) {
        int s = 0, e = a.length - 1;
        while (s < a.length && Math.abs(a[s]) < 0.01f) s++;
        while (e > s && Math.abs(a[e]) < 0.01f) e--;
        s = Math.max(0, s - 600);
        e = Math.min(a.length - 1, e + 1200);
        if (e <= s) return new float[0];
        float[] o = new float[e - s + 1];
        System.arraycopy(a, s, o, 0, o.length);
        return o;
    }

    @SuppressWarnings("deprecation")
    private static void play(Context app, short[] pcm, int fs) {
        AudioTrack t = null;
        try {
            int ms = (int) (pcm.length * 1000L / fs);
            Nav.requestNavFocus(app, ms + 600);
            AudioAttributes aa = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
            AudioFormat af = new AudioFormat.Builder().setSampleRate(fs).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build();
            t = new AudioTrack(aa, af, pcm.length * 2, AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE);
            t.write(pcm, 0, pcm.length);
            Thread.sleep(150);     // let the music duck first
            t.play();
            Thread.sleep(ms + 200);
        } catch (Throwable e) {
            Guard.log("PRUEBA copiloto audio: " + e);
        } finally {
            if (t != null) try { t.stop(); t.release(); } catch (Throwable ignored) { }
        }
    }

    // ── phone turns (Google Maps / Waze on the Samsung, relayed by the Companion) ──

    static final Pattern REROUTE_RX = Pattern.compile("rerout|recalculat|new route|finding (a |the )?(new |better )?route|recalculando|nueva ruta");
    static final Pattern ARRIVE_RX = Pattern.compile("arriv|destination|you('ve| have) reached|has llegado|tu destino|llegaste");
    static final Pattern TRAFFIC_RX = Pattern.compile("heavy traffic|slow traffic|slowdown|traffic jam|congestion|tráfico");
    static final Pattern DIST_RX = Pattern.compile("(\\d+(?:[.,]\\d+)?)\\s*(ft|feet|foot|mi|miles?|yd|yards?|km|m)\\b", Pattern.CASE_INSENSITIVE);
    static final Pattern VERB_RX = Pattern.compile("\\b(turn|keep|bear|take|exit|merge|continue|head|slight|sharp|make|use|stay|enter|roundabout|u-turn|go)\\b", Pattern.CASE_INSENSITIVE);
    private static String navKey;
    private static int navLastFt = -1;
    private static long navAt;
    private static boolean arrived;
    private static String lastReroute;
    private static long lastRerouteAt;

    /** Called for each update of the phone's navigation notification. */
    static void onPhoneNav(Context c, String title, String text, boolean end) {
        if (!wanted(c) || !c.getSharedPreferences("launcher", 0).getBoolean("copilot_phone", true)) return;
        long now = SystemClock.elapsedRealtime();
        boolean fresh = navAt == 0 || now - navAt > 180000;
        navAt = now;
        String t = title == null ? "" : title.trim(), x = text == null ? "" : text.trim();
        String both = (t + " " + x).toLowerCase(Locale.US);
        if (end) {
            if (!arrived && navLastFt >= 0 && navLastFt < 600) say(c, one(ARRIVE[counter++ % ARRIVE.length], "s"), null);
            navKey = null; navLastFt = -1; arrived = false; navAt = 0;
            return;
        }
        if (REROUTE_RX.matcher(both).find()) {
            if (now - lastRerouteAt > 20000) { lastRerouteAt = now; say(c, one(REROUTE[counter++ % REROUTE.length], "s"), null); }
            navKey = null; navLastFt = -1;
            return;
        }
        int ft = -1;
        Matcher m = DIST_RX.matcher(t + " " + x);
        if (m.find()) ft = toFeet(Double.parseDouble(m.group(1).replace(',', '.')), m.group(2));
        String a = clean(t), b = clean(x);
        boolean va = VERB_RX.matcher(a).find(), vb = VERB_RX.matcher(b).find();
        String instr;
        if (va && !vb && b.length() > 2 && !hasLink(a)) instr = a + " onto " + b;
        else if (vb && !va && a.length() > 2 && !hasLink(b)) instr = b + " onto " + a;
        else if (va) instr = a;
        else if (vb) instr = b;
        else instr = (a + (a.length() > 0 && b.length() > 0 ? ", " : "") + b).trim();
        if (instr.length() == 0) return;
        instr = speakable(instr);
        String key = instr.toLowerCase(Locale.US);
        List<String[]> lines = new ArrayList<String[]>();
        if (ARRIVE_RX.matcher(both).find()) {
            if (arrived) return;
            arrived = true;
            // «Talbot Health Center, on your right.»: the place (the part without «arrive / destination») + the side
            String place = !ARRIVE_RX.matcher(a.toLowerCase(Locale.US)).find() && !VERB_RX.matcher(a).find() ? a
                : !ARRIVE_RX.matcher(b.toLowerCase(Locale.US)).find() && !VERB_RX.matcher(b).find() ? b : "";
            String side = both.contains("on the right") || both.contains("on your right") ? "on your right"
                : both.contains("on the left") || both.contains("on your left") ? "on your left" : "";
            String line = place.length() > 0 ? speakable(place) + (side.length() > 0 ? ", " + side : ", ahead") + "."
                : side.length() > 0 ? "Destination " + side + "." : "Destination ahead.";
            lines.add(new String[]{line, "n"});
            lines.add(new String[]{ARRIVE[counter++ % ARRIVE.length], "s"});
            say(c, lines, null);
            return;
        }
        boolean isNew = !key.equals(navKey);
        if (isNew) {
            navKey = key;
            if (fresh) lines.add(new String[]{START[counter++ % START.length], "s"});
            if (TRAFFIC_RX.matcher(both).find()) lines.add(new String[]{TRAFFIC, "s"});
            lines.add(new String[]{withDistance(instr, ft), "n"});
            String low = key;
            if (ft > 5 * 5280 && low.matches("^(continue|head|stay|keep).*")) lines.add(new String[]{LONG, "s"});
            else if (ft > 2 * 5280 && low.matches("^(continue|head|stay).*")) lines.add(new String[]{HOLDING, "s"});
            else if (low.contains("exit")) lines.add(new String[]{SHARP, "s"});
            else if (++counter % 5 == 0) lines.add(new String[]{COPY, "s"});
            navLastFt = ft;
            say(c, lines, null);
            prepare(c, withDistance(instr, 0));   // the turn part, ready for the next calls
            return;
        }
        if (ft < 0 || navLastFt < 0) { navLastFt = ft; return; }
        // later calls at half a mile, 1000 ft and the last one at the turn, each once
        int[] marks = {2640, 1000, 300};
        for (int mk : marks) {
            if (ft <= mk && navLastFt > mk * 1.25) {
                navLastFt = ft;
                say(c, one(withDistance(instr, mk == 300 ? 0 : ft), "n"), null, true);
                return;
            }
        }
    }

    private static boolean hasLink(String s) { return Pattern.compile("\\b(onto|on|toward|towards|to|at)\\b", Pattern.CASE_INSENSITIVE).matcher(s).find(); }

    private static String clean(String s) {
        s = DIST_RX.matcher(s).replaceAll(" ");
        s = s.replaceAll("(?i)\\bin\\s*$", " ").replaceAll("^(?i)in\\s+", " ");
        s = s.replaceAll("[·•|–—]+", " ").replaceAll("\\s+", " ").trim();
        s = s.replaceAll("^[,.:;\\-]+|[,.:;\\-]+$", "").trim();
        return s;
    }

    private static List<String[]> one(String t, String kind) {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[]{t, kind});
        return l;
    }

    static int toFeet(double v, String u) {
        u = u.toLowerCase(Locale.US);
        if (u.startsWith("mi")) return (int) Math.round(v * 5280);
        if (u.startsWith("y")) return (int) Math.round(v * 3);
        if (u.equals("km")) return (int) Math.round(v * 3280.84);
        if (u.equals("m")) return (int) Math.round(v * 3.28084);
        return (int) Math.round(v);
    }

    /** «In a quarter mile, turn right onto …». 0 or less = no distance (the call at the turn). */
    static String withDistance(String instr, int ft) {
        String i = instr.length() > 0 ? Character.toLowerCase(instr.charAt(0)) + instr.substring(1) : instr;
        if (ft <= 0) return cap(instr) + (instr.endsWith(".") ? "" : ".");
        return "In " + distWords(ft) + ", " + i + (i.endsWith(".") ? "" : ".");
    }

    static String distWords(int ft) {
        if (ft < 1000) {
            int r = ft < 200 ? Math.max(50, Math.round(ft / 50f) * 50) : Math.round(ft / 100f) * 100;
            return num(r) + " feet";
        }
        double mi = ft / 5280.0;
        if (mi < 0.35) return "a quarter mile";
        if (mi < 0.6) return "half a mile";
        if (mi < 0.85) return "three quarters of a mile";
        if (mi < 1.25) return "a mile";
        if (mi < 10) {
            double h = Math.round(mi * 2) / 2.0;
            int whole = (int) h;
            return h == whole ? num(whole) + " miles" : num(whole) + " and a half miles";
        }
        return num((int) Math.round(mi)) + " miles";
    }

    // ── text the voice reads well ──

    private static final String[][] ABBR = {
        {"St", "Street"}, {"Ave", "Avenue"}, {"Rd", "Road"}, {"Dr", "Drive"}, {"Blvd", "Boulevard"}, {"Hwy", "Highway"},
        {"Ln", "Lane"}, {"Ct", "Court"}, {"Pkwy", "Parkway"}, {"Pl", "Place"}, {"Cir", "Circle"}, {"Ter", "Terrace"},
        {"Trl", "Trail"}, {"Expy", "Expressway"}, {"Fwy", "Freeway"}, {"Tpke", "Turnpike"}, {"Mt", "Mount"}, {"Ft", "Fort"},
        {"N", "North"}, {"S", "South"}, {"E", "East"}, {"W", "West"}, {"NE", "Northeast"}, {"NW", "Northwest"},
        {"SE", "Southeast"}, {"SW", "Southwest"}, {"Rte", "Route"}, {"Rt", "Route"}};
    private static final Map<String, String> STATES = new HashMap<String, String>();
    static {
        String[] s = {"MD", "Maryland", "DE", "Delaware", "VA", "Virginia", "PA", "Pennsylvania", "NJ", "New Jersey", "DC", "D C",
            "WV", "West Virginia", "NY", "New York", "NC", "North Carolina", "US", "Route", "I", "Interstate"};
        for (int i = 0; i < s.length; i += 2) STATES.put(s[i], s[i + 1]);
    }

    static String speakable(String s) {
        if (s == null) return "";
        s = s.replace("&", " and ").replaceAll("\\s+", " ").trim();
        // route numbers: «MD-322» → «Maryland three twenty two», «I-95» → «Interstate ninety five»
        Matcher r = Pattern.compile("\\b([A-Z]{1,2})[- ](\\d{1,3})\\b").matcher(s);
        StringBuffer sb = new StringBuffer();
        while (r.find()) {
            String st = STATES.get(r.group(1));
            r.appendReplacement(sb, st == null ? r.group(0) : st + " " + routeNum(Integer.parseInt(r.group(2))));
        }
        r.appendTail(sb);
        s = sb.toString();
        // ordinals: «3rd» → «third», «41st» → «forty first»
        Matcher od = Pattern.compile("\\b(\\d{1,4})(st|nd|rd|th)\\b", Pattern.CASE_INSENSITIVE).matcher(s);
        sb = new StringBuffer();
        while (od.find()) od.appendReplacement(sb, ordinal(Integer.parseInt(od.group(1))));
        od.appendTail(sb);
        s = sb.toString();
        for (String[] a : ABBR) s = s.replaceAll("\\b" + a[0] + "\\.?(?=\\s|,|$)", a[1]);
        // numbers left: «500» → words, «0.5» → «point five»
        Matcher n = Pattern.compile("\\d+(?:\\.\\d+)?").matcher(s);
        sb = new StringBuffer();
        while (n.find()) {
            String v = n.group();
            String w;
            if (v.contains(".")) {
                String[] p = v.split("\\.");
                StringBuilder d = new StringBuilder(num(Integer.parseInt(p[0]))).append(" point");
                for (char ch : p[1].toCharArray()) d.append(' ').append(num(ch - '0'));
                w = d.toString();
            } else w = v.length() > 6 ? v : num(Integer.parseInt(v));
            n.appendReplacement(sb, w);
        }
        n.appendTail(sb);
        return cap(sb.toString().replaceAll("\\s+", " ").trim());
    }

    static String ordinal(int v) {
        String w = num(v);
        String[][] irr = {{"one", "first"}, {"two", "second"}, {"three", "third"}, {"five", "fifth"}, {"eight", "eighth"}, {"nine", "ninth"}, {"twelve", "twelfth"}};
        for (String[] r : irr) if (w.endsWith(r[0])) return w.substring(0, w.length() - r[0].length()) + r[1];
        if (w.endsWith("y")) return w.substring(0, w.length() - 1) + "ieth";
        return w + "th";
    }

    private static String routeNum(int v) {
        if (v >= 100 && v % 100 != 0) return num(v / 100) + " " + (v % 100 < 10 ? "oh " + num(v % 100) : num(v % 100));
        return num(v);
    }

    private static final String[] ONES = {"zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
        "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen"};
    private static final String[] TENS = {"", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"};

    static String num(int v) {
        if (v < 0) return "minus " + num(-v);
        if (v < 20) return ONES[v];
        if (v < 100) return TENS[v / 10] + (v % 10 > 0 ? " " + ONES[v % 10] : "");
        if (v < 1000) return ONES[v / 100] + " hundred" + (v % 100 > 0 ? " " + num(v % 100) : "");
        if (v < 1000000) return num(v / 1000) + " thousand" + (v % 1000 > 0 ? " " + num(v % 1000) : "");
        return String.valueOf(v);
    }

    private static String cap(String s) { return s.length() == 0 ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1); }

    static String norm(String s) {
        return s.toLowerCase(Locale.US).replaceAll("[^a-z0-9' ]+", " ").replaceAll("\\s+", " ").trim();
    }

    private static String str(String s) { return s == null ? "" : s.trim(); }

    // ── files ──

    /** Everything the co-pilot said (newest last, kept short): for the tests and for «what did it say?». */
    private static synchronized void logSaid(Context app, String line) {
        try {
            File f = new File(app.getFilesDir(), "copilot-said.txt");
            if (f.length() > 64 * 1024) f.delete();
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            w.write(line.replace('\n', ' ') + "\n");
            w.close();
        } catch (Throwable ignored) { }
    }

    private static Map<String, String> readConfig(AssetManager am) {
        try {
            InputStream in = am.open("copilot/config.txt");
            BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            Map<String, String> m = new HashMap<String, String>();
            for (String l; (l = r.readLine()) != null; ) { int i = l.indexOf('='); if (i > 0) m.put(l.substring(0, i).trim(), l.substring(i + 1).trim()); }
            r.close();
            return m.containsKey("version") ? m : null;
        } catch (Throwable e) { return null; }
    }

    /** Pre-rendered lines: copilot/bank/index.txt = «file<TAB>text», 16-bit mono PCM at «rate». */
    private static synchronized void loadBank(AssetManager am) throws Exception {
        if (bank != null) return;
        Map<String, short[]> b = new HashMap<String, short[]>();
        BufferedReader r = new BufferedReader(new InputStreamReader(am.open("copilot/bank/index.txt"), "UTF-8"));
        for (String l; (l = r.readLine()) != null; ) {
            if (l.startsWith("rate=")) { bankRate = Integer.parseInt(l.substring(5).trim()); continue; }
            int i = l.indexOf('\t');
            if (i <= 0) continue;
            InputStream in = am.open("copilot/bank/" + l.substring(0, i));
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int k; (k = in.read(buf)) > 0; ) bo.write(buf, 0, k);
            in.close();
            byte[] by = bo.toByteArray();
            short[] s = new short[by.length / 2];
            for (int j = 0; j < s.length; j++) s[j] = (short) ((by[2 * j] & 0xff) | (by[2 * j + 1] << 8));
            b.put(norm(l.substring(i + 1)), s);
        }
        r.close();
        bank = b;
    }

    private static void copyAssets(AssetManager am, String path, File to) throws Exception {
        String[] list = am.list(path);
        if (list == null || list.length == 0) {
            to.getParentFile().mkdirs();
            InputStream in = am.open(path);
            OutputStream out = new FileOutputStream(to);
            byte[] buf = new byte[1 << 16];
            for (int k; (k = in.read(buf)) > 0; ) out.write(buf, 0, k);
            out.close();
            in.close();
            return;
        }
        to.mkdirs();
        for (String f : list) copyAssets(am, path + "/" + f, new File(to, f));
    }

    private static void deleteTree(File f) {
        File[] l = f.listFiles();
        if (l != null) for (File x : l) deleteTree(x);
        f.delete();
    }

    static void writeWav(File f, short[] pcm, int fs) {
        try {
            OutputStream o = new FileOutputStream(f);
            int data = pcm.length * 2;
            java.nio.ByteBuffer h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            h.put("RIFF".getBytes()).putInt(36 + data).put("WAVE".getBytes()).put("fmt ".getBytes()).putInt(16).putShort((short) 1)
                .putShort((short) 1).putInt(fs).putInt(fs * 2).putShort((short) 2).putShort((short) 16).put("data".getBytes()).putInt(data);
            o.write(h.array());
            java.nio.ByteBuffer d = java.nio.ByteBuffer.allocate(data).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            for (short s : pcm) d.putShort(s);
            o.write(d.array());
            o.close();
        } catch (Throwable ignored) { }
    }

    // ── the co-pilot sound (same chain as the samples you approved) ──
    static final class Fx {
        static short[] process(float[] x, int fs, boolean radio) {
            float[] y = x.clone();
            if (radio) {
                y = bq(y, hp(150, 0.707, fs)); y = bq(y, lp(5200, 0.707, fs));
                y = bq(y, shelf(180, 2, fs)); y = bq(y, peak(1700, 1.0, 3, fs)); y = bq(y, peak(3200, 1.4, 2, fs));
                y = comp(y, fs, -24, 5, 3, 90, 4);
                float g = (float) Math.pow(10, 3 / 20.0);
                for (int i = 0; i < y.length; i++) y[i] = (float) Math.tanh(y[i] * g);
                y = echo(y, fs, 7, 0.18f, 13, 0.10f);
            } else {
                y = bq(y, hp(70, 0.707, fs)); y = bq(y, shelf(140, 3, fs)); y = bq(y, peak(3000, 1.2, 2.5, fs));
                y = comp(y, fs, -20, 3, 5, 120, 2);
                y = echo(y, fs, 14, 0.10f, 27, 0.06f);
            }
            // level: speech around -18 dBFS RMS, peaks never above -1.5 dBFS
            double ss = 0; int n = 0; float pk = 1e-6f;
            for (float v : y) { float a = Math.abs(v); if (a > pk) pk = a; if (a > 0.01f) { ss += v * v; n++; } }
            double rms = n > 0 ? Math.sqrt(ss / n) : 0.1;
            float gain = (float) Math.min(0.84 / pk, 0.126 / Math.max(1e-4, rms));
            short[] o = new short[y.length];
            for (int i = 0; i < y.length; i++) o[i] = (short) Math.max(-32767, Math.min(32767, Math.round(y[i] * gain * 32767)));
            return o;
        }

        private static float[] bq(float[] x, double[] c) {
            double b0 = c[0] / c[3], b1 = c[1] / c[3], b2 = c[2] / c[3], a1 = c[4] / c[3], a2 = c[5] / c[3];
            double x1 = 0, x2 = 0, y1 = 0, y2 = 0;
            float[] y = new float[x.length];
            for (int i = 0; i < x.length; i++) {
                double v = b0 * x[i] + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
                x2 = x1; x1 = x[i]; y2 = y1; y1 = v;
                y[i] = (float) v;
            }
            return y;
        }

        private static double[] lp(double f, double q, int fs) {
            double w = 2 * Math.PI * f / fs, cs = Math.cos(w), al = Math.sin(w) / (2 * q);
            return new double[]{(1 - cs) / 2, 1 - cs, (1 - cs) / 2, 1 + al, -2 * cs, 1 - al};
        }

        private static double[] hp(double f, double q, int fs) {
            double w = 2 * Math.PI * f / fs, cs = Math.cos(w), al = Math.sin(w) / (2 * q);
            return new double[]{(1 + cs) / 2, -(1 + cs), (1 + cs) / 2, 1 + al, -2 * cs, 1 - al};
        }

        private static double[] peak(double f, double q, double db, int fs) {
            double A = Math.pow(10, db / 40), w = 2 * Math.PI * f / fs, cs = Math.cos(w), al = Math.sin(w) / (2 * q);
            return new double[]{1 + al * A, -2 * cs, 1 - al * A, 1 + al / A, -2 * cs, 1 - al / A};
        }

        private static double[] shelf(double f, double db, int fs) {
            double A = Math.pow(10, db / 40), w = 2 * Math.PI * f / fs, cs = Math.cos(w), al = Math.sin(w) / 2 * Math.sqrt(2), sa = 2 * Math.sqrt(A) * al;
            return new double[]{A * ((A + 1) - (A - 1) * cs + sa), 2 * A * ((A - 1) - (A + 1) * cs), A * ((A + 1) - (A - 1) * cs - sa),
                (A + 1) + (A - 1) * cs + sa, -2 * ((A - 1) + (A + 1) * cs), (A + 1) + (A - 1) * cs - sa};
        }

        private static float[] comp(float[] x, int fs, double thr, double ratio, double atkMs, double relMs, double makeup) {
            double at = Math.exp(-1 / (fs * atkMs / 1000)), rl = Math.exp(-1 / (fs * relMs / 1000)), env = 0;
            float[] y = new float[x.length];
            for (int i = 0; i < x.length; i++) {
                double a = Math.abs(x[i]);
                env = a > env ? at * env + (1 - at) * a : rl * env + (1 - rl) * a;
                double db = 20 * Math.log10(Math.max(env, 1e-6));
                double gr = db > thr ? (thr + (db - thr) / ratio) - db : 0;
                y[i] = (float) (x[i] * Math.pow(10, (gr + makeup) / 20));
            }
            return y;
        }

        private static float[] echo(float[] x, int fs, int ms1, float g1, int ms2, float g2) {
            int d1 = fs * ms1 / 1000, d2 = fs * ms2 / 1000;
            float[] y = new float[x.length];
            for (int i = 0; i < x.length; i++) {
                float v = x[i];
                if (i >= d1) v += g1 * x[i - d1];
                if (i >= d2) v += g2 * x[i - d2];
                y[i] = v;
            }
            return y;
        }
    }
}
