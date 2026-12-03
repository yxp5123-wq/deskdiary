package app.deskdiary.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class OfficeJob extends Service {
    private static final String CHANNEL = "office-daily";
    private static final int NOTIFICATION = 7911;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static volatile boolean active;
    private static volatile long retryAt;
    private static volatile String transcription = "";
    private static volatile String summary = "";

    private final Handler main = new Handler(Looper.getMainLooper());
    private OfficePipeline pipeline;
    private Future<?> worker;

    static String transcription(Context context, String waiting) {
        return active ? transcription : OfficeRecorder.preferences(context)
                .getString("transcriptionError", waiting);
    }

    static String summary(Context context, boolean pending) {
        if (pending && BackendSettings.read(context).model.isEmpty()) return "请先设置模型后台";
        return active ? summary : OfficeRecorder.preferences(context)
                .getString("summaryError", pending ? "待转写完成" : "暂无待生成日报");
    }

    static void kick(Context context, boolean immediate) {
        if (active || (!immediate && SystemClock.elapsedRealtime() < retryAt)) return;
        if (BackendSettings.read(context).model.isEmpty()) return;
        OfficeStore store = new OfficeStore(context);
        if (store.hasDue(Instant.now(), ZoneId.systemDefault())) {
            try {
                context.startForegroundService(new Intent(context, OfficeJob.class));
            } catch (IllegalStateException | SecurityException unavailable) {
                retryAt = SystemClock.elapsedRealtime() + 5 * 60_000;
                OfficeAlarm.retry(context, retryAt);
                Log.w(DashboardActivity.TAG, "Could not start office daily processing");
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (worker != null) return START_REDELIVER_INTENT;
        BackendSettings settings = BackendSettings.read(this);
        if (settings.model.isEmpty()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        active = true;
        update("检查待转写录音", "待转写完成");
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(
                CHANNEL, "办公室日报处理", NotificationManager.IMPORTANCE_LOW));
        PendingIntent show = PendingIntent.getActivity(this, 0,
                new Intent(this, DashboardActivity.class), PendingIntent.FLAG_IMMUTABLE);
        startForeground(NOTIFICATION, new Notification.Builder(this, CHANNEL)
                .setSmallIcon(getApplicationInfo().icon).setContentTitle("办公室日报处理中")
                .setContentIntent(show).setOnlyAlertOnce(true).setOngoing(true).build());
        pipeline = new OfficePipeline(new OfficeStore(this), new OfficeGateway(settings), this::update);
        worker = WORKER.submit(() -> process(pipeline));
        return START_REDELIVER_INTENT;
    }

    private void update(String asr, String report) {
        transcription = asr;
        summary = report;
    }

    private void process(OfficePipeline current) {
        PowerManager.WakeLock lock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "note8:office-daily");
        lock.acquire();
        try {
            Log.i(DashboardActivity.TAG, "Office processing started");
            current.run(Instant.now(), ZoneId.systemDefault());
            OfficeRecorder.preferences(this).edit().remove("transcriptionError").remove("summaryError").apply();
            retryAt = 0;
            OfficeAlarm.clearRetry(this);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (Exception failed) {
            if (!Thread.currentThread().isInterrupted()) {
                String asr = summary.startsWith("日报 ") ? transcription : transcription + "待重试";
                String report = summary.startsWith("日报 ") ? summary + "待重试" : summary;
                OfficeRecorder.preferences(this).edit().putString("transcriptionError", asr)
                        .putString("summaryError", report).apply();
                retryAt = SystemClock.elapsedRealtime() + 5 * 60_000;
                OfficeAlarm.retry(this, retryAt);
                Log.w(DashboardActivity.TAG, "Office daily retry: " + failed.getClass().getSimpleName()
                        + (failed instanceof OfficeGateway.HttpFailure ? " HTTP "
                        + ((OfficeGateway.HttpFailure) failed).status : ""));
            }
        } finally {
            lock.release();
            main.post(() -> {
                if (pipeline == current) {
                    active = false;
                    stopSelf();
                }
            });
        }
    }

    @Override
    public void onDestroy() {
        OfficePipeline current = pipeline;
        pipeline = null;
        if (worker != null) worker.cancel(true);
        if (current != null) current.close();
        active = false;
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
