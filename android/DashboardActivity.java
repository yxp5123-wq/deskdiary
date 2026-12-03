package app.deskdiary.android;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class DashboardActivity extends Activity {
    static final String TAG = "DeskDiary";
    private static final long MINUTE = 60000;
    private static final long REFRESH_WEATHER = 30 * MINUTE;
    private static final long RETRY_WEATHER = 3 * MINUTE;
    private static final int SOUND_PERMISSION = 1;
    private static final int OFFICE_PERMISSION = 2;
    private static final String PAGE = "file:///android_asset/monitor/index.html";
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("M月d日  ·  EEEE", Locale.SIMPLIFIED_CHINESE);

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService metricsWorker = Executors.newFixedThreadPool(2);
    private final Runnable refresh = this::refreshWeather;
    private final Runnable poll = this::pollMonitor;
    private final DarkScreenControl darkScreen = new DarkScreenControl();
    private final Runnable tickEnvironment = new Runnable() {
        @Override
        public void run() {
            publishEnvironment();
            checkDarkScreen();
            publishOfficeStatus();
            handler.postDelayed(this, 1000);
        }
    };
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            long millis = System.currentTimeMillis();
            publishHeader();
            handler.postDelayed(this, MINUTE - millis % MINUTE);
        }
    };
    private final BroadcastReceiver battery = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 0);
            batteryPercent = level < 0 || scale <= 0 ? -1 : Math.round(100f * level / scale);
            charging = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
                    == BatteryManager.BATTERY_STATUS_CHARGING;
            publishHeader();
        }
    };

    private WebView dashboard;
    private EnvironmentReadings environment;
    private KeyguardManager keyguard;
    private boolean foreground;
    private boolean soundAfterUnlock;
    private boolean soundAfterPermission;
    private String lastOfficeStatus;
    private boolean pageReady;
    private int batteryPercent = -1;
    private boolean charging;
    private boolean polling;
    private String lastSnapshot;
    private SharedPreferences preferences;
    private SharedPreferences displayPreferences;
    private File screenSleepRequest;
    private boolean darkScreenEnabled;
    private Weather weather;
    private boolean shown;
    private boolean requesting;
    private boolean cached;
    private boolean weatherFailed;
    private long nextRequest;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        environment = new EnvironmentReadings(this, this::checkDarkScreen);
        keyguard = getSystemService(KeyguardManager.class);
        displayPreferences = getSharedPreferences("display", MODE_PRIVATE);
        darkScreenEnabled = displayPreferences.getBoolean("darkScreen", false);
        screenSleepRequest = new File(getFilesDir(), "screen-sleep.request");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        dashboard = new WebView(this);
        dashboard.setBackgroundColor(0xff000000);
        dashboard.getSettings().setJavaScriptEnabled(true);
        dashboard.getSettings().setAllowContentAccess(false);
        dashboard.getSettings().setAllowFileAccess(false);
        dashboard.getSettings().setAllowFileAccessFromFileURLs(false);
        dashboard.getSettings().setAllowUniversalAccessFromFileURLs(false);
        dashboard.getSettings().setBlockNetworkLoads(true);
        dashboard.addJavascriptInterface(new BoardActions(), "Board");
        dashboard.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (!PAGE.equals(url)) return;
                pageReady = true;
                publishHeader();
                publishEnvironment();
                lastOfficeStatus = null;
                publishOfficeStatus();
                if (lastSnapshot != null) {
                    send("receiveSnapshot", lastSnapshot);
                }
            }
        });
        setContentView(dashboard);
        enterFullscreen();

        preferences = getSharedPreferences("weather", MODE_PRIVATE);
        String saved = preferences.getString("forecast", null);
        if (saved != null) {
            try {
                weather = new Weather(saved);
                cached = true;
            } catch (JSONException | DateTimeException invalid) {
                preferences.edit().remove("forecast").apply();
            }
        }
        dashboard.loadUrl(PAGE);
    }

    @Override
    protected void onStart() {
        super.onStart();
        shown = true;
        OfficeAlarm.schedule(this);
        OfficeJob.kick(this, true);
        registerReceiver(battery, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        tick.run();
        scheduleWeather();
        pollMonitor();
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = true;
        environment.startSensors();
        if (soundAfterPermission) {
            soundAfterPermission = false;
            environment.startSound();
        }
        continueSoundAfterUnlock();
        tickEnvironment.run();
    }

    @Override
    protected void onPause() {
        foreground = false;
        darkScreen.resetDelay();
        handler.removeCallbacks(tickEnvironment);
        environment.stop();
        publishEnvironment();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) {
            enterFullscreen();
            continueSoundAfterUnlock();
        } else {
            darkScreen.resetDelay();
        }
    }

    private void enterFullscreen() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    public void onBackPressed() {
        if (pageReady) dashboard.evaluateJavascript("window.navigateBack && window.navigateBack()", null);
        else finishAndRemoveTask();
    }

    @Override
    protected void onStop() {
        shown = false;
        unregisterReceiver(battery);
        handler.removeCallbacks(tick);
        handler.removeCallbacks(refresh);
        handler.removeCallbacks(poll);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        environment.close();
        worker.shutdownNow();
        metricsWorker.shutdownNow();
        handler.removeCallbacksAndMessages(null);
        dashboard.removeJavascriptInterface("Board");
        dashboard.destroy();
        super.onDestroy();
    }

    private void publishEnvironment() {
        if (!pageReady) return;
        try {
            JSONObject readings = environment.snapshot();
            if (OfficeRecorder.running) {
                readings.put("soundState", "office");
                if (Double.isFinite(OfficeRecorder.soundLevel)) readings.put("sound", OfficeRecorder.soundLevel);
            }
            send("receiveEnvironment", readings.toString());
        } catch (JSONException error) {
            Log.w(TAG, "Cannot build environment readings", error);
        }
    }

    private void checkDarkScreen() {
        if (!darkScreenEnabled || !foreground || !hasWindowFocus()) return;
        long now = SystemClock.elapsedRealtime();
        if (!darkScreen.observe(environment.light(), now)) return;
        File temporary = new File(screenSleepRequest.getParentFile(), "screen-sleep.tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(temporary)) {
                out.write((Long.toString(now / 1000) + "\n").getBytes(StandardCharsets.US_ASCII));
            }
            if (!temporary.renameTo(screenSleepRequest)) {
                throw new IOException("Could not publish screen sleep request");
            }
        } catch (IOException failure) {
            darkScreen.rearm();
            Log.w(TAG, "Cannot request dark-screen sleep", failure);
        }
    }

    private void toggleDarkScreen() {
        darkScreenEnabled = !darkScreenEnabled;
        displayPreferences.edit().putBoolean("darkScreen", darkScreenEnabled).apply();
        darkScreen.rearm();
        if (!darkScreenEnabled) screenSleepRequest.delete();
        publishHeader();
    }

    private void publishOfficeStatus() {
        if (!pageReady) return;
        try {
            OfficeStore store = new OfficeStore(this);
            SharedPreferences state = OfficeRecorder.preferences(this);
            JSONObject result = new JSONObject();
            result.put("state", OfficeRecorder.status);
            result.put("listening", OfficeRecorder.running || state.getBoolean("listening", false));

            int pending = 0;
            int review = 0;
            Instant now = Instant.now();
            ZoneId zone = ZoneId.systemDefault();
            LocalDate yesterday = now.atZone(zone).toLocalDate().minusDays(1);
            boolean waitingToday = false;
            boolean waitingYesterday = false;
            for (File day : OfficeStore.files(store.queue)) {
                if (!OfficeStore.validDay(day)) continue;
                LocalDate date = LocalDate.parse(day.getName());
                boolean due = OfficeSchedule.eligible(date, now, zone);
                for (File item : OfficeStore.files(day)) {
                    boolean audio = OfficeStore.audioFile(item);
                    if (!due && (audio || OfficeStore.partFile(item))) {
                        if (date.equals(yesterday)) waitingYesterday = true;
                        else waitingToday = true;
                    }
                    if (!audio) continue;
                    if (OfficeStore.reviewResult(item).isFile() || OfficeStore.keepAudio(item).isFile()) review++;
                    else if (!OfficeStore.result(item).isFile()) pending++;
                }
            }
            boolean due = store.hasDue(now, zone);
            String waitingStatus = "暂无待处理录音";
            if (due) waitingStatus = "等待处理积压录音";
            else if (waitingYesterday) waitingStatus = "等待早上 6 点转写";
            else if (waitingToday) waitingStatus = "等待明早 6 点转写";
            result.put("transcription", OfficeJob.transcription(this, waitingStatus));
            result.put("summary", OfficeJob.summary(this, due || waitingToday || waitingYesterday));
            result.put("pending", pending);
            result.put("review", review);
            JSONArray dates = new JSONArray();
            File[] reports = OfficeStore.files(store.reports);
            for (int i = reports.length - 1; i >= 0 && dates.length() < 90; i--) {
                String name = reports[i].getName();
                if (name.matches("办公室工作记录-[0-9]{4}-[0-9]{2}-[0-9]{2}\\.md")) {
                    dates.put(name.substring(name.length() - 13, name.length() - 3));
                }
            }
            result.put("dates", dates);
            String json = result.toString();
            if (!json.equals(lastOfficeStatus)) {
                lastOfficeStatus = json;
                send("receiveOfficeStatus", json);
            }
        } catch (JSONException invalid) {
            Log.w(TAG, "Office status unavailable");
        }
    }

    private void toggleOffice() {
        if (!foreground || isDestroyed()) return;
        if (OfficeRecorder.running || OfficeRecorder.preferences(this).getBoolean("listening", false)) {
            OfficeRecorder.pause(this);
            publishOfficeStatus();
            return;
        }
        if (keyguard != null && keyguard.isKeyguardLocked()) {
            keyguard.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                @Override public void onDismissSucceeded() { confirmOfficeStart(); }
            });
        } else {
            confirmOfficeStart();
        }
    }

    private void confirmOfficeStart() {
        if (isDestroyed() || isFinishing()) return;
        new AlertDialog.Builder(this).setTitle("开启办公室录音")
                .setMessage("开启后，两路麦克风持续监听，检测到人声时自动保存。请先让在场人员知情并同意。可以在看板或通知栏随时暂停。")
                .setNegativeButton("取消", null)
                .setPositiveButton("已取得同意，开启", (dialog, which) -> {
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        startOfficeCapture();
                    } else {
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, OFFICE_PERMISSION);
                    }
                }).show();
    }

    private void startOfficeCapture() {
        environment.stopSound();
        handler.postDelayed(() -> {
            if (!isFinishing() && !isDestroyed()) {
                OfficeRecorder.start(this);
                publishOfficeStatus();
            }
        }, 350);
    }

    private void toggleSound() {
        if (!foreground || isDestroyed()) return;
        if (OfficeRecorder.running) {
            Toast.makeText(this, "正在显示办公室录音的实时声强", Toast.LENGTH_SHORT).show();
            return;
        }
        if (environment.soundRequested()) {
            environment.stopSound();
            publishEnvironment();
        } else if (keyguard != null && keyguard.isKeyguardLocked()) {
            keyguard.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                @Override
                public void onDismissSucceeded() {
                    soundAfterUnlock = true;
                    continueSoundAfterUnlock();
                }

                @Override
                public void onDismissError() {
                    Toast.makeText(DashboardActivity.this, "请先解锁手机，再开启声强", Toast.LENGTH_SHORT).show();
                }
            });
        } else {
            requestSoundAccess();
        }
    }

    private void continueSoundAfterUnlock() {
        if (soundAfterUnlock && foreground && hasWindowFocus()) {
            soundAfterUnlock = false;
            requestSoundAccess();
        }
    }

    private void requestSoundAccess() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            environment.startSound();
            publishEnvironment();
        } else {
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, SOUND_PERMISSION);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        if (code == OFFICE_PERMISSION) {
            if (grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) startOfficeCapture();
            else Toast.makeText(this, "麦克风权限未开启", Toast.LENGTH_SHORT).show();
            return;
        }
        if (code != SOUND_PERMISSION) return;
        if (grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) {
            if (foreground) environment.startSound();
            else soundAfterPermission = true;
        } else {
            environment.permissionDenied();
        }
        publishEnvironment();
    }

    private void scheduleWeather() {
        if (shown && !requesting && !BackendSettings.read(this).weather.isEmpty()) {
            handler.postDelayed(refresh, Math.max(0, nextRequest - SystemClock.elapsedRealtime()));
        }
    }

    private void refreshWeather() {
        String coordinates = BackendSettings.read(this).weather;
        if (coordinates.isEmpty()) return;
        requesting = true;
        worker.execute(() -> {
            Weather result;
            try {
                result = Weather.fetch(coordinates);
            } catch (IOException | JSONException | DateTimeException failure) {
                Log.w(TAG, "Weather request failed", failure);
                result = null;
            }
            Weather response = result;
            handler.post(() -> {
                if (coordinates.equals(BackendSettings.read(this).weather)) acceptWeather(response);
                else {
                    requesting = false;
                    scheduleWeather();
                }
            });
        });
    }

    private void acceptWeather(Weather response) {
        if (isDestroyed()) return;
        requesting = false;
        Instant now = Instant.now();
        weatherFailed = response == null || !response.isFresh(now);
        nextRequest = SystemClock.elapsedRealtime() + (weatherFailed ? RETRY_WEATHER : REFRESH_WEATHER);
        cached = weatherFailed && weather != null;
        if (!weatherFailed) {
            weather = response;
            preferences.edit().putString("forecast", weather.payload).apply();
            Log.i(TAG, "Weather updated at " + weather.measuredAt);
        }
        if (shown) {
            publishHeader();
            scheduleWeather();
        }
    }

    private void publishHeader() {
        if (!pageReady) return;
        Instant now = Instant.now();
        ZonedDateTime local = now.atZone(ZoneId.systemDefault());
        try {
            JSONObject header = new JSONObject();
            header.put("clock", local.format(CLOCK));
            header.put("date", local.format(DATE));
            header.put("battery", batteryPercent);
            header.put("charging", charging);
            header.put("darkScreen", darkScreenEnabled);
            if (weather != null && weather.isFresh(now)) {
                header.put("weather", weather.temperature + " " + weather.description());
                header.put("range", weather.todayRange(now));
                header.put("cached", cached);
                int icon = Weather.icon(weather.code);
                if (icon == 0 && weather.night) icon = 7;
                header.put("icon", icon);
            } else {
                header.put("weather", BackendSettings.read(this).weather.isEmpty()
                        ? "未设置天气" : weatherFailed ? "天气暂不可用" : "天气更新中");
            }
            send("receiveHeader", header.toString());
        } catch (JSONException error) {
            Log.w(TAG, "Cannot build dashboard header", error);
        }
    }

    private void pollMonitor() {
        if (!shown || polling || isDestroyed()) return;
        polling = true;
        metricsWorker.submit(() -> {
            String response = readMonitor("state");
            handler.post(() -> {
                if (isDestroyed()) return;
                polling = false;
                if (response != null) lastSnapshot = response;
                send("receiveSnapshot", response);
                if (shown) handler.postDelayed(poll, 8000);
            });
        });
    }

    private void send(String function, String json) {
        if (!pageReady || isDestroyed()) return;
        String argument = json == null ? "null" : "JSON.parse(" + JSONObject.quote(json) + ")";
        dashboard.evaluateJavascript("window." + function + "(" + argument + ")", null);
    }

    private String readMonitor(String path) {
        BackendSettings settings = BackendSettings.read(this);
        if (settings.monitor.isEmpty()) return null;
        HttpURLConnection http = null;
        try {
            http = (HttpURLConnection) new URL(settings.monitor + "v1/" + path).openConnection();
            http.setConnectTimeout(4000);
            http.setReadTimeout(6000);
            http.setInstanceFollowRedirects(false);
            BackendSettings.authorize(http, settings.token);
            if (http.getResponseCode() != 200) return null;
            try (InputStream input = http.getInputStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (bytes.size() + count > 2200000) return null;
                    bytes.write(buffer, 0, count);
                }
                return new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8)).toString();
            }
        } catch (IOException | JSONException error) {
            Log.w(TAG, "Monitor unavailable: " + error.getClass().getSimpleName());
            return null;
        } finally {
            if (http != null) http.disconnect();
        }
    }

    private void openBackendSettings() {
        BackendSettings old = BackendSettings.read(this);
        LinearLayout fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        fields.setPadding(pad, 0, pad, 0);
        EditText model = settingsField(fields, "模型后台地址", old.model, InputType.TYPE_TEXT_VARIATION_URI);
        EditText monitor = settingsField(fields, "监控后台地址（可选）", old.monitor, InputType.TYPE_TEXT_VARIATION_URI);
        EditText token = settingsField(fields, "访问令牌（可选）", old.token, InputType.TYPE_TEXT_VARIATION_PASSWORD);
        EditText coordinates = settingsField(fields, "天气纬度,经度（可选）", old.weather, 0);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(fields);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("后台设置").setView(scroll)
                .setNegativeButton("取消", null).setPositiveButton("保存", null)
                .setNeutralButton("测试连接", null).create();
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
                BackendSettings settings = readFields(model, monitor, token, coordinates);
                if (settings == null) return;
                if (!BackendSettings.save(this, settings)) {
                    Toast.makeText(this, "保存后台设置失败", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!old.weather.equals(settings.weather)) {
                    weather = null;
                    nextRequest = 0;
                    handler.removeCallbacks(refresh);
                    preferences.edit().remove("forecast").apply();
                    publishHeader();
                    scheduleWeather();
                }
                lastSnapshot = null;
                handler.removeCallbacks(poll);
                pollMonitor();
                OfficeJob.kick(this, true);
                dialog.dismiss();
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(button -> {
                BackendSettings settings = readFields(model, monitor, token, coordinates);
                if (settings == null) return;
                button.setEnabled(false);
                metricsWorker.submit(() -> {
                    String message = "模型后台 " + connectionStatus(settings.model, "health/liveliness", settings.token)
                            + "；监控后台 " + connectionStatus(settings.monitor, "v1/state", settings.token);
                    handler.post(() -> {
                        button.setEnabled(true);
                        if (dialog.isShowing() && !isDestroyed()) {
                            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                        }
                    });
                });
            });
        });
        dialog.show();
    }

    private EditText settingsField(LinearLayout form, String hint, String value, int variation) {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | variation);
        field.setHint(hint);
        field.setText(value);
        form.addView(field);
        return field;
    }

    private BackendSettings readFields(EditText model, EditText monitor, EditText token, EditText coordinates) {
        try {
            return new BackendSettings(model.getText().toString(), monitor.getText().toString(),
                    token.getText().toString(), coordinates.getText().toString());
        } catch (IllegalArgumentException invalid) {
            Toast.makeText(this, invalid.getMessage(), Toast.LENGTH_SHORT).show();
            return null;
        }
    }

    private static String connectionStatus(String base, String path, String token) {
        if (base.isEmpty()) return "未设置";
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(base + path).openConnection();
            connection.setConnectTimeout(4000);
            connection.setReadTimeout(5000);
            connection.setInstanceFollowRedirects(false);
            BackendSettings.authorize(connection, token);
            int status = connection.getResponseCode();
            return status == 200 ? "已连通" : "HTTP " + status;
        } catch (IOException unavailable) {
            return "连接失败";
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    final class BoardActions {
        @JavascriptInterface
        public void openSettings() {
            runOnUiThread(DashboardActivity.this::openBackendSettings);
        }

        @JavascriptInterface
        public String officeLevel() {
            return OfficeRecorder.levelMeter;
        }

        @JavascriptInterface
        public void toggleOffice() {
            runOnUiThread(DashboardActivity.this::toggleOffice);
        }

        @JavascriptInterface
        public void readOfficeReport(String date) {
            if (date == null || !date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) return;
            runOnUiThread(() -> {
                if (!shown || isDestroyed()) return;
                metricsWorker.submit(() -> {
                    JSONObject result = new JSONObject();
                    try {
                        result.put("date", date);
                        OfficeStore store = new OfficeStore(DashboardActivity.this);
                        result.put("content", OfficeStore.read(store.report(date)));
                        File source = store.sources(date);
                        if (source.isFile()) {
                            JSONObject archive = new JSONObject(OfficeStore.read(source));
                            result.put("sources", archive.getJSONArray("entries"));
                            result.put("asrReview", archive.getJSONArray("asrReview"));
                        }
                    } catch (IOException | JSONException | RuntimeException error) {
                        Log.w(TAG, "Could not open office report");
                    }
                    handler.post(() -> send("receiveOfficeReport", result.toString()));
                });
            });
        }

        @JavascriptInterface
        public void refreshOffice() {
            runOnUiThread(() -> OfficeJob.kick(DashboardActivity.this, true));
        }

        @JavascriptInterface
        public void toggleDarkScreen() {
            runOnUiThread(DashboardActivity.this::toggleDarkScreen);
        }

        @JavascriptInterface
        public void toggleSound() {
            runOnUiThread(DashboardActivity.this::toggleSound);
        }

        @JavascriptInterface
        public void exit() {
            runOnUiThread(() -> finishAndRemoveTask());
        }

        @JavascriptInterface
        public void history(String id, int seconds) {
            if (id == null || !id.matches("[a-zA-Z0-9:.%-]{1,80}")) return;
            if (seconds != 300 && seconds != 3600 && seconds != 86400) return;
            runOnUiThread(() -> {
                if (!shown || isDestroyed()) return;
                metricsWorker.submit(() -> {
                    try {
                        String response = readMonitor("history?id=" + URLEncoder.encode(id, "UTF-8")
                                + "&seconds=" + seconds);
                        JSONObject result = response == null ? new JSONObject() : new JSONObject(response);
                        result.put("id", id);
                        result.put("seconds", seconds);
                        handler.post(() -> send("receiveHistory", result.toString()));
                    } catch (IOException | JSONException error) {
                        Log.w(TAG, "Could not read device history", error);
                    }
                });
            });
        }
    }
}
