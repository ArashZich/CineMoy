package app.cinemoy;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Html;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.text.Cue;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.ui.CaptionStyleCompat;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.SubtitleView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native player (Media3 ExoPlayer). Hardware decoders handle H.264/HEVC/VP9/AV1; the Jellyfin FFmpeg
 * extension decodes audio the device can't (DTS, TrueHD, AC3/E-AC3…).
 *
 * Online subtitles (found by the engine) are drawn here rather than by ExoPlayer, so their timing
 * can be shifted live with the Sync control. Subtitles embedded in the video file still play
 * through ExoPlayer; one "Subtitles" menu lists both.
 */
@OptIn(markerClass = UnstableApi.class)
public class PlayerActivity extends Activity {
    // The web UI sends its text in the chosen language, keyed by the English text.
    private JSONObject uiText = new JSONObject();
    private String l(String english) {
        return uiText.optString(english, english);
    }
    public static final String EXTRA_REQUEST = "request";
    public static final String EXTRA_POSITION = "position";
    public static final String EXTRA_DURATION = "duration";
    public static final String EXTRA_ENDED = "ended";

    private static final long SEEK_MS = 10_000;
    // Subtitle time = (video time − delay) × rate. The rate fixes a drift that grows over the film
    // (subtitle made for a 25 / 24 fps release of a 23.976 fps video, or the reverse).
    private static final double[] RATES = {1, 23.976 / 25, 25 / 23.976, 23.976 / 24, 24 / 23.976};
    private static final String[] RATE_LABELS = {"Normal", "25 → 23.976", "23.976 → 25", "24 → 23.976", "23.976 → 24"};
    // Left-to-right mark: keeps "فارسی · Provider · release" in reading order in menus.
    private static final String LTR = "‎";

    private ExoPlayer player;
    private PlayerView view;
    private SubtitleView subsView;
    private View topBar;
    private View topScrim;
    private TextView titleView;
    private TextView statusView;
    private String statusUrl;
    private boolean ended;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService subsIo = Executors.newSingleThreadExecutor();

    /** An online subtitle offered by the engine. */
    private static final class OnlineSub {
        String cuesUrl, label, lang;
    }

