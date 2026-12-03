package app.deskdiary.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

final class OfficeGateway implements OfficePipeline.Transport {
    static final int SUMMARY_TIMEOUT_MS = 5 * 60_000;
    private static final int BODY_LIMIT = 1_500_000;
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "office-http-timeout");
        thread.setDaemon(true);
        return thread;
    });

    static { TIMER.setRemoveOnCancelPolicy(true); }
    private final String base;
    private final int summaryTimeout;
    private final String token;
    private volatile HttpURLConnection connection;

    OfficeGateway(BackendSettings settings) { this(settings.model + "v1/", SUMMARY_TIMEOUT_MS, settings.token); }

    OfficeGateway(String base, int summaryTimeout) {
        this(base, summaryTimeout, "");
    }

    private OfficeGateway(String base, int summaryTimeout, String token) {
        this.base = base;
        this.summaryTimeout = summaryTimeout;
        this.token = token;
    }

    @Override
    public void close() {
        HttpURLConnection current = connection;
        if (current != null) current.disconnect();
    }

    @Override
    public JSONObject transcribe(File audio) throws IOException, JSONException, InterruptedException {
        return request("audio/transcriptions", audio, null, 175_000, (in, started) -> {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) != -1; ) {
                if (bytes.size() + n > BODY_LIMIT) throw new IOException("Mac response is too large");
                bytes.write(buffer, 0, n);
            }
            return new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
        });
    }

    @Override
    public Chat chat(byte[] body) throws IOException, JSONException, InterruptedException {
        return request("chat/completions", null, body, summaryTimeout, OfficeGateway::readChat);
    }

    private static Chat readChat(InputStream input, long started) throws IOException, JSONException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
        StringBuilder text = new StringBuilder();
        String finish = "";
        int tokens = -1;
        int outputTokens = -1;
        long first = -1;
        int count = 0;
        boolean done = false;
        for (String line; (line = reader.readLine()) != null; ) {
            count += line.length() + 1;
            if (count > BODY_LIMIT) throw new IOException("Mac response is too large");
            if (!line.startsWith("data:")) continue;
            String data = line.substring(5).trim();
            if ("[DONE]".equals(data)) {
                done = true;
                break;
            }
            JSONObject event = new JSONObject(data);
            if (event.has("error")) throw new IOException("Mac summary stream returned an error");
            JSONObject usage = event.optJSONObject("usage");
            if (usage != null) {
                tokens = usage.optInt("prompt_tokens", tokens);
                outputTokens = usage.optInt("completion_tokens", outputTokens);
            }
            JSONArray choices = event.optJSONArray("choices");
            if (choices == null || choices.length() == 0) continue;
            JSONObject choice = choices.getJSONObject(0);
            if (!choice.isNull("finish_reason")) finish = choice.getString("finish_reason");
            JSONObject delta = choice.optJSONObject("delta");
            if (delta == null || delta.isNull("content")) continue;
            String part = delta.getString("content");
            if (first < 0 && !part.isEmpty()) first = millisSince(started);
            text.append(part);
        }
        if (!done || !"stop".equals(finish) || text.toString().trim().isEmpty()) {
            String reason = "length".equals(finish) ? "length" : "missing completion";
            throw new IOException("Incomplete meeting summary (" + reason + ", done=" + done
                    + ", inputTokens=" + tokens + ", outputTokens=" + outputTokens + ")");
        }
        return new Chat(text.toString().trim(), tokens, outputTokens, first, millisSince(started));
    }

    private <T> T request(String path, File audio, byte[] body, int timeout, ReadResponse<T> read)
            throws IOException, JSONException, InterruptedException {
        OfficePipeline.checkInterrupted();
        long started = System.nanoTime();
        HttpURLConnection request = (HttpURLConnection) new URL(base + path).openConnection();
        connection = request;
        ScheduledFuture<?> watchdog = TIMER.schedule(request::disconnect, timeout, TimeUnit.MILLISECONDS);
        try {
            OfficePipeline.checkInterrupted();
            request.setRequestMethod("POST");
            request.setConnectTimeout(Math.min(8000, timeout));
            request.setReadTimeout(timeout);
            request.setInstanceFollowRedirects(false);
            request.setUseCaches(false);
            request.setRequestProperty("Content-Type", audio == null ? "application/json" : "audio/wav");
            request.setRequestProperty("Connection", "close");
            BackendSettings.authorize(request, token);
            if (audio != null) request.setRequestProperty("X-Model", OfficeStore.MODEL);
            request.setDoOutput(true);
            request.setFixedLengthStreamingMode(audio == null ? body.length : audio.length());
            try (OutputStream out = request.getOutputStream()) {
                if (audio == null) out.write(body);
                else Files.copy(audio.toPath(), out);
            }
            int code = request.getResponseCode();
            if (code != 200) throw new HttpFailure(code);
            try (InputStream in = request.getInputStream()) {
                T result = read.read(in, started);
                if (millisSince(started) >= timeout) throw new SocketTimeoutException("Office request timed out");
                OfficePipeline.checkInterrupted();
                return result;
            }
        } catch (IOException failure) {
            OfficePipeline.checkInterrupted();
            if (millisSince(started) >= timeout && !(failure instanceof SocketTimeoutException)) {
                SocketTimeoutException elapsed = new SocketTimeoutException("Office request timed out");
                elapsed.initCause(failure);
                throw elapsed;
            }
            throw failure;
        } finally {
            watchdog.cancel(false);
            request.disconnect();
            connection = null;
        }
    }

    private static long millisSince(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private interface ReadResponse<T> {
        T read(InputStream in, long started) throws IOException, JSONException;
    }

    static final class HttpFailure extends IOException {
        final int status;

        HttpFailure(int status) {
            super("Mac gateway returned HTTP " + status);
            this.status = status;
        }
    }

    static final class Chat {
        final String text;
        final int inputTokens;
        final int outputTokens;
        final long firstMs;
        final long elapsedMs;

        Chat(String text, int inputTokens, int outputTokens, long firstMs, long elapsedMs) {
            this.text = text;
            this.inputTokens = inputTokens;
            this.outputTokens = outputTokens;
            this.firstMs = firstMs;
            this.elapsedMs = elapsedMs;
        }
    }
}
