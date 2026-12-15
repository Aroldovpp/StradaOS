package com.stradaos.crv.companion;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Automatic Companion connection: after the one-time setup (Start pressed once), the relay starts by itself when the
 * phone boots, when this app is updated, and when the saved stereo's Bluetooth connects. No need to open the app.
 */
public class AutoStart extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        Relay r = Relay.get(c);
        if (!r.prefs.getBoolean("auto_on", false)) return;
        String a = i.getAction();
        String why = a;
        if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(a)) {
            BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            String saved = r.prefs.getString("bt_addr", null);
            if (d == null || saved == null || !saved.equalsIgnoreCase(d.getAddress())) return;
            r.stereoAcl = true;
            why = "stereo's Bluetooth connected";
            if (r.isRunning()) { r.kick(why); return; }
        }
        try {
            c.startForegroundService(new Intent(c, RelayService.class).putExtra("why", why));
        } catch (Throwable e) {
            // Android blocks starting it from the background unless battery is «Unrestricted»: noted for the report
            r.lastErr = "auto start blocked (" + e.getClass().getSimpleName() + "): set battery to Unrestricted";
            r.logLine(r.lastErr);
        }
    }
}
