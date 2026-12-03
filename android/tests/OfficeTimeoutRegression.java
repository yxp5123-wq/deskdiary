package app.deskdiary.android;

import android.content.Context;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class OfficeTimeoutRegression {
    private static final String DAY = "2026-12-02";
    private static final ZoneId ZONE = ZoneId.of("Asia/Taipei");
    private static final Instant WAKE = Instant.parse("2026-12-02T22:00:00Z");
    private static final int OLD_LIMIT = 1_200;
    private static final int NEW_LIMIT = OfficeGateway.SUMMARY_TIMEOUT_MS / 100;

    public static void main(String[] args) throws Exception {
        check(OfficeGateway.SUMMARY_TIMEOUT_MS == TimeUnit.MINUTES.toMillis(5), "Expected five-minute default");
        File root = new File(args[0]);
        verifySlowFinal(new File(root, "slow"));
        verifyStalledFinal(new File(root, "stalled"));
        verifyPulsingFinal(new File(root, "pulsing"));
        verifyTruncatedOutput(new File(root, "truncated"));
    }

    private static void verifySlowFinal(File root) throws Exception {
        OfficeStore store = setup(root);
        try (Service service = new Service(Mode.SLOW)) {
            run(store, service, NEW_LIMIT, WAKE.minusSeconds(1));
            check(service.transcriptions.get() == 0, "Report started before 06:00");
            long oldTime = readTimeout(store, service, OLD_LIMIT);
            check(clip(store).isFile() && !store.report(DAY).isFile(), "Failure changed the original archive");
            long start = System.nanoTime();
            run(store, service, NEW_LIMIT, WAKE);
            long newTime = millisSince(start);
            check(service.transcriptions.get() == 1 && service.groups.get() == 1,
                    "Retry repeated a completed transcription or group");
            check(service.finals.size() == 2 && service.finals.get(0).equals(service.finals.get(1)),
                    "Timeout change altered the final-summary input");
            check(OfficeStore.read(store.report(DAY)).contains("验收后交回签字表"), "Missing final report");
            check(store.sources(DAY).isFile() && !clip(store).exists(), "Archive was not committed");
            System.out.printf("PASS slow final: old timeout %d ms; new completed %d ms, reused progress and archived%n",
                    oldTime, newTime);
        }
    }

    private static void verifyStalledFinal(File root) throws Exception {
        OfficeStore store = setup(root);
        try (Service service = new Service(Mode.STALLED)) {
            long elapsed = readTimeout(store, service, NEW_LIMIT);
            check(elapsed >= NEW_LIMIT - 250 && elapsed < NEW_LIMIT + 1_200,
                    "Stalled response did not honor five-minute scaled deadline: " + elapsed);
            check(clip(store).isFile() && OfficeStore.savedResult(clip(store)).isFile()
                    && !store.report(DAY).exists(), "Timeout did not retain partial progress");
            System.out.printf("PASS stalled final: new timeout %d ms, retained audio and checkpoints%n", elapsed);
        }
    }

    private static void verifyPulsingFinal(File root) throws Exception {
        OfficeStore store = setup(root);
        try (Service service = new Service(Mode.PULSING)) {
            long elapsed = readTimeout(store, service, NEW_LIMIT);
            check(elapsed >= NEW_LIMIT - 250 && elapsed < NEW_LIMIT + 1_200,
                    "Keep-alives extended the request deadline: " + elapsed);
            check(clip(store).isFile() && !store.report(DAY).exists(), "An open stream must not archive audio");
            System.out.printf("PASS stream keep-alives: new timeout %d ms without a completion%n", elapsed);
        }
    }

    private static void verifyTruncatedOutput(File root) throws Exception {
        OfficeStore store = setup(root);
        try (Service service = new Service(Mode.LENGTH)) {
            for (int retry = 0; retry < 2; retry++) {
                try {
                    run(store, service, NEW_LIMIT, WAKE);
                    throw new AssertionError("Expected truncated output to be rejected");
                } catch (IOException expected) {
                    check(expected.getMessage().contains("summary (length"), "Unexpected failure " + expected);
                }
            }
            check(service.finals.size() == 2 && service.finals.get(0).equals(service.finals.get(1))
                    && service.groups.get() == 1 && service.transcriptions.get() == 1, "Unexpected retry behavior");
            check(clip(store).isFile() && !store.report(DAY).exists(), "Truncated response changed the archive");
            System.out.println("REPRODUCED output-length failure on identical retries despite the longer wait");
        }
    }

    private static long readTimeout(OfficeStore store, Service service, int timeout) throws Exception {
        long start = System.nanoTime();
        try {
            run(store, service, timeout, WAKE);
            throw new AssertionError("Expected request deadline");
        } catch (SocketTimeoutException expected) {
            return millisSince(start);
        }
    }

    private static void run(OfficeStore store, Service service, int timeout, Instant now) throws Exception {
        OfficeGateway gateway = new OfficeGateway(service.address(), timeout);
        try {
            new OfficePipeline(store, gateway, (asr, summary) -> { }).run(now, ZONE);
        } finally {
            gateway.close();
        }
    }

    private static OfficeStore setup(File root) throws IOException {
        OfficeStore store = new OfficeStore(new Context(root));
        File clip = clip(store);
        Files.createDirectories(clip.getParentFile().toPath());
        Files.write(clip.toPath(), new byte[48]);
        return store;
    }

    private static File clip(OfficeStore store) {
        return new File(new File(store.queue, DAY), "1796162460000-00000000-0000-0000-0000-000000000000.wav");
    }

    private static long millisSince(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private enum Mode { SLOW, STALLED, PULSING, LENGTH }

    private static final class Service implements AutoCloseable {
        final AtomicInteger transcriptions = new AtomicInteger();
        final AtomicInteger groups = new AtomicInteger();
        final List<String> finals = Collections.synchronizedList(new ArrayList<>());
        private final HttpServer server;
        private final ExecutorService worker = Executors.newCachedThreadPool();
        private final Mode mode;

        Service(Mode mode) throws IOException {
            this.mode = mode;
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.setExecutor(worker);
            server.createContext("/v1/audio/transcriptions", exchange -> {
                transcriptions.incrementAndGet();
                try (InputStream body = exchange.getRequestBody()) {
                    check(!readBody(body).isEmpty(), "Missing audio upload");
                    check(OfficeStore.MODEL.equals(exchange.getRequestHeaders().getFirst("X-Model")),
                            "Wrong transcription model");
                    JSONArray tracks = new JSONArray();
                    for (int channel = 1; channel <= 2; channel++) {
                        JSONObject row = new JSONObject().put("start", 0).put("end", 3)
                                .put("text", "请安排验收后交回签字表。");
                        tracks.put(new JSONObject().put("channel", channel)
                                .put("segments", new JSONArray().put(row)));
                    }
                    byte[] data = new JSONObject().put("model", OfficeStore.MODEL)
                            .put("tracks", tracks).toString().getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, data.length);
                    exchange.getResponseBody().write(data);
                } catch (Exception bad) {
                    throw new IOException(bad);
                } finally {
                    exchange.close();
                }
            });
            server.createContext("/v1/chat/completions", this::chat);
            server.start();
        }

        private void chat(HttpExchange exchange) throws IOException {
            try (InputStream body = exchange.getRequestBody()) {
                String payload = readBody(body);
                String content = new JSONObject(payload).getJSONArray("messages").getJSONObject(1).getString("content");
                boolean isGroup = content.contains("\n\n本组原话\n");
                if (isGroup) groups.incrementAndGet();
                else finals.add(OfficeSummary.sha256(payload.getBytes(StandardCharsets.UTF_8)));
                JSONObject item = new JSONObject().put("text", "验收后交回签字表")
                        .put("src", new JSONArray().put("S1-1"));
                if (!isGroup) item.put("from", new JSONArray().put("G1-1"));
                String finish = !isGroup && mode == Mode.LENGTH ? "length" : "stop";
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                OutputStream output = exchange.getResponseBody();
                if (!isGroup && mode == Mode.SLOW) Thread.sleep(1_850);
                if (!isGroup && mode == Mode.STALLED) Thread.sleep(6_000);
                if (!isGroup && mode == Mode.PULSING) {
                    for (int pulse = 0; pulse < 30; pulse++) {
                        output.write(": waiting\n\n".getBytes(StandardCharsets.UTF_8));
                        output.flush();
                        Thread.sleep(200);
                    }
                }
                JSONObject choice = new JSONObject().put("delta",
                        new JSONObject().put("content", new JSONArray().put(item).toString())).put("finish_reason", finish);
                JSONObject event = new JSONObject().put("choices", new JSONArray().put(choice))
                        .put("usage", new JSONObject().put("prompt_tokens", 500).put("completion_tokens", 40));
                output.write(("data: " + event + "\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
            } catch (Exception bad) {
                throw new IOException(bad);
            } finally {
                exchange.close();
            }
        }

        private static String readBody(InputStream stream) throws IOException {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            for (int read; (read = stream.read(buffer)) != -1; ) data.write(buffer, 0, read);
            return new String(data.toByteArray(), StandardCharsets.UTF_8);
        }

        String address() { return "http://localhost:" + server.getAddress().getPort() + "/v1/"; }

        @Override public void close() {
            server.stop(0);
            worker.shutdownNow();
        }
    }
}