    private final List<OnlineSub> online = new ArrayList<>();
    private int selectedOnline = -1;   // index into online, -1 = none
    private double[] cueStart = new double[0], cueEnd = new double[0];
    private CharSequence[] cueText = new CharSequence[0];
    private float delay;               // seconds; positive = subtitles later
    private double rate = 1;
    private Toast seekToast;
    private String shownKey = "";
    private int loadToken;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_player);
        view = findViewById(R.id.player);
        subsView = findViewById(R.id.subs);
        topBar = findViewById(R.id.topBar);
        topScrim = findViewById(R.id.topScrim);
        titleView = findViewById(R.id.title);
        statusView = findViewById(R.id.status);
        goFullscreen();

        JSONObject req;
        try {
            req = new JSONObject(getIntent().getStringExtra(EXTRA_REQUEST));
        } catch (Exception e) {
            finish();
            return;
        }
        JSONObject sent = req.optJSONObject("labels");
        if (sent != null) uiText = sent;
        String title = req.optString("title");
        String subtitle = req.optString("subtitle");
        titleView.setText(subtitle.isEmpty() ? title : title + "\n" + subtitle);
        statusUrl = req.optString("statusUrl");

        // Adapt buffer sizes & byte caps to device RAM so low-memory TVs/phones don't OOM alongside NodeEngine.
        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        long totalMb = 2048;
        int memClass = 192;
        boolean lowRam = false;
        if (am != null) {
            am.getMemoryInfo(mi);
            if (mi.totalMem > 0) totalMb = mi.totalMem / (1024L * 1024L);
            memClass = am.getMemoryClass();
            lowRam = am.isLowRamDevice() || totalMb <= 2560 || memClass <= 192;
        }
        final int targetBufferBytes;
        final int minBufferMs;
        final int maxBufferMs;
        final int playbackMs;
        final int rebufferMs;
        final int backBufferMs;
        if (lowRam) {
            targetBufferBytes = 16 * 1024 * 1024;
            minBufferMs = 10_000;
            maxBufferMs = 25_000;
            playbackMs = 2_000;
            rebufferMs = 4_500;
            backBufferMs = 5_000;
        } else if (totalMb <= 4608) {
            targetBufferBytes = 36 * 1024 * 1024;
            minBufferMs = 15_000;
            maxBufferMs = 45_000;
            playbackMs = 2_500;
            rebufferMs = 5_000;
            backBufferMs = 10_000;
        } else {
            targetBufferBytes = 64 * 1024 * 1024;
            minBufferMs = 20_000;
            maxBufferMs = 60_000;
            playbackMs = 2_500;
            rebufferMs = 6_000;
            backBufferMs = 15_000;
        }

        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(60_000)
                .setReadTimeoutMs(60_000)
                .setAllowCrossProtocolRedirects(true);
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(this)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                .setEnableDecoderFallback(true);
        DefaultLoadControl load = new DefaultLoadControl.Builder()
                .setTargetBufferBytes(targetBufferBytes)
                .setBufferDurationsMs(minBufferMs, maxBufferMs, playbackMs, rebufferMs)
                .setPrioritizeTimeOverSizeThresholds(false)
                .setBackBuffer(backBufferMs, true)
                .build();
        player = new ExoPlayer.Builder(this, renderers)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(new DefaultDataSource.Factory(this, http))
                        .setLoadErrorHandlingPolicy(new DefaultLoadErrorHandlingPolicy(6)))
                .setLoadControl(load)
                .setSeekBackIncrementMs(SEEK_MS)
                .setSeekForwardIncrementMs(SEEK_MS)
                .build();
        view.setPlayer(player);
        view.setKeepScreenOn(true);
        view.setControllerVisibilityListener((PlayerView.ControllerVisibilityListener) visibility -> {
            titleView.setVisibility(visibility);
            topBar.setVisibility(visibility);
            topScrim.setVisibility(visibility);
            updateStatusVisibility();
        });
        styleSubtitles(view.getSubtitleView(), req);
        styleSubtitles(subsView, req);
        linkFocus();

        findViewById(R.id.subsBtn).setOnClickListener(v -> showSubtitleMenu());
        findViewById(R.id.syncBtn).setOnClickListener(v -> showSyncDialog());

        JSONArray list = req.optJSONArray("subtitles");
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject s = list.optJSONObject(i);
            if (s == null || s.optString("cuesUrl").isEmpty()) continue;
            OnlineSub o = new OnlineSub();
            o.cuesUrl = s.optString("cuesUrl");
            o.lang = s.optString("lang");
            o.label = LTR + languageName(o.lang) + " · " + s.optString("label");
            online.add(o);
        }

        // Embedded subtitles in the preferred language play if no online one is chosen.
        String preferred = req.optString("preferredSubLang");
        if (!preferred.isEmpty()) {
            player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                    .setPreferredTextLanguage(preferred)
                    .setSelectUndeterminedTextLanguage(false)
                    .build());
            for (int i = 0; i < online.size(); i++) {
                if (preferred.equals(online.get(i).lang)) { // the engine lists the best match first
                    selectOnline(i, true);
                    break;
                }
            }
        }

        MediaItem item = new MediaItem.Builder()
                .setUri(req.optString("url"))
                .setMediaMetadata(new MediaMetadata.Builder().setTitle(title).build())
                .build();
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_ENDED) {
                    ended = true;
                    finish();
                }
                updateStatusVisibility();
            }

            @Override
            public void onPlayerError(PlaybackException error) {
                showError(error);
            }
        });
        player.setMediaItem(item, Math.max(0, req.optLong("startMs")));
        player.prepare();
        player.setPlayWhenReady(true);
        pollStatus();
        renderSubtitles();
    }

    /** D-pad Up from the playback controls reaches the Subtitles / Sync buttons. */
    private void linkFocus() {
        int[] ids = {
                androidx.media3.ui.R.id.exo_play_pause, androidx.media3.ui.R.id.exo_prev,
                androidx.media3.ui.R.id.exo_next, androidx.media3.ui.R.id.exo_rew,
                androidx.media3.ui.R.id.exo_ffwd, androidx.media3.ui.R.id.exo_settings,
                androidx.media3.ui.R.id.exo_rew_with_amount, androidx.media3.ui.R.id.exo_ffwd_with_amount,
                androidx.media3.ui.R.id.exo_progress,
        };
        for (int id : ids) {
            View v = view.findViewById(id);
            if (v != null) v.setNextFocusUpId(R.id.subsBtn);
        }
        findViewById(R.id.subsBtn).setNextFocusDownId(androidx.media3.ui.R.id.exo_play_pause);
        findViewById(R.id.syncBtn).setNextFocusDownId(androidx.media3.ui.R.id.exo_play_pause);
    }

    /**
     * With the controls hidden, Left / Right seek 10 s (instead of only showing the controls) and
     * Space / Enter on a keyboard toggle play. With the controls up, the D-pad moves between buttons.
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int k = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        if (player != null && !view.isControllerFullyVisible()
                && (k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            if (down) seekBy(k == KeyEvent.KEYCODE_DPAD_RIGHT ? SEEK_MS : -SEEK_MS);
            return true;
        }
        if (player != null && k == KeyEvent.KEYCODE_SPACE) {
            if (down && event.getRepeatCount() == 0) {
                if (player.isPlaying()) player.pause(); else player.play();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void seekBy(long ms) {
        long dur = player.getDuration();
        long to = Math.max(0, player.getCurrentPosition() + ms);
        if (dur != C.TIME_UNSET) to = Math.min(to, Math.max(0, dur - 1000));
        player.seekTo(to); // keeps play / pause as it was
        if (seekToast != null) seekToast.cancel();
        seekToast = Toast.makeText(this, (ms > 0 ? "+" : "−") + Math.abs(ms / 1000) + "s", Toast.LENGTH_SHORT);
        seekToast.show();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // Remote shortcuts: CC / Menu open the subtitle menu.
        if (keyCode == KeyEvent.KEYCODE_CAPTIONS || keyCode == KeyEvent.KEYCODE_MENU) {
            showSubtitleMenu();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ------------------------------------------------------------------ subtitles

    private static int parseCssColor(String raw, int fallback) {
        if (raw == null) return fallback;
        String s = raw.trim();
        if (s.isEmpty()) return fallback;
        if ("transparent".equalsIgnoreCase(s)) return Color.TRANSPARENT;
        if (s.startsWith("#")) {
            try { return Color.parseColor(s); } catch (IllegalArgumentException ignored) { return fallback; }
        }
        if (s.regionMatches(true, 0, "rgba(", 0, 5) || s.regionMatches(true, 0, "rgb(", 0, 4)) {
            int open = s.indexOf('('), close = s.lastIndexOf(')');
            if (open < 0 || close <= open) return fallback;
            String[] parts = s.substring(open + 1, close).split(",");
            if (parts.length < 3) return fallback;
            try {
                int r = Math.max(0, Math.min(255, Math.round(Float.parseFloat(parts[0].trim()))));
                int g = Math.max(0, Math.min(255, Math.round(Float.parseFloat(parts[1].trim()))));
                int b = Math.max(0, Math.min(255, Math.round(Float.parseFloat(parts[2].trim()))));
                float alpha = parts.length >= 4 ? Float.parseFloat(parts[3].trim()) : 1f;
                int a = Math.max(0, Math.min(255, Math.round(alpha * 255f)));
                return Color.argb(a, r, g, b);
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        try { return Color.parseColor(s); } catch (IllegalArgumentException ignored) { return fallback; }
    }

    private void styleSubtitles(SubtitleView sv, JSONObject req) {
        if (sv == null) return;
        double subSize = req != null ? req.optDouble("subSize", 34) : 34;
        if (Double.isNaN(subSize) || subSize <= 0) subSize = 34;
        float scale = (float) Math.max(0.75, Math.min(2.2, (subSize / 34.0) * 1.3));
        int fgColor = parseCssColor(req != null ? req.optString("subColor", "") : "", Color.WHITE);
        int bgColor = parseCssColor(req != null ? req.optString("subBg", "") : "", 0x66000000);
        sv.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * scale);
        sv.setStyle(new CaptionStyleCompat(fgColor, bgColor, Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, Typeface.DEFAULT_BOLD));
    }

    /** One list: Off, the online subtitles, then the ones embedded in the file. */
    private void showSubtitleMenu() {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        int checked = 0;

        labels.add(l("Off"));
        actions.add(() -> {
            selectOnline(-1, false);
            setEmbeddedText(null, -1);
        });
        for (int i = 0; i < online.size(); i++) {
            final int idx = i;
            if (i == selectedOnline) checked = labels.size();
            labels.add(online.get(i).label);
            actions.add(() -> selectOnline(idx, false));
        }
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() != C.TRACK_TYPE_TEXT) continue;
            for (int i = 0; i < g.length; i++) {
                if (!g.isTrackSupported(i)) continue;
                Format f = g.getTrackFormat(i);
                final int track = i;
                if (selectedOnline < 0 && g.isTrackSelected(i)) checked = labels.size();
                String name = f.label != null ? f.label : languageName(f.language == null ? "" : f.language);
                labels.add(LTR + l("In video") + " · " + (name.isEmpty() ? l("Track") + " " + (i + 1) : name));
                actions.add(() -> {
                    selectOnline(-1, false);
                    setEmbeddedText(g, track);
                });
            }
        }
        if (labels.size() == 1) {
            Toast.makeText(this, l("No subtitles found for this video"), Toast.LENGTH_LONG).show();
            return;
        }
        new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle(l("Subtitles"))
                .setSingleChoiceItems(labels.toArray(new String[0]), checked, (d, which) -> {
                    actions.get(which).run();
                    d.dismiss();
                })
                .setNeutralButton(l("Sync…"), (d, w) -> showSyncDialog())
                .show();
    }

    /** group == null turns embedded subtitles off. */
    private void setEmbeddedText(Tracks.Group group, int track) {
        var p = player.getTrackSelectionParameters().buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT);
        if (group == null) p.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true);
        else p.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(new TrackSelectionOverride(group.getMediaTrackGroup(), track));
        player.setTrackSelectionParameters(p.build());
    }

    private void selectOnline(int index, boolean auto) {
        selectedOnline = index;
        cueStart = new double[0];
        cueEnd = new double[0];
        cueText = new CharSequence[0];
        shownKey = "";
        subsView.setCues(new ArrayList<>());
        final int token = ++loadToken;
        if (index < 0) return;
        setEmbeddedText(null, -1); // never show two subtitles at once
        final OnlineSub sub = online.get(index);
        subsIo.execute(() -> {
            try {
                JSONArray cues = new JSONObject(get(sub.cuesUrl, 30_000)).getJSONArray("cues");
                int n = cues.length();
                double[] s = new double[n], e = new double[n];
                CharSequence[] t = new CharSequence[n];
                for (int i = 0; i < n; i++) {
                    JSONObject c = cues.getJSONObject(i);
                    s[i] = c.optDouble("s");
                    e[i] = c.optDouble("e");
                    t[i] = styledText(c.optString("t"));
                }
                handler.post(() -> {
                    if (token != loadToken) return;
                    cueStart = s;
                    cueEnd = e;
                    cueText = t;
                    shownKey = "";
                    String name = sub.label.length() > 70 ? sub.label.substring(0, 70) + "…" : sub.label;
                    Toast.makeText(this, (auto ? l("Subtitle: ") : "") + name, Toast.LENGTH_SHORT).show();
                });
            } catch (Exception ex) {
                handler.post(() -> {
                    if (token != loadToken) return;
                    selectedOnline = -1;
                    Toast.makeText(this, l("Subtitle failed to load"), Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    /** Keeps <i>/<b>/<u> from the engine's cleaned text; everything else is literal. */
    private static CharSequence styledText(String t) {
        String html = t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replaceAll("&lt;(/?)([ibu])&gt;", "<$1$2>")
                .replace("\n", "<br>");
        return Build.VERSION.SDK_INT >= 24 ? Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY) : Html.fromHtml(html);
    }

    /** Shows the cues active at (position − delay); runs ~12 times a second. */
    private void renderSubtitles() {
        if (player == null) return;
        double t = (player.getCurrentPosition() / 1000.0 - delay) * rate;
        StringBuilder key = new StringBuilder();
        List<Cue> active = new ArrayList<>();
        int lo = 0, hi = cueStart.length - 1, idx = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (cueStart[mid] <= t) { idx = mid; lo = mid + 1; } else hi = mid - 1;
        }
        for (int i = Math.max(0, idx - 7); i <= idx; i++) {
            if (cueEnd[i] > t) {
                key.append(i).append(',');
                active.add(new Cue.Builder().setText(cueText[i]).build());
            }
        }
        if (!key.toString().equals(shownKey)) {
            shownKey = key.toString();
            subsView.setCues(active);
        }
        handler.postDelayed(this::renderSubtitles, 80);
    }

    private void showSyncDialog() {
        if (selectedOnline < 0) {
            Toast.makeText(this, l("Sync works with the online subtitles. Choose one in Subtitles first."), Toast.LENGTH_LONG).show();
            return;
        }
        float pad = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding((int) (16 * pad), (int) (12 * pad), (int) (16 * pad), 0);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        TextView value = new TextView(this);
        value.setTextSize(20);
        value.setMinWidth((int) (80 * pad));
        value.setGravity(Gravity.CENTER);
        Runnable show = () -> value.setText(String.format(Locale.US, "%+.1fs", delay));
        show.run();
        float[] steps = {-1f, -0.1f, 0.1f, 1f};
        Button focus = null;
        for (int i = 0; i < steps.length; i++) {
            final float step = steps[i];
            Button b = new Button(this);
            b.setAllCaps(false);
            b.setText(String.format(Locale.US, step < 0 ? "−%s" : "+%s", Math.abs(step) >= 1 ? "1s" : "0.1"));
            b.setOnClickListener(v -> { delay = Math.round((delay + step) * 10) / 10f; shownKey = ""; show.run(); });
            if (i == 2) { row.addView(value); focus = b; }
            row.addView(b);
        }
        box.addView(row);

        TextView driftTitle = new TextView(this);
        driftTitle.setText(l("Drift") + " — " + l("Use when the subtitle drifts further away as the film goes on"));
        driftTitle.setPadding(0, (int) (12 * pad), 0, (int) (4 * pad));
        box.addView(driftTitle);
        LinearLayout rates = new LinearLayout(this);
        rates.setOrientation(LinearLayout.HORIZONTAL);
        rates.setGravity(Gravity.CENTER);
        List<Button> rateButtons = new ArrayList<>();
        Runnable markRate = () -> {
            for (int i = 0; i < rateButtons.size(); i++) {
                boolean on = Math.abs(RATES[i] - rate) < 1e-9;
                rateButtons.get(i).setText((on ? "● " : "") + l(RATE_LABELS[i]));
            }
        };
        for (int i = 0; i < RATES.length; i++) {
            final double r = RATES[i];
            Button b = new Button(this);
            b.setAllCaps(false);
            b.setTextSize(12);
            b.setOnClickListener(v -> { rate = r; shownKey = ""; markRate.run(); });
            rateButtons.add(b);
            rates.addView(b);
        }
        markRate.run();
        android.widget.HorizontalScrollView scroll = new android.widget.HorizontalScrollView(this);
        scroll.addView(rates);
        box.addView(scroll);

        final Button first = focus;
        AlertDialog dialog = new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle(l("Subtitle sync"))
                .setMessage(l("Text before the voices → +. Text after the voices → −."))
                .setView(box)
                .setPositiveButton(l("Done"), null)
                .setNeutralButton(l("Reset"), null)
                .create();
        dialog.setOnShowListener(d -> {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                delay = 0; rate = 1; shownKey = ""; show.run(); markRate.run();
            });
            if (first != null) first.requestFocus();
        });
        dialog.show();
    }

    private static String languageName(String code) {
        switch (code) {
            case "fa": case "fas": case "per": return "فارسی";
            case "en": case "eng": return "English";
            case "ar": case "ara": return "العربية";
            case "tr": case "tur": return "Türkçe";
            case "": return "";
            default:
                String name = new Locale(code).getDisplayLanguage();
                return name.isEmpty() ? code : name;
        }
    }

    // ------------------------------------------------------------------ status + errors

    private static String get(String url, int readTimeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(3000);
        c.setReadTimeout(readTimeoutMs);
        try {
            if (c.getResponseCode() >= 400) throw new IOException("HTTP " + c.getResponseCode());
        } catch (IOException e) {
            c.disconnect();
            throw e;
        }
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    /** Peers and download speed from the engine, shown while buffering or when controls are up. */
    private void pollStatus() {
        if (statusUrl.isEmpty() || isFinishing()) return;
        io.execute(() -> {
            String text = null;
            try {
                JSONObject s = new JSONObject(get(statusUrl, 3000));
                if (!"idle".equals(s.optString("state"))) {
                    double speed = s.optDouble("downloadSpeed", 0);
                    text = String.format(Locale.US, l("%d peers · %s"),
                            s.optInt("peers"), speed > 1048576
                                    ? String.format(Locale.US, "%.1f MB/s", speed / 1048576)
                                    : String.format(Locale.US, "%d KB/s", Math.round(speed / 1024)));
                    if (s.optBoolean("lowDisk")) text += " · " + l("storage almost full");
                }
            } catch (Exception ignored) {
                // engine busy
            }
            final String t = text;
            handler.post(() -> {
                if (t != null) statusView.setText(t);
                updateStatusVisibility();
            });
        });
        handler.postDelayed(this::pollStatus, 1500);
    }

    private void updateStatusVisibility() {
        boolean buffering = player != null && player.getPlaybackState() != Player.STATE_READY;
        boolean show = statusView.getText().length() > 0 && (buffering || view.isControllerFullyVisible());
        statusView.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void showError(PlaybackException error) {
        String msg = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                || error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
                ? l("This source could not be loaded (too few peers?). Try another source.")
                : l("Playback failed: ") + error.getErrorCodeName();
        new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                .setTitle("CineMoy")
                .setMessage(msg)
                .setPositiveButton(l("Close"), (d, w) -> finish())
                .setOnCancelListener(d -> finish())
                .show();
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void finish() {
        if (player != null) {
            Intent result = new Intent();
            long dur = player.getDuration();
            result.putExtra(EXTRA_POSITION, player.getCurrentPosition());
            result.putExtra(EXTRA_DURATION, dur == C.TIME_UNSET ? 0 : dur);
            result.putExtra(EXTRA_ENDED, ended);
            setResult(RESULT_OK, result);
        }
        super.finish();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (player != null) player.pause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        io.shutdownNow();
        subsIo.shutdownNow();
        if (player != null) {
            player.release();
            player = null;
        }
        super.onDestroy();
    }

    private void goFullscreen() {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }
}
