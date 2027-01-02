package ph.dsber.tripreport;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.core.content.FileProvider;

import java.io.File;
import java.util.ArrayList;

/**
 * DSBER Trip Report: the Trip Report page (served from GitHub) in a full-screen window, with the phone's camera,
 * gallery, microphone and GPS. The page tells this app which truck and status to track (AndroidTrip.sync), and
 * TrackService keeps sending the truck's location with the screen off.
 */
public class MainActivity extends Activity {

    static final String APP_URL = "https://manuobueniii.github.io/DSBERTRIPREPORT/app.html";
    static final int REQ_FILE = 51, REQ_START = 61, REQ_GEO = 62, REQ_WEB = 63, REQ_TRACK = 64;

    static volatile String pendingGo = "";   // what the page should open next (after a call, or when the truck starts to move)
    static volatile boolean visible;   // on screen now: the page shows new messages itself, no notification needed

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private Uri cameraUri;
    private File cameraFile;
    private GeolocationPermissions.Callback geoCallback;
    private String geoOrigin;
    private PermissionRequest webRequest;
    private String[] pendingTrack;   // plate, status, api: waiting for the location permission
    private boolean pageDone;        // the page has finished loading since it was (re)started
    private android.widget.TextView diag;                 // bottom strip: what the page is doing, until it shows
    private final StringBuilder diagLog = new StringBuilder();
    private int renderGone, progress;
    private boolean pageShown;

    private boolean offlineCopy;     // showing the copy of the page kept on this phone (no signal)
    private boolean mainError;       // the page itself failed to load this time

    private File savedPage() { return new File(getFilesDir(), "app.html"); }

