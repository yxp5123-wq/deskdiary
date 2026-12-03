package app.deskdiary.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

final class OfficeTranscript {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT);

    static void validate(JSONObject result) throws JSONException {
        JSONArray tracks = result.getJSONArray("tracks");
        if (!OfficeStore.MODEL.equals(result.optString("model")) || tracks.length() != 2) {
            throw new JSONException("Expected two transcript tracks");
        }
        for (int i = 0; i < 2; i++) {
            JSONObject track = tracks.getJSONObject(i);
            if (track.getInt("channel") != i + 1) throw new JSONException("Channel order mismatch");
            JSONArray segments = track.getJSONArray("segments");
            for (int j = 0; j < segments.length(); j++) {
                JSONObject segment = segments.getJSONObject(j);
                double begin = segment.getDouble("start");
                double end = segment.getDouble("end");
                if (!Double.isFinite(begin) || !Double.isFinite(end) || begin < 0 || end < begin ||
                        end > 100 || segment.getString("text").trim().isEmpty()) {
                    throw new JSONException("Invalid transcript segment");
                }
            }
        }
    }

    static boolean needsReview(JSONObject result) throws JSONException {
        JSONArray tracks = result.getJSONArray("tracks");
        return tracks.getJSONObject(0).optBoolean("needs_review")
                || tracks.getJSONObject(1).optBoolean("needs_review");
    }

    static JSONObject invalidAudio() throws JSONException {
        JSONArray tracks = new JSONArray();
        for (int channel = 1; channel <= 2; channel++) {
            tracks.put(new JSONObject().put("channel", channel).put("segments", new JSONArray())
                    .put("needs_review", true).put("review_reason", "invalid_audio"));
        }
        return new JSONObject().put("model", OfficeStore.MODEL).put("tracks", tracks);
    }

    private static List<Utterance> track(JSONObject track) throws JSONException {
        List<Utterance> lines = new ArrayList<>();
        JSONArray segments = track.getJSONArray("segments");
        for (int i = 0; i < segments.length(); i++) lines.add(new Utterance(segments.getJSONObject(i)));
        return lines;
    }

    private static boolean same(Utterance a, Utterance b) {
        double overlap = Math.min(a.end, b.end) - Math.max(a.start, b.start);
        double duration = Math.max(a.end - a.start, b.end - b.start);
        return a.text.equals(b.text) && Math.abs(a.start - b.start) <= 0.3000000001
                && Math.abs(a.end - b.end) <= 0.3000000001 && duration > 0
                && overlap / duration >= 0.7999999999;
    }

    static Segment format(File audio, int position, JSONObject result, ZoneId zone) throws JSONException {
        JSONArray tracks = result.getJSONArray("tracks");
        List<Utterance> left = track(tracks.getJSONObject(0));
        List<Utterance> right = track(tracks.getJSONObject(1));
        int[] leftMatches = new int[left.size()];
        int[] rightMatches = new int[right.size()];
        int[] pairs = new int[left.size()];
        for (int a = 0; a < left.size(); a++) {
            for (int b = 0; b < right.size(); b++) {
                if (same(left.get(a), right.get(b))) {
                    leftMatches[a]++;
                    rightMatches[b]++;
                    pairs[a] = b;
                }
            }
        }
        boolean[] paired = new boolean[right.size()];
        Segment segment = new Segment(audio, position, needsReview(result), zone);
        for (int a = 0; a < left.size(); a++) {
            int b = pairs[a];
            if (leftMatches[a] == 1 && rightMatches[b] == 1) {
                paired[b] = true;
                segment.rows.add(new Row(segment, left.get(a), right.get(b)));
            } else {
                segment.rows.add(new Row(segment, left.get(a), null));
            }
        }
        for (int b = 0; b < right.size(); b++) {
            if (!paired[b]) segment.rows.add(new Row(segment, null, right.get(b)));
        }
        segment.rows.sort(Comparator.comparingDouble(Row::start));
        for (int i = 0; i < segment.rows.size(); i++) {
            segment.rows.get(i).id = "S" + position + "-" + (i + 1);
        }
        return segment;
    }

    private static final class Utterance {
        final double start;
        final double end;
        final String text;
        final String speaker;

        Utterance(JSONObject row) throws JSONException {
            start = row.getDouble("start");
            end = row.getDouble("end");
            text = row.getString("text");
            speaker = row.optString("speaker", "");
        }
    }

    static final class Segment {
        final File audio;
        final int position;
        final ZoneId zone;
        final boolean asrReview;
        final List<Row> rows = new ArrayList<>();

        Segment(File audio, int position, boolean asrReview, ZoneId zone) {
            this.audio = audio;
            this.position = position;
            this.zone = zone;
            this.asrReview = asrReview;
        }

        String time(double offset) {
            return TIME.format(Instant.ofEpochMilli(OfficeStore.segmentTime(audio)
                    + Math.round(offset * 1000)).atZone(zone));
        }

        String prompt() {
            StringBuilder text = new StringBuilder("录音段 S").append(position)
                    .append(' ').append(time(0)).append('\n');
            for (Row row : rows) text.append(row.prompt()).append('\n');
            return text.toString();
        }
    }

    static final class Row {
        final Segment segment;
        private final Utterance left;
        private final Utterance right;
        String id;

        Row(Segment segment, Utterance left, Utterance right) {
            this.segment = segment;
            this.left = left;
            this.right = right;
        }

        int channel() { return left == null ? 2 : right == null ? 1 : 0; }

        double start() {
            if (left == null) return right.start;
            return right == null ? left.start : Math.min(left.start, right.start);
        }

        private double end() {
            if (left == null) return right.end;
            return right == null ? left.end : Math.max(left.end, right.end);
        }

        boolean competing(Row other) {
            return segment == other.segment && channel() != 0 && other.channel() != 0
                    && channel() != other.channel()
                    && (Math.min(end(), other.end()) > Math.max(start(), other.start())
                    || Math.abs(start() - other.start()) <= 0.5);
        }

        String text() { return left == null ? right.text : left.text; }

        String times() { return segment.time(start()) + "–" + segment.time(end()); }

        String quote() {
            return times() + " " + (channel() == 0 ? "双麦一致" : "麦" + channel()) + "「" + text() + "」";
        }

        String prompt() { return id + " " + quote(); }

        JSONObject evidence() throws JSONException {
            JSONObject source = new JSONObject().put("id", id).put("audio", segment.audio.getName())
                    .put("text", text());
            JSONArray microphones = new JSONArray();
            if (left != null) microphones.put(trackEvidence(1, left));
            if (right != null) microphones.put(trackEvidence(2, right));
            return source.put("microphones", microphones);
        }

        private JSONObject trackEvidence(int channel, Utterance row) throws JSONException {
            return new JSONObject().put("channel", channel).put("start", segment.time(row.start))
                    .put("end", segment.time(row.end)).put("offsetStart", row.start).put("offsetEnd", row.end)
                    .put("speaker", row.speaker);
        }
    }
}
