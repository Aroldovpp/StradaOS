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
            if (Build.VERSION.SDK_INT >= 29) {
                // with location allowed, also as a location service so the phone GPS keeps flowing with the screen locked
                boolean loc = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                try {
                    startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE | (loc ? ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION : 0));
                } catch (Throwable e) {
                    startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
                    Relay.get(this).logLine("phone GPS only while the app is open (Android blocked location in background start)");
                }
            } else startForeground(1, n);
        } catch (Throwable e) {
            Relay.get(this).lastErr = "foreground service: " + e;
        }
        Relay r = Relay.get(this);
        r.start();
        watch();
        String why = intent != null ? intent.getStringExtra("why") : null;
        r.kick(why != null ? why : "service started");
        return START_STICKY;   // Android restarts it if it has to stop it
    }

    // ── automatic reconnection: react to the stereo's Bluetooth and to Wi-Fi changes ──
    private android.content.BroadcastReceiver acl;
    private android.net.ConnectivityManager.NetworkCallback wifiCb;

    private void watch() {
        final Relay r = Relay.get(this);
        if (acl == null) {
            acl = new android.content.BroadcastReceiver() {
                @Override public void onReceive(android.content.Context c, Intent i) {
                    String a = i.getAction();
                    if (android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED.equals(a)) {
                        if (i.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1) == android.bluetooth.BluetoothAdapter.STATE_ON) r.kick("Bluetooth turned on");
                        return;
                    }
                    android.bluetooth.BluetoothDevice d = i.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE);
                    String saved = r.prefs.getString("bt_addr", null);
                    if (d == null || saved == null || !saved.equalsIgnoreCase(d.getAddress())) return;
                    if (android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED.equals(a)) { r.stereoAcl = true; r.kick("stereo's Bluetooth connected"); }
                    else { r.stereoAcl = false; r.logLine("stereo's Bluetooth disconnected (car off?)"); }
                }
            };
            android.content.IntentFilter f = new android.content.IntentFilter(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED);
            f.addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_DISCONNECTED);
            f.addAction(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(acl, f, RECEIVER_EXPORTED); else registerReceiver(acl, f);
        }
        if (wifiCb == null) {
            try {
                android.net.ConnectivityManager cm = getSystemService(android.net.ConnectivityManager.class);
                wifiCb = new android.net.ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(android.net.Network n) { r.kick("joined a Wi-Fi network"); }
                };
                cm.registerNetworkCallback(new android.net.NetworkRequest.Builder()
                    .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI).build(), wifiCb);
            } catch (Throwable e) { wifiCb = null; }
        }
    }

    @Override public void onDestroy() {
        try { if (acl != null) unregisterReceiver(acl); } catch (Throwable ignored) { }
        try { if (wifiCb != null) getSystemService(android.net.ConnectivityManager.class).unregisterNetworkCallback(wifiCb); } catch (Throwable ignored) { }
        acl = null;
        wifiCb = null;
        Relay.get(this).stop();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
