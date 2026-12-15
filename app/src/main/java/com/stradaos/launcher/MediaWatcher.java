package com.stradaos.launcher;

import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.List;

/** Pista en reproducción en Android 5+: cualquier app de música, Android Auto/CarPlay nativos, Bluetooth del sistema. */
public class MediaWatcher {
    private static MediaWatcher instance;
    private final Context ctx;
    private final NowPlaying.Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private MediaSessionManager msm;
    private MediaController current;
    /** Todas las sesiones activas, cada una con su escucha: si otra app empieza a sonar (p. ej. un video que
     *  se puso en segundo plano), el reproductor pasa a ella aunque la lista de sesiones no haya cambiado. */
    private final List<MediaController> all = new ArrayList<MediaController>();
    private final List<MediaController.Callback> allCb = new ArrayList<MediaController.Callback>();

    public MediaWatcher(Context c, NowPlaying.Listener l) {
        ctx = c.getApplicationContext();
        listener = l;
        instance = this;
    }

    static void kick(Context c) { if (instance != null) instance.start(); }

    public boolean start() {
        try {
            msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            ComponentName cn = new ComponentName(ctx, MediaListener.class);
            // CR-V: si Android soltó el lector de notificaciones (pasa en pantallas que cierran apps en segundo plano),
            // se le pide volver a conectarlo. Sin él, la lista de sesiones deja de avisar y la tarjeta queda vieja.
            if (android.os.Build.VERSION.SDK_INT >= 24 && !MediaListener.connected && Modern.notificationAccess(ctx)) {
                try { android.service.notification.NotificationListenerService.requestRebind(cn); } catch (Throwable ignored) { }
            }
            msm.removeOnActiveSessionsChangedListener(sessions);
            msm.addOnActiveSessionsChangedListener(sessions, cn);
            pick(msm.getActiveSessions(cn));
            return true;
        } catch (Throwable e) {
            return false;   // sin "Acceso a notificaciones"
        }
    }

    public void stop() {
        try { if (msm != null) msm.removeOnActiveSessionsChangedListener(sessions); } catch (Throwable ignored) { }
        if (current != null) try { current.unregisterCallback(cb); } catch (Throwable ignored) { }
        current = null;
        watchAll(null);
    }

    private static boolean playing(MediaController m) {
        try {
            PlaybackState st = m.getPlaybackState();
            return st != null && (st.getState() == PlaybackState.STATE_PLAYING || st.getState() == PlaybackState.STATE_BUFFERING);
        } catch (Throwable e) { return false; }
    }

    /** CR-V: Ajustes → Música → «Preferir Spotify». */
    private boolean preferSpotify() {
        try { return ctx.getSharedPreferences("launcher", 0).getBoolean("prefer_spotify", false); }
        catch (Throwable e) { return false; }
    }

    private static boolean isSpotify(MediaController m) {
        try { return m != null && NowPlaying.SPOTIFY.equals(m.getPackageName()); } catch (Throwable e) { return false; }
    }

    private static boolean hasSong(MediaController m) {
        try {
            MediaMetadata md = m.getMetadata();
            return md != null && (md.getString(MediaMetadata.METADATA_KEY_TITLE) != null || md.getString(MediaMetadata.METADATA_KEY_ARTIST) != null);
        } catch (Throwable e) { return false; }
    }

    private static boolean same(MediaController a, MediaController b) {
        try { return a != null && b != null && a.getSessionToken().equals(b.getSessionToken()); } catch (Throwable e) { return false; }
    }

    /** Escucha el estado de todas las sesiones (no solo la que se muestra). */
    private void watchAll(List<MediaController> list) {
        for (int i = 0; i < all.size(); i++) try { all.get(i).unregisterCallback(allCb.get(i)); } catch (Throwable ignored) { }
        all.clear();
        allCb.clear();
        if (list == null) return;
        for (final MediaController m : list) {
            MediaController.Callback c = new MediaController.Callback() {
                public void onPlaybackStateChanged(PlaybackState st) {
                    if (st == null || st.getState() != PlaybackState.STATE_PLAYING || same(current, m)) return;
                    // CR-V «Preferir Spotify»: si Spotify suena, nadie se la quita; si Spotify empieza a sonar, pasa a ella
                    if (preferSpotify()) {
                        if (isSpotify(current) && playing(current)) return;
                        if (isSpotify(m)) { switchTo(m); return; }
                    }
                    // otra app empezó a sonar y la que se muestra no: pasar a la que suena
                    if (current == null || !playing(current)) switchTo(m);
                }
            };
            try { m.registerCallback(c, ui); all.add(m); allCb.add(c); } catch (Throwable ignored) { }
        }
    }

