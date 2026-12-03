package app.deskdiary.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;

final class OfficePipeline {
    private final OfficeStore store;
    private final Transport transport;
    private final BiConsumer<String, String> progress;

    OfficePipeline(OfficeStore store, Transport transport, BiConsumer<String, String> progress) {
        this.store = store;
        this.transport = transport;
        this.progress = progress;
    }

    void close() { transport.close(); }

    void run(Instant now, ZoneId zone) throws IOException, JSONException, InterruptedException {
        for (File day : OfficeStore.files(store.queue)) {
            checkInterrupted();
            if (!store.due(day, now, zone)) continue;
            String date = day.getName();
            File report = store.report(date);
            File sources = store.sources(date);
            if (!report.isFile()) {
                OfficeStore.repairClosedParts(day);
                List<File> audio = new ArrayList<>();
                for (File file : OfficeStore.files(day)) {
                    if (OfficeStore.partFile(file)) throw new IOException("Recording has not been committed");
                    if (OfficeStore.audioFile(file)) audio.add(file);
                }
                if (audio.isEmpty()) continue;
                List<OfficeTranscript.Segment> transcripts = new ArrayList<>();
                for (int i = 0; i < audio.size(); i++) {
                    checkInterrupted();
                    int position = i + 1;
                    progress.accept("转写 " + date + " 第 " + position + "/" + audio.size() + " 段", "待转写完成");
                    File clip = audio.get(i);
                    JSONObject result = savedTranscript(clip);
                    if (result == null) result = transcribe(clip);
                    transcripts.add(OfficeTranscript.format(clip, position, result, zone));
                }
                String asr = date + " 转写完成 " + audio.size() + " 段";
                OfficeSummary summary = new OfficeSummary(transport, day,
                        step -> progress.accept(asr, "日报 " + date + " " + step));
                OfficeSummary.Result result = summary.summarize(transcripts);
                checkInterrupted();
                progress.accept(asr, "日报 " + date + " 写入");
                saveReport(date, report, sources, transcripts, summary, result);
            }
            verifyAndClean(day, report, sources);
        }
    }

    private JSONObject transcribe(File clip) throws IOException, JSONException, InterruptedException {
        JSONObject result;
        try {
            result = transport.transcribe(clip);
        } catch (OfficeGateway.HttpFailure failure) {
            if (failure.status != 400) throw failure;
            result = OfficeTranscript.invalidAudio();
        }
        OfficeTranscript.validate(result);
        checkInterrupted();
        File saved = OfficeStore.savedResult(clip);
        File target = OfficeTranscript.needsReview(result) ? OfficeStore.reviewResult(clip) : saved;
        OfficeStore.write(target, result.toString());
        return result;
    }

    private static JSONObject savedTranscript(File clip) {
        File saved = OfficeStore.savedResult(clip);
        if (saved.isFile()) {
            try {
                JSONObject result = new JSONObject(OfficeStore.read(saved));
                OfficeTranscript.validate(result);
                return result;
            } catch (IOException | JSONException invalid) {
                // The audio remains available for another transcription attempt.
            }
        }
        return null;
    }

    private static void saveReport(String date, File report, File sources,
                                   List<OfficeTranscript.Segment> transcripts, OfficeSummary summary,
                                   OfficeSummary.Result result) throws JSONException, IOException {
        StringBuilder text = new StringBuilder(heading(date));
        Set<String> retained = new LinkedHashSet<>();
        Set<String> segmentNames = new LinkedHashSet<>();
        JSONArray asrReview = new JSONArray();
        String firstReview = "";
        for (OfficeTranscript.Segment segment : transcripts) {
            String audio = segment.audio.getName();
            segmentNames.add(audio);
            if (!segment.asrReview) continue;
            retained.add(audio);
            String time = segment.time(0);
            asrReview.put(new JSONObject().put("audio", audio).put("start", time));
            if (firstReview.isEmpty()) firstReview = time;
        }

        JSONArray entries = new JSONArray();
        if (result.items.length() == 0) text.append("当天暂无可确认的工作事项。\n");
        for (int i = 0; i < result.items.length(); i++) {
            JSONObject item = result.items.getJSONObject(i);
            String id = "D" + (i + 1);
            boolean review = item.getBoolean("review");
            text.append("- ").append(item.getString("text"));
            JSONArray refs = item.getJSONArray("src");
            OfficeTranscript.Row first = summary.row(refs.getString(0));
            text.append("〔").append(id).append(" · ").append(first.times()).append("〕\n");
            JSONArray evidence = new JSONArray();
            for (int j = 0; j < refs.length(); j++) {
                OfficeTranscript.Row row = summary.row(refs.getString(j));
                evidence.put(row.evidence());
            }
            if (review) {
                text.append("  待审核\n");
                JSONArray disputed = item.getJSONArray("review_src");
                for (int j = 0; j < disputed.length(); j++) {
                    OfficeTranscript.Row row = summary.row(disputed.getString(j));
                    retained.add(row.segment.audio.getName());
                    text.append("  ").append(row.quote().replaceAll("[\r\n]+", " ")).append('\n');
                }
            }
            entries.put(new JSONObject().put("id", id).put("text", item.getString("text"))
                    .put("review", review).put("source", evidence).put("from", item.getJSONArray("from")));
        }
        if (asrReview.length() > 0) {
            text.append("\n待审核录音 ").append(asrReview.length()).append(" 段，原音已保留。最早 ")
                    .append(firstReview).append("。\n");
        }
        String markdown = text.toString();
        JSONObject archive = new JSONObject().put("date", date)
                .put("reportSha256", OfficeSummary.sha256(markdown.getBytes(StandardCharsets.UTF_8)))
                .put("entries", entries).put("asrReview", asrReview)
                .put("audio", new JSONArray(segmentNames)).put("retainAudio", new JSONArray(retained))
                .put("metrics", result.metrics);
        OfficeStore.write(sources, archive.toString());
        OfficeStore.write(report, markdown);
    }

