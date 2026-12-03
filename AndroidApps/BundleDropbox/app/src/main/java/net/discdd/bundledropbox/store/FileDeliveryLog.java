package net.discdd.bundledropbox.store;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Append-only {@link DeliveryLog} at {@code Dropbox/meta/delivery-log.jsonl}: one JSON object per line,
 * {@code {"bundleId":"...","servedAt":<epoch millis>}}, written each time a DOWNSTREAM bundle finished
 * streaming to a client ({@code psiDownloadBundle} or legacy {@code downloadBundle} completed).
 *
 * <p>Use: debugging on the device only. It is not sent to the server (inventory reports carry no served counts,
 * {@code control/InventoryBuilder}) and is not proof of delivery: the client might still discard the bundle
 * (e.g. not its newest, Research/R2 §6); the server decides deletion from the client's own ack.
 *
 * <p>JSON Lines rather than one JSON document so recording is a cheap append that never rewrites
 * history; a torn last line after a crash is skipped by {@link #readAll()}. Because a torn line has no
 * trailing newline, the next append first terminates it ({@link #needsLineBreak}); otherwise the new record
 * would be glued onto the torn one and both lines would be lost (Audit i4).
 *
 * <p>Size: about 100 bytes per served bundle. {@link #pruneAgainst} drops an event once its bundle is no longer held
 * (deleted by a retention plan or the operator) and the event is older than {@link #MAX_AGE_MS}, so the log covers the
 * bundles still held plus the last 30 days of the rest.
 *
 * <p>Threading: appends and prunes are {@code synchronized}. I/O failures are logged, never thrown, so a full disk
 * cannot break the RPC that served the bundle. Pure Java, JVM-testable.
 */
public final class FileDeliveryLog implements DeliveryLog {
    private static final Logger logger = Logger.getLogger(FileDeliveryLog.class.getName());

    /** File name inside {@link DropboxPaths#meta}. */
    public static final String FILE_NAME = "delivery-log.jsonl";

    /** an event of a bundle no longer held is kept this long after it was served, for debugging */
    public static final long MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000;

    private static final Gson GSON = new Gson();

    private final Path file;

    /** @param paths dropbox layout; the log lives at {@code paths.meta/delivery-log.jsonl} */
    public FileDeliveryLog(DropboxPaths paths) {
        this(paths.meta.resolve(FILE_NAME));
    }

    /** @param file explicit log file (tests); created on the first record */
    public FileDeliveryLog(Path file) {
        this.file = Objects.requireNonNull(file, "file");
    }

    @Override
    public synchronized void recordServed(String downstreamBundleId, long atMillis) {
        if (downstreamBundleId == null) return;
        JsonObject o = new JsonObject();
        o.addProperty("bundleId", downstreamBundleId);
        o.addProperty("servedAt", atMillis);
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            boolean lineBreakFirst = needsLineBreak(file);
            try (BufferedWriter w = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                                                            StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                if (lineBreakFirst) w.write('\n');
                w.write(GSON.toJson(o));
                w.write('\n');
            }
        } catch (IOException e) {
            logger.log(Level.WARNING, "Could not append to delivery log " + file, e);
        }
    }

    /**
     * Drops each event whose bundle no longer exists and that is older than {@link #MAX_AGE_MS} at {@code nowMillis}.
     * An event the clock puts in the future is kept, so a wrong clock cannot empty the log. The file is rewritten
     * only if an event was dropped, atomically ({@link AtomicFiles#write}), so a crash leaves the old or the new log;
     * malformed lines are dropped with it. A failure is logged and the old log kept.
     *
     * @param bundleStillExists returns true for ids whose events are kept whatever their age
     * @param nowMillis         wall-clock time the ages are measured at
     * @return number of events removed (0 if the rewrite failed)
     */
    public synchronized int prune(Predicate<String> bundleStillExists, long nowMillis) {
        List<Served> all = readAll();
        StringBuilder kept = new StringBuilder();
        int removed = 0;
        for (Served served : all) {
            if (nowMillis - served.servedAtMillis() > MAX_AGE_MS && !bundleStillExists.test(served.bundleId())) {
                removed++;
                continue;
            }
            JsonObject o = new JsonObject();
            o.addProperty("bundleId", served.bundleId());
            o.addProperty("servedAt", served.servedAtMillis());
            kept.append(GSON.toJson(o)).append('\n');
        }
        if (removed == 0) return 0;
        try {
            AtomicFiles.write(file, kept.toString().getBytes(StandardCharsets.UTF_8));
            return removed;
        } catch (IOException e) {
            logger.log(Level.WARNING, "Could not prune delivery log " + file, e);
            return 0;
        }
    }

    /**
     * {@link #prune} keeping, whatever their age, the events of ids still committed in the store's
     * {@link Direction#DOWNSTREAM} queue (the only direction served to clients).
     *
     * @param store     the relay store
     * @param nowMillis wall-clock time the ages are measured at
     * @return number of events removed
     */
    public int pruneAgainst(RelayStore store, long nowMillis) {
        return prune(id -> store.contains(Direction.DOWNSTREAM, id), nowMillis);
    }

    /** @return true if {@code f} exists, is non-empty and does not end in a newline (a torn last line). */
    private static boolean needsLineBreak(Path f) throws IOException {
        try (FileChannel ch = FileChannel.open(f, StandardOpenOption.READ)) {
            long size = ch.size();
            if (size == 0) return false;
            ByteBuffer last = ByteBuffer.allocate(1);
            ch.read(last, size - 1);
            return last.get(0) != '\n';
        } catch (NoSuchFileException e) {
            return false;
        }
    }

    /**
     * Reads the whole log, oldest first, skipping malformed lines (e.g. a line torn by a crash).
     *
     * @return all served events (unmodifiable); empty if the log does not exist or cannot be read
     */
    public synchronized List<Served> readAll() {
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            return Collections.emptyList();
        } catch (IOException e) {
            logger.log(Level.WARNING, "Could not read delivery log " + file, e);
            return Collections.emptyList();
        }
        List<Served> out = new ArrayList<>(lines.size());
        for (String line : lines) {
            if (line.trim().isEmpty()) continue;
            try {
                JsonObject o = JsonParser.parseString(line).getAsJsonObject();
                out.add(new Served(o.get("bundleId").getAsString(), o.get("servedAt").getAsLong()));
            } catch (JsonParseException | IllegalStateException | NullPointerException |
                     UnsupportedOperationException | NumberFormatException e) {
                logger.log(Level.FINE, "Skipping malformed delivery-log line");
            }
        }
        return Collections.unmodifiableList(out);
    }

    /** One "bundle streamed to a client" event. Immutable. */
    public static final class Served {
        private final String bundleId;
        private final long servedAtMillis;

        /**
         * @param bundleId       encrypted DOWNSTREAM bundle id
         * @param servedAtMillis wall-clock time the stream completed
         */
        public Served(String bundleId, long servedAtMillis) {
            this.bundleId = Objects.requireNonNull(bundleId, "bundleId");
            this.servedAtMillis = servedAtMillis;
        }

        /** @return encrypted DOWNSTREAM bundle id. */
        public String bundleId() { return bundleId; }

        /** @return wall-clock time the stream completed, epoch millis. */
        public long servedAtMillis() { return servedAtMillis; }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Served)) return false;
            Served s = (Served) o;
            return servedAtMillis == s.servedAtMillis && bundleId.equals(s.bundleId);
        }

        @Override
        public int hashCode() { return Objects.hash(bundleId, servedAtMillis); }

        @Override
        public String toString() { return "Served{" + bundleId + " at " + servedAtMillis + "}"; }
    }
}
