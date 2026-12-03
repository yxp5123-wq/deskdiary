package app.deskdiary.android;

import android.content.Context;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.LongBuffer;
import java.util.HashMap;
import java.util.Map;

final class OfficeVad implements AutoCloseable {
    private static final int CONTEXT = 64;
    private static final int SAMPLES = OfficeStore.FRAME_SAMPLES;
    private final OrtEnvironment env = OrtEnvironment.getEnvironment();
    private final OrtSession session;
    private final OnnxTensor rate;
    private final Channel[] channels = {new Channel(), new Channel()};

    OfficeVad(Context context) throws IOException, OrtException {
        byte[] model;
        try (InputStream input = context.getAssets().open("silero_vad.onnx");
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            for (int n; (n = input.read(buffer)) != -1; ) out.write(buffer, 0, n);
            model = out.toByteArray();
        }
        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(1);
            options.setInterOpNumThreads(1);
            session = env.createSession(model, options);
        }
        try {
            rate = OnnxTensor.createTensor(env, LongBuffer.wrap(new long[]{OfficeStore.RATE}), new long[0]);
        } catch (OrtException error) {
            session.close();
            throw error;
        }
    }

    float probability(short[] stereo, int channel) throws OrtException {
        Channel state = channels[channel];
        for (int i = 0; i < SAMPLES; i++) state.wave[0][CONTEXT + i] = stereo[i * 2 + channel] / 32768f;
        try (OnnxTensor audio = OnnxTensor.createTensor(env, state.wave);
             OnnxTensor memory = OnnxTensor.createTensor(env, state.memory)) {
            Map<String, OnnxTensor> inputs = new HashMap<>();
            inputs.put("input", audio);
            inputs.put("state", memory);
            inputs.put("sr", rate);
            try (OrtSession.Result result = session.run(inputs)) {
                float value = ((float[][])result.get(0).getValue())[0][0];
                state.memory = (float[][][])result.get(1).getValue();
                System.arraycopy(state.wave[0], SAMPLES, state.wave[0], 0, CONTEXT);
                return value;
            }
        }
    }

    @Override
    public void close() throws OrtException {
        rate.close();
        session.close();
    }

    private static final class Channel {
        final float[][] wave = new float[1][CONTEXT + SAMPLES];
        float[][][] memory = new float[2][1][128];
    }
}