    private static String heading(String date) {
        return "# 办公室工作记录 " + date + "\n\n";
    }

    private static Set<String> names(JSONArray array) throws JSONException {
        Set<String> names = new LinkedHashSet<>();
        for (int i = 0; i < array.length(); i++) names.add(array.getString(i));
        return names;
    }

    private static void verifyAndClean(File day, File report, File sources)
            throws IOException, JSONException, InterruptedException {
        String markdown = OfficeStore.read(report);
        JSONObject archive = new JSONObject(OfficeStore.read(sources));
        if (!day.getName().equals(archive.getString("date")) || !markdown.startsWith(heading(day.getName()))
                || !OfficeSummary.sha256(markdown.getBytes(StandardCharsets.UTF_8))
                .equals(archive.getString("reportSha256"))) {
            throw new IOException("Daily report and sources could not be verified");
        }
        archive.getJSONArray("entries");
        archive.getJSONArray("asrReview");
        OfficeStore.syncDirectory(report.getParent());
        Set<String> included = names(archive.getJSONArray("audio"));
        Set<String> retained = names(archive.getJSONArray("retainAudio"));
        File[] entries = OfficeStore.files(day);
        for (File file : entries) {
            if (OfficeStore.partFile(file) || (OfficeStore.audioFile(file) && !included.contains(file.getName()))) {
                throw new IOException("An unarchived audio file remains");
            }
        }
        for (File file : entries) {
            checkInterrupted();
            if (!OfficeStore.audioFile(file)) continue;
            if (retained.contains(file.getName()) || OfficeStore.reviewResult(file).isFile()) {
                OfficeStore.write(OfficeStore.keepAudio(file), "待审核");
            } else {
                JSONObject transcript = savedTranscript(file);
                if (transcript != null && !OfficeTranscript.needsReview(transcript)) delete(file);
            }
        }
        for (File file : OfficeStore.files(day)) {
            checkInterrupted();
            String name = file.getName();
            if (!name.matches("[0-9]{13}-[a-f0-9-]{36}\\.json(?:\\.(?:new|bak))?")) continue;
            String audioName = name.substring(0, name.indexOf('.')) + ".wav";
            if (included.contains(audioName) && !new File(day, audioName).exists()) delete(file);
        }
        File work = OfficeStore.summaryWork(day);
        for (File file : OfficeStore.files(work)) {
            checkInterrupted();
            if (file.isFile() && file.getName().matches(
                    "(?:(?:group-[0-9]{4,}|final)-[a-f0-9]{64}\\.json|[a-f0-9]{64}\\.txt)(?:\\.(?:new|bak))?")) {
                delete(file);
            }
        }
        if (work.isDirectory() && OfficeStore.files(work).length == 0) delete(work);
        if (OfficeStore.files(day).length == 0) delete(day);
        else OfficeStore.write(OfficeStore.archived(day), "已归档");
    }

    private static void delete(File file) throws IOException {
        if (!file.delete()) throw new IOException("Could not clear completed office file");
    }

    static void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    interface Transport {
        JSONObject transcribe(File audio) throws IOException, JSONException, InterruptedException;
        OfficeGateway.Chat chat(byte[] body) throws IOException, JSONException, InterruptedException;
        void close();
    }
}
