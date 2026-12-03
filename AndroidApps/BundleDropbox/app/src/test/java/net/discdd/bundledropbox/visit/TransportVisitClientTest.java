package net.discdd.bundledropbox.visit;

import com.google.protobuf.ByteString;
import net.discdd.bundledropbox.store.BundleRecord;
import net.discdd.bundledropbox.store.Direction;
import net.discdd.bundledropbox.store.DropboxPaths;
import net.discdd.bundledropbox.store.FileRecencyBlobStore;
import net.discdd.bundledropbox.store.FileRelayStore;
import net.discdd.bundledropbox.store.JsonForwardLedger;
import net.discdd.bundledropbox.store.ServerTrust;
import net.discdd.bundledropbox.store.Staged;
import net.discdd.bundlesecurity.SecurityUtils;
import net.discdd.grpc.GetRecencyBlobResponse;
import net.discdd.grpc.RecencyBlob;
import net.discdd.grpc.RecencyBlobStatus;
import net.discdd.tls.GrpcSecurityKey;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.whispersystems.libsignal.ecc.Curve;
import org.whispersystems.libsignal.ecc.ECKeyPair;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * End-to-end JVM tests of {@link TransportVisitClient} against {@link FakeCarrier}, a localhost copy of the
 * stock transport's gRPC service served over real TLS (OkHttp server + {@code GrpcSecurityKey}), using the
 * production {@link CarrierChannelFactory#tls} channel. No Android runtime and no in-process transport needed.
 */
public class TransportVisitClientTest {
    private static final String CARRIER = "carrier-T1";
    /** The dropbox's own sender id: never the carrier's ("sha1-of-T"). */
    private static final String OWN_SENDER = "own-dropbox-sender";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private FakeCarrier carrier;
    private FakeRelayStore store;
    private FakeLedgerAndRecency.Ledger ledger;
    private FakeLedgerAndRecency.Recency recency;
    private TransportVisitClient client;
    private Path fixtures;

    @Before
    public void setUp() throws Exception {
        carrier = new FakeCarrier(tmp.newFolder("carrier").toPath());
        store = new FakeRelayStore(tmp.newFolder("dropbox").toPath());
        ledger = new FakeLedgerAndRecency.Ledger();
        recency = new FakeLedgerAndRecency.Recency();
        fixtures = tmp.newFolder("fixtures").toPath();
        GrpcSecurityKey dropboxKey = new GrpcSecurityKey(tmp.newFolder("GrpcSecurity").toPath(), SecurityUtils.SERVER);
        client = new TransportVisitClient(store,
                                          ledger,
                                          recency::isServerSigned,
                                          CarrierChannelFactory.tls(dropboxKey),
                                          VisitOptions.DEFAULTS.withProbe(3, 50),
                                          System::currentTimeMillis);
    }

    @After
    public void tearDown() throws Exception {
        carrier.close();
    }

    // ------------------------------------------------------------------ helpers

    private VisitResult visit() {
        return visit(() -> true);
    }

    private VisitResult visit(java.util.function.BooleanSupplier keepGoing) {
        return client.visit(InetAddress.getLoopbackAddress(), carrier.port, CARRIER, keepGoing);
    }

    /** Puts a bundle on the carrier exactly as T stores server bundles: file name == bundle id. */
    private Path carrierHolds(String id, int payload) throws IOException {
        return BundleFixtures.bundleJar(carrier.toClient, id, id, payload);
    }

    private BundleRecord dropboxHoldsUpstream(String id, int payload) throws IOException {
        return store.seed(Direction.UPSTREAM, BundleFixtures.bundleJar(fixtures, id, id, payload));
    }

    private static GetRecencyBlobResponse successBlob(long ts) {
        return GetRecencyBlobResponse.newBuilder()
                .setStatus(RecencyBlobStatus.RECENCY_BLOB_STATUS_SUCCESS)
                .setRecencyBlob(RecencyBlob.newBuilder().setBlobTimestamp(ts).setSenderId("sha1-of-T"))
                .build();
    }

    private List<String> downstreamIds() {
        return store.list(Direction.DOWNSTREAM).stream().map(BundleRecord::bundleId).sorted().collect(Collectors.toList());
    }

    private void assertSameBytes(Path expected, Path actual) throws IOException {
        assertArrayEquals(expected.toString(), Files.readAllBytes(expected), Files.readAllBytes(actual));
    }

    // ------------------------------------------------------------------ tests

    @Test(timeout = 60_000)
    public void fullVisitUploadsUnforwardedAndDownloadsAllWithDedupe() throws Exception {
        carrier.recency = successBlob(1_000);
        dropboxHoldsUpstream("up1", 300);
        dropboxHoldsUpstream("up2", 500);
        ledger.recordForwarded("up1", carrier.peerId, 1); // already given to this carrier on an earlier visit
        Path d1 = carrierHolds("d1", 100);
        Path d2 = carrierHolds("d2", 200);
        Path d3 = carrierHolds("d3", 300);
        store.seed(Direction.DOWNSTREAM, d2); // already held: must be downloaded but discarded

        VisitResult r = visit();

        assertTrue(r.toString(), r.ok());
        assertTrue(r.reachable());
        assertTrue(r.carrierTrusted());
        assertEquals("the carrier's blob is never offered", 0, recency.offers);
        assertEquals(0, recency.currentTimestamp());
        assertEquals(1, r.uploaded());
        assertEquals(2, r.downloaded());
        assertEquals(1, r.skipped());
        assertEquals(0, r.errors());
        // upload: only up2, byte-identical under its id; ledger updated after SUCCESS
        assertFalse(Files.exists(carrier.toServer.resolve("up1")));
        assertSameBytes(store.pathFor(Direction.UPSTREAM, "up2"), carrier.toServer.resolve("up2"));
        assertTrue(ledger.wasForwardedTo("up2", carrier.peerId));
        // download-all: everything held, named from bundle.id, byte-identical
        assertEquals(List.of("d1", "d2", "d3"), downstreamIds());
        assertSameBytes(d1, store.pathFor(Direction.DOWNSTREAM, "d1"));
        assertSameBytes(d3, store.pathFor(Direction.DOWNSTREAM, "d3"));
        // one PSI session per bundle (counting session reused for index 0), single pass
        assertEquals(3, carrier.psiExchanges.get());
        assertEquals(0, store.stagingFileCount());
    }

    @Test(timeout = 60_000)
    public void secondVisitTransfersNothingNew() throws Exception {
        carrier.recency = successBlob(1_000);
        dropboxHoldsUpstream("up1", 100);
        carrierHolds("d1", 100);
        carrierHolds("d2", 100);
        assertTrue(visit().ok());

        VisitResult again = visit();

        assertTrue(again.toString(), again.ok());
        assertTrue(again.carrierTrusted());
        assertEquals(0, again.uploaded());
        assertEquals(0, again.downloaded());
        assertEquals(2, again.skipped());
        assertEquals(1, carrier.uploads.get());
        // Audit M9: re-offered ids are touched, which keeps them in the HOST PSI snapshot.
        assertEquals(List.of("d1", "d2"), store.touched.stream().sorted().collect(Collectors.toList()));
    }

    @Test(timeout = 60_000)
    public void uploadsToADifferentCarrierAgain() throws Exception {
        dropboxHoldsUpstream("up1", 100);
        ledger.recordForwarded("up1", "some-other-carrier", 1);

        VisitResult r = visit();

        assertEquals(1, r.uploaded());
        assertTrue(ledger.wasForwardedTo("up1", carrier.peerId));
    }

    /**
     * The ledger is keyed by the TLS key a carrier presents, not its advertised transportId: a look-alike advertising
     * the real carrier's id takes the bundle under its own key, and the real carrier still gets it.
     */
    @Test(timeout = 60_000)
    public void lookAlikeAdvertisingTheSameIdDoesNotMakeTheRealCarrierSkipped() throws Exception {
        dropboxHoldsUpstream("up1", 100);
        try (FakeCarrier lookAlike = new FakeCarrier(tmp.newFolder("lookAlike").toPath())) {
            assertTrue(client.visit(InetAddress.getLoopbackAddress(), lookAlike.port, CARRIER, () -> true).ok());
            assertEquals(List.of("up1"), lookAlike.uploadOrder);
            assertTrue(ledger.wasForwardedTo("up1", lookAlike.peerId));
        }

        VisitResult r = visit(); // the real carrier, advertising the same CARRIER id

        assertTrue(r.toString(), r.ok());
        assertEquals(1, r.uploaded());
        assertEquals(List.of("up1"), carrier.uploadOrder);
        assertTrue(ledger.wasForwardedTo("up1", carrier.peerId));
        assertFalse("the advertised id is never a ledger key", ledger.wasForwardedTo("up1", CARRIER));
    }

    /** The same carrier advertising a different id is still recognised by its TLS key: nothing is re-sent. */
    @Test(timeout = 60_000)
    public void sameKeyUnderAnotherAdvertisedIdIsNotResent() throws Exception {
        dropboxHoldsUpstream("up1", 100);
        InetAddress lo = InetAddress.getLoopbackAddress();

        assertEquals(1, client.visit(lo, carrier.port, "advertised-A", () -> true).uploaded());
        assertEquals(0, client.visit(lo, carrier.port, "advertised-B", () -> true).uploaded());
        assertEquals(List.of("up1"), carrier.uploadOrder);
    }

    @Test(timeout = 60_000)
    public void keepGoingStopsBetweenBundlesAndInFlightBundleCompletes() throws Exception {
        dropboxHoldsUpstream("up1", 100);
        dropboxHoldsUpstream("up2", 100);
        Path d1 = carrierHolds("d1", 50_000);
        Path d2 = carrierHolds("d2", 50_000);
        Path d3 = carrierHolds("d3", 50_000);

        // Dwell "expires" as soon as the first downstream bundle has landed.
        VisitResult r = visit(() -> store.list(Direction.DOWNSTREAM).isEmpty());

        assertTrue(r.stoppedEarly());
        assertFalse(r.ok());
        assertEquals("uploads run before downloads", 2, r.uploaded());
        assertEquals(1, r.downloaded());
        assertEquals(0, r.errors());
        String got = store.list(Direction.DOWNSTREAM).get(0).bundleId();
        Path original = got.equals("d1") ? d1 : got.equals("d2") ? d2 : d3;
        assertSameBytes(original, store.pathFor(Direction.DOWNSTREAM, got)); // complete, not truncated
        assertEquals(1, carrier.psiDownloads.get());
        assertEquals(0, store.stagingFileCount());
    }

    @Test(timeout = 60_000)
    public void uploadsNewestFirst() throws Exception {
        // The server ignores counters at or below the last one it saw from a client, so the newest bundle is
        // the valuable one and must go first when the dwell only allows one upload.
        dropboxHoldsUpstream("up-old", 100);
        dropboxHoldsUpstream("up-new", 100);

        VisitResult r = visit(() -> carrier.uploads.get() == 0);

        assertEquals(1, r.uploaded());
        assertTrue(Files.exists(carrier.toServer.resolve("up-new")));
        assertFalse(Files.exists(carrier.toServer.resolve("up-old")));
    }

    @Test(timeout = 60_000)
    public void downloadsResumeWhereThePreviousVisitStopped() throws Exception {
        carrierHolds("d1", 100);
        carrierHolds("d2", 100);
        carrierHolds("d3", 100);

        // Each "dwell" only has time for one new bundle. Without resume, every visit would restart at index 0
        // and spend its time re-downloading bundles the dropbox already holds.
        for (int visitNo = 1; visitNo <= 3; visitNo++) {
            int target = visitNo;
            VisitResult r = visit(() -> store.list(Direction.DOWNSTREAM).size() < target);
            assertEquals("visit " + visitNo, 1, r.downloaded());
            assertEquals("visit " + visitNo + " re-downloaded a held bundle", 0, r.skipped());
        }
        assertEquals(List.of("d1", "d2", "d3"), downstreamIds());
    }

    @Test(timeout = 60_000)
    public void callerCancelSignalStopsVisitEvenIfRaisedBeforeItStarts() throws Exception {
        carrier.recency = successBlob(5_000);
        dropboxHoldsUpstream("up1", 100);
        carrierHolds("d1", 100);

        // The gate token was force-released between tryAdmit and visit(): nothing may run.
        VisitResult r = client.visit(InetAddress.getLoopbackAddress(), carrier.port, CARRIER, () -> true, () -> true);

        assertTrue(r.stoppedEarly());
        assertFalse(r.carrierTrusted());
        assertEquals(0, r.uploaded());
        assertEquals(0, carrier.psiExchanges.get());
    }

    @Test(timeout = 60_000)
    public void carrierRecencyIsProbedEvenWhenAlreadyToldToStop() throws Exception {
        carrier.recency = successBlob(5_000);
        dropboxHoldsUpstream("up1", 100);
        carrierHolds("d1", 100);

        VisitResult r = visit(() -> false);

        assertTrue(r.carrierTrusted());
        assertEquals(0, recency.offers);
        assertTrue(r.stoppedEarly());
        assertEquals(0, r.uploaded());
        assertEquals(0, r.downloaded());
        assertEquals(0, carrier.psiExchanges.get());
    }

    @Test(timeout = 60_000)
    public void undefinedRecencyBlobIsNotAnError() throws Exception {
        carrier.recency = GetRecencyBlobResponse.getDefaultInstance(); // carrier never synced with the server
        carrierHolds("d1", 100);

        VisitResult r = visit();

        assertTrue(r.toString(), r.ok());
        assertFalse(r.carrierTrusted());
        assertEquals(0, recency.currentTimestamp());
        assertEquals(1, r.downloaded());
    }

    @Test(timeout = 120_000)
    public void largeBundlesAreChunkedBothWays() throws Exception {
        // > 4,000,000 bytes: the upload must be split into 2 chunks to stay under T's 5 MiB inbound limit (one
        // 5 MiB message would be rejected); the download streams through T's 4 MiB transfer buffer.
        int big = 5 * 1024 * 1024;
        dropboxHoldsUpstream("bigUp", big);
        Path bigDown = carrierHolds("bigDown", big);

        VisitResult r = visit();

        assertTrue(r.toString(), r.ok());
        assertSameBytes(store.pathFor(Direction.UPSTREAM, "bigUp"), carrier.toServer.resolve("bigUp"));
        assertSameBytes(bigDown, store.pathFor(Direction.DOWNSTREAM, "bigDown"));
    }

    /**
     * Audit m6: a stock transport creates the client-bound file before its own server download and leaves it
     * empty or truncated if that fails. Such files are skipped; they must not mark the whole visit failed.
     */
    @Test(timeout = 60_000)
    public void emptyOrNonBundleFilesOnCarrierAreSkippedNotErrors() throws Exception {
        byte[] junk = new byte[1000];
        new Random(1).nextBytes(junk);
        Files.write(carrier.toClient.resolve("junk"), junk);
        Files.write(carrier.toClient.resolve("empty"), new byte[0]);
        carrierHolds("d1", 100);

        VisitResult r = visit();

        assertTrue(r.toString(), r.ok());
        assertEquals(0, r.errors());
        assertEquals(2, r.skipped());
        assertEquals(1, r.downloaded());
        assertEquals(List.of("d1"), downstreamIds());
        assertEquals(0, store.stagingFileCount());
    }

    /** Audit m7 + M10: the DOWNSTREAM quota is enforced while the bundle streams in, not just before it. */
    @Test(timeout = 60_000)
    public void downloadThatWouldExceedTheDownstreamQuotaIsCutOffMidStream() throws Exception {
        carrierHolds("big", 200_000);
        store.downstreamQuotaBytes = 50_000;

        VisitResult r = visit();

        assertFalse(r.ok());
        assertEquals(1, r.errors());
        assertTrue(r.lastError(), r.lastError().contains("does not fit"));
        assertEquals(0, r.downloaded());
        assertTrue(downstreamIds().isEmpty());
        assertEquals("partial download discarded", 0, store.stagingFileCount());

        store.downstreamQuotaBytes = Long.MAX_VALUE / 4;   // space freed: the next visit gets it
        VisitResult next = visit();
        assertTrue(next.toString(), next.ok());
        assertEquals(List.of("big"), downstreamIds());
    }

    @Test(timeout = 60_000)
    public void listingChangeDuringPassTriggersOneExtraPass() throws Exception {
        carrierHolds("d1", 100);
        carrierHolds("d2", 100);
        AtomicBoolean added = new AtomicBoolean();
        carrier.afterDownload = i -> {
            if (added.compareAndSet(false, true)) {
                try {
                    carrierHolds("dNew", 100); // a T<->S sync landing mid-visit
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
        };

        VisitResult r = visit();

        assertTrue(r.toString(), r.ok());
        assertEquals(List.of("d1", "d2", "dNew"), downstreamIds());
        assertEquals(3, r.downloaded());
        assertTrue("second pass re-downloads held bundles", r.skipped() >= 2);
    }

    @Test(timeout = 60_000)
    public void storeFullStopsDownloads() throws Exception {
        carrierHolds("d1", 100);
        store.hasCapacity = false;

        VisitResult r = visit();

        assertFalse(r.ok());
        assertEquals(0, r.downloaded());
        assertEquals(0, carrier.psiDownloads.get());
    }

    @Test(timeout = 60_000)
    public void cancelAbortsTheInFlightDownloadAndKeepsItRetryable() throws Exception {
        carrierHolds("d1", 100);
        carrier.downloadGate = new CountDownLatch(1);

        CompletableFuture<VisitResult> running = CompletableFuture.supplyAsync(this::visit);
        assertTrue(carrier.downloadBlocked.await(20, TimeUnit.SECONDS));
        client.cancel(); // drain cap reached
        VisitResult r = running.get(20, TimeUnit.SECONDS);

        assertTrue(r.toString(), r.stoppedEarly());
        assertFalse(r.ok());
        assertEquals(0, r.downloaded());
        assertTrue(downstreamIds().isEmpty());
        assertEquals(0, store.stagingFileCount());

        // The next visit starts clean and gets the bundle.
        carrier.downloadGate = null;
        VisitResult next = visit();
        assertTrue(next.toString(), next.ok());
        assertEquals(List.of("d1"), downstreamIds());
    }

    @Test(timeout = 30_000)
    public void unreachableCarrierFailsFastWithoutThrowing() throws Exception {
        int closedPort;
        try (ServerSocket s = new ServerSocket(0)) {
            closedPort = s.getLocalPort();
        }

        VisitResult r = client.visit(InetAddress.getLoopbackAddress(), closedPort, CARRIER, () -> true);

        assertFalse(r.reachable());
        assertFalse(r.ok());
        assertEquals(1, r.errors());
        assertTrue(r.lastError().contains("not reachable"));
    }

    /** Same round trip against the production store/ implementations instead of the test fakes. */
    @Test(timeout = 60_000)
    public void worksWithRealStoreImplementations() throws Exception {
        DropboxPaths paths = new DropboxPaths(tmp.newFolder("realRoot").toPath());
        FileRelayStore realStore = new FileRelayStore(paths, 64L * 1024 * 1024);
        JsonForwardLedger realLedger = new JsonForwardLedger(paths);
        ECKeyPair server = Curve.generateKeyPair();
        FileRecencyBlobStore realRecency =
                new FileRecencyBlobStore(paths, new ServerTrust(server.getPublicKey(), System::currentTimeMillis),
                                         OWN_SENDER);
        Staged up = realStore.beginStaging(Direction.UPSTREAM);
        try (var out = up.open()) {
            Files.copy(BundleFixtures.bundleJar(fixtures, "realUp", "realUp", 1000), out);
        }
        realStore.commit(up, "realUp");
        carrier.recency = signedBlob(server, 7_000);
        Path d1 = carrierHolds("d1", 2000);
        TransportVisitClient real = new TransportVisitClient(realStore,
                                                             realLedger,
                                                             realRecency::isServerSigned,
                                                             CarrierChannelFactory.tls(null),
                                                             VisitOptions.DEFAULTS.withProbe(3, 50),
                                                             System::currentTimeMillis);

        VisitResult r = real.visit(InetAddress.getLoopbackAddress(), carrier.port, CARRIER, () -> true);

        assertTrue(r.toString(), r.ok());
        assertTrue(r.carrierTrusted());
        assertEquals("a carrier's blob is never stored, however genuine", 0, realRecency.currentTimestamp());
        assertFalse(Files.exists(paths.recencyBlobFile));
        assertTrue(realLedger.wasForwardedTo("realUp", carrier.peerId));
        assertSameBytes(realStore.pathFor(Direction.UPSTREAM, "realUp"), carrier.toServer.resolve("realUp"));
        assertSameBytes(d1, realStore.pathFor(Direction.DOWNSTREAM, "d1"));
        assertEquals(0, realStore.stats().stagedBytes());
    }

    /**
     * Audit M5 and 09 Own Recency Blob Design: a carrier synced to another deployment's server serves a SUCCESS
     * blob our clients would reject, so it is not trusted; its bundles are still exchanged as usual. A carrier
     * synced to OUR server is trusted, but its blob is not stored either.
     */
    @Test(timeout = 60_000)
    public void carrierBlobIsNeverStoredWhetherTrustedOrNot() throws Exception {
        DropboxPaths paths = new DropboxPaths(tmp.newFolder("trustRoot").toPath());
        ECKeyPair ours = Curve.generateKeyPair();
        ECKeyPair foreign = Curve.generateKeyPair();
        FileRecencyBlobStore realRecency =
                new FileRecencyBlobStore(paths, new ServerTrust(ours.getPublicKey(), System::currentTimeMillis),
                                         OWN_SENDER);
        TransportVisitClient real = new TransportVisitClient(store, ledger, realRecency::isServerSigned,
                                                             CarrierChannelFactory.tls(null),
                                                             VisitOptions.DEFAULTS.withProbe(3, 50),
                                                             System::currentTimeMillis);
        carrier.recency = signedBlob(foreign, 9_000);
        carrierHolds("d1", 100);

        VisitResult r = real.visit(InetAddress.getLoopbackAddress(), carrier.port, CARRIER, () -> true);

        assertTrue(r.toString(), r.ok());
        assertFalse(r.carrierTrusted());
        assertEquals(0, realRecency.currentTimestamp());
        assertEquals(List.of("d1"), downstreamIds());

        carrier.recency = signedBlob(ours, 8_000);
        VisitResult good = real.visit(InetAddress.getLoopbackAddress(), carrier.port, CARRIER, () -> true);
        assertTrue(good.toString(), good.ok());
        assertTrue(good.carrierTrusted());
        assertEquals("trusted, yet never stored", 0, realRecency.currentTimestamp());
        assertFalse(realRecency.current().isPresent());
    }

    /** Visit success does not depend on the carrier's getRecencyBlob: a failing call is not a visit error. */
    @Test(timeout = 60_000)
    public void failingCarrierRecencyCallIsNotAVisitError() throws Exception {
        carrier.recencyFailure = io.grpc.Status.INTERNAL.withDescription("no blob for you");
        dropboxHoldsUpstream("up1", 100);
        carrierHolds("d1", 100);

        VisitResult r = visit();

        assertTrue(r.toString(), r.ok());
        assertFalse(r.carrierTrusted());
        assertEquals(1, r.uploaded());
        assertEquals(1, r.downloaded());
    }

    /**
     * While the own bundle does not change, the same bundle id goes to each carrier once and is not re-sent to a
     * carrier that already acknowledged it.
     */
    @Test(timeout = 60_000)
    public void reusedOwnBundleUploadedOnceToEachOfTwoCarriers() throws Exception {
        ControlChannel.OwnBundle own =
                new ControlChannel.OwnBundle("own1", BundleFixtures.bundleJar(fixtures.resolve("own"), "own1",
                                                                              "own1", 64));
        java.util.concurrent.atomic.AtomicInteger ownCalls = new java.util.concurrent.atomic.AtomicInteger();
        ControlChannel reusing = new ControlChannel() {
            @Override
            public OwnBundle ownBundleForVisit() {
                ownCalls.incrementAndGet();
                return own; // what the endpoint returns while nothing changed
            }

            @Override
            public Ownership classify(String bundleId) { return Ownership.NOT_MINE; }

            @Override
            public boolean accept(Path stagedJar) { return false; }
        };
        TransportVisitClient withControl = new TransportVisitClient(store, ledger, recency::isServerSigned, reusing,
                                                                    CarrierChannelFactory.tls(null),
                                                                    VisitOptions.DEFAULTS.withProbe(3, 50),
                                                                    System::currentTimeMillis);
        carrier.recency = successBlob(1_000);
        try (FakeCarrier second = new FakeCarrier(tmp.newFolder("carrier2").toPath())) {
            second.recency = successBlob(2_000);
            InetAddress lo = InetAddress.getLoopbackAddress();
            for (int round = 0; round < 2; round++) {
                assertTrue(withControl.visit(lo, carrier.port, CARRIER, () -> true).ok());
                assertTrue(withControl.visit(lo, second.port, "carrier-T2", () -> true).ok());
            }

            assertEquals(4, ownCalls.get());
            assertEquals(List.of("own1"), carrier.uploadOrder);
            assertEquals(List.of("own1"), second.uploadOrder);
            assertSameBytes(own.path(), second.toServer.resolve("own1"));
        }
    }

    private static GetRecencyBlobResponse signedBlob(ECKeyPair signer, long ts) throws Exception {
        RecencyBlob blob = RecencyBlob.newBuilder().setBlobTimestamp(ts).setSenderId("sha1-of-T").build();
        return GetRecencyBlobResponse.newBuilder()
                .setStatus(RecencyBlobStatus.RECENCY_BLOB_STATUS_SUCCESS)
                .setRecencyBlob(blob)
                .setRecencyBlobSignature(ByteString.copyFrom(Curve.calculateSignature(signer.getPrivateKey(),
                                                                                      blob.toByteArray())))
                .setServerPublicKey(ByteString.copyFrom(signer.getPublicKey().serialize()))
                .build();
    }

    /** The visit-cost metrics count what download-all cost; a relay-only dropbox never probes by id. */
    @Test(timeout = 60_000)
    public void visitResultReportsCost() throws Exception {
        carrier.recency = successBlob(1_000);
        carrierHolds("d1", 100);
        carrierHolds("d2", 200);
        carrierHolds("d3", 300);

        VisitResult r = visit();

        assertTrue(r.toString(), r.ok());
        assertEquals(3, r.carrierBundleCount());
        assertEquals("one fresh session per index, the counting one reused", 3, r.psiExchanges());
        assertEquals(carrier.psiExchanges.get(), r.psiExchanges());
        assertTrue(r.downloadAllMs() >= 0);
        assertFalse(r.ownByProbe());
        assertEquals(0, carrier.byIdDownloads.get());

        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        VisitResult unreachable = client.visit(InetAddress.getLoopbackAddress(), closedPort, CARRIER, () -> true);
        assertEquals("never listed", -1, unreachable.carrierBundleCount());
        assertEquals(0, unreachable.psiExchanges());
    }

    @Test
    public void readJarBundleIdRejectsNonJarsAndUncleanIds() throws Exception {
        assertEquals("abc-_=1", TransportVisitClient.readJarBundleId(
                BundleFixtures.bundleJar(fixtures, "ok", " abc-_=1\n", 10)));
        assertNull(TransportVisitClient.readJarBundleId(BundleFixtures.bundleJar(fixtures, "bad", "../evil", 10)));
        Path notJar = Files.write(fixtures.resolve("plain"), new byte[] { 1, 2, 3 });
        assertNull(TransportVisitClient.readJarBundleId(notJar));
    }
}
