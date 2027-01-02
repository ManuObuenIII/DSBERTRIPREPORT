package ph.dsber.tripreport;

import android.Manifest;
import android.app.Activity;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.location.LocationManager;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Central Dispatch calls this phone: a full-screen incoming call, also when the phone is locked or the app is closed.
 * It rings, a recorded voice asks (assets, from the voice folder of this repository), the crew taps an answer and the
 * answer goes to the server. There is no Decline button: an unanswered call stops by itself and the system calls again.
 */
public class CallActivity extends Activity {

    static final String CHANNEL = "calls", MISSED = "msgs", TAG = "call";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Set<String> RUNG = new LinkedHashSet<>();      // calls this phone already rang for
    private static volatile CallActivity open;                          // the call screen that is showing
    private static volatile String ringing = "";                        // the id of the call that is ringing now

    private JSONObject call;
    private LinearLayout root, answers;
    private final java.util.Map<String, Button> buttons = new java.util.HashMap<>();
    private TextView top, question, mic;
    private SpeechRecognizer ear;
    private String heard = "";
    private MediaPlayer player;
    private TextToSpeech tts;
    private boolean answered, done, sending;
    private int seq;

    static boolean busy() { return open != null || !ringing.isEmpty(); }

    // ---------------------------------------------------------------- ringing

