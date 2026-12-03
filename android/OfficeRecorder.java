package app.deskdiary.android;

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
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.MicrophoneInfo;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Process;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Deque;

public final class OfficeRecorder extends Service {
    private static final String CHANNEL = "office-recording";
    private static final String PAUSE = "app.deskdiary.android.PAUSE_OFFICE";
    private static final int NOTIFICATION = 7910;
    private static final int PREROLL = 62;
    private static final int END_SILENCE = 312;
    private static final int START_SPEECH = 4;
    private static final double CHANNEL_ONE_GAIN = Math.pow(10.0, 12.0 / 20.0);

    static volatile String status = "已暂停";
    static volatile boolean running;
    static volatile double soundLevel = Double.NaN;
    static volatile String levelMeter = "";

    private volatile boolean stopping;
    private Thread worker;
    private NotificationManager notifications;

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("office", Context.MODE_PRIVATE);
    }

    static void start(Context context) {
        preferences(context).edit().putBoolean("listening", true).apply();
        context.startForegroundService(new Intent(context, OfficeRecorder.class));
    }

    static void pause(Context context) {
        preferences(context).edit().putBoolean("listening", false).apply();
        context.stopService(new Intent(context, OfficeRecorder.class));
    }

    static void restore(Context context) {
        if (preferences(context).getBoolean("listening", false) &&
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            context.startForegroundService(new Intent(context, OfficeRecorder.class));
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && PAUSE.equals(intent.getAction())) {
            preferences(this).edit().putBoolean("listening", false).apply();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!preferences(this).getBoolean("listening", false) ||
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (worker == null) {
            notifications = getSystemService(NotificationManager.class);
            notifications.createNotificationChannel(new NotificationChannel(
                    CHANNEL, "办公室录音", NotificationManager.IMPORTANCE_LOW));
            startForeground(NOTIFICATION, notification("正在启动双路监听"));
            running = true;
            status = "正在启动";
            stopping = false;
            worker = new Thread(this::capture, "office-stereo");
            worker.start();
        }
        return START_STICKY;
    }

    private Notification notification(String text) {
        PendingIntent show = PendingIntent.getActivity(this, 0,
                new Intent(this, DashboardActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent pause = PendingIntent.getService(this, 1,
                new Intent(this, OfficeRecorder.class).setAction(PAUSE), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(getApplicationInfo().icon)
                .setContentTitle("设备看板 · 办公室记录").setContentText(text)
                .setVisibility(Notification.VISIBILITY_PUBLIC).setOnlyAlertOnce(true).setOngoing(true)
                .setContentIntent(show).addAction(new Notification.Action.Builder(null, "暂停", pause).build())
                .build();
    }

    private void publish(String value) {
        status = value;
        if (!stopping && notifications != null) notifications.notify(NOTIFICATION, notification(value));
    }

    @Override
    public void onDestroy() {
        stopping = true;
        if (worker != null) worker.interrupt();
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private AudioRecord openStereo() {
        AudioManager manager = getSystemService(AudioManager.class);
        boolean raw = "true".equals(manager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED));
        int source = raw ? MediaRecorder.AudioSource.UNPROCESSED : MediaRecorder.AudioSource.CAMCORDER;
        int mask = AudioFormat.CHANNEL_IN_STEREO;
        int minimum = AudioRecord.getMinBufferSize(OfficeStore.RATE, mask, AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IllegalStateException("Stereo capture unavailable");
        AudioRecord recorder = new AudioRecord(source, OfficeStore.RATE, mask, AudioFormat.ENCODING_PCM_16BIT,
                Math.max(minimum, 4 * OfficeStore.FRAME_BYTES));
        if (recorder.getState() != AudioRecord.STATE_INITIALIZED || recorder.getChannelCount() != 2) {
            recorder.release();
            throw new IllegalStateException("Stereo capture unavailable");
        }
        return recorder;
    }

    private static void applyChannelOneGain(short[] samples) {
        for (int i = 0; i < samples.length; i += 2) {
            int amplified = (int) Math.round(samples[i] * CHANNEL_ONE_GAIN);
            samples[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, amplified));
        }
    }

    private static final class LevelWindow {
        private int frames;
        private double level = -96;
        private boolean voice;
        private boolean clipping;

        void accept(short[] samples, boolean activeSpeech) {
            level = Math.max(level, EnvironmentReadings.fullScaleLevel(samples, samples.length));
            voice |= activeSpeech;
            if (!clipping) {
                for (short sample : samples) {
                    if (sample == Short.MIN_VALUE || sample == Short.MAX_VALUE) {
                        clipping = true;
                        break;
                    }
                }
            }
            if (++frames < 4) return;
            String state = clipping ? "clipping" : voice ? "voice" : "idle";
            levelMeter = "[" + Math.round(level) + ",\"" + state + "\"]";
            frames = 0;
            level = -96;
            voice = false;
            clipping = false;
        }
    }

    private void capture() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        AudioRecord recorder = null;
        PowerManager.WakeLock awake = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "note8:office-recording");
        OfficeStore store = new OfficeStore(this);
        OfficeStore.Segment segment = null;
        boolean failed = false;
        try (OfficeVad detector = new OfficeVad(this)) {
            if (stopping) return;
            awake.acquire();
            recorder = openStereo();
            recorder.startRecording();
            if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("Could not start stereo capture");
            }
            logMicrophoneMapping(recorder);
            publish("监听中");
            short[] samples = new short[OfficeStore.FRAME_SAMPLES * 2];
            LevelWindow meter = new LevelWindow();
            Deque<byte[]> ring = new ArrayDeque<>();
            ByteBuffer bytes = ByteBuffer.allocate(OfficeStore.FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN);
            int speechFrames = 0;
            int silentFrames = 0;
            String day = OfficeStore.dayAt(System.currentTimeMillis());
            while (!stopping) {
                for (int offset = 0; offset < samples.length; ) {
                    int received = recorder.read(samples, offset, samples.length - offset, AudioRecord.READ_BLOCKING);
                    if (received <= 0) throw new IOException("Could not read stereo audio");
                    offset += received;
                }
                if (stopping) break;
                long now = System.currentTimeMillis();
                String currentDay = OfficeStore.dayAt(now);
                if (!currentDay.equals(day)) {
                    OfficeStore.Segment completed = segment;
                    segment = null;
                    finish(completed);
                    ring.clear();
                    speechFrames = 0;
                    silentFrames = 0;
                    day = currentDay;
                    publish("监听中");
                }
                soundLevel = EnvironmentReadings.fullScaleLevel(samples, samples.length);
                applyChannelOneGain(samples);
                float left = detector.probability(samples, 0);
                float right = detector.probability(samples, 1);
                boolean speech = Math.max(left, right) >= 0.45f;
                meter.accept(samples, speech && (segment != null || speechFrames >= START_SPEECH - 1));
                bytes.asShortBuffer().put(samples);
                if (segment == null) {
                    if (ring.size() == PREROLL) ring.removeFirst();
                    ring.addLast(bytes.array().clone());
                    speechFrames = speech ? speechFrames + 1 : 0;
                    if (speechFrames < START_SPEECH) continue;
                    long first = now - (ring.size() - 1L) * 32;
                    if (!OfficeStore.dayAt(first).equals(day)) first = now;
                    segment = store.begin(first);
                    for (byte[] pcm : ring) segment.append(pcm);
                    ring.clear();
                    silentFrames = 0;
                    publish("录音中");
                } else {
                    segment.append(bytes.array());
                    silentFrames = speech ? 0 : silentFrames + 1;
                    if (silentFrames >= END_SILENCE || segment.frames >= OfficeStore.MAX_FRAMES) {
                        OfficeStore.Segment completed = segment;
                        segment = null;
                        finish(completed);
                        speechFrames = 0;
                        publish("监听中");
                    }
                }
            }
        } catch (Exception | LinkageError error) {
            if (!stopping) {
                failed = true;
                preferences(this).edit().putBoolean("listening", false).apply();
                Log.w(DashboardActivity.TAG, "Office capture stopped: " + error.getClass().getSimpleName(), error);
            }
        } finally {
            if (recorder != null) recorder.release();
            if (awake.isHeld()) awake.release();
            try {
                finish(segment);
            } catch (IOException error) {
                failed = true;
                Log.w(DashboardActivity.TAG, "Office recording needs recovery", error);
                OfficeJob.kick(this, false);
            }
            soundLevel = Double.NaN;
            levelMeter = "";
            running = false;
            status = failed ? "采集异常" : "已暂停";
            if (failed) stopSelf();
        }
    }

    private void finish(OfficeStore.Segment segment) throws IOException {
        if (segment == null) return;
        segment.finish();
        OfficeJob.kick(this, false);
    }

    private static void logMicrophoneMapping(AudioRecord recorder) {
        try {
            for (MicrophoneInfo mic : recorder.getActiveMicrophones()) {
                Log.i(DashboardActivity.TAG, "Office stereo mic=" + mic.getDescription() + " mapping=" + mic.getChannelMapping());
            }
        } catch (IOException | RuntimeException unavailable) {
            Log.i(DashboardActivity.TAG, "Office microphone mapping unavailable");
        }
    }
}
