package app.deskdiary.android;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.ZoneId;

public final class OfficeReviewRegression {
    private static final String DAY = "2026-12-02";
    private static final String[][] ORIGINAL = {
        {"让王工发一下签字表。", "请王工把签字表发过来。"},
        {"周五上午九点和业主回访。", "周五九点跟业主会访。"},
        {"三号项目的服务费调为十二万元。", "三号项目的服务费调为二十万元。"}
    };

    public static void main(String[] args) throws Exception {
        OfficeStore store = new OfficeStore(new Context(new File(args[0])));
        File day = new File(store.queue, DAY);
        Files.createDirectories(day.toPath());
        for (int i = 1; i <= ORIGINAL.length; i++) Files.createFile(audio(day, i).toPath());

        Gateway invalid = new Gateway(true);
        try {
            run(store, invalid);
            throw new AssertionError("Expected one-sided review evidence to be rejected");
        } catch (JSONException expected) {
            check("Review requires both microphone sources".equals(expected.getMessage()),
                    "Unexpected validation failure");
            check(invalid.transcriptions == 3 && invalid.calls == 1, "Unexpected initial processing");
        }

        Gateway valid = new Gateway(false);
        run(store, valid);
        check(valid.transcriptions == 0 && valid.calls == 2, "Expected saved transcripts and one final merge");
        Files.write(Paths.get(args[1]), valid.groupRequest);
        String report = OfficeStore.read(store.report(DAY));
        for (int i = 0; i < ORIGINAL.length; i++) {
            for (String version : ORIGINAL[i]) {
                check(report.contains(version) == (i == 2), "Wrong original wording attached for review");
            }
        }
        JSONObject archive = new JSONObject(OfficeStore.read(store.sources(DAY)));
        JSONArray entries = archive.getJSONArray("entries");
        check(entries.getJSONObject(0).getBoolean("review"), "Unresolved amount not marked in merged item");
        check(!entries.getJSONObject(1).getBoolean("review"), "Equivalent wording marked for review");
        check(archive.getJSONArray("retainAudio").toString().equals(new JSONArray()
                .put(audio(day, 3).getName()).toString()), "Wrong audio retained for review");
        check(audio(day, 3).isFile() && OfficeStore.archived(day).isFile(), "Review was not archived");
        check(!audio(day, 1).exists() && !audio(day, 2).exists(), "Resolved samples were incorrectly retained");
        System.out.println("PASS equivalent and contextual wording accepted; only the unresolved amount attached");
        System.out.println("PASS verified review sources, original-free merge and saved-transcript resume");
    }

    private static void run(OfficeStore store, Gateway gateway) throws Exception {
        new OfficePipeline(store, gateway, (asr, summary) -> { }).run(
                Instant.parse("2026-12-03T04:00:00Z"), ZoneId.of("Asia/Taipei"));
    }

    private static File audio(File day, int number) {
        return new File(day, (1_796_162_400_000L + number * 60_000L)
                + "-00000000-0000-0000-0000-000000000000.wav");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class Gateway implements OfficePipeline.Transport {
        final boolean invalid;
        int transcriptions;
        int calls;
        byte[] groupRequest;

        Gateway(boolean invalid) { this.invalid = invalid; }

        @Override public void close() { }

        @Override
        public JSONObject transcribe(File audio) throws JSONException {
            String[] voices = ORIGINAL[transcriptions++];
            JSONArray tracks = new JSONArray();
            for (int channel = 1; channel <= voices.length; channel++) {
                JSONObject row = new JSONObject().put("start", 0).put("end", 3).put("text", voices[channel - 1]);
                tracks.put(new JSONObject().put("channel", channel).put("segments", new JSONArray().put(row)));
            }
            return new JSONObject().put("model", OfficeStore.MODEL).put("tracks", tracks);
        }

        @Override
        public OfficeGateway.Chat chat(byte[] body) throws IOException, JSONException {
            calls++;
            String input = new JSONObject(new String(body, StandardCharsets.UTF_8)).getJSONArray("messages")
                    .getJSONObject(1).getString("content");
            if (calls == 1) {
                groupRequest = body;
                JSONArray judgment = new JSONArray()
                        .put(item("王工发送签字表", "S1-1", "S1-2"))
                        .put(item("周五上午九点回访业主", "S2-1", "S2-2"))
                        .put(item("三号项目服务费调整，金额待核实", "S3-1", "S3-2")
                                .put("review_src", invalid ? ids("S3-1") : ids("S3-1", "S3-2")));
                return response(judgment);
            }
            for (String[] voices : ORIGINAL) {
                for (String voice : voices) check(!input.contains(voice), "Final request sent original speech");
            }
            JSONArray items = new JSONArray(input.substring(input.indexOf("\n[") + 1));
            check(!items.getJSONObject(0).has("review") && !items.getJSONObject(1).has("review")
                    && items.getJSONObject(2).getBoolean("review"), "Wrong review flags in final request");
            return response(new JSONArray()
                    .put(item("回访与三号项目服务费安排", "S2-1", "S2-2", "S3-1")
                            .put("from", ids("G1-2", "G1-3")))
                    .put(item("王工发送签字表", "S1-1", "S1-2").put("from", ids("G1-1"))));
        }
    }

    private static JSONObject item(String text, String... sources) throws JSONException {
        return new JSONObject().put("text", text).put("src", ids(sources));
    }

    private static JSONArray ids(String... values) {
        JSONArray ids = new JSONArray();
        for (String value : values) ids.put(value);
        return ids;
    }

    private static OfficeGateway.Chat response(JSONArray answer) {
        return new OfficeGateway.Chat(answer.toString(), 100, 10, 1, 2);
    }
}
