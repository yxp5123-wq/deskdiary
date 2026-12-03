package app.deskdiary.android;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class EnvironmentReadings implements SensorEventListener {
    private static final int SAMPLE_RATE = 16000;
    private static final int WINDOW_SAMPLES = SAMPLE_RATE / 4;

    private final SensorManager sensors;
    private final Runnable onLightChanged;
    private final int audioSource;
    private final ExecutorService audioWorker = Executors.newSingleThreadExecutor();
    private double light = Double.NaN;
    private double pressure = Double.NaN;
    private double magnetic = Double.NaN;
    private SoundCapture capture;
    private boolean denied;

    EnvironmentReadings(Context context, Runnable onLightChanged) {
        sensors = context.getSystemService(SensorManager.class);
        this.onLightChanged = onLightChanged;
        AudioManager audio = context.getSystemService(AudioManager.class);
        audioSource = audio != null && "true".equals(
                audio.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED))
                ? MediaRecorder.AudioSource.UNPROCESSED : MediaRecorder.AudioSource.VOICE_RECOGNITION;
    }

    void startSensors() {
        if (sensors == null) return;
        for (int type : new int[] {Sensor.TYPE_LIGHT, Sensor.TYPE_PRESSURE, Sensor.TYPE_MAGNETIC_FIELD}) {
            Sensor sensor = sensors.getDefaultSensor(type);
            if (sensor != null) sensors.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL);
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        float[] values = event.values;
        switch (event.sensor.getType()) {
            case Sensor.TYPE_LIGHT:
                light = values[0] >= 0 ? values[0] : Double.NaN;
                onLightChanged.run();
                break;
            case Sensor.TYPE_PRESSURE:
                pressure = values[0] > 0 ? values[0] : Double.NaN;
                break;
            case Sensor.TYPE_MAGNETIC_FIELD:
                magnetic = Math.hypot(Math.hypot(values[0], values[1]), values[2]);
                break;
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    void stop() {
        if (sensors != null) sensors.unregisterListener(this);
        light = pressure = magnetic = Double.NaN;
        stopSound();
    }

    double light() {
        return light;
    }

    void close() {
        stop();
        audioWorker.shutdownNow();
    }

    boolean soundRequested() {
        return capture != null && !capture.failed;
    }

    void startSound() {
        if (soundRequested()) return;
        denied = false;
        capture = new SoundCapture();
        audioWorker.execute(capture);
    }

    void stopSound() {
        if (capture != null) capture.cancelled = true;
        capture = null;
    }

    void permissionDenied() {
        denied = true;
    }

    JSONObject snapshot() throws JSONException {
        JSONObject result = new JSONObject();
        addReading(result, "light", light);
        addReading(result, "pressure", pressure);
        addReading(result, "magnetic", magnetic);
        String state = denied ? "denied" : "off";
        if (capture != null) {
            state = capture.failed ? "error" : "on";
            if (!capture.failed) addReading(result, "sound", capture.level);
        }
        result.put("soundState", state);
        return result;
    }

    private static void addReading(JSONObject result, String key, double value) throws JSONException {
        if (Double.isFinite(value)) result.put(key, value);
    }

    static double fullScaleLevel(short[] pcm, int count) {
        double sum = 0;
        for (int i = 0; i < count; i++) {
            double sample = pcm[i] / 32768.0;
            sum += sample * sample;
        }
        return Math.max(-96, 10 * Math.log10(sum / count));
    }

    private final class SoundCapture implements Runnable {
        volatile boolean cancelled;
        volatile boolean failed;
        volatile double level = Double.NaN;

        @Override
        public void run() {
            if (cancelled) return;
            AudioRecord recorder = null;
            try {
                int minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                if (minimum <= 0) throw new IllegalStateException("Microphone format unavailable");
                recorder = new AudioRecord(audioSource, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, Math.max(minimum, 2 * WINDOW_SAMPLES));
                if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                    throw new IllegalStateException("Microphone unavailable");
                }
                if (cancelled) return;
                recorder.startRecording();
                if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IllegalStateException("Microphone could not start");
                }
                short[] pcm = new short[WINDOW_SAMPLES];
                while (!cancelled) {
                    int count = recorder.read(pcm, 0, pcm.length);
                    if (count <= 0) throw new IllegalStateException("Microphone read failed: " + count);
                    level = fullScaleLevel(pcm, count);
                }
            } catch (RuntimeException error) {
                if (!cancelled) {
                    failed = true;
                    Log.w(DashboardActivity.TAG, "Sound meter unavailable", error);
                }
            } finally {
                if (recorder != null) recorder.release();
            }
        }
    }
}