    private void switchTo(MediaController best) {
        if (current != null && best != null && same(current, best)) { emit(); return; }
        boolean changed = current != null;
        if (current != null) try { current.unregisterCallback(cb); } catch (Throwable ignored) { }
        current = best;
        shownSong = false;
        // CR-V: al cambiar de app, primero se borra lo de la anterior (antes, si la nueva no traía canción, se quedaba
        // el título y la carátula de la otra app)
        if (changed && best != null) emitClear();
        if (current != null) try { current.registerCallback(cb, ui); } catch (Throwable ignored) { }
        emit();
    }

    private final MediaSessionManager.OnActiveSessionsChangedListener sessions = new MediaSessionManager.OnActiveSessionsChangedListener() {
        public void onActiveSessionsChanged(List<MediaController> list) { pick(list); }
    };

    private void pick(List<MediaController> list) {
        watchAll(list);
        MediaController best = null;
        if (list != null) {
            // CR-V «Preferir Spotify»: su sesión manda mientras exista, salvo que esté en pausa y otra app esté sonando
            if (preferSpotify()) {
                MediaController sp = null;
                boolean otherPlaying = false;
                for (MediaController m : list) {
                    if (isSpotify(m)) { if (sp == null) sp = m; }
                    else if (playing(m)) otherPlaying = true;
                }
                if (sp != null && (playing(sp) || !otherPlaying)) best = sp;
            }
            if (best == null) for (MediaController m : list) if (playing(m)) { best = m; break; }
            // nada suena: se mantiene la que se mostraba si sigue activa
            if (best == null && current != null)
                for (MediaController m : list) if (same(m, current)) { best = m; break; }
            // CR-V: si no, la primera con canción (las apps del equipo publican sesiones vacías que dejaban «Nada sonando»)
            if (best == null) for (MediaController m : list) if (hasSong(m)) { best = m; break; }
            if (best == null && !list.isEmpty()) best = list.get(0);
        }
        switchTo(best);
    }

    /** CR-V: true si la app tiene una sesión multimedia activa (p. ej. Spotify abierta). */
    public boolean hasPackage(String pkg) {
        return find(pkg) != null;
    }

    /** CR-V: paquete de la sesión que se muestra, o null. */
    public String currentPackage() {
        try { return current != null ? current.getPackageName() : null; } catch (Throwable e) { return null; }
    }

    private MediaController find(String pkg) {
        if (pkg == null) return null;
        try {
            if (current != null && pkg.equals(current.getPackageName())) return current;
        } catch (Throwable ignored) { }
        for (MediaController m : all) try { if (pkg.equals(m.getPackageName())) return m; } catch (Throwable ignored) { }
        try {
            List<MediaController> list = msm.getActiveSessions(new ComponentName(ctx, MediaListener.class));
            if (list != null) for (MediaController m : list) if (pkg.equals(m.getPackageName())) return m;
        } catch (Throwable ignored) { }
        return null;
    }

