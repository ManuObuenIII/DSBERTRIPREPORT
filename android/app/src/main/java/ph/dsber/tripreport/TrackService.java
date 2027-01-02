package ph.dsber.tripreport;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Sends the truck's location while a trip is on, with the screen off or the app in the background.
 * Same rule as the Trip Report page: every 30 seconds once the truck has moved 100 m or more, and at least every
 * 5 minutes while it is stopped. It calls the same server function the page calls (updateLiveLocation), which
 * updates LATITUDE / LONGITUDE on the truck's latest status row. Not running while the truck is parked at the garage.
 */
public class TrackService extends Service implements LocationListener {

    static final long MIN_MS = 30_000L, MAX_MS = 5 * 60_000L;
    static final float MIN_METERS = 100f, MAX_ACCURACY_METERS = 100f;
    static final String CHANNEL = "trip", PREFS = "track";

    private String plate = "", status = "", api = "";
    private LocationManager locations;
    private PowerManager.WakeLock wakeLock;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private volatile boolean sending;
    private Location lastSent;
    private long lastSentAt;

    /** Statuses where the truck is parked: no tracking. */
    static boolean isParked(String status) {
        String s = status == null ? "" : status.trim().toLowerCase();
        return s.equals("garage") || s.equals("garage loaded") || s.equals("undermaintenance");
    }

    static void forget(Context c) {
        c.getSharedPreferences(PREFS, MODE_PRIVATE).edit().clear().apply();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        locations = (LocationManager) getSystemService(LOCATION_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tripreport:track");
            wakeLock.setReferenceCounted(false);
        }
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Trip tracking", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shown while the truck's location is being sent");
            ch.setShowBadge(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (intent != null && intent.hasExtra("plate")) {
            String p = intent.getStringExtra("plate"), st = intent.getStringExtra("status"), a = intent.getStringExtra("api");
            boolean newTruck = !plate.equals(p);
            plate = p == null ? "" : p; status = st == null ? "" : st; api = a == null ? "" : a;
            prefs.edit().putString("plate", plate).putString("status", status).putString("api", api).apply();
            if (newTruck) { lastSent = null; lastSentAt = 0; }
        } else {   // Android restarted the service: carry on with the trip it was tracking
            plate = prefs.getString("plate", ""); status = prefs.getString("status", ""); api = prefs.getString("api", "");
        }
        if (plate.isEmpty() || status.isEmpty() || api.isEmpty() || isParked(status)
                || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            else startForeground(1, notification());
        } catch (Exception e) {   // Android refused (started from the background without "all the time" location)
            stopSelf();
            return START_NOT_STICKY;
        }
        if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        listen();
        return START_STICKY;
    }