    static void channel(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null || nm.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Tawag ng Central Dispatch", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("Incoming calls from the DSBER Central Dispatch");
        ch.enableVibration(true);
        ch.setVibrationPattern(new long[]{0, 900, 500, 900, 500});
        ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        ch.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build());
        nm.createNotificationChannel(ch);
    }

    /** A call arrived (push message, or the open page asked the server). d: id, key, plate, kind, q, o, at, ring, api. */
    static void ring(final Context c, final JSONObject d) {
        final Context app = c.getApplicationContext();
        MAIN.post(() -> {
            try {
                final String id = d.optString("id");
                synchronized (RUNG) {
                    if (id.isEmpty() || d.optString("key").isEmpty() || !RUNG.add(id)) return;
                    if (RUNG.size() > 40) RUNG.remove(RUNG.iterator().next());
                }
                if (busy()) { missed(app, d); return; }
                if (d.optBoolean("late")) {                           // opened from the notification after it stopped ringing
                    app.startActivity(intent(app, d).putExtra("answer", true));
                    return;
                }
                long ring = Math.max(20_000L, Math.min(60_000L, d.optLong("ring", 50_000L)));
                if (System.currentTimeMillis() - d.optLong("at", 0) > 5 * 60_000L && d.optLong("at", 0) > 0) { missed(app, d); return; }   // the phone had no signal
                ringing = id;
                if (MainActivity.visible) {
                    app.startActivity(intent(app, d).putExtra("sound", true));
                } else {
                    channel(app);
                    PendingIntent show = PendingIntent.getActivity(app, 70, intent(app, d), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                    PendingIntent take = PendingIntent.getActivity(app, 71, intent(app, d).putExtra("answer", true), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                    Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(app, CHANNEL) : new Notification.Builder(app);
                    b.setContentTitle("\uD83D\uDCDE Tumatawag ang Central Dispatch")
                            .setContentText(d.optString("plate") + " \u00b7 Pindutin para sagutin")
                            .setSmallIcon(android.R.drawable.sym_call_incoming)
                            .setCategory(Notification.CATEGORY_CALL)
                            .setVisibility(Notification.VISIBILITY_PUBLIC)
                            .setContentIntent(take).setFullScreenIntent(show, true)
                            .setOngoing(true).setAutoCancel(false)
                            .addAction(new Notification.Action.Builder(null, "SAGUTIN", take).build());
                    if (Build.VERSION.SDK_INT >= 26) b.setTimeoutAfter(ring);
                    else b.setPriority(Notification.PRIORITY_MAX).setVibrate(new long[]{0, 900, 500, 900})
                            .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE), new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build());
                    Notification n = b.build();
                    n.flags |= Notification.FLAG_INSISTENT;            // keeps ringing until answered or timed out
                    NotificationManager nm = (NotificationManager) app.getSystemService(NOTIFICATION_SERVICE);
                    if (nm != null) nm.notify(TAG, 1, n);
                }
                MAIN.postDelayed(() -> { if (id.equals(ringing)) { stop(app, id); missed(app, d); } }, ring);
            } catch (Throwable ignored) { ringing = ""; }
        });
    }

    /** Stops the ringing of this call (answered on the other phone, or timed out). */
    static void stop(final Context c, final String id) {
        final Context app = c.getApplicationContext();
        MAIN.post(() -> {
            CallActivity a = open;
            if (a != null && a.call != null && id.equals(a.call.optString("id")) && !a.answered) a.finish();
            if (id.equals(ringing)) { ringing = ""; hush(app); }
        });
    }

    private static void hush(Context c) {
        try { NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE); if (nm != null) nm.cancel(TAG, 1); } catch (Exception ignored) { }
    }

    private static void missed(Context c, JSONObject d) {
        try {
            MsgService.channel(c);
            PendingIntent take = PendingIntent.getActivity(c, 72, intent(c, d).putExtra("answer", true), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, MISSED) : new Notification.Builder(c);
            b.setContentTitle("Hindi nasagot na tawag \u00b7 Central Dispatch").setContentText(d.optString("plate") + ": " + d.optString("q"))
                    .setStyle(new Notification.BigTextStyle().bigText(d.optString("plate") + ": " + d.optString("q") + "\nPindutin para sumagot."))
                    .setSmallIcon(android.R.drawable.sym_call_missed).setContentIntent(take).setAutoCancel(true);
            if (Build.VERSION.SDK_INT >= 26) b.setTimeoutAfter(15 * 60_000L);
            NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(TAG, 2, b.build());
        } catch (Exception ignored) { }
    }

    private static Intent intent(Context c, JSONObject d) {
        return new Intent(c, CallActivity.class).putExtra("call", d.toString()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    }

    // ---------------------------------------------------------------- the screen

    private boolean flag(String k) { String v = call == null ? "" : call.optString(k); return "1".equals(v) || "true".equals(v); }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private TextView text(String s, float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(size); t.setTextColor(color); t.setGravity(Gravity.CENTER);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private static GradientDrawable shape(int color, float radius) {
        GradientDrawable g = new GradientDrawable(); g.setColor(color); g.setCornerRadius(radius); return g;
    }

    private LinearLayout.LayoutParams lp(int w, int h, int topMargin) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h); p.topMargin = topMargin; p.gravity = Gravity.CENTER_HORIZONTAL; return p;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true); }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(0xFF1D4ED8); getWindow().setNavigationBarColor(0xFF071431);
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        open = this;
        take(getIntent());
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        String now = call == null ? "" : call.optString("id");
        try {
            String id = new JSONObject(i.getStringExtra("call")).optString("id");
            if (id.equals(now)) { if (i.getBooleanExtra("answer", false) && !answered) answer(); return; }
        } catch (Exception e) { return; }
        if (!answered || done) take(i);
    }

    private void take(Intent i) {
        try { call = new JSONObject(i.getStringExtra("call")); } catch (Exception e) { finish(); return; }
        answered = false; done = false; sending = false;
        drawRinging();
        if (i.getBooleanExtra("answer", false)) { answer(); return; }
        if (i.getBooleanExtra("sound", false)) ringHere();
        if (flag("auto")) {                                    // the driver of a truck on the road: picks up by itself, he does not touch the phone
            final String id = call.optString("id");
            MAIN.postDelayed(() -> { if (!answered && !done && !isFinishing() && call != null && id.equals(call.optString("id"))) answer(); }, 10_000L);
        }
    }

    private void base() {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF1D4ED8, 0xFF0D2A5C, 0xFF071431}));
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(22), dp(34), dp(22), dp(28));
        sv.addView(root, new ScrollView.LayoutParams(-1, -1));
        setContentView(sv);
    }

    private TextView avatar(int size) {
        TextView a = text("\uD83D\uDCDE", size * 0.42f, 0xFF0D2A5C, false);
        a.setBackground(shape(Color.WHITE, dp(size)));
        return a;
    }

    private void drawRinging() {
        base();
        top = text("Tumatawag\u2026", 15, 0xFFBFD3FF, true); root.addView(top, lp(-2, -2, 0));
        TextView av = avatar(124); root.addView(av, lp(dp(124), dp(124), dp(34)));
        beat(av);
        root.addView(text("Central Dispatch", 28, Color.WHITE, true), lp(-2, -2, dp(22)));
        root.addView(text("\uD83D\uDE9A " + call.optString("plate"), 19, 0xFFFDE68A, true), lp(-2, -2, dp(8)));
        View gap = new View(this); root.addView(gap, new LinearLayout.LayoutParams(1, 0, 1f));
        TextView go = text("\uD83D\uDCDE", 38, Color.WHITE, false); go.setBackground(shape(0xFF16A34A, dp(50)));
        go.setContentDescription("Sagutin ang tawag"); go.setOnClickListener(v -> answer());
        root.addView(go, lp(dp(92), dp(92), dp(20)));
        TextView lb = text("Sagutin", 18, Color.WHITE, true); lb.setOnClickListener(v -> answer()); lb.setPadding(dp(30), dp(12), dp(30), dp(12)); root.addView(lb, lp(-2, -2, 0));
        root.addView(text("Kung nagmamaneho, ang helper ang pasagutin o huminto muna sa ligtas na lugar.", 14, 0xFFCFE0FF, false), lp(-1, -2, dp(12)));
    }

    private void beat(final View v) {
        v.animate().scaleX(1.08f).scaleY(1.08f).setDuration(600).withEndAction(() -> v.animate().scaleX(1f).scaleY(1f).setDuration(600).withEndAction(() -> { if (!answered && !isFinishing()) beat(v); }).start()).start();
    }

    /** The app is on screen: this activity rings by itself (otherwise the notification rings). */
    private void ringHere() {
        final int my = ++seq;
        try {
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build());
            player.setDataSource(this, RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_RINGTONE));
            player.setLooping(true); player.prepare(); player.start();
        } catch (Exception e) { if (my == seq) play(true, "ring"); }
        try {
            Vibrator vb = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (vb != null) { if (Build.VERSION.SDK_INT >= 26) vb.vibrate(VibrationEffect.createWaveform(new long[]{0, 900, 500}, 0)); else vb.vibrate(new long[]{0, 900, 500}, 0); }
        } catch (Exception ignored) { }
    }

    private void quiet() {
        seq++;
        deaf();
        try { if (player != null) { player.release(); player = null; } } catch (Exception ignored) { }
        try { Vibrator vb = (Vibrator) getSystemService(VIBRATOR_SERVICE); if (vb != null) vb.cancel(); } catch (Exception ignored) { }
        try { if (tts != null) tts.stop(); } catch (Exception ignored) { }
    }

    /** Recorded sentences one after the other (assets/NAME.mp3). */
    private void play(boolean loop, String... names) {
        quiet(); next(seq, loop, names, 0);
    }

    private void next(final int my, final boolean loop, final String[] names, final int i) {
        if (my != seq || isFinishing()) return;
        if (i >= names.length) {
            if (!answered || done || sending || loop) return;
            String k = call.optString("kind");
            if (names.length > 1 && ("CUSTOM".equals(k) || "AHEAD".equals(k))) speak(call.optString("q")); else if (names.length == 1) listen(1 + heardTries); else listen(0);
            return;
        }
        try {
            final MediaPlayer p = new MediaPlayer(); player = p;
            p.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            try (AssetFileDescriptor f = getAssets().openFd(names[i] + ".mp3")) { p.setDataSource(f.getFileDescriptor(), f.getStartOffset(), f.getLength()); }
            p.setLooping(loop);
            p.setOnCompletionListener(m -> { if (my != seq) return; try { m.release(); } catch (Exception ignored) { } player = null; next(my, loop, names, i + 1); });
            p.prepare(); p.start();
        } catch (Exception e) { next(my, loop, names, i + 1); }
    }

    /** The office's own text: read by the phone's Filipino voice when it has one (it is on the screen anyway). */
    private void speak(final String s) {
        final int my = seq;
        final Runnable then = () -> MAIN.post(() -> { if (my == seq && answered && !done && !sending) listen(0); });
        try {
            tts = new TextToSpeech(this, st -> {
                if (st != TextToSpeech.SUCCESS || my != seq || tts == null) { then.run(); return; }
                if (tts.setLanguage(new Locale("fil", "PH")) < TextToSpeech.LANG_AVAILABLE) { then.run(); return; }
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String u) { }
                    @Override public void onDone(String u) { then.run(); }
                    @Override public void onError(String u) { then.run(); }
                });
                tts.speak(s, TextToSpeech.QUEUE_FLUSH, null, "dc");
            });
        } catch (Exception e) { then.run(); }
    }

    // ---------------------------------------------------------------- the answer may also be said

    private int heardTries;

    private boolean canListen() {
        return flag("voice") && SpeechRecognizer.isRecognitionAvailable(this) && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void deaf() {
        if (ear != null) { try { ear.cancel(); ear.destroy(); } catch (Exception ignored) { } ear = null; }
        if (mic != null) mic.setVisibility(View.GONE);
    }

    /** Opens the microphone after the question; the words go to the server, which finds the answer they mean. Three tries, then the buttons stay. */
    private void listen(final int n) {
        if (!answered || done || sending || isFinishing() || n > 2 || !canListen()) return;
        deaf(); heardTries = n;
        final int my = seq;
        try {
            ear = SpeechRecognizer.createSpeechRecognizer(this);
            ear.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle b) { if (my == seq && mic != null) { mic.setText("\uD83C\uDFA4 Nakikinig. Sabihin ang sagot."); mic.setVisibility(View.VISIBLE); } }
                @Override public void onBeginningOfSpeech() { }
                @Override public void onRmsChanged(float v) { }
                @Override public void onBufferReceived(byte[] b) { }
                @Override public void onEndOfSpeech() { }
                @Override public void onPartialResults(Bundle b) { }
                @Override public void onEvent(int t, Bundle b) { }
                @Override public void onError(int e) { if (my == seq) { if (e == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) deaf(); else again(n); } }
                @Override public void onResults(Bundle b) {
                    if (my != seq || done || sending) return;
                    java.util.ArrayList<String> l = b == null ? null : b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (l == null || l.isEmpty()) { again(n); return; }
                    if (mic != null) mic.setText("\u201C" + l.get(0) + "\u201D");
                    JSONArray a = new JSONArray(); for (int i = 0; i < Math.min(5, l.size()); i++) a.put(l.get(i));
                    send("say", a, 2, r -> {
                        if (my != seq || done || sending) return;
                        String k = r == null ? "" : r.optString("k");
                        Button hit = k.isEmpty() ? null : buttons.get(k);
                        if (hit == null) { again(n); return; }
                        heard = r.optString("heard");
                        pick(k, hit);
                    });
                }
            });
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fil-PH").putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "fil-PH")
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5).putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
            ear.startListening(i);
        } catch (Exception e) { deaf(); }
    }

    private void again(int n) {
        deaf();
        if (n < 2 && answered && !done && !sending) { heardTries = n; play(false, "ulit"); }
    }

    private void ask() {
        heardTries = 0;
        String v = call.optString("v");                       // several recordings in a row (BLOWBAGETS, coding, truck ban)
        play(false, ("intro," + (v.isEmpty() ? call.optString("kind").toLowerCase(Locale.US) : v) + (canListen() ? ",sabihin" : ",outro")).split(","));
    }

    private void answer() {
        if (answered) return;
        answered = true; ringing = ""; hush(this); quiet();
        try { NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE); if (nm != null) nm.cancel(TAG, 2); } catch (Exception ignored) { }
        base();
        top = text("Konektado \u00b7 pumili ng sagot", 15, 0xFFBFD3FF, true); root.addView(top, lp(-2, -2, 0));
        root.addView(avatar(70), lp(dp(70), dp(70), dp(14)));
        root.addView(text("Central Dispatch", 21, Color.WHITE, true), lp(-2, -2, dp(10)));
        root.addView(text("\uD83D\uDE9A " + call.optString("plate"), 17, 0xFFFDE68A, true), lp(-2, -2, dp(4)));
        question = text(call.optString("q"), 19, Color.WHITE, true); question.setBackground(shape(0x22FFFFFF, dp(18))); question.setPadding(dp(14), dp(13), dp(14), dp(13));
        root.addView(question, lp(-1, -2, dp(12)));
        mic = text("", 17, 0xFFFDE68A, true); mic.setVisibility(View.GONE); root.addView(mic, lp(-1, -2, dp(8)));
        buttons.clear(); heard = "";
        answers = new LinearLayout(this); answers.setOrientation(LinearLayout.VERTICAL); root.addView(answers, lp(-1, -2, dp(8)));
        try {
            JSONArray o = call.optJSONArray("o"); if (o == null) o = new JSONArray(call.optString("o", "[]"));
            for (int i = 0; i < o.length(); i++) {
                final JSONObject x = o.getJSONObject(i);
                final boolean bad = "PROBLEM".equals(x.optString("k"));
                final Button bt = new Button(this);
                bt.setAllCaps(false); bt.setText(x.optString("t")); bt.setTextSize(19); bt.setTypeface(Typeface.DEFAULT_BOLD); bt.setMinHeight(dp(56)); bt.setStateListAnimator(null);
                bt.setTextColor(bad ? Color.WHITE : 0xFF0D2A5C); bt.setBackground(shape(bad ? 0xFFDC2626 : Color.WHITE, dp(16)));
                bt.setOnClickListener(v -> pick(x.optString("k"), bt));
                buttons.put(x.optString("k"), bt);
                answers.addView(bt, lp(-1, -2, dp(9)));
            }
        } catch (Exception ignored) { }
        TextView again = text("\uD83D\uDD0A Ulitin ang tanong", 15, Color.WHITE, true); again.setPadding(dp(20), dp(12), dp(20), dp(12)); again.setOnClickListener(v -> { if (!sending) ask(); });
        root.addView(again, lp(-2, -2, dp(8)));
        ask();
        final String id = call.optString("id");
        send("open", "", 1, r -> { if (r != null && r.optBoolean("taken") && !sending) finished(r.optString("msg"), "", ""); });
        MAIN.postDelayed(() -> { if (!done && !sending && call != null && id.equals(call.optString("id"))) finish(); }, 170_000L);
    }

    private void pick(String code, Button b) {
        if (sending || done) return;
        sending = true; quiet();
        for (int i = 0; i < answers.getChildCount(); i++) { View v = answers.getChildAt(i); v.setEnabled(false); if (v != b) v.setAlpha(0.45f); }
        b.setBackground(shape(0xFF16A34A, dp(16))); b.setTextColor(Color.WHITE);
        top.setText("Ipinapadala ang sagot\u2026");
        send("pick", code, 8, r -> {
            if (r == null) {
                sending = false; top.setText("Hindi naipadala. Pindutin ulit.");
                for (int i = 0; i < answers.getChildCount(); i++) { View v = answers.getChildAt(i); v.setEnabled(true); v.setAlpha(1f); }
                return;
            }
            String saved = r.optString("saved");
            finished("\u2713 " + r.optString("msg", "Salamat po."), r.optString("say", "thanks"), !saved.isEmpty() ? "refresh" : r.optString("go"));
        });
    }

    private void finished(String msg, String say, final String go) {
        done = true; quiet();
        top.setText("Tapos na ang tawag");
        root.removeViews(1, root.getChildCount() - 1);
        root.addView(avatar(70), lp(dp(70), dp(70), dp(14)));
        root.addView(text("Central Dispatch", 21, Color.WHITE, true), lp(-2, -2, dp(10)));
        root.addView(text(msg, 21, Color.WHITE, true), lp(-1, -2, dp(18)));
        if (!say.isEmpty()) play(false, say);
        final boolean show = !go.isEmpty() && !"refresh".equals(go);
        if ("refresh".equals(go)) MainActivity.pendingGo = "refresh";
        MAIN.postDelayed(() -> {
            if (isFinishing()) return;
            if (show) {
                KeyguardManager k = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
                if (Build.VERSION.SDK_INT >= 26 && k != null && k.isKeyguardLocked()) k.requestDismissKeyguard(this, null);
                startActivity(new Intent(this, MainActivity.class).putExtra("go", go).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            }
            finish();
        }, 4200);
    }

    // ---------------------------------------------------------------- server

    interface Got { void on(JSONObject r); }

    private JSONObject where() {
        try {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null;
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            Location best = null;
            for (String p : lm.getProviders(true)) { Location l = lm.getLastKnownLocation(p); if (l != null && (best == null || l.getTime() > best.getTime())) best = l; }
            if (best == null || System.currentTimeMillis() - best.getTime() > 5 * 60_000L || (best.hasAccuracy() && best.getAccuracy() > 300)) return null;
            return new JSONObject().put("lat", best.getLatitude()).put("lon", best.getLongitude());
        } catch (Exception e) { return null; }
    }

    private void send(final String what, final Object code, final int tries, final Got got) {
        JSONObject loc = "pick".equals(what) ? where() : null;
        if ("pick".equals(what) && !heard.isEmpty()) { try { if (loc == null) loc = new JSONObject(); loc.put("heard", heard); } catch (Exception ignored) { } }
        final JSONObject at = loc;
        final String api = call.optString("api").startsWith("https://") ? call.optString("api") : "https://34-143-242-183.sslip.io/trip/exec", key = call.optString("key"), id = call.optString("id");
        new Thread(() -> {
            for (int n = 0; n < tries; n++) {
                try {
                    JSONObject body = new JSONObject().put("fn", "answerCall").put("args", new JSONArray().put(key).put(id).put(what).put(code).put(at == null ? JSONObject.NULL : at));
                    HttpURLConnection c = (HttpURLConnection) new URL(api).openConnection();
                    c.setConnectTimeout(12_000); c.setReadTimeout(25_000); c.setRequestMethod("POST"); c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "text/plain;charset=utf-8");
                    try (OutputStream os = c.getOutputStream()) { os.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
                    if (c.getResponseCode() == 200) {
                        ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] buf = new byte[4096]; int r;
                        try (InputStream in = c.getInputStream()) { while ((r = in.read(buf)) > 0) bo.write(buf, 0, r); }
                        JSONObject j = new JSONObject(new String(bo.toByteArray(), StandardCharsets.UTF_8));
                        final JSONObject v = j.optBoolean("ok") ? j.optJSONObject("v") : new JSONObject().put("msg", j.optString("error")).put("say", "");
                        if (v != null) { MAIN.post(() -> { if (!isFinishing()) got.on(v); }); return; }
                    }
                } catch (Exception ignored) { }
                if (n < tries - 1) { MAIN.post(() -> { if (!isFinishing() && top != null) top.setText("Mahina ang signal, inuulit\u2026"); }); try { Thread.sleep(3000); } catch (InterruptedException e) { return; } }
            }
            MAIN.post(() -> { if (!isFinishing()) got.on(null); });
        }, "dispatch-answer").start();
    }

    @Override
    public void onBackPressed() { if (answered) super.onBackPressed(); }        // while ringing: no way to decline

    @Override
    protected void onDestroy() {
        quiet();
        try { if (tts != null) tts.shutdown(); } catch (Exception ignored) { }
        if (open == this) open = null;
        super.onDestroy();
    }
}