    /** Para el diagnóstico: cada sesión multimedia activa (app, estado, canción). «*» = la que se muestra. */
    static String report() {
        MediaWatcher w = instance;
        if (w == null) return "el lector no arrancó";
        List<MediaController> list;
        try {
            list = w.msm.getActiveSessions(new ComponentName(w.ctx, MediaListener.class));
        } catch (Throwable e) {
            return "sin acceso (" + e.getClass().getSimpleName() + ")";
        }
        if (list == null || list.isEmpty()) return "ninguna (ninguna app publica lo que suena)";
        StringBuilder sb = new StringBuilder(list.size() + "");
        for (MediaController m : list) {
            boolean cur = w.current != null && w.current.getSessionToken().equals(m.getSessionToken());
            String st = "?";
            try {
                PlaybackState p = m.getPlaybackState();
                if (p != null) st = p.getState() == PlaybackState.STATE_PLAYING ? "sonando"
                    : p.getState() == PlaybackState.STATE_PAUSED ? "en pausa"
                    : p.getState() == PlaybackState.STATE_BUFFERING ? "cargando" : "estado " + p.getState();
            } catch (Throwable ignored) { }
            String song = "sin datos de la canción";
            try {
                MediaMetadata md = m.getMetadata();
                if (md != null) {
                    String t = md.getString(MediaMetadata.METADATA_KEY_TITLE), a = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
                    if (t != null || a != null) song = "«" + t + "» — " + a;
                    // CR-V: ¿trae carátula? (para saber qué fuente la da: Spotify en la pantalla, Bluetooth, X-Car…)
                    boolean art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) != null || md.getBitmap(MediaMetadata.METADATA_KEY_ART) != null
                        || md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON) != null;
                    song += art ? " · con carátula" : " · sin carátula";
                }
            } catch (Throwable ignored) { }
            sb.append("\n  ").append(cur ? "* " : "· ").append(m.getPackageName()).append(": ").append(st).append(", ").append(song);
        }
        return sb.toString();
    }

    /** true si hay una sesión activa de cualquier app (aunque esté en pausa). */
    public boolean hasSession() { return current != null; }

    private final MediaController.Callback cb = new MediaController.Callback() {
        public void onMetadataChanged(MediaMetadata m) { emit(); }
        public void onPlaybackStateChanged(PlaybackState s) { emit(); }
        public void onSessionDestroyed() { start(); }
    };

    /** CR-V: true cuando la sesión que se muestra ya mandó una canción (para no poner el nombre de la app encima). */
    private boolean shownSong;

    private void emitClear() {
        NowPlaying.Track t = new NowPlaying.Track();
        t.origin = "ms";
        t.clear = true;
        t.artSet = true;
        listener.onTrack(t);
    }

    private void emit() {
        final NowPlaying.Track t = new NowPlaying.Track();
        t.origin = "ms";
        if (current == null) {
            t.clear = true;
            t.artSet = true;
        } else {
            try { t.pkg = current.getPackageName(); } catch (Throwable ignored) { }
            try {
                t.source = String.valueOf(ctx.getPackageManager().getApplicationLabel(
                        ctx.getPackageManager().getApplicationInfo(current.getPackageName(), 0)));
            } catch (Throwable e) { t.source = current.getPackageName(); }
            MediaMetadata m = current.getMetadata();
            if (m != null) {
                t.title = m.getString(MediaMetadata.METADATA_KEY_TITLE);
                if (t.title == null) t.title = m.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
                t.artist = m.getString(MediaMetadata.METADATA_KEY_ARTIST);
                if (t.artist == null) t.artist = m.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
                t.album = m.getString(MediaMetadata.METADATA_KEY_ALBUM);
                long d = m.getLong(MediaMetadata.METADATA_KEY_DURATION);
                if (d > 0) t.durationMs = d;
                Bitmap art = m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (art == null) art = m.getBitmap(MediaMetadata.METADATA_KEY_ART);
                if (art == null) art = m.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                t.art = art;
                t.artSet = true;
            }
            if (t.title != null || t.artist != null) shownSong = true;
            else if (!shownSong) {
                // CR-V: la app aún no manda la canción (Spotify recién abierta): su nombre y la carátula vacía, no
                // «Nada sonando» ni la canción de otra fuente
                t.title = t.source;
                t.artist = "";
                t.art = null;
                t.artSet = true;
            }
            PlaybackState st = current.getPlaybackState();
            if (st != null) {
                t.playing = st.getState() == PlaybackState.STATE_PLAYING || st.getState() == PlaybackState.STATE_BUFFERING;
                long pos = st.getPosition();
                if (pos >= 0) {
                    if (t.playing && st.getLastPositionUpdateTime() > 0)
                        pos += (long) ((SystemClock.elapsedRealtime() - st.getLastPositionUpdateTime()) * st.getPlaybackSpeed());
                    t.positionMs = pos;
                }
            }
        }
        listener.onTrack(t);
    }

    /** Controles: 1 siguiente, -1 anterior, 0 play/pausa. Devuelve false si no hay sesión. */
    public boolean command(int which) {
        return command(which, null);
    }

    /**
     * CR-V: los botones van a la sesión de la app que muestra la tarjeta (pkg); si es null, a la que se muestra.
     * Antes iban siempre a la sesión elegida aquí, aunque la tarjeta mostrara otra fuente.
     */
    public boolean command(int which, String pkg) {
        MediaController c = pkg != null ? find(pkg) : current;
        if (c == null) return false;
        MediaController.TransportControls tc = c.getTransportControls();
        if (which == 1) tc.skipToNext();
        else if (which == -1) tc.skipToPrevious();
        else if (playing(c)) tc.pause();   // también «cargando» (Spotify DJ entre canciones): antes mandaba play
        else tc.play();
        return true;
    }
}
