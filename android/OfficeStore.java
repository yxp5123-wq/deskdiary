package app.deskdiary.android;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.AtomicFile;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.UUID;

final class OfficeStore {
    static final int RATE = 16000;
    static final int FRAME_SAMPLES = 512;
    static final int FRAME_BYTES = FRAME_SAMPLES * 4;
    static final int MAX_FRAMES = 90 * RATE / FRAME_SAMPLES;
    static final long FREE_SPACE_FLOOR = 64L * 1024 * 1024;
    static final String MODEL = "moss-transcribe-diarize-0.9b";
    private static final String ROOT = "office-records";
    private static final String PREFIX = "办公室工作记录-";
    private static File activePart;

    final File queue;
    final File reports;

    OfficeStore(Context context) {
        File root = new File(context.getFilesDir(), ROOT);
        queue = new File(root, "queue");
        reports = new File(root, "reports");
    }

    static String dayAt(long millis) {
        return Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate().toString();
    }

    static File[] files(File directory) {
        File[] entries = directory.listFiles();
        if (entries == null) return new File[0];
        Arrays.sort(entries);
        return entries;
    }

    File report(String date) {
        return new File(reports, PREFIX + LocalDate.parse(date) + ".md");
    }

    File sources(String date) {
        return new File(reports, PREFIX + LocalDate.parse(date) + ".sources.json");
    }

    boolean hasDue(Instant now, ZoneId zone) {
        for (File day : files(queue)) {
            if (due(day, now, zone)) return true;
        }
        return false;
    }

    boolean due(File day, Instant now, ZoneId zone) {
        if (!validDay(day) || archived(day).isFile()) return false;
        LocalDate date = LocalDate.parse(day.getName());
        if (!OfficeSchedule.eligible(date, now, zone)) return false;
        if (report(day.getName()).isFile()) return sources(day.getName()).isFile();
        for (File file : files(day)) {
            if (audioFile(file) || partFile(file)) return true;
        }
        return false;
    }

    static File archived(File day) {
        return new File(day, ".archived");
    }

    static File keepAudio(File audio) {
        return new File(audio.getParentFile(), audio.getName().replace(".wav", ".keep"));
    }

    static String read(File path) throws IOException {
        return new String(Files.readAllBytes(path.toPath()), StandardCharsets.UTF_8);
    }

    static void write(File path, String value) throws IOException {
        makeDirectory(path.getParentFile());
        AtomicFile file = new AtomicFile(path);
        FileOutputStream out = file.startWrite();
        try {
            out.write(value.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
            file.finishWrite(out);
        } catch (IOException | RuntimeException error) {
            file.failWrite(out);
            throw error;
        }
        if (!read(path).equals(value)) throw new IOException("Office file verification failed");
        syncDirectory(path.getParent());
    }

    static void syncDirectory(String path) throws IOException {
        try {
            FileDescriptor directory = Os.open(path, OsConstants.O_RDONLY, 0);
            try { Os.fsync(directory); }
            finally { Os.close(directory); }
        } catch (ErrnoException error) {
            throw new IOException("Office directory could not be synced", error);
        }
    }

    static void makeDirectory(File directory) throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Could not create office recording directory");
        }
    }

    static File result(File audio) {
        return new File(audio.getParentFile(), audio.getName().replace(".wav", ".json"));
    }

    static File reviewResult(File audio) {
        return new File(audio.getParentFile(), audio.getName().replace(".wav", ".review.json"));
    }

    static File savedResult(File audio) {
        File review = reviewResult(audio);
        return review.isFile() ? review : result(audio);
    }

    static File summaryWork(File day) {
        return new File(day, "summary-work");
    }

    static long segmentTime(File audio) {
        return Long.parseLong(audio.getName().substring(0, 13));
    }

    static boolean audioFile(File path) {
        return path.isFile() && path.getName().matches("[0-9]{13}-[a-f0-9-]{36}\\.wav");
    }

    static boolean partFile(File path) {
        return path.isFile() && path.getName().matches("[0-9]{13}-[a-f0-9-]{36}\\.part");
    }

    static boolean validDay(File folder) {
        if (!folder.isDirectory() || !folder.getName().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) return false;
        try {
            LocalDate.parse(folder.getName());
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    Segment begin(long start) throws IOException {
        File day = new File(queue, dayAt(start));
        makeDirectory(day);
        if (day.getUsableSpace() < FREE_SPACE_FLOOR) throw new IOException("Office recording storage is full");
        synchronized (OfficeStore.class) {
            if (activePart != null) throw new IOException("Another recording is active");
            File temp = new File(day, start + "-" + UUID.randomUUID() + ".part");
            RandomAccessFile writer = new RandomAccessFile(temp, "rw");
            try {
                header(writer, 0);
                activePart = temp;
                return new Segment(temp, writer);
            } catch (IOException error) {
                writer.close();
                throw error;
            }
        }
    }

    static void repairClosedParts(File folder) throws IOException {
        synchronized (OfficeStore.class) {
            for (File part : files(folder)) {
                if (!partFile(part) || part.equals(activePart)) continue;
                if (part.length() <= 44) {
                    if (!part.delete()) throw new IOException("Could not remove empty recording");
                    continue;
                }
                try (RandomAccessFile clip = new RandomAccessFile(part, "rw")) {
                    seal(clip);
                }
                promote(part);
            }
        }
    }

    private static void seal(RandomAccessFile clip) throws IOException {
        int size = (int)((clip.length() - 44) / 4 * 4);
        if (size <= 0 || size > (MAX_FRAMES + 10) * FRAME_BYTES) throw new IOException("Invalid capture length");
        clip.setLength(44 + size);
        header(clip, size);
        clip.getFD().sync();
    }

    private static void promote(File part) throws IOException {
        File audio = new File(part.getParentFile(), part.getName().replace(".part", ".wav"));
        if (audio.exists() || !part.renameTo(audio)) throw new IOException("Could not commit recording");
    }

    private static void header(RandomAccessFile clip, int size) throws IOException {
        clip.seek(0);
        clip.writeBytes("RIFF");
        clip.writeInt(Integer.reverseBytes(size + 36));
        clip.writeBytes("WAVEfmt ");
        clip.writeInt(Integer.reverseBytes(16));
        clip.writeShort(Short.reverseBytes((short) 1));
        clip.writeShort(Short.reverseBytes((short) 2));
        clip.writeInt(Integer.reverseBytes(RATE));
        clip.writeInt(Integer.reverseBytes(RATE * 4));
        clip.writeShort(Short.reverseBytes((short) 4));
        clip.writeShort(Short.reverseBytes((short) 16));
        clip.writeBytes("data");
        clip.writeInt(Integer.reverseBytes(size));
    }

    static final class Segment {
        final File part;
        final RandomAccessFile writer;
        int frames;

        private Segment(File part, RandomAccessFile writer) {
            this.part = part;
            this.writer = writer;
        }

        void append(byte[] pcm) throws IOException {
            writer.write(pcm);
            frames++;
        }

        void finish() throws IOException {
            synchronized (OfficeStore.class) {
                try (RandomAccessFile clip = writer) {
                    seal(clip);
                } finally {
                    activePart = null;
                }
                promote(part);
            }
        }
    }
}
