package com.stradaos.crv.companion;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/** Keeps the relay alive while driving (foreground service with a small notification). */
public class RelayService extends Service {
    static final String CH = "relay";

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CH, "Relay to the stereo", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CH)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("StradaOS Companion")
            .setContentText("Sending Spotify and directions to the stereo")
            .setContentIntent(open)
            .setOngoing(true)
            .build();
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            else startForeground(1, n);
        } catch (Throwable e) {
            Relay.get(this).lastErr = "foreground service: " + e;
        }
        Relay.get(this).start();
        return START_STICKY;
    }

    @Override public void onDestroy() {
        Relay.get(this).stop();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
