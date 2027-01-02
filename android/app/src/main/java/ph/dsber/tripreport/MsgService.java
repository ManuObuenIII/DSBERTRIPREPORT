package ph.dsber.tripreport;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.os.Build;
import android.service.notification.StatusBarNotification;

import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import java.util.Map;

/**
 * Messages from the DSBER server (new chat message, budget sent, maintenance notice) shown as a notification,
 * also when the app is closed. The server sends them to this phone's address (token), which the page hands to the
 * server after login (AndroidTrip.pushToken).
 */
public class MsgService extends FirebaseMessagingService {

    static final String CHANNEL = "msgs", PREFS = "push", TAG = "msg";

    static String token(Context c) {
        return c.getSharedPreferences(PREFS, MODE_PRIVATE).getString("token", "");
    }

    /** Asks Google for this phone's address and keeps it. Phones without Google Play services simply have none. */
    static void fetchToken(final Context c) {
        try {
            final Context app = c.getApplicationContext();
            FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
                try {
                    if (task.isSuccessful() && task.getResult() != null)
                        app.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("token", task.getResult()).apply();
                } catch (Exception ignored) { }
            });
        } catch (Throwable ignored) { }
    }

    static void channel(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null || nm.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Messages", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("Chat messages and notices from the office");
        ch.enableVibration(true);
        ch.setVibrationPattern(new long[]{0, 250, 150, 250});
        ch.setShowBadge(true);
        ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        ch.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build());
        nm.createNotificationChannel(ch);
    }

    /** The app is on screen again: its message notifications have been seen. */
    static void clear(Context c) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            for (StatusBarNotification n : nm.getActiveNotifications()) if (TAG.equals(n.getTag())) nm.cancel(TAG, n.getId());
        } catch (Exception ignored) { }
    }

    @Override
    public void onNewToken(String t) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("token", t == null ? "" : t).apply();
    }

    @Override
    public void onMessageReceived(RemoteMessage m) {
        try {
            Map<String, String> d = m.getData();
            if ("call".equals(d.get("kind"))) {               // Central Dispatch is calling: ring (CallActivity)
                org.json.JSONObject c = new org.json.JSONObject();
                for (Map.Entry<String, String> e : d.entrySet()) c.put("topic".equals(e.getKey()) ? "kind" : "call".equals(e.getKey()) ? "id" : "kind".equals(e.getKey()) ? "push" : e.getKey(), e.getValue());
                CallActivity.ring(this, c);
                return;
            }
            if ("callend".equals(d.get("kind"))) { CallActivity.stop(this, String.valueOf(d.get("call"))); return; }     // the other crew member answered
            String title = d.get("title"), body = d.get("body"), room = d.get("room");
            if (title == null && m.getNotification() != null) { title = m.getNotification().getTitle(); body = m.getNotification().getBody(); }
            if ((title == null || title.isEmpty()) && (body == null || body.isEmpty())) return;
            if (MainActivity.visible && !"remind".equals(d.get("kind"))) return;          // the page itself shows it
            channel(this);
            Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            if (room != null) open.putExtra("room", room);
            int id = room == null ? ("remind".equals(d.get("kind")) ? 3 : 2) : (room.hashCode() & 0x0FFFFFFF) + 10;     // one notification per conversation
            PendingIntent tap = PendingIntent.getActivity(this, id, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
            b.setContentTitle(title == null || title.isEmpty() ? "DSBER Trip Report" : title)
                    .setContentText(body == null ? "" : body)
                    .setStyle(new Notification.BigTextStyle().bigText(body == null ? "" : body))
                    .setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setContentIntent(tap)
                    .setAutoCancel(true)
                    .setWhen(System.currentTimeMillis())
                    .setShowWhen(true);
            if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(TAG, id, b.build());
        } catch (Exception ignored) { }
    }
}
