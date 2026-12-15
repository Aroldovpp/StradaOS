package com.stradaos.crv.companion;

import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

/** Notification access: needed to read Spotify's media session and the Google Maps / Waze navigation notification. */
public class PhoneListener extends NotificationListenerService {
    static volatile boolean connected;

    @Override public void onListenerConnected() {
        connected = true;
        Relay r = Relay.get(this);
        r.listenerReady();
        try {
            StatusBarNotification[] a = getActiveNotifications();
            if (a != null) for (StatusBarNotification n : a) r.onNotif(n);
        } catch (Throwable ignored) { }
    }

    @Override public void onListenerDisconnected() { connected = false; }

    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        try { Relay.get(this).onNotif(sbn); } catch (Throwable ignored) { }
    }

    @Override public void onNotificationRemoved(StatusBarNotification sbn) {
        try { Relay.get(this).onNotifRemoved(sbn); } catch (Throwable ignored) { }
    }
}