    private boolean online() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            android.net.NetworkInfo ni = cm == null ? null : cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Exception e) { return true; }
    }

    /** Opens the page: from the internet, or with no signal the copy kept on this phone, so the crew can still
     *  update statuses and fill in reports (the page saves them and sends them when the signal is back). */
    private void loadPage() {
        if (web == null) return;
        if (!online() && showSaved()) return;
        offlineCopy = false; mainError = false;
        web.loadUrl(APP_URL);
    }

    private boolean showSaved() {
        try {
            File f = savedPage();
            if (web == null || !f.isFile() || f.length() < 50000) return false;
            byte[] b = new byte[(int) f.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int off = 0, r;
                while (off < b.length && (r = in.read(b, off, b.length - off)) > 0) off += r;
                if (off != b.length) return false;
            }
            offlineCopy = true; mainError = false;
            web.loadDataWithBaseURL(APP_URL, new String(b, java.nio.charset.StandardCharsets.UTF_8), "text/html", "UTF-8", APP_URL);
            note("walang signal: gamit ang kopya sa phone");
            return true;
        } catch (Throwable e) { return false; }
    }

    /** After the page opened from the internet: keep a copy on the phone for the next time there is no signal.
     *  Asks GitHub only for a changed page (ETag), so it costs almost no data. */
    private void keepCopy() {
        final android.content.SharedPreferences prefs = getSharedPreferences("page", MODE_PRIVATE);
        final File out = savedPage(), tmp = new File(getFilesDir(), "app.html.tmp");
        new Thread(() -> {
            java.net.HttpURLConnection c = null;
            try {
                c = (java.net.HttpURLConnection) new java.net.URL(APP_URL).openConnection();
                c.setConnectTimeout(15000); c.setReadTimeout(30000);
                String etag = prefs.getString("etag", "");
                if (!etag.isEmpty() && out.isFile()) c.setRequestProperty("If-None-Match", etag);
                if (c.getResponseCode() != 200) return;
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(1 << 20);
                try (java.io.InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[16384]; int r;
                    while ((r = in.read(buf)) > 0) { bo.write(buf, 0, r); if (bo.size() > 20 * 1024 * 1024) return; }
                }
                byte[] b = bo.toByteArray();
                String tail = new String(b, Math.max(0, b.length - 400), Math.min(400, b.length), java.nio.charset.StandardCharsets.UTF_8);
                if (b.length < 50000 || !tail.contains("</html>")) return;      // not the whole page: keep the old copy
                try (java.io.FileOutputStream fo = new java.io.FileOutputStream(tmp)) { fo.write(b); }
                if (tmp.renameTo(out)) { String e = c.getHeaderField("ETag"); prefs.edit().putString("etag", e == null ? "" : e).apply(); }
            } catch (Throwable ignored) {
            } finally { if (c != null) c.disconnect(); }
        }, "keep-page").start();
    }

    /** One more line for the strip (kept short: the last few lines). */
    private void note(String line) {
        diagLog.append(line).append('\n');
        if (diagLog.length() > 900) diagLog.delete(0, diagLog.length() - 900);
        showDiag();
    }

    private void showDiag() {
        if (diag == null) return;
        if (pageShown) { diag.setVisibility(android.view.View.GONE); return; }
        String wv = "?";
        try { android.content.pm.PackageInfo pi = Build.VERSION.SDK_INT >= 26 ? WebView.getCurrentWebViewPackage() : null; if (pi != null) wv = pi.versionName; } catch (Exception ignored) { }
        diag.setText("DSBER Trip Report " + appVersion() + " · WebView " + wv + " · Android " + Build.VERSION.RELEASE + " · " + Build.MODEL
                + "\nNaglo-load… " + progress + "%\n" + diagLog + "(Pindutin dito para subukan ulit)");
        diag.setVisibility(android.view.View.VISIBLE);
    }

    /** Is the page really on screen (start screen or app, with a size)? Then hide the strip. */
    private void checkShown() {
        if (web == null) return;
        try {
            web.evaluateJavascript("(function(){try{var i=document.getElementById('intro'),r=i?i.getBoundingClientRect():null,b=document.body;"
                    + "return JSON.stringify({ready:document.readyState,intro:r?Math.round(r.width)+'x'+Math.round(r.height):'none',"
                    + "kids:b?b.children.length:0,text:b?(b.innerText||'').trim().length:0,vw:window.innerWidth,vh:window.innerHeight});}catch(e){return 'err '+e;}})()", v -> {
                String t = v == null ? "" : v.replace("\\\"", "\"");
                boolean ok = t.contains("\"ready\":\"complete\"") && !t.contains("\"text\":0,") && !t.contains("\"vw\":0,") && !t.contains("\"intro\":\"0x0\"");
                if (ok) { pageShown = true; showDiag(); }
                else { note("page: " + t); web.postDelayed(this::checkShown, 4000); }
            });
        } catch (Exception e) { note("check: " + e); }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildWeb();
        // Always load the page fresh. When the phone closes this app in the background (opening the camera or the
        // location settings can do that), restoring the old WebView state brings back only a white screen.
        loadPage();
        askStartPermissions();
        MsgService.channel(this);
        CallActivity.channel(this);
        MsgService.fetchToken(this);
        takeIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent i) { super.onNewIntent(i); setIntent(i); takeIntent(i); }

    /** Opened by a call's answer ("status", "report", "por", "maint") or by the moving truck ("map"). */
    private void takeIntent(Intent i) {
        String go = i == null ? null : i.getStringExtra("go");
        if (go == null || go.isEmpty()) return;
        i.removeExtra("go");
        pendingGo = go;
        boolean map = "map".equals(go);
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(map); setTurnScreenOn(map); }
        if (map) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        tellPage();
    }

    private void tellPage() {
        if (web != null && !pendingGo.isEmpty()) try { web.evaluateJavascript("window.DSPGO&&DSPGO()", null); } catch (Exception ignored) { }
    }

    /** Once: the permissions a ringing call and the live map need to come up by themselves. */
    private void askPopUps() {
        final android.content.SharedPreferences p = getSharedPreferences("page", MODE_PRIVATE);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        final boolean full = Build.VERSION.SDK_INT >= 34 && nm != null && !nm.canUseFullScreenIntent();
        final boolean over = Build.VERSION.SDK_INT >= 29 && !android.provider.Settings.canDrawOverlays(this);
        // the crew may say the answer to a call (hands-free while driving): needs the microphone
        if (visible && !isFinishing() && !p.getBoolean("askMic", false) && !has(Manifest.permission.RECORD_AUDIO)) {
            p.edit().putBoolean("askMic", true).apply();
            new android.app.AlertDialog.Builder(this).setCancelable(false).setTitle("Payagan ang mikropono")
                    .setMessage("Para masagot ninyo ang Central Dispatch sa pagsasalita lang, nang hindi hinahawakan ang phone habang nagmamaneho. Bukas lang ang mikropono pagkatapos ng tanong sa tawag.")
                    .setPositiveButton("Sige", (d, w) -> requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_FILE + 100)).show();
            return;
        }
        final String key = full ? "askFull" : over ? "askOver" : "";
        if (key.isEmpty() || p.getBoolean(key, false) || !visible || isFinishing()) return;
        p.edit().putBoolean(key, true).apply();
        new android.app.AlertDialog.Builder(this).setCancelable(false)
                .setTitle(full ? "Payagan ang tawag ng Central Dispatch" : "Payagan ang live map na lumabas nang kusa")
                .setMessage(full ? "Sa susunod na screen, i-ON ang DSBER Trip Report para tumunog at lumabas ang tawag kahit naka-lock ang phone."
                        : "Sa susunod na screen, hanapin ang DSBER Trip Report at i-ON. Lalabas nang kusa ang live map kapag umandar na ang truck.")
                .setPositiveButton("Buksan ang settings", (d, w) -> {
                    try { startActivity(new Intent(full ? "android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT" : android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()))); } catch (Exception ignored) { }
                }).show();
    }

    /** The full-screen page. Also used to start over when the page's renderer was closed by the phone. */
    private void buildWeb() {
        if (web != null) {
            try { ((android.view.ViewGroup) web.getParent()).removeView(web); } catch (Exception ignored) { }
            try { web.destroy(); } catch (Exception ignored) { }
        }
        web = new WebView(this);
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.addView(web, new android.widget.FrameLayout.LayoutParams(-1, -1));
        diag = new android.widget.TextView(this);
        diag.setTextSize(11); diag.setTextColor(0xFF0D2A5C); diag.setBackgroundColor(0xF2FFF7D6); diag.setPadding(24, 16, 24, 16);
        diag.setOnClickListener(v -> { diagLog.setLength(0); note("reload"); web.clearCache(true); loadPage(); });
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(-1, -2);
        lp.gravity = android.view.Gravity.BOTTOM;
        box.addView(diag, lp);
        setContentView(box);
        pageShown = false; progress = 0;
        showDiag();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(false);
        s.setAllowFileAccess(false);
        s.setTextZoom(100);
        // The page shows an "open in Chrome" screen inside other apps' built-in browsers ("; wv" in the name). This is its own app.
        s.setUserAgentString(s.getUserAgentString().replace("; wv", "") + " DSBERTripApp/" + appVersion());
        CookieManager.getInstance().setAcceptCookie(true);

        web.addJavascriptInterface(new Bridge(), "AndroidTrip");
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());
        web.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) -> openOutside(Uri.parse(url)));
    }

    private String appVersion() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { return "1"; }
    }

    private boolean has(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    /** First open: location, camera and (Android 13+) the notification that shows while a trip is tracked. */
    private void askStartPermissions() {
        ArrayList<String> need = new ArrayList<>();
        if (!has(Manifest.permission.ACCESS_FINE_LOCATION)) need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (!has(Manifest.permission.CAMERA)) need.add(Manifest.permission.CAMERA);
        if (Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS)) need.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), REQ_START);
    }

    private void openOutside(Uri uri) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); } catch (Exception ignored) { }
    }

    /** Links: the app's own page stays inside; phone, SMS, maps and other sites open in their own apps. */
    private class Client extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri u = request.getUrl();
            String scheme = u.getScheme() == null ? "" : u.getScheme();
            String host = u.getHost() == null ? "" : u.getHost();
            if ((scheme.equals("https") || scheme.equals("http")) && host.equals("manuobueniii.github.io")) return false;
            if (!request.isForMainFrame() && (scheme.equals("https") || scheme.equals("http"))) return false;
            openOutside(u);
            return true;
        }

        @Override
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) { pageDone = false; pageShown = false; RadioService.page(false); note("start " + url); }

        @Override
        public void onPageFinished(WebView view, String url) {
            pageDone = true; note("finished"); view.postDelayed(MainActivity.this::checkShown, 1200);
            if (!offlineCopy && !mainError && url != null && url.startsWith(APP_URL)) keepCopy();
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, android.webkit.WebResourceError error) {
            if (!request.isForMainFrame()) return;
            mainError = true;
            note("ERROR " + error.getErrorCode() + " " + error.getDescription());
            // no signal, or the page's address cannot be reached: open the copy kept on this phone
            if (!offlineCopy) view.post(() -> { if (!offlineCopy) showSaved(); });
        }

        @Override
        public void onReceivedHttpError(WebView view, WebResourceRequest request, android.webkit.WebResourceResponse r) {
            if (request.isForMainFrame()) { mainError = true; note("HTTP " + r.getStatusCode() + " " + request.getUrl()); }
        }

        @Override
        public void onReceivedSslError(WebView view, android.webkit.SslErrorHandler handler, android.net.http.SslError error) {
            note("SSL error " + error.getPrimaryError() + " " + error.getUrl() + " (check the phone's date and time)");
            handler.cancel();
        }

        /** The phone closed the page's renderer (low memory, often while the camera is open): start the page again
         *  instead of leaving a white screen. */
        @android.annotation.TargetApi(26)
        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            if (fileCallback != null) { try { fileCallback.onReceiveValue(null); } catch (Exception ignored) { } fileCallback = null; }
            renderGone++;
            RadioService.page(false);
            String why = "page closed by the phone #" + renderGone + (detail.didCrash() ? " (crashed)" : " (memory)");
            buildWeb();
            note(why);
            if (renderGone <= 2) loadPage(); else note("Stopped retrying. Pindutin dito para subukan ulit.");
            return true;
        }
    }

    private class Chrome extends WebChromeClient {
        @Override
        public void onProgressChanged(WebView view, int p) { progress = p; if (!pageShown) showDiag(); }

        @Override
        public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
            if (!pageShown && m.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR) note("JS: " + m.message() + " @" + m.lineNumber());
            return false;
        }

        @Override
        public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
            if (has(Manifest.permission.ACCESS_FINE_LOCATION)) { callback.invoke(origin, true, false); return; }
            geoOrigin = origin; geoCallback = callback;
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_GEO);
        }

        @Override
        public void onPermissionRequest(PermissionRequest request) {
            ArrayList<String> need = new ArrayList<>();
            for (String r : request.getResources()) {
                if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r) && !has(Manifest.permission.RECORD_AUDIO)) need.add(Manifest.permission.RECORD_AUDIO);
                if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r) && !has(Manifest.permission.CAMERA)) need.add(Manifest.permission.CAMERA);
            }
            if (need.isEmpty()) { request.grant(request.getResources()); return; }
            webRequest = request;
            requestPermissions(need.toArray(new String[0]), REQ_WEB);
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            if (fileCallback != null) fileCallback.onReceiveValue(null);
            fileCallback = callback;
            boolean image = false, audio = false;
            String[] types = params.getAcceptTypes();
            if (types != null) for (String t : types) {
                if (t == null) continue;
                if (t.startsWith("image")) image = true;
                if (t.startsWith("audio")) audio = true;
            }
            Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType(image ? "image/*" : audio ? "audio/*" : "*/*");
            if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);

            ArrayList<Intent> extra = new ArrayList<>();
            cameraUri = null; cameraFile = null;
            if ((image || !audio) && has(Manifest.permission.CAMERA)) {
                try {
                    File dir = new File(getCacheDir(), "camera");
                    if (!dir.exists()) dir.mkdirs();
                    cameraFile = File.createTempFile("photo_", ".jpg", dir);
                    cameraUri = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".files", cameraFile);
                    Intent cam = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                    cam.putExtra(MediaStore.EXTRA_OUTPUT, cameraUri);
                    cam.setClipData(ClipData.newRawUri("photo", cameraUri));
                    cam.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    extra.add(cam);
                } catch (Exception e) { cameraUri = null; cameraFile = null; }
            }
            if (audio) extra.add(new Intent(MediaStore.Audio.Media.RECORD_SOUND_ACTION));

            Intent chooser = Intent.createChooser(pick, image ? "Camera o Gallery" : "Pumili ng file");
            chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, extra.toArray(new Intent[0]));
            try {
                startActivityForResult(chooser, REQ_FILE);
            } catch (Exception e) {
                fileCallback = null;
                return false;
            }
            return true;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_FILE || fileCallback == null) return;
        Uri[] result = null;
        if (resultCode == RESULT_OK) {
            if (data != null && data.getClipData() != null && data.getData() == null) {
                ClipData clip = data.getClipData();
                result = new Uri[clip.getItemCount()];
                for (int i = 0; i < clip.getItemCount(); i++) result[i] = clip.getItemAt(i).getUri();
            } else if (data != null && data.getData() != null) {
                result = new Uri[]{data.getData()};
            } else if (cameraUri != null && cameraFile != null && cameraFile.length() > 0) {
                result = new Uri[]{cameraUri};
            }
        }
        fileCallback.onReceiveValue(result);
        fileCallback = null;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_GEO && geoCallback != null) {
            geoCallback.invoke(geoOrigin, has(Manifest.permission.ACCESS_FINE_LOCATION), false);
            geoCallback = null;
        }
        if (requestCode == REQ_WEB && webRequest != null) {
            boolean ok = true;
            for (int g : grantResults) if (g != PackageManager.PERMISSION_GRANTED) ok = false;
            if (ok) webRequest.grant(webRequest.getResources()); else webRequest.deny();
            webRequest = null;
        }
        if ((requestCode == REQ_TRACK || requestCode == REQ_START) && pendingTrack != null && has(Manifest.permission.ACCESS_FINE_LOCATION)) {
            String[] p = pendingTrack; pendingTrack = null;
            startTracking(p[0], p[1], p[2]);
        }
    }

    private void startTracking(String plate, String status, String api) {
        Intent i = new Intent(this, TrackService.class);
        i.putExtra("plate", plate).putExtra("status", status).putExtra("api", api);
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        } catch (Exception ignored) { }
    }

    private void radio(String what, String url, String token) {
        if ("off".equals(what)) RadioService.off(this);
        if ("mine".equals(what)) RadioService.page(true);
        if (!"on".equals(what) || url == null || token == null) return;
        RadioService.on(this, url, token);
        // once: Android's own question whether the app may stay on in the background; without the yes some phones stop it after a while
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        if (!RadioService.wanted(this) || pm == null || pm.isIgnoringBatteryOptimizations(getPackageName()) || RadioService.kept(this).getBoolean("asked", false)) return;
        RadioService.kept(this).edit().putBoolean("asked", true).apply();
        try { startActivity(new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()))); } catch (Exception ignored) { }
    }

    @Override
    protected void onStart() { super.onStart(); RadioService.screen(this, true); }

    @Override
    protected void onStop() { RadioService.screen(this, false); super.onStop(); }

    /** What the page can call: window.AndroidTrip. */
    public class Bridge {
        /** The truck and status now on screen. Empty, or parked at the garage = stop tracking. */
        @JavascriptInterface
        public void sync(final String plate, final String status, final String api) {
            runOnUiThread(() -> {
                String p = plate == null ? "" : plate.trim(), st = status == null ? "" : status.trim(), a = api == null ? "" : api.trim();
                if (p.isEmpty() || st.isEmpty() || !a.startsWith("https://") || TrackService.isParked(st)) {
                    stopService(new Intent(MainActivity.this, TrackService.class));
                    TrackService.forget(MainActivity.this);
                    return;
                }
                if (!has(Manifest.permission.ACCESS_FINE_LOCATION)) {
                    pendingTrack = new String[]{p, st, a};
                    requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_TRACK);
                    return;
                }
                startTracking(p, st, a);
                web.postDelayed(MainActivity.this::askPopUps, 9000);
            });
        }

        @JavascriptInterface
        public boolean isApp() { return true; }

        /** This phone's address for notifications ("" until Google has given one, or on phones without Google Play). */
        @JavascriptInterface
        public String pushToken() {
            String t = MsgService.token(MainActivity.this);
            if (t.isEmpty()) MsgService.fetchToken(MainActivity.this);
            return t;
        }

        @JavascriptInterface
        public String version() { return appVersion(); }

        /** The open page found a call from Central Dispatch: this app's own ringing screen shows it. */
        @JavascriptInterface
        public void call(final String json) { try { CallActivity.ring(MainActivity.this, new org.json.JSONObject(json)); } catch (Exception ignored) { } }

        /** What to open now ("map", "status", "report", ...), once. */
        @JavascriptInterface
        public String takeGo() { String g = pendingGo; pendingGo = ""; return g; }

        /** The push radio (RadioService): "on" = logged in, heard also while the phone is locked; "mine" = the page hears it now; "off" = logged out. */
        @JavascriptInterface
        public void radio(final String what, final String url, final String token) { runOnUiThread(() -> MainActivity.this.radio(what, url, token)); }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack(); else moveTaskToBack(true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        MsgService.clear(this);
        if (web == null) return;
        web.onResume();
        web.postDelayed(this::tellPage, 300);
        // Back from the camera, gallery or a settings screen: if the page came back empty (white), load it again.
        web.postDelayed(() -> {
            if (web == null || fileCallback != null || !pageDone) return;   // still loading: leave it
            try {
                web.evaluateJavascript("(function(){var b=document.body;return !!(b&&b.children.length&&(b.innerText||'').trim().length>3);})()", v -> {
                    if (!"true".equals(v)) loadPage();
                });
            } catch (Exception e) { loadPage(); }
        }, 1500);
    }

    @Override
    protected void onPause() { visible = false; if (web != null) web.onPause(); super.onPause(); }
}
