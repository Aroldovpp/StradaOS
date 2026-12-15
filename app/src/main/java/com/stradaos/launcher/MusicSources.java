package com.stradaos.launcher;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * CR-V: «Probar las fuentes de música» (Ajustes → Música). Solo Android 5+.
 *
 * Que el sonido salga por los parlantes no dice que StradaOS reciba la canción: cada fuente (Spotify en la pantalla,
 * el celular por Bluetooth, X-Car) puede publicar o no una sesión multimedia con título, carátula y controles. Esto
 * mira, en este momento, qué publica cada una, sin adivinar.
 */
final class MusicSources {
    private MusicSources() { }

    private static final class Src {
        String pkg, label, state = "?", song;
        boolean title, art, next, prev, play;
    }

    static boolean isXcar(String pkg, String label) { return Projection.isXcar(pkg, label); }

    static boolean isBluetooth(String pkg, String label) {
        String p = pkg == null ? "" : pkg.toLowerCase(Locale.US);
        String l = label == null ? "" : label.toLowerCase(Locale.US);
        return p.equals("com.android.bluetooth") || p.contains("bluetooth") || p.contains(".bt") || p.contains("btmusic")
            || p.contains("a2dp") || l.contains("bluetooth");
    }

    private static String label(Context c, String pkg) {
        try {
            PackageManager pm = c.getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Throwable e) { return pkg; }
    }