    private Notification notification() {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent tap = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return b.setContentTitle("Trip in progress \u00b7 " + plate)
                .setContentText(status + " \u00b7 ipinapadala ang lokasyon ng truck")
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentIntent(tap)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    private void listen() {
        if (locations == null) return;
        try {
            locations.removeUpdates(this);
            for (String provider : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                if (locations.getAllProviders().contains(provider)) {
                    locations.requestLocationUpdates(provider, MIN_MS, 0f, this, Looper.getMainLooper());
                }
            }
        } catch (SecurityException ignored) {
        } catch (Exception ignored) { }
    }

    @Override
    public void onLocationChanged(Location loc) {
        if (loc == null || plate.isEmpty()) return;
        moving(loc);
        if (sending) return;
        if (loc.hasAccuracy() && loc.getAccuracy() > MAX_ACCURACY_METERS) return;   // weak fix: don't move the truck on the sheet
        long now = System.currentTimeMillis(), since = now - lastSentAt;
        float moved = lastSent == null ? Float.MAX_VALUE : loc.distanceTo(lastSent);
        if (!(since >= MAX_MS || (since >= MIN_MS && moved >= MIN_METERS))) return;
        sending = true;
        final Location fix = loc;
        final String p = plate, st = status, url = api;
        io.execute(() -> {
            try {
                JSONObject answer = post(url, p, st, fix.getLatitude(), fix.getLongitude());
                JSONObject v = answer == null ? null : answer.optJSONObject("v");
                if (v != null && v.optBoolean("ok")) {
                    lastSent = fix; lastSentAt = System.currentTimeMillis();
                } else if (v != null && v.optBoolean("stale")) {
                    // the status changed (on this phone or another): follow it, or stop when the truck is parked
                    String latest = v.optString("status", "");
                    if (!latest.isEmpty() && p.equals(plate)) {
                        status = latest;
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("status", latest).apply();
                        if (isParked(latest)) { forget(TrackService.this); stopSelf(); }
                        else refreshNotification();
                    }
                }
            } catch (Exception ignored) {   // no signal: the next fix tries again
            } finally {
                sending = false;
            }
        });
    }

    // ---- the truck starts to move on the way to the source or the destination: the app comes up with the live map, once per trip leg
    //      (and again after a stop of 10 minutes or more)
    private Location lastMove;
    private long lastMoveAt, stillSince;
    private String shownFor = "";

    private void moving(Location loc) {
        try {
            if (loc.hasAccuracy() && loc.getAccuracy() > 60f) return;
            long now = System.currentTimeMillis();
            boolean fast = loc.hasSpeed() && loc.getSpeed() >= 3f;
            if (lastMove != null && now - lastMoveAt < 120_000L && loc.distanceTo(lastMove) >= 200f) fast = true;
            if (lastMove == null || now - lastMoveAt >= 60_000L) { lastMove = loc; lastMoveAt = now; }
            if (!fast) { if (stillSince == 0) stillSince = now; else if (now - stillSince > 10 * 60_000L) shownFor = ""; return; }
            stillSince = 0;
            String s = status.trim().toLowerCase(), leg = plate + "|" + s;
            if (!(s.equals("on the way source") || s.equals("on the way destination")) || leg.equals(shownFor)) return;
            if (MainActivity.visible) { shownFor = leg; return; }      // the page opens the map itself
            if (CallActivity.busy()) return;
            shownFor = leg;
            Intent open = new Intent(this, MainActivity.class).putExtra("go", "map").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (Build.VERSION.SDK_INT < 29 || android.provider.Settings.canDrawOverlays(this)) { startActivity(open); return; }
            CallMap.notify(this, plate, open);                          // without that permission: a notification that opens it (full screen when the phone is locked)
        } catch (Exception ignored) { }
    }

    static class CallMap {
        static void notify(Context c, String plate, Intent open) {
            NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(new NotificationChannel("map", "Live map", NotificationManager.IMPORTANCE_HIGH));
            PendingIntent pi = PendingIntent.getActivity(c, 73, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, "map") : new Notification.Builder(c);
            nm.notify("map", 1, b.setContentTitle("Umaandar na ang " + plate).setContentText("Pindutin para sa live map").setSmallIcon(android.R.drawable.ic_dialog_map)
                    .setContentIntent(pi).setFullScreenIntent(pi, true).setAutoCancel(true).build());
        }
    }

    private void refreshNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(1, notification());
        } catch (Exception ignored) { }
    }

    /** The same request the page sends: { fn: "updateLiveLocation", args: [plate, status, lat, lon] } as text. */
    private static JSONObject post(String api, String plate, String status, double lat, double lon) throws Exception {
        JSONObject body = new JSONObject();
        body.put("fn", "updateLiveLocation");
        body.put("args", new JSONArray().put(plate).put(status).put(lat).put(lon));
        byte[] out = body.toString().getBytes(StandardCharsets.UTF_8);

        HttpURLConnection c = (HttpURLConnection) new URL(api).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(20_000);
        c.setReadTimeout(40_000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "text/plain;charset=utf-8");
        try (OutputStream os = c.getOutputStream()) { os.write(out); }
        int code = c.getResponseCode();
        // Apps Script answers a POST with a redirect to the page that holds the result: fetch that with GET
        for (int hop = 0; hop < 4 && (code == 301 || code == 302 || code == 303 || code == 307); hop++) {
            String next = c.getHeaderField("Location");
            c.disconnect();
            if (next == null) return null;
            c = (HttpURLConnection) new URL(next).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20_000);
            c.setReadTimeout(40_000);
            code = c.getResponseCode();
        }
        if (code != 200) { c.disconnect(); return null; }
        try (InputStream is = c.getInputStream()) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = is.read(chunk)) > 0) buf.write(chunk, 0, n);
            return new JSONObject(new String(buf.toByteArray(), StandardCharsets.UTF_8));
        } finally {
            c.disconnect();
        }
    }

    @Override public void onProviderEnabled(String provider) { listen(); }
    @Override public void onProviderDisabled(String provider) { }
    @Override public void onStatusChanged(String provider, int status, Bundle extras) { }

    @Override
    public void onDestroy() {
        try { if (locations != null) locations.removeUpdates(this); } catch (Exception ignored) { }
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) { }
        io.shutdown();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
