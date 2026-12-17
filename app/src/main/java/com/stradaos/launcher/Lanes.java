package com.stradaos.launcher;

import android.content.Context;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;

/**
 * CR-V: offline lane pack (OpenStreetMap turn:lanes for Maryland and Delaware, made at build time, ODbL).
 * Fills Step.lanes for routes that don't bring lanes (StradaOS's offline routes), in the same format as OSRM's lanes:
 * lanes left to right, each with its arrows, and LANE_VALID on the ones to use. Nothing is guessed: if the junction has
 * no lane data, or no lane fits the turn, the step keeps no lanes and the usual turn arrow and distance are shown.
 */
final class Lanes {
    private static final double CELL = 0.005;   // ~500 m
    private static volatile boolean loaded;
    private static final List<String[]> tags = new ArrayList<String[]>();   // {forward, backward}
    private static final List<double[]> geom = new ArrayList<double[]>();   // lat0, lon0, lat1, lon1…
    private static final HashMap<Long, List<int[]>> grid = new HashMap<Long, List<int[]>>();   // {way, segment}
    static volatile int lastFilled, lastTried;

    private static long key(int a, int b) { return ((long) a << 32) | (b & 0xffffffffL); }

    static synchronized void load(Context c) {
        if (loaded) return;
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(c.getAssets().open("lanes/lanes.txt"), "UTF-8"), 1 << 16);
            for (String l; (l = r.readLine()) != null; ) {
                String[] f = l.split("\t", -1);
                if (f.length < 3) continue;
                String[] cs = f[2].split(";");
                double[] g = new double[cs.length * 2];
                double la = 0, lo = 0;
                for (int i = 0; i < cs.length; i++) {     // delta-coded, 1e-5 degrees
                    int k = cs[i].indexOf(',');
                    la += Integer.parseInt(cs[i].substring(0, k)) / 1e5;
                    lo += Integer.parseInt(cs[i].substring(k + 1)) / 1e5;
                    g[2 * i] = la; g[2 * i + 1] = lo;
                }
                int w = tags.size();
                tags.add(new String[]{f[0], f[1]});
                geom.add(g);
                for (int i = 0; i + 3 < g.length; i += 2) {
                    int a0 = (int) Math.floor(g[i] / CELL), b0 = (int) Math.floor(g[i + 1] / CELL);
                    int a1 = (int) Math.floor(g[i + 2] / CELL), b1 = (int) Math.floor(g[i + 3] / CELL);
                    for (int a = Math.min(a0, a1); a <= Math.max(a0, a1); a++)
                        for (int b = Math.min(b0, b1); b <= Math.max(b0, b1); b++) {
                            List<int[]> cell = grid.get(key(a, b));
                            if (cell == null) grid.put(key(a, b), cell = new ArrayList<int[]>());
                            cell.add(new int[]{w, i / 2});
                        }
                }
            }
            r.close();
            Guard.log("PRUEBA carriles: paquete cargado, vías=" + tags.size());
        } catch (Throwable e) {
            Guard.log("PRUEBA carriles: sin paquete (" + e + ")");
        }
        loaded = true;
    }

    /** Puts lanes on the route's steps that have none. Safe to call on any thread. */
    static void fill(Context c, Nav.Route r) {
        if (r == null || r.pts == null || r.stepPtIdx == null) return;
        load(c);
        int filled = 0, tried = 0;
        for (int i = 1; i < r.steps.size() && i < r.stepPtIdx.length; i++) {
            Nav.Step st = r.steps.get(i);
            // lanes only before real turns, exits and splits (not on «keep straight / road changes name»)
            if (st.lanes != null || st.icon == 9 || st.icon == 8 || st.icon == 0 || st.merge) continue;
            tried++;
            int[] l = forStep(r, r.stepPtIdx[i], st.icon);
            if (l != null) { st.lanes = l; filled++; }
        }
        lastFilled = filled; lastTried = tried;
        tlog(c, "carriles: ruta con " + tried + " maniobras, " + filled + " con carriles");
    }

    private static int[] forStep(Nav.Route r, int idx, int icon) {
        int n = r.pts.length / 2;
        if (idx <= 0 || idx >= n) return null;
        double mLat = r.pts[2 * idx], mLon = r.pts[2 * idx + 1];
        // a point ~20 m before the maneuver along the route, and the direction we arrive in
        int j = idx;
        double back = 0;
        while (j > 0 && back < 20) { back += dist(r.pts[2 * j], r.pts[2 * j + 1], r.pts[2 * j - 2], r.pts[2 * j - 1]); j--; }
        double pLat = r.pts[2 * j], pLon = r.pts[2 * j + 1];
        if (j == idx) return null;
        double inBr = bearing(pLat, pLon, mLat, mLon);
        double qLat = (pLat + mLat) / 2, qLon = (pLon + mLon) / 2;
        int a = (int) Math.floor(qLat / CELL), b = (int) Math.floor(qLon / CELL);
        String best = null;
        double bestD = 25;   // metres
        java.util.HashSet<String> seen = new java.util.HashSet<String>();
        for (int da = -1; da <= 1; da++) for (int db = -1; db <= 1; db++) {
            List<int[]> cell = grid.get(key(a + da, b + db));
            if (cell == null) continue;
            for (int[] ws : cell) {
                double[] g = geom.get(ws[0]);
                int s = ws[1];
                double d = segDist(qLat, qLon, g[2 * s], g[2 * s + 1], g[2 * s + 2], g[2 * s + 3]);
                if (d >= bestD) continue;
                double sb = bearing(g[2 * s], g[2 * s + 1], g[2 * s + 2], g[2 * s + 3]);
                double diff = Math.abs(((sb - inBr) % 360 + 540) % 360 - 180);
                String[] t = tags.get(ws[0]);
                String lanes = diff < 35 ? t[0] : diff > 145 ? t[1] : null;
                if (lanes == null || lanes.length() == 0) continue;
                // OSM lanes describe the approach to the END of that way (in the direction of travel): only use them
                // when this maneuver is at that end, like the routers do
                int last = g.length / 2 - 1, endI = diff < 35 ? last : 0;
                if (dist(mLat, mLon, g[2 * endI], g[2 * endI + 1]) > 20) continue;
                seen.add(lanes);
                best = lanes;
                bestD = d;
            }
        }
        if (seen.size() > 1) return null;   // two different lane sets could apply: unclear, show the turn alone
        return best == null ? null : masks(best, icon);
    }

    /** «left|through|through;right» + the turn icon → lane masks with LANE_VALID on the lanes to use (or null). */
    static int[] masks(String lanes, int icon) {
        String[] ls = lanes.split("\\|", -1);
        if (ls.length < 2 || ls.length > 8) return null;
        int want;
        switch (icon) {
            case 0: want = Nav.LANE_STRAIGHT; break;
            case 1: want = Nav.LANE_SLIGHT_RIGHT; break;
            case 2: want = Nav.LANE_RIGHT; break;
            case 3: want = Nav.LANE_SHARP_RIGHT | Nav.LANE_RIGHT; break;
            case 4: want = Nav.LANE_UTURN; break;
            case 5: want = Nav.LANE_SHARP_LEFT | Nav.LANE_LEFT; break;
            case 6: want = Nav.LANE_LEFT; break;
            case 7: want = Nav.LANE_SLIGHT_LEFT; break;
            default: return null;
        }
        int[] out = new int[ls.length];
        boolean marked = false;
        for (int i = 0; i < ls.length; i++) {
            int m = 0;
            for (String t : ls[i].toLowerCase(Locale.US).split(";")) {
                t = t.trim();
                if (t.equals("through")) m |= Nav.LANE_STRAIGHT;
                else if (t.equals("left")) m |= Nav.LANE_LEFT;
                else if (t.equals("slight_left")) m |= Nav.LANE_SLIGHT_LEFT;
                else if (t.equals("sharp_left")) m |= Nav.LANE_SHARP_LEFT;
                else if (t.equals("right")) m |= Nav.LANE_RIGHT;
                else if (t.equals("slight_right")) m |= Nav.LANE_SLIGHT_RIGHT;
                else if (t.equals("sharp_right")) m |= Nav.LANE_SHARP_RIGHT;
                else if (t.equals("reverse")) m |= Nav.LANE_UTURN;
                else if (t.equals("merge_to_left") || t.equals("merge_to_right")) m |= Nav.LANE_STRAIGHT;
            }
            if (m != 0) marked = true;
            out[i] = m;
        }
        if (!marked) return null;   // lanes without arrows: no lane data for this junction
        // an exit or fork drawn as plain «right» in the map still counts for a slight right (and left the same)
        int alt = want == Nav.LANE_SLIGHT_RIGHT ? Nav.LANE_RIGHT : want == Nav.LANE_SLIGHT_LEFT ? Nav.LANE_LEFT
            : want == Nav.LANE_RIGHT ? Nav.LANE_SLIGHT_RIGHT : want == Nav.LANE_LEFT ? Nav.LANE_SLIGHT_LEFT : 0;
        boolean any = false;
        for (int i = 0; i < out.length; i++) if ((out[i] & want) != 0) { out[i] |= Nav.LANE_VALID; any = true; }
        if (!any && alt != 0) for (int i = 0; i < out.length; i++) if ((out[i] & alt) != 0) { out[i] |= Nav.LANE_VALID; any = true; }
        // a split where the route keeps the «through» side (slight left/right with no lane marked that way)
        if (!any && (icon == 1 || icon == 7)) for (int i = 0; i < out.length; i++) if ((out[i] & Nav.LANE_STRAIGHT) != 0) { out[i] |= Nav.LANE_VALID; any = true; }
        if (!any) return null;   // no lane fits this turn: don't guess
        for (int i = 0; i < out.length; i++) if (out[i] == 0) out[i] = Nav.LANE_STRAIGHT;   // unmarked lane: shown as straight, not lit
        return out;
    }

    /** Drive/lane events for the tests (own file: the main log is kept short). */
    static synchronized void tlog(Context c, String line) {
        Guard.log("PRUEBA " + line);
        try {
            java.io.File f = new java.io.File(c.getFilesDir(), "drive-log.txt");
            if (f.length() > 256 * 1024) f.delete();
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            w.write(line + "\n");
            w.close();
        } catch (Throwable ignored) { }
    }

    static String describe(int[] l) {
        if (l == null) return "none";
        StringBuilder b = new StringBuilder();
        for (int m : l) {
            if (b.length() > 0) b.append('|');
            b.append((m & Nav.LANE_VALID) != 0 ? "*" : "").append(m & 255);
        }
        return b.toString();
    }

    private static double dist(double la1, double lo1, double la2, double lo2) {
        double dy = (la2 - la1) * 111320, dx = (lo2 - lo1) * 111320 * Math.cos(Math.toRadians(la1));
        return Math.sqrt(dx * dx + dy * dy);
    }

    private static double bearing(double la1, double lo1, double la2, double lo2) {
        double dy = la2 - la1, dx = (lo2 - lo1) * Math.cos(Math.toRadians(la1));
        return (Math.toDegrees(Math.atan2(dx, dy)) + 360) % 360;
    }

    private static double segDist(double la, double lo, double a1, double o1, double a2, double o2) {
        double k = Math.cos(Math.toRadians(la)) * 111320, m = 111320;
        double px = (lo - o1) * k, py = (la - a1) * m, vx = (o2 - o1) * k, vy = (a2 - a1) * m;
        double l2 = vx * vx + vy * vy, t = l2 > 0 ? Math.max(0, Math.min(1, (px * vx + py * vy) / l2)) : 0;
        double dx = px - t * vx, dy = py - t * vy;
        return Math.sqrt(dx * dx + dy * dy);
    }
}
