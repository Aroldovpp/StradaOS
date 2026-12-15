package com.stradaos.crv.companion;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Setup in 4 taps and a live status (what the stereo receives); «Share report» for troubleshooting. */
public class MainActivity extends Activity {
    private TextView status;
    private final Handler h = new Handler(Looper.getMainLooper());

    private Button button(LinearLayout l, String text, View.OnClickListener c) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(c);
        l.addView(b, new LinearLayout.LayoutParams(-1, -2));
        return b;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        // emulator tests: «am start … --ez crv_test_start true» starts the relay like the Start button (debug builds only)
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                && getIntent() != null && getIntent().getBooleanExtra("crv_test_start", false))
            try { startForegroundService(new Intent(this, RelayService.class).putExtra("why", "emulator test")); } catch (Throwable ignored) { }
        ScrollView sv = new ScrollView(this);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        int p = (int) (16 * getResources().getDisplayMetrics().density);
        l.setPadding(p, p, p, p);
        TextView intro = new TextView(this);
        intro.setTextSize(15);
        intro.setText("Sends the Spotify song you're playing through Android Auto, and the next turn from Google Maps / Waze, "
            + "to StradaOS on your stereo. It uses Bluetooth (and Wi-Fi if the phone and stereo share one). No hotspot needed. "
            + "It never starts Spotify: it follows the session that's already playing.");
        l.addView(intro);
        button(l, "1. Allow notification access", new View.OnClickListener() { public void onClick(View v) {
            startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
        }});
        TextView hint = new TextView(this);
        hint.setTextSize(12);
        hint.setText("If Android says \"Restricted setting\": Settings → Apps → StradaOS Companion → ⋮ → Allow restricted settings, then try again.");
        l.addView(hint);
        button(l, "2. Allow Bluetooth, location and notifications", new View.OnClickListener() { public void onClick(View v) { askPerms(); } });
        button(l, "3. Pick your stereo (paired Bluetooth device)", new View.OnClickListener() { public void onClick(View v) { pickStereo(); } });
        button(l, "4. Start relay (automatic from now on) / Stop", new View.OnClickListener() { public void onClick(View v) {
            Relay r = Relay.get(MainActivity.this);
            // Start once: it stays on, starts with the phone and reconnects by itself. Stop turns automatic off too.
            if (r.isRunning()) {
                r.prefs.edit().putBoolean("auto_on", false).apply();
                stopService(new Intent(MainActivity.this, RelayService.class));
            } else {
                r.prefs.edit().putBoolean("auto_on", true).apply();
                startForegroundService(new Intent(MainActivity.this, RelayService.class).putExtra("why", "started by you"));
            }
            h.postDelayed(tick, 300);
        }});
        button(l, "5. Battery: Unrestricted (so it reconnects with the phone locked)", new View.OnClickListener() { public void onClick(View v) {
            try {
                startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:" + getPackageName())));
            } catch (Throwable e) {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + getPackageName())));
            }
        }});
        button(l, "Shared places open in… (Google Maps / Waze on this phone, or the stereo)", new View.OnClickListener() { public void onClick(View v) {
            final String[] keys = {"gmaps", "waze", "stereo"};
            String[] names = {"Google Maps on this phone (Android Auto shows it)", "Waze on this phone (Android Auto shows it)", "StradaOS on the stereo (needs the stereo online)"};
            new AlertDialog.Builder(MainActivity.this).setTitle("When you share a place to StradaOS")
                .setItems(names, (d, w) -> { Relay.get(MainActivity.this).prefs.edit().putString("share_mode", keys[w]).apply(); tick.run(); })
                .show();
        }});
        button(l, "Reconnect now (troubleshooting)", new View.OnClickListener() { public void onClick(View v) {
            Relay r = Relay.get(MainActivity.this);
            if (!r.isRunning()) startForegroundService(new Intent(MainActivity.this, RelayService.class).putExtra("why", "reconnect button"));
            else r.reconnect();
            h.postDelayed(tick, 300);
        }});
        button(l, "6. Allow \"Appear on top\" (so the stereo can start routes here)", new View.OnClickListener() { public void onClick(View v) {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + getPackageName())));
        }});
        button(l, "Share report", new View.OnClickListener() { public void onClick(View v) {
            Intent i = new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "StradaOS Companion report")
                .putExtra(Intent.EXTRA_TEXT, Relay.get(MainActivity.this).report());
            startActivity(Intent.createChooser(i, "Share report"));
        }});
        status = new TextView(this);
        status.setTextSize(13);
        status.setTextIsSelectable(true);
        status.setPadding(0, p, 0, 0);
        l.addView(status);
        sv.addView(l);
        setContentView(sv);
    }

    private void askPerms() {
        List<String> want = new ArrayList<String>();
        want.add(Manifest.permission.ACCESS_FINE_LOCATION);   // phone GPS for the stereo's map
        if (Build.VERSION.SDK_INT >= 31) want.add(Manifest.permission.BLUETOOTH_CONNECT);
        if (Build.VERSION.SDK_INT >= 33) want.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!want.isEmpty()) requestPermissions(want.toArray(new String[0]), 1);
    }

    private void pickStereo() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            askPerms();
            return;
        }
        BluetoothAdapter a = ((BluetoothManager) getSystemService(BLUETOOTH_SERVICE)).getAdapter();
        if (a == null || !a.isEnabled()) { status.setText("Turn Bluetooth on first."); return; }
        Set<BluetoothDevice> bonded = a.getBondedDevices();
        final List<BluetoothDevice> list = new ArrayList<BluetoothDevice>(bonded);
        String[] names = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            String n = list.get(i).getName();
            names[i] = (n != null ? n : "?") + "  (" + list.get(i).getAddress() + ")";
        }
        new AlertDialog.Builder(this).setTitle("Which one is your stereo?")
            .setItems(names, (d, w) -> {
                Relay.get(this).prefs.edit().putString("bt_addr", list.get(w).getAddress()).apply();
                Relay.get(this).logLine("stereo set to " + names[w]);
                tick.run();
            })
            .setNegativeButton("Cancel", null).show();
    }

    private final Runnable tick = new Runnable() { public void run() {
        status.setText(Relay.get(MainActivity.this).report());
        h.removeCallbacks(this);
        h.postDelayed(this, 1000);
    }};

    @Override protected void onResume() { super.onResume(); tick.run(); }
    @Override protected void onPause() { super.onPause(); h.removeCallbacks(tick); }
}
