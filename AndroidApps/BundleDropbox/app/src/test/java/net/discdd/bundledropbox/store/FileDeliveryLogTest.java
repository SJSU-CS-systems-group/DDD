package net.discdd.bundledropbox.store;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** JVM tests for {@link FileDeliveryLog}. */
public class FileDeliveryLogTest {
    /** a time when the events recorded at small timestamps are long past {@link FileDeliveryLog#MAX_AGE_MS} */
    private static final long LATER = 2 * FileDeliveryLog.MAX_AGE_MS;

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void appendsAndReadsBackInOrder() throws IOException {
        DropboxPaths paths = new DropboxPaths(tmp.getRoot().toPath());   // meta dir created lazily
        FileDeliveryLog log = new FileDeliveryLog(paths);
        assertTrue(log.readAll().isEmpty());
        log.recordServed("d1", 10);
        log.recordServed("d2", 20);
        log.recordServed("d1", 30);
        List<FileDeliveryLog.Served> all = new FileDeliveryLog(paths).readAll();
        assertEquals(List.of(new FileDeliveryLog.Served("d1", 10), new FileDeliveryLog.Served("d2", 20),
                             new FileDeliveryLog.Served("d1", 30)), all);
        assertEquals(3, Files.readAllLines(paths.meta.resolve(FileDeliveryLog.FILE_NAME)).size());
    }

    @Test
    public void skipsTornAndMalformedLines() throws IOException {
        Path f = tmp.getRoot().toPath().resolve("log.jsonl");
        FileDeliveryLog log = new FileDeliveryLog(f);
        log.recordServed("ok1", 1);
        Files.write(f, "{\"bundleId\":\"torn\",\"serv\n\n[1,2]\n{\"servedAt\":5}\n".getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.APPEND);
        log.recordServed("ok2", 2);
        assertEquals(List.of(new FileDeliveryLog.Served("ok1", 1), new FileDeliveryLog.Served("ok2", 2)),
                     log.readAll());
    }

    /** Audit i4: an append after a torn last line (no trailing newline) must not merge into it. */
    @Test
    public void appendAfterTornLastLineStartsANewLine() throws IOException {
        Path f = tmp.getRoot().toPath().resolve("torn.jsonl");
        FileDeliveryLog log = new FileDeliveryLog(f);
        log.recordServed("before", 1);
        Files.write(f, "{\"bundleId\":\"cut-by-power-loss\",\"serv".getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.APPEND);
        log.recordServed("after", 2);
        assertEquals(List.of(new FileDeliveryLog.Served("before", 1), new FileDeliveryLog.Served("after", 2)),
                     log.readAll());
        assertEquals(3, Files.readAllLines(f).size());
    }

    /** Old events of bundles no longer held are dropped; the kept ones stay in order and appends carry on after. */
    @Test
    public void pruneDropsOldEventsOfBundlesNoLongerHeld() throws IOException {
        Path f = tmp.getRoot().toPath().resolve("prune.jsonl");
        FileDeliveryLog log = new FileDeliveryLog(f);
        log.recordServed("gone", 1);
        log.recordServed("kept", 2);
        log.recordServed("gone", 3);
        log.recordServed("alsoGone", 4);

        assertEquals(3, log.prune("kept"::equals, LATER));
        assertEquals(List.of(new FileDeliveryLog.Served("kept", 2)), log.readAll());
        assertEquals(1, Files.readAllLines(f).size());

        log.recordServed("new", 5);
        assertEquals(List.of(new FileDeliveryLog.Served("kept", 2), new FileDeliveryLog.Served("new", 5)),
                     log.readAll());
    }

    /**
     * An event is dropped only when its bundle is gone AND it is older than 30 days: a held bundle keeps its events
     * however old, a gone bundle keeps them for 30 days, and an event the clock puts in the future is kept.
     */
    @Test
    public void pruneKeepsHeldBundlesAndRecentEvents() throws IOException {
        long now = 100 * FileDeliveryLog.MAX_AGE_MS;
        long day = 24 * 60 * 60 * 1000L;
        FileDeliveryLog log = new FileDeliveryLog(tmp.getRoot().toPath().resolve("age.jsonl"));
        log.recordServed("heldOld", now - 90 * day);
        log.recordServed("goneRecent", now - 29 * day);
        log.recordServed("goneOld", now - 31 * day);
        log.recordServed("goneFuture", now + day);

        assertEquals(1, log.prune("heldOld"::equals, now));
        assertEquals(List.of(new FileDeliveryLog.Served("heldOld", now - 90 * day),
                             new FileDeliveryLog.Served("goneRecent", now - 29 * day),
                             new FileDeliveryLog.Served("goneFuture", now + day)), log.readAll());
    }

    /** Nothing to drop: the file is not rewritten, so a torn line stays for the next append to terminate. */
    @Test
    public void pruneWithNothingToDropLeavesTheFileAlone() throws IOException {
        Path f = tmp.getRoot().toPath().resolve("keep.jsonl");
        FileDeliveryLog log = new FileDeliveryLog(f);
        log.recordServed("a", 1);
        Files.write(f, "{\"bundleId\":\"torn".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        byte[] before = Files.readAllBytes(f);

        assertEquals(0, log.prune(id -> true, LATER));
        assertArrayEquals(before, Files.readAllBytes(f));
        assertEquals(0, new FileDeliveryLog(tmp.getRoot().toPath().resolve("missing.jsonl")).prune(id -> false, LATER));
    }

    /** A rewrite drops malformed lines along with the dropped events. */
    @Test
    public void pruneRewriteDropsMalformedLines() throws IOException {
        Path f = tmp.getRoot().toPath().resolve("mixed.jsonl");
        FileDeliveryLog log = new FileDeliveryLog(f);
        log.recordServed("gone", 1);
        Files.write(f, "[1,2]\n".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        log.recordServed("kept", 2);

        assertEquals(1, log.prune("kept"::equals, LATER));
        assertEquals(List.of("{\"bundleId\":\"kept\",\"servedAt\":2}"), Files.readAllLines(f));
    }

    /** {@link FileDeliveryLog#pruneAgainst} keeps the old events of bundles still committed DOWNSTREAM only. */
    @Test
    public void pruneAgainstKeepsOnlyHeldDownstreamBundles() throws IOException {
        DropboxPaths paths = new DropboxPaths(tmp.getRoot().toPath());
        FileRelayStore store = new FileRelayStore(paths, 10_000_000L);
        commit(store, Direction.DOWNSTREAM, "held");
        commit(store, Direction.DOWNSTREAM, "deleted");
        commit(store, Direction.UPSTREAM, "upstreamOnly");
        FileDeliveryLog log = new FileDeliveryLog(paths);
        log.recordServed("held", 1);
        log.recordServed("deleted", 2);
        log.recordServed("upstreamOnly", 3); // not a DOWNSTREAM bundle, so never served: dropped
        store.delete(Direction.DOWNSTREAM, "deleted");

        assertEquals(2, log.pruneAgainst(store, LATER));
        assertEquals(List.of(new FileDeliveryLog.Served("held", 1)), log.readAll());
    }

    private static void commit(FileRelayStore store, Direction d, String id) throws IOException {
        Staged s = store.beginStaging(d);
        try (OutputStream out = s.open()) {
            TestBundles.writeJar(out, id, 100);
        }
        store.commit(s, null);
    }

    @Test
    public void nullIdIgnored() {
        FileDeliveryLog log = new FileDeliveryLog(tmp.getRoot().toPath().resolve("x.jsonl"));
        log.recordServed(null, 1);
        assertTrue(log.readAll().isEmpty());
    }
}