    private static List<Src> sessions(Context c, StringBuilder err) {
        List<Src> out = new ArrayList<Src>();
        List<MediaController> list;
        try {
            MediaSessionManager msm = (MediaSessionManager) c.getSystemService(Context.MEDIA_SESSION_SERVICE);
            list = msm.getActiveSessions(new ComponentName(c, MediaListener.class));
        } catch (Throwable e) {
            err.append(e.getClass().getSimpleName());
            return out;
        }
        if (list == null) return out;
        for (MediaController m : list) {
            Src s = new Src();
            s.pkg = m.getPackageName();
            s.label = label(c, s.pkg);
            try {
                PlaybackState p = m.getPlaybackState();
                if (p != null) {
                    int st = p.getState();
                    s.state = st == PlaybackState.STATE_PLAYING ? I18n.t("sonando") : st == PlaybackState.STATE_PAUSED ? I18n.t("en pausa")
                        : st == PlaybackState.STATE_BUFFERING ? I18n.t("cargando") : st == PlaybackState.STATE_STOPPED ? I18n.t("detenida") : "#" + st;
                    long a = p.getActions();
                    s.next = (a & PlaybackState.ACTION_SKIP_TO_NEXT) != 0;
                    s.prev = (a & PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0;
                    s.play = (a & (PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE)) != 0;
                }
            } catch (Throwable ignored) { }
            try {
                MediaMetadata md = m.getMetadata();
                if (md != null) {
                    String t = md.getString(MediaMetadata.METADATA_KEY_TITLE), ar = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
                    if (t == null) t = md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
                    s.title = t != null || ar != null;
                    if (s.title) s.song = "«" + t + "» — " + ar;
                    s.art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) != null || md.getBitmap(MediaMetadata.METADATA_KEY_ART) != null
                        || md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON) != null;
                }
            } catch (Throwable ignored) { }
            out.add(s);
        }
        return out;
    }

    private static String yes(boolean b) { return I18n.t(b ? "sí" : "no"); }

    private static void line(StringBuilder sb, Src s) {
        sb.append("\n  ").append(s.label).append(" (").append(s.pkg).append("): ").append(s.state)
          .append("\n    ").append(I18n.t("Canción")).append(": ").append(s.title ? s.song : I18n.t("no la manda"))
          .append(" · ").append(I18n.t("Carátula")).append(": ").append(yes(s.art))
          .append("\n    ").append(I18n.t("Controles")).append(": ⏮ ").append(yes(s.prev)).append(" · ⏯ ").append(yes(s.play)).append(" · ⏭ ").append(yes(s.next));
    }

    /** El informe, para mostrarlo y guardarlo. */
    static String report(Context c) {
        StringBuilder sb = new StringBuilder();
        boolean access = Modern.notificationAccess(c);
        sb.append(I18n.t("Acceso a notificaciones")).append(": ").append(access ? I18n.t("SÍ") : I18n.t("NO"))
          .append(" · ").append(I18n.t("lector conectado")).append(": ").append(yes(MediaListener.connected));
        if (!access) {
            sb.append("\n\n").append(I18n.t("Sin ese permiso StradaOS no ve ninguna app: ni Spotify, ni Bluetooth, ni X-Car. Actívalo en Ajustes → Música → «Música de cualquier app». En Android 13 o más nuevo, si sale «Ajuste restringido», ve a Ajustes de Android → Apps → StradaOS → ⋮ → «Permitir ajustes restringidos» y vuelve a intentarlo."));
            return sb.toString();
        }
        StringBuilder err = new StringBuilder();
        List<Src> all = sessions(c, err);
        if (err.length() > 0) sb.append("\n").append(I18n.t("No se pudo leer las sesiones")).append(": ").append(err);

        List<Src> spotify = new ArrayList<Src>(), bt = new ArrayList<Src>(), xcar = new ArrayList<Src>(), other = new ArrayList<Src>();
        Set<String> withSession = new HashSet<String>();
        for (Src s : all) {
            withSession.add(s.pkg);
            if (NowPlaying.SPOTIFY.equals(s.pkg)) spotify.add(s);
            else if (isXcar(s.pkg, s.label)) xcar.add(s);
            else if (isBluetooth(s.pkg, s.label)) bt.add(s);
            else other.add(s);
        }

        sb.append("\n\n1) ").append(I18n.t("Spotify en esta pantalla"));
        if (spotify.isEmpty()) sb.append("\n  ").append(I18n.t("Sin sesión: Spotify está cerrada o todavía no publica nada"));
        for (Src s : spotify) line(sb, s);

        sb.append("\n\n2) ").append(I18n.t("Celular por Bluetooth"));
        if (bt.isEmpty()) sb.append("\n  ").append(I18n.t("Ninguna sesión de Bluetooth en la pantalla"));
        for (Src s : bt) line(sb, s);
        sb.append("\n  ").append(I18n.t("Avisos AVRCP del sistema")).append(": ");
        if (NowPlaying.avrcpAt == 0) sb.append(I18n.t("ninguno"));
        else sb.append(NowPlaying.avrcpCount).append(", ").append(I18n.t("el último hace {} s").replace("{}", String.valueOf((SystemClock.elapsedRealtime() - NowPlaying.avrcpAt) / 1000)))
            .append(": ").append(NowPlaying.avrcpLast);

        sb.append("\n\n3) ").append(I18n.t("X-Car (Android Auto del celular)"));
        if (xcar.isEmpty()) sb.append("\n  ").append(I18n.t("X-Car no publica una sesión multimedia"));
        for (Src s : xcar) line(sb, s);
        String pn = PhoneNotif.describe();
        sb.append("\n  ").append(I18n.t("Notificación del celular (X-Car / Android Auto)")).append(": ").append(pn != null ? pn : I18n.t("ninguna"));
        boolean xSession = !xcar.isEmpty() || PhoneNotif.token != null;
        boolean xTitle = PhoneNotif.title != null;
        for (Src s : xcar) if (s.title) xTitle = true;
        sb.append("\n  → ").append(I18n.t(xSession ? "Resultado: StradaOS usa la sesión del celular (canción, carátula, tiempo y botones)."
            : xTitle ? "Resultado: solo el título. La tarjeta lo muestra con carátula vacía y sus botones aprietan los de la notificación."
            : "Resultado: X-Car no comparte nada que StradaOS pueda leer."));
        List<String> xNotif = new ArrayList<String>();
        synchronized (Projection.mediaApps) {
            for (String p : Projection.mediaApps) if (isXcar(p, label(c, p))) xNotif.add(p);
        }
        for (String p : xNotif) if (!withSession.contains(p))
            sb.append("\n  ").append(I18n.t("Tiene notificación multimedia, pero sin sesión: StradaOS no puede leer la canción ni mandarle botones")).append(" (").append(p).append(")");

        if (!other.isEmpty()) {
            sb.append("\n\n").append(I18n.t("Otras apps con sesión"));
            for (Src s : other) line(sb, s);
        }
        List<String> notifOnly = new ArrayList<String>();
        synchronized (Projection.mediaApps) {
            for (String p : Projection.mediaApps) if (!withSession.contains(p) && !xNotif.contains(p)) notifOnly.add(label(c, p) + " (" + p + ")");
        }
        if (!notifOnly.isEmpty()) sb.append("\n\n").append(I18n.t("Notificación multimedia sin sesión")).append(": ").append(notifOnly);

        sb.append("\n\n").append(I18n.t("Cómo leerlo: haz la prueba con la música sonando desde esa fuente. «Canción: no la manda» o ninguna sesión = esa fuente no le da los datos a StradaOS, aunque se oiga por los parlantes."));
        return sb.toString();
    }

    /** Lo guarda en StradaDiag/fuentes-musica.txt. Devuelve el archivo o null. */
    static java.io.File save(String text) {
        try {
            java.io.File d = new java.io.File(Canal.PLAY ? Store.root() : android.os.Environment.getExternalStorageDirectory(), "StradaDiag");
            d.mkdirs();
            java.io.File f = new java.io.File(d, "fuentes-musica.txt");
            java.io.FileOutputStream o = new java.io.FileOutputStream(f);
            try { o.write(text.getBytes("UTF-8")); } finally { o.close(); }
            return f;
        } catch (Throwable e) { return null; }
    }
}
