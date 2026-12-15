package com.crv.fakespotify;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

/**
 * Stand-in for Spotify in the emulator. Tracks have solid-color covers (red, green, blue, yellow) so the test can tell
 * which cover the card shows. Commands (am start-foreground-service -n com.spotify.music/com.crv.fakespotify.Player -a X):
 *   start · next · artlate (next track: title now, cover 1.5 s later) · drop (session gone for 6 s, then back) · stop
 */
public class Player extends Service {
    static final String[][] TRACKS = {{"Sky Walker", "Miguel"}, {"Song Two", "Artist Two"}, {"Song Three", "Artist Three"}, {"Song Four", "Artist Four"}};
    static final int[] COLORS = {0xFFE53935, 0xFF43A047, 0xFF1E88E5, 0xFFFDD835};
    private final Handler h = new Handler(Looper.getMainLooper());
    private MediaSession ms;
    private int idx;
    private boolean playing = true;

    private static Bitmap cover(int color) {
        Bitmap b = Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888);
        new Canvas(b).drawColor(color);
        return b;
    }

    private void meta(boolean withArt) {
        MediaMetadata.Builder m = new MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, TRACKS[idx][0])
            .putString(MediaMetadata.METADATA_KEY_ARTIST, TRACKS[idx][1])
            .putLong(MediaMetadata.METADATA_KEY_DURATION, 244000);
        if (withArt) m.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, cover(COLORS[idx]));
        ms.setMetadata(m.build());
    }

    private void state() {
        ms.setPlaybackState(new PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS)
            .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED, 68000, playing ? 1f : 0f, SystemClock.elapsedRealtime())
            .build());
        notif();
    }

    private void notif() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("p", "Playback", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "p")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(TRACKS[idx][0]).setContentText(TRACKS[idx][1])
            .setStyle(new Notification.MediaStyle().setMediaSession(ms.getSessionToken()))
            .build();
        startForeground(1, n);
    }

    private void open() {
        ms = new MediaSession(this, "Spotify");
        ms.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { playing = true; state(); }
            @Override public void onPause() { playing = false; state(); }
            @Override public void onSkipToNext() { idx = (idx + 1) % TRACKS.length; meta(true); state(); }
            @Override public void onSkipToPrevious() { idx = (idx + TRACKS.length - 1) % TRACKS.length; meta(true); state(); }
        });
        ms.setActive(true);
        meta(true);
        state();
    }

    @Override public int onStartCommand(Intent i, int f, int id) {
        String a = i != null && i.getAction() != null ? i.getAction() : "start";
        if (ms == null) open();
        if ("next".equals(a)) { idx = (idx + 1) % TRACKS.length; meta(true); state(); }
        else if ("artlate".equals(a)) {
            idx = (idx + 1) % TRACKS.length;
            meta(false); state();
            h.postDelayed(new Runnable() { public void run() { meta(true); } }, 1500);
        } else if ("drop".equals(a)) {
            ms.setActive(false); ms.release(); ms = null;
            h.postDelayed(new Runnable() { public void run() { open(); } }, 6000);
        } else if ("stop".equals(a)) { stopForeground(true); if (ms != null) ms.release(); ms = null; stopSelf(); }
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
