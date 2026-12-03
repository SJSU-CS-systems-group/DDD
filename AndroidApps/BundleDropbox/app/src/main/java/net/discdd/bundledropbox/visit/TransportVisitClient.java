package net.discdd.bundledropbox.visit;

import com.google.protobuf.ByteString;
import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import net.discdd.bundledropbox.store.BundleRecord;
import net.discdd.bundledropbox.store.Direction;
import net.discdd.bundledropbox.store.ForwardLedger;
import net.discdd.bundledropbox.store.RelayStore;
import net.discdd.bundledropbox.store.Staged;
import net.discdd.grpc.BundleChunk;
import net.discdd.grpc.BundleDownloadRequest;
import net.discdd.grpc.BundleDownloadResponse;
import net.discdd.grpc.BundleExchangeServiceGrpc;
import net.discdd.grpc.BundleSenderType;
import net.discdd.grpc.BundleUploadRequest;
import net.discdd.grpc.BundleUploadResponse;
import net.discdd.grpc.EncryptedBundleId;
import net.discdd.grpc.GetRecencyBlobRequest;
import net.discdd.grpc.GetRecencyBlobResponse;
import net.discdd.grpc.PSIDownloadRequest;
import net.discdd.grpc.PSIRequest;
import net.discdd.grpc.PSIResponse;
import net.discdd.grpc.RecencyBlobStatus;
import net.discdd.bundlesecurity.SecurityUtils;
import net.discdd.client.bundletransmission.ClientBundleTransmission;
import net.discdd.dropbox.control.DropboxControl;
import net.discdd.tls.GrpcSecurityKey;
import net.discdd.utils.BundleUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.logging.Level.FINE;
import static java.util.logging.Level.INFO;
import static java.util.logging.Level.WARNING;

/**
 * The dropbox's VISIT-mode worker: one gRPC exchange with a carrier (an unmodified BundleTransport) that the
 * Wi-Fi layer has already joined. To the carrier the dropbox looks exactly like a BundleClient.
 *
 * <p>One {@link #visit} performs 03 Architecture step 3 / Research/R2 §8, in this order:
 * <ol>
 *   <li><b>Socket probe</b> of {@code host:7777} with bounded retries, as the stock client does
 *       ({@code ClientBundleTransmission.isServerRunning}): right after a P2P join the carrier's port may not be
 *       routable yet.</li>
 *   <li><b>{@code getRecencyBlob}</b>, as a stock client does. The carrier's blob is <b>never stored or
 *       served</b>: it names the carrier, not the dropbox (09 Own Recency Blob Design). It is only checked with
 *       {@code carrierBlobTrusted} (pinned server key, valid signature, not from the future), which sets
 *       {@link VisitResult#carrierTrusted()}. A trusted blob whose {@code senderId} names the carrier's TLS key is
 *       recorded as a routing peer ({@link ControlChannel#recordCarrier}), as a stock client records the carriers
 *       it meets, so the own bundle below lists it. A failure here is logged, not counted as a visit error; it
 *       only skips the recording and the own-bundle probe below (download-all still runs).</li>
 *   <li><b>Own control bundle</b> ({@link ControlChannel#ownBundleForVisit()}): the dropbox's own DDD client
 *       bundle, carrying its inventory report, its outstanding recency request (the dropbox's only way to get a
 *       recency blob of its own) and the ack of the last control bundle it processed, is uploaded
 *       <b>before</b> any relayed bundle so a short dwell never starves the server-managed cleanup loop
 *       (06 Storage Management Design "Visit flow"). It is not in the relay store or the ledger; an id already
 *       acknowledged by this carrier is not re-sent.</li>
 *   <li><b>Upload</b> every UPSTREAM bundle not yet in the {@link ForwardLedger} for this carrier, newest first.
 *       Upload goes before download so the most valuable direction (client mail toward the internet) gets the
 *       radio time if the transport dwell is short (R2 §8).</li>
 *   <li><b>Own bundle by id</b>, only from a carrier that synced with our server ({@code carrierTrusted}): each
 *       of {@link ControlChannel#ownProbeIds()} is downloaded by id ({@code downloadBundle}), newest first, until
 *       one is found. The server keeps the dropbox's counter within its window (Research/R11 RT5), so at most ten
 *       requests find the own bundle without any PSI. A miss changes nothing: download-all still finds it. On a
 *       stock transport each miss also logs one WARNING "Could not produce a path for &lt;id&gt;" on the carrier's
 *       on-screen Logs (a 100-line buffer) and has no other effect, so up to
 *       {@code DropboxControlEndpoint.PROBE_WINDOW} such lines per dropbox visit are expected there.</li>
 *   <li><b>Download-all</b> of the carrier's client-bound bundles via repeated PSI sessions (R2 §4.3), committing
 *       each new one to DOWNSTREAM under the id read from the jar's {@code bundle.id}, within the DOWNSTREAM
 *       quota (checked per chunk). An id already held is {@linkplain RelayStore#touch touched} instead, which
 *       keeps a client's still-current bundle in the HOST PSI snapshot. Each visit to a carrier resumes at the
 *       index where the previous visit to it stopped, so a listing too long for one dwell is still covered over
 *       several visits. A bundle addressed to the dropbox itself ({@link ControlChannel#classify}) goes to
 *       {@link ControlChannel#accept} and <b>never</b> into the relay store: no client could ever use it. When
 *       the quota is full the walk goes on in <b>control-only</b> mode (see {@link #CONTROL_BUNDLE_MAX_BYTES}),
 *       because the retention plan that frees the space arrives in exactly such a bundle; if the own bundle was
 *       already found by id, downloads simply stop there.</li>
 *   <li><b>Ack re-upload</b>: if a control bundle (retention plan, recency grant) was processed during this visit,
 *       the dropbox's own bundle is regenerated (it now acks that bundle, reports the plan's results and carries
 *       the next recency request) and uploaded once more, which saves the server a full carrier round trip
 *       (Research/R7 §8).</li>
 * </ol>
 *
 * <p><b>Stopping.</b> {@code keepGoing} is checked BETWEEN bundles only, so a bundle in flight always completes
 * ("flexible" timer rule in 02 Decisions): the role cycle closes its gate at dwell expiry and the visit stops at
 * the next bundle boundary. {@link #cancel()} is the hard stop for the drain cap: it shuts the channel down, the
 * in-flight RPC fails, its staged file is aborted and nothing is marked forwarded, so the work is retried on the
 * next visit.
 *
 * <p><b>Threading.</b> {@link #visit} blocks for the whole exchange; call it on a background worker, never the
 * main thread. Visits on one instance are serialized. {@link #cancel()} may be called from any thread and only
 * affects the visit in progress (a cancel issued while no visit runs is forgotten when the next one starts).
 * A caller that can be cancelled before its visit even starts (the service's gate token, force-released by the
 * drain cap) passes its own {@code cancelled} signal to {@link #visit(InetAddress, int, String, BooleanSupplier,
 * BooleanSupplier)}; that signal is never reset, so such an early cancel cannot be lost.
 *
 * <p>Pure Java (no Android APIs) so it is exercised by JVM tests against a localhost fake carrier.
 */
public final class TransportVisitClient {
    private static final Logger logger = Logger.getLogger(TransportVisitClient.class.getName());

    /** gRPC port of the stock transport ({@code RpcServer.port}) and of the dropbox's own host mode. */
    public static final int TRANSPORT_PORT = 7777;

    /**
     * Upload chunk size: identical to the stock client ({@code 1000 * 1000 * 4}). The transport accepts at most
     * 5 MiB per inbound message ({@code RpcServer maxInboundMessageSize}), so a chunk must stay well below it.
     */
    static final int UPLOAD_CHUNK_BYTES = 4_000_000;

    /** Jar entry holding the encrypted bundle id ({@code "bundle.id"}). */
    static final String BUNDLE_ID_ENTRY = SecurityUtils.BUNDLEID_FILENAME;

    /** Upper bound on the size of a {@code bundle.id} entry we are willing to read (ids are at most 100 chars). */
    private static final int MAX_BUNDLE_ID_ENTRY_BYTES = 1024;

    /**
     * Control reserve: the most a download in control-only mode may stage outside the DOWNSTREAM quota. When the
     * quota is full the dropbox still has to find its own downstream bundle, since the retention plan inside it is
     * the only thing that frees space (06 Storage Management Design "Visit flow"); charging that bundle to the
     * relay quota would deadlock a full box. The jar's {@code bundle.id} entry is written after the payload
     * ({@code BundleUtils.encryptPayloadAndCreateBundle}), so ownership is known only once the whole jar is
     * staged; a control bundle carries one control message ({@code DropboxControl.MAX_MESSAGE_BYTES}) plus jar
     * and encryption overhead, so anything larger cannot be ours and is abandoned at this cap. The staged copy
     * is never committed and is deleted right after classification.
     */
    static final long CONTROL_BUNDLE_MAX_BYTES = DropboxControl.MAX_MESSAGE_BYTES + 1024L * 1024;

    /** Extra wait beyond the RPC deadline for the upload response before giving up locally. */
    private static final long UPLOAD_RESPONSE_GRACE_MS = 5_000;

    /** Longest single sleep while waiting for upload flow control, so a caller-side cancel is noticed. */
    static final long READY_WAIT_SLICE_MS = 100;

    private final RelayStore store;
    private final ForwardLedger ledger;
    private final Predicate<byte[]> carrierBlobTrusted;
    private final ControlChannel control;
    private final CarrierChannelFactory channelFactory;
    private final VisitOptions options;
    private final LongSupplier wallClock;

    private final Object visitLock = new Object();
    private volatile boolean cancelRequested;
    private volatile ManagedChannel activeChannel;
    /**
     * Per carrier key ({@link Visit#carrierKey}): the transport index the next download-all pass starts at. The carrier lists its files in
     * {@code File.listFiles()} order, which is stable while its directory is unchanged, and every index costs a
     * fresh {@code psiExchange} (N modPows on the carrier). Always starting at 0 would replay the same prefix on
     * every visit and never reach the tail of a long listing within one dwell. In memory only: after a restart
     * the dropbox simply starts at 0 again. FUTURE: PSI known-ID skip makes this mostly unnecessary.
     */
    private final Map<String, Integer> nextDownloadIndex = new ConcurrentHashMap<>();
    /**
     * Per carrier key ({@link Visit#carrierKey}): the id of the dropbox's own bundle that carrier last acknowledged. The same id is not sent to
     * the same carrier again: it would only overwrite an identical file there, and the server ignores a bundle
     * whose counter it already received. In memory only: after a restart the current bundle is sent once more.
     */
    private final Map<String, String> ownBundleAckedBy = new ConcurrentHashMap<>();

    /**
     * Production constructor: TLS channels built like the stock client, stock-client timeouts, system wall clock.
     *
     * @param store          the relay store (UPSTREAM is read, DOWNSTREAM is written)
     * @param ledger         per-carrier record of acknowledged uploads
     * @param carrierBlobTrusted true if a serialized carrier {@code GetRecencyBlobResponse} is signed by the server
     *                           the dropbox's clients trust ({@code RecencyBlobStore::isServerSigned}); decides
     *                           {@link VisitResult#carrierTrusted()} and so whether the own-bundle probe runs
     * @param control        the dropbox's own control endpoint, or {@link ControlChannel#NONE}
     * @param identityOrNull the dropbox TLS identity presented as client certificate, or {@code null}
     */
    public TransportVisitClient(RelayStore store,
                                ForwardLedger ledger,
                                Predicate<byte[]> carrierBlobTrusted,
                                ControlChannel control,
                                GrpcSecurityKey identityOrNull) {
        this(store,
             ledger,
             carrierBlobTrusted,
             control,
             CarrierChannelFactory.tls(identityOrNull),
             VisitOptions.DEFAULTS,
             System::currentTimeMillis);
    }

    /**
     * Relay-only constructor (no control channel), for tests of the relay path.
     *
     * @see #TransportVisitClient(RelayStore, ForwardLedger, Predicate, ControlChannel, CarrierChannelFactory,
     *      VisitOptions, LongSupplier)
     */
    public TransportVisitClient(RelayStore store,
                                ForwardLedger ledger,
                                Predicate<byte[]> carrierBlobTrusted,
                                CarrierChannelFactory channelFactory,
                                VisitOptions options,
                                LongSupplier wallClock) {
        this(store, ledger, carrierBlobTrusted, ControlChannel.NONE, channelFactory, options, wallClock);
    }

    /**
     * Full constructor (tests and custom wiring).
     *
     * @param store          the relay store
     * @param ledger         per-carrier record of acknowledged uploads
     * @param carrierBlobTrusted whether a carrier's serialized recency blob comes from our server
     * @param control        the dropbox's own control endpoint, or {@link ControlChannel#NONE}
     * @param channelFactory creates one new channel per visit
     * @param options        probe, deadline and pass bounds
     * @param wallClock      wall-clock millis for {@link ForwardLedger#recordForwarded}
     */
    public TransportVisitClient(RelayStore store,
                                ForwardLedger ledger,
                                Predicate<byte[]> carrierBlobTrusted,
                                ControlChannel control,
                                CarrierChannelFactory channelFactory,
                                VisitOptions options,
                                LongSupplier wallClock) {
        this.store = Objects.requireNonNull(store, "store");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.carrierBlobTrusted = Objects.requireNonNull(carrierBlobTrusted, "carrierBlobTrusted");
        this.control = Objects.requireNonNull(control, "control");
        this.channelFactory = Objects.requireNonNull(channelFactory, "channelFactory");
        this.options = Objects.requireNonNull(options, "options");
        this.wallClock = Objects.requireNonNull(wallClock, "wallClock");
    }

    /**
     * Performs one complete visit. Never throws for network or carrier problems: everything is reported in the
     * returned {@link VisitResult}.
     *
     * @param host      the carrier address (Wi-Fi Direct {@code groupOwnerAddress})
     * @param port      the carrier gRPC port, normally {@link #TRANSPORT_PORT}
     * @param carrierId the carrier's advertised DNS-SD {@code transportId}, for logs and the result only: any
     *                  device can advertise it, so the {@link ForwardLedger} is keyed by the TLS key instead
     * @param keepGoing polled between bundles; returning false ends the visit after the in-flight bundle
     *                  (wire it to {@code !gate.isClosing()})
     * @return what happened
     */
    public VisitResult visit(InetAddress host, int port, String carrierId, BooleanSupplier keepGoing) {
        return visit(host, port, carrierId, keepGoing, () -> false);
    }

    /**
     * {@link #visit(InetAddress, int, String, BooleanSupplier)} with a caller-owned hard-cancel signal.
     *
     * @param cancelled checked wherever {@link #cancel()} is honored; true stops the visit at once. Unlike the
     *                  internal flag it is not reset when the visit starts, so a cancel that arrives between the
     *                  caller taking its gate token and this call is not lost (wire it to
     *                  {@code token::isCancelled})
     */
    public VisitResult visit(InetAddress host,
                             int port,
                             String carrierId,
                             BooleanSupplier keepGoing,
                             BooleanSupplier cancelled) {
        Objects.requireNonNull(host, "host");
        Objects.requireNonNull(carrierId, "carrierId");
        Objects.requireNonNull(keepGoing, "keepGoing");
        Objects.requireNonNull(cancelled, "cancelled");
        synchronized (visitLock) {
            cancelRequested = false;
            return new Visit(host, port, carrierId, keepGoing, cancelled).run();
        }
    }

    /**
     * Hard-stops the visit in progress (drain cap reached): shuts the channel down so the in-flight RPC fails
     * immediately. The partial bundle is discarded and stays retryable. Safe from any thread; idempotent.
     */
    public void cancel() {
        cancelRequested = true;
        ManagedChannel channel = activeChannel;
        if (channel != null) {
            channel.shutdownNow();
        }
    }

    /**
     * Reads the encrypted bundle id from a bundle jar's {@code bundle.id} entry, trimmed like
     * {@code BundleUtils.extractBundle} does, and validated with {@code BundleUtils.checkIdClean}.
     *
     * <p>The PSI download stream carries only chunks, no name; but every bundle the server makes stores its
     * encrypted id in {@code bundle.id}, and that id is exactly the transport's file name and the string a client
     * blinds in PSI (R2 §4.2). Storing under any other name would make the bundle undeliverable.
     *
     * @param jar a downloaded file
     * @return the clean id, or {@code null} if the file is not a jar, lacks the entry, or the id is unclean
     */
    static String readJarBundleId(Path jar) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry(BUNDLE_ID_ENTRY);
            if (entry == null) return null;
            byte[] raw;
            try (InputStream in = zip.getInputStream(entry)) {
                raw = in.readNBytes(MAX_BUNDLE_ID_ENTRY_BYTES + 1);
            }
            if (raw.length > MAX_BUNDLE_ID_ENTRY_BYTES) return null;
            String id = new String(raw, StandardCharsets.UTF_8).trim();
            BundleUtils.checkIdClean(id);
            return id;
        } catch (IOException | RuntimeException e) {
            logger.log(FINE, "no usable bundle.id in " + jar + ": " + e);
            return null;
        }
    }

    /** Thrown internally when the visit must stop early (keepGoing false, cancel, interrupt). */
    private static final class VisitStopped extends RuntimeException {
        private static final long serialVersionUID = 1L;

        VisitStopped(String reason) { super(reason, null, false, false); }
    }

    /** Thrown internally when the carrier connection is gone (UNAVAILABLE/CANCELLED); ends the visit. */
    private static final class CarrierLost extends RuntimeException {
        private static final long serialVersionUID = 1L;

        CarrierLost(String reason) { super(reason, null, false, false); }
    }

    /** Per-visit mutable state and the step implementations. Used by exactly one thread. */
    private final class Visit {
        private final InetAddress host;
        private final int port;
        private final String carrierId;
        private final BooleanSupplier keepGoing;
        private final BooleanSupplier cancelled;

        private boolean reachable;
        private boolean carrierTrusted;
        private int uploaded;
        private int downloaded;
        private int skipped;
        private int errors;
        private boolean stoppedEarly;
        private String lastError;
        private int controlUploaded;
        private int controlProcessed;
        /**
         * The own bundle was fetched by id and accepted this visit, so control-only mode has nothing left to look
         * for.
         */
        private boolean ownFoundThisVisit;
        private int probes;
        private int psiExchanges;
        private int carrierBundleCount = -1;
        private long downloadAllMs;
        private CarrierChannelFactory.CarrierChannel carrierChannel;
        private String carrierKey;

        Visit(InetAddress host, int port, String carrierId, BooleanSupplier keepGoing, BooleanSupplier cancelled) {
            this.host = host;
            this.port = port;
            this.carrierId = carrierId;
            this.keepGoing = keepGoing;
            this.cancelled = cancelled;
        }

        VisitResult run() {
            logger.log(INFO, "visit to carrier " + carrierId + " at " + host.getHostAddress() + ":" + port);
            try {
                if (!probe()) {
                    error("carrier " + host.getHostAddress() + ":" + port + " not reachable after " +
                                  options.probeAttempts() + " attempts");
                } else {
                    reachable = true;
                    exchange();
                }
            } catch (VisitStopped e) {
                stoppedEarly = true;
                logger.log(INFO, "visit to " + carrierId + " stopped early: " + e.getMessage());
            } catch (CarrierLost e) {
                error(e.getMessage());
            } catch (Exception e) {
                error("visit failed: " + e);
            }
            VisitResult result = new VisitResult(carrierId,
                                                 reachable,
                                                 carrierTrusted,
                                                 uploaded,
                                                 downloaded,
                                                 skipped,
                                                 errors,
                                                 stoppedEarly,
                                                 lastError).withControl(controlUploaded, controlProcessed)
                    .withCost(carrierBundleCount, psiExchanges, downloadAllMs, ownFoundThisVisit);
            logger.log(INFO, "visit finished: " + result);
            logger.log(INFO, "[VisitCost] carrier=" + carrierId + " carrierBundles=" + carrierBundleCount +
                    " psiExchanges=" + psiExchanges + " downloadAllMs=" + downloadAllMs + " probes=" + probes +
                    " ownByProbe=" + ownFoundThisVisit);
            return result;
        }

        private void exchange() throws Exception {
            carrierChannel = channelFactory.create(host, port);
            ManagedChannel channel = carrierChannel.channel();
            // Publish before checking the flag; cancel() sets the flag before reading the channel, so one of the
            // two always sees the other (both fields are volatile).
            activeChannel = channel;
            try {
                checkCancelled();
                var blocking = BundleExchangeServiceGrpc.newBlockingStub(channel);
                var async = BundleExchangeServiceGrpc.newStub(channel);
                fetchRecencyBlob(blocking);
                uploadOwnBundle(async);
                uploadAll(async);
                if (carrierTrusted) probeOwn(blocking);
                long downloadStart = System.nanoTime();
                try {
                    downloadAll(blocking);
                } finally {
                    downloadAllMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - downloadStart);
                }
                // Optional extra (class Javadoc): only while the dwell lasts, so it never turns a complete visit
                // into a "stopped early" one.
                if (controlProcessed > 0 && keepGoing.getAsBoolean()) uploadOwnBundle(async);
            } finally {
                activeChannel = null;
                channel.shutdownNow();
            }
        }

        // ---------------------------------------------------------------- probe

        /** Plain TCP probe, as the stock client does before its first RPC. */
        private boolean probe() {
            for (int attempt = 1; attempt <= options.probeAttempts(); attempt++) {
                checkCancelled();
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress(host, port), options.probeConnectTimeoutMs());
                    return true;
                } catch (IOException e) {
                    logger.log(FINE, "probe " + attempt + " to " + host.getHostAddress() + ":" + port + " failed: " + e);
                }
                if (attempt < options.probeAttempts()) {
                    try {
                        Thread.sleep(options.probeDelayMs());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new VisitStopped("interrupted during probe");
                    }
                }
            }
            return false;
        }

        // ---------------------------------------------------------------- recency

        /**
         * Asks the carrier for its recency blob, as a stock client would, to learn whether the carrier synced with
         * our server ({@code carrierTrusted}: it gates {@link #probeOwn} and is shown in the status line) and, if
         * so, to record the carrier as a routing peer ({@link #recordCarrier}). The blob is <b>never</b> stored or
         * served: it was minted for the carrier, and the dropbox gets its own through the control channel (09 Own
         * Recency Blob Design). A carrier that never synced answers with the default instance (status UNDEFINED);
         * that, and a failing RPC, are logged, not visit errors.
         */
        private void fetchRecencyBlob(BundleExchangeServiceGrpc.BundleExchangeServiceBlockingStub blocking) {
            GetRecencyBlobResponse response;
            try {
                response = blocking.withDeadlineAfter(options.shortDeadlineMs(), MILLISECONDS)
                        .getRecencyBlob(GetRecencyBlobRequest.getDefaultInstance());
            } catch (StatusRuntimeException e) {
                checkCancelled();
                io.grpc.Status.Code code = e.getStatus().getCode();
                if (code == io.grpc.Status.Code.UNAVAILABLE || code == io.grpc.Status.Code.CANCELLED) {
                    throw new CarrierLost("getRecencyBlob failed: " + e.getStatus());
                }
                logger.log(INFO, "carrier " + carrierId + " did not answer getRecencyBlob (" + e.getStatus() +
                        "); treated as not synced with our server");
                return;
            }
            if (response.getStatus() != RecencyBlobStatus.RECENCY_BLOB_STATUS_SUCCESS) {
                logger.log(INFO, "carrier " + carrierId + " has no server-signed recency blob (status " +
                        response.getStatus() + "); it has probably never synced with the server");
                return;
            }
            carrierTrusted = carrierBlobTrusted.test(response.toByteArray());
            if (!carrierTrusted) {
                logger.log(WARNING, "carrier " + carrierId + " serves a recency blob our clients would reject " +
                        "(another server, bad signature or future timestamp)");
            }
            logger.log(INFO, "carrier " + carrierId + " recency blob ts=" +
                    response.getRecencyBlob().getBlobTimestamp() + " trusted=" + carrierTrusted +
                    " (checked only, never stored)");
            if (carrierTrusted) recordCarrier(response, carrierChannel.peerCertificate());
        }

        /**
         * The key the ledger and the per-carrier maps use for this carrier: the peer ID of the TLS key it presented
         * on this channel ({@code SecurityUtils.peerIdForTlsKey}). Only the holder of the private key can present
         * it, while the advertised {@code transportId} is a public string any device can copy, so a look-alike can
         * never make the dropbox skip a real carrier. Null until a TLS handshake ran on the channel (the first RPC
         * does it); callers then neither skip nor record anything.
         */
        private String carrierKey() {
            if (carrierKey == null && carrierChannel != null) {
                X509Certificate cert = carrierChannel.peerCertificate();
                if (cert != null) carrierKey = SecurityUtils.peerIdForTlsKey(cert.getPublicKey());
            }
            return carrierKey;
        }

        /**
         * Records the carrier in the dropbox's own routing list, as a stock client records the carriers it meets,
         * only if the blob's {@code senderId} names the TLS key this channel talks to: anyone can replay another
         * carrier's blob, but not its key. Runs before the own bundle is prepared, so that bundle already lists the
         * carrier.
         */
        private void recordCarrier(GetRecencyBlobResponse response, X509Certificate peerCert) {
            String peerId = ClientBundleTransmission.boundPeerId(response, peerCert);
            if (peerId == null) {
                logger.log(WARNING, "carrier " + carrierId + " recency blob names " +
                        response.getRecencyBlob().getSenderId() + ", not its TLS key; not recorded");
                return;
            }
            try {
                control.recordCarrier(peerId);
            } catch (RuntimeException e) {
                // The control channel must never break the relay.
                logger.log(WARNING, "control channel failed to record carrier " + peerId, e);
            }
        }

        // ---------------------------------------------------------------- upload

        /**
         * Uploads the dropbox's own control bundle, unless this carrier already acknowledged the same id. Runs
         * before the relayed uploads: it is small, the inventory it carries is what lets the server free the
         * dropbox's storage, and its recency request is how the dropbox gets a blob to host with. A failure is
         * recorded like any upload failure and retried on the next visit.
         */
        private void uploadOwnBundle(BundleExchangeServiceGrpc.BundleExchangeServiceStub async) {
            checkContinue();
            ControlChannel.OwnBundle own;
            try {
                own = control.ownBundleForVisit();
            } catch (RuntimeException e) {
                // The control channel must never break the relay.
                logger.log(WARNING, "control channel failed to prepare its bundle", e);
                return;
            }
            if (own == null) return;
            String key = carrierKey();
            if (key != null && own.bundleId().equals(ownBundleAckedBy.get(key))) return;
            if (uploadOne(async, own.bundleId(), own.path())) {
                key = carrierKey(); // the upload's handshake may be the first
                if (key != null) ownBundleAckedBy.put(key, own.bundleId());
                controlUploaded++;
                logger.log(INFO, "uploaded own control bundle " + own.bundleId() + " to " + carrierId);
            }
        }

        /**
         * Uploads every committed UPSTREAM bundle this carrier has not acknowledged yet, <b>newest first</b>. The
         * ledger is updated only after a SUCCESS response, so failures are retried on the next visit.
         *
         * <p>Why newest first: the ledger is per carrier, so the first visit to a new carrier re-offers every
         * UPSTREAM bundle still held. The server ignores bundles whose counter is at or below the last one it
         * received from that client ({@code ServerBundleTransmission}, R4), so each client's newest bundle is the
         * one that matters and must not be starved by stale ones when the dwell is short. Stale bundles leave the
         * store once a server retention plan reports them received or superseded. The carrier stores each upload verbatim as
         * {@code BundleTransmission/server/<id>} and forwards it on its next server sync; it does no identity or
         * sender-type checks (R2 §3), so relaying other clients' bundles works unmodified.
         */
        private void uploadAll(BundleExchangeServiceGrpc.BundleExchangeServiceStub async) {
            List<BundleRecord> upstream = new ArrayList<>(store.list(Direction.UPSTREAM));
            Collections.reverse(upstream); // list() is oldest first
            for (BundleRecord record : upstream) {
                String bundleId = record.bundleId();
                String key = carrierKey();
                if (key != null && ledger.wasForwardedTo(bundleId, key)) continue;
                checkContinue();
                Path path = store.pathFor(Direction.UPSTREAM, bundleId);
                if (path == null) continue; // removed by the operator since list()
                try {
                    // The transport never sanitizes upload ids and uses them as file names (R2 §3); the store
                    // already validated on commit, re-check before sending anything.
                    BundleUtils.checkIdClean(bundleId);
                } catch (RuntimeException e) {
                    error("refusing to upload unclean id " + bundleId);
                    continue;
                }
                if (uploadOne(async, bundleId, path)) {
                    key = carrierKey(); // the upload's handshake may be the first
                    if (key != null) ledger.recordForwarded(bundleId, key, wallClock.getAsLong());
                    uploaded++;
                    logger.log(INFO, "uploaded " + bundleId + " to " + carrierId);
                }
            }
        }

        /**
         * One {@code uploadBundle} stream in the stock client's message order: {@code bundleId}, chunks of at most
         * 4,000,000 bytes, {@code senderType=CLIENT}, then half-close and wait for the response.
         *
         * @return true only if the carrier answered {@code SUCCESS}
         */
        private boolean uploadOne(BundleExchangeServiceGrpc.BundleExchangeServiceStub async, String bundleId, Path path) {
            CompletableFuture<BundleUploadResponse> response = new CompletableFuture<>();
            // Released by gRPC's onReady callback and by the call ending, so awaitReady sleeps instead of polling.
            Semaphore readySignal = new Semaphore(0);
            ClientResponseObserver<BundleUploadRequest, BundleUploadResponse> responseObserver =
                    new ClientResponseObserver<>() {
                        @Override
                        public void beforeStart(ClientCallStreamObserver<BundleUploadRequest> requestStream) {
                            // Must be registered before the call starts (gRPC contract for setOnReadyHandler).
                            requestStream.setOnReadyHandler(readySignal::release);
                        }

                        @Override
                        public void onNext(BundleUploadResponse value) {
                            response.complete(value);
                            readySignal.release();
                        }

                        @Override
                        public void onError(Throwable t) {
                            response.completeExceptionally(t);
                            readySignal.release();
                        }

                        @Override
                        public void onCompleted() {
                            response.complete(null);
                            readySignal.release();
                        }
                    };
            var requests = (ClientCallStreamObserver<BundleUploadRequest>) async.withDeadlineAfter(options.longDeadlineMs(),
                                                                                                     MILLISECONDS)
                    .uploadBundle(responseObserver);
            boolean sentAll = false;
            try (InputStream in = Files.newInputStream(path)) {
                requests.onNext(BundleUploadRequest.newBuilder()
                                        .setBundleId(EncryptedBundleId.newBuilder().setEncryptedId(bundleId))
                                        .build());
                byte[] buffer = new byte[UPLOAD_CHUNK_BYTES];
                int n;
                while ((n = in.readNBytes(buffer, 0, buffer.length)) > 0) {
                    if (!awaitReady(requests, response, readySignal)) break;
                    requests.onNext(BundleUploadRequest.newBuilder()
                                            .setChunk(BundleChunk.newBuilder().setChunk(ByteString.copyFrom(buffer, 0, n)))
                                            .build());
                }
                if (!response.isDone()) {
                    // senderType last, exactly like the stock client; the transport ignores it anyway.
                    requests.onNext(BundleUploadRequest.newBuilder().setSenderType(BundleSenderType.CLIENT).build());
                    requests.onCompleted();
                    sentAll = true;
                }
            } catch (IOException e) {
                requests.cancel("local read failed", e);
                error("cannot read upstream bundle " + bundleId + ": " + e.getMessage());
                return false;
            } catch (RuntimeException e) {
                requests.cancel("visit stopped", e);
                throw e;
            }

            BundleUploadResponse reply;
            try {
                reply = response.get(options.longDeadlineMs() + UPLOAD_RESPONSE_GRACE_MS, MILLISECONDS);
            } catch (ExecutionException e) {
                rpcFailed(io.grpc.Status.fromThrowable(e.getCause()), "upload of " + bundleId);
                return false;
            } catch (TimeoutException e) {
                requests.cancel("no upload response", null);
                error("no upload response for " + bundleId);
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                requests.cancel("interrupted", e);
                throw new VisitStopped("interrupted during upload");
            }
            if (!sentAll || reply == null || reply.getStatus() != net.discdd.grpc.Status.SUCCESS) {
                error("carrier did not acknowledge " + bundleId + " (" + (reply == null ? "no reply" : reply.getStatus()) +
                              ")");
                return false;
            }
            return true;
        }

        /**
         * Light outbound flow control: the stock client pushes chunks without waiting, which buffers the whole
         * bundle in memory. Waiting for {@code isReady()} bounds that to roughly one chunk. Only cancel stops this
         * wait; {@code keepGoing} does not, because the in-flight bundle must complete.
         *
         * <p>Event driven: {@code readySignal} is released by gRPC's onReady handler and when the call ends, so
         * the worker sleeps while the carrier drains the window instead of polling {@code isReady()} every few
         * milliseconds for the whole upload (Audit i5). The wait still wakes every {@value #READY_WAIT_SLICE_MS}
         * ms because the caller's cancel signal ({@code token::isCancelled}) cannot notify; {@link #cancel()}
         * itself also ends the call, which releases the signal at once.
         *
         * @return false if the call already finished (error) and nothing more should be sent
         */
        private boolean awaitReady(ClientCallStreamObserver<BundleUploadRequest> requests,
                                   CompletableFuture<BundleUploadResponse> response,
                                   Semaphore readySignal) {
            long giveUpAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(options.longDeadlineMs());
            while (!requests.isReady()) {
                if (response.isDone()) return false;
                checkCancelled();
                if (System.nanoTime() > giveUpAt) return true; // let the RPC deadline report the failure
                try {
                    // A permit left over from an earlier onReady only causes one extra isReady() check.
                    readySignal.tryAcquire(READY_WAIT_SLICE_MS, MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new VisitStopped("interrupted during upload");
                }
            }
            return !response.isDone();
        }

        // ---------------------------------------------------------------- own bundle by id

        /**
         * Downloads the dropbox's own newest bundle by id, before download-all and without PSI (Research/R11 RT8).
         * A stock carrier answers {@code downloadBundle} from its file name and NOT_FOUND otherwise (R11 §0 item
         * 8). Probing stops at the first hit, and also at any answer other than "not there", leaving the rest to
         * download-all. A hit counts as found ({@link #ownFoundThisVisit}) only if {@code control.accept}
         * succeeded; otherwise download-all and control-only mode look for the own bundle as before. Only called
         * for a carrier that synced with our server: any other carrier cannot hold a bundle our server made for
         * the dropbox.
         * <p>
         * On a stock transport a miss has one visible side effect: its {@code downloadBundle} logs a WARNING
         * "Could not produce a path for &lt;id&gt;", which reaches the transport's on-screen Logs (a 100-line
         * buffer); the transport ignores the download events otherwise. Up to
         * {@code DropboxControlEndpoint.PROBE_WINDOW} such lines per visit are expected. Probing is deliberately not gated on an outstanding dropbox request: the server can
         * send plans the dropbox never asked for, and gating would hide them until download-all.
         */
        private void probeOwn(BundleExchangeServiceGrpc.BundleExchangeServiceBlockingStub blocking) {
            List<String> ids;
            try {
                ids = control.ownProbeIds();
            } catch (RuntimeException e) {
                logger.log(WARNING, "control channel failed to derive its bundle ids", e); // must not break the relay
                return;
            }
            if (ids == null || ids.isEmpty()) return;
            for (String id : ids) {
                checkContinue();
                probes++;
                BundleDownloadRequest request = BundleDownloadRequest.newBuilder()
                        .setBundleId(EncryptedBundleId.newBuilder().setEncryptedId(id))
                        .setSenderType(BundleSenderType.CLIENT)
                        .build();
                // controlOnly staging: the own bundle never enters the relay store, so the quota does not apply
                IndexOutcome outcome = stageAndCommit("own id " + id,
                                                      () -> blocking.withDeadlineAfter(options.longDeadlineMs(),
                                                                                       MILLISECONDS)
                                                              .downloadBundle(request),
                                                      id,
                                                      true);
                if (outcome.own) {
                    if (outcome.accepted) {
                        ownFoundThisVisit = true;
                        logger.log(INFO, "own bundle " + id + " found by id on " + carrierId + " after " + probes +
                                " request(s)");
                    }
                    return;
                }
                if (!outcome.listingChanged) return; // not a plain "not there": leave it to download-all
            }
            logger.log(INFO, "no own bundle by id on " + carrierId + " (" + probes + " ids tried)");
        }

        // ---------------------------------------------------------------- download-all

        /**
         * v1 "simple, wasteful" download-all (02 Decisions; R2 §4.3). The transport has no listing RPC, but:
         * <ul>
         *   <li>{@code psiExchange} with ZERO client elements is allowed and returns exactly one transport-blinded
         *       value per client-bound file, so its count is N;</li>
         *   <li>{@code psiDownloadBundle(session, i)} serves ANY index {@code 0..N-1} without checking for a PSI
         *       match;</li>
         *   <li>but a session is removed after one successful download, so every bundle after the first needs a
         *       fresh {@code psiExchange} (the counting session is reused for index 0). That costs the carrier
         *       about N^2 modPows per visit, acceptable for tens of bundles.</li>
         * </ul>
         * Each new session re-lists the carrier's directory in {@code File.listFiles()} order, which is stable
         * only while the directory is unchanged. So the bundle id is taken from the jar, duplicates are dropped,
         * and one extra pass runs (bounded by {@link VisitOptions#maxDownloadPasses()}) if the count changed or a
         * duplicate showed up during a pass, both signs that an index may have been missed.
         *
         * <p>Resume: a pass walks the indices cyclically from {@link #nextDownloadIndex} for this carrier and
         * records the index after each one attempted, so when the dwell (or the drain cap) cuts a visit short,
         * the next visit continues with the indices this one never reached instead of replaying the same prefix.
         *
         * <p>Full quota: instead of stopping, the walk switches to control-only mode (if a control channel is
         * wired): each remaining index is staged under {@link #CONTROL_BUNDLE_MAX_BYTES} without the quota check,
         * only the dropbox's own bundle is kept (and handed to the endpoint), and the walk ends once it is found.
         * The resume index does not advance in this mode, so relayed bundles passed over are fetched by a later
         * visit once the plan has freed space. An index that ran out of quota mid-stream is retried once in
         * control-only mode, since it may be the own bundle itself.
         *
         * <p>FUTURE: PSI known-ID skip — send up to 10 blinded ids the dropbox already holds per
         * {@code psiExchange} and download only unmatched indices (R2 §4.3 optional optimization).
         * <p>FUTURE: server-issued destination manifests replace download-all, so the dropbox pulls only bundles
         * for clients that actually use it (02 Decisions, R4 §5 item 2).
         */
        private void downloadAll(BundleExchangeServiceGrpc.BundleExchangeServiceBlockingStub blocking) {
            for (int pass = 1; pass <= options.maxDownloadPasses(); pass++) {
                checkContinue();
                PSIResponse session = countingExchange(blocking);
                if (session == null) return;
                int n = session.getTransportBlindedValuesCount();
                logger.log(INFO, "download pass " + pass + ": carrier " + carrierId + " holds " + n + " client bundles");
                boolean listingChanged = false;
                int duplicatesInPass = 0;
                Set<String> idsThisPass = new HashSet<>();
                String key = carrierKey();
                int start = n == 0 || key == null ? 0 : Math.floorMod(nextDownloadIndex.getOrDefault(key, 0), n);
                if (start != 0) logger.log(INFO, "resuming downloads from " + carrierId + " at index " + start);
                boolean controlOnly = false;
                for (int k = 0; k < n; k++) {
                    int i = (start + k) % n;
                    checkContinue();
                    if (!controlOnly && !store.hasCapacityFor(Direction.DOWNSTREAM, 0)) {
                        // DOWNSTREAM has its own quota below the total capacity, so a full DOWNSTREAM never
                        // blocks client uploads (Audit M10). Keep looking for the own bundle only.
                        if (!enterControlOnly("downstream quota full")) return;
                        controlOnly = true;
                    }
                    if (session == null) {
                        session = countingExchange(blocking);
                        if (session == null) return;
                        int m = session.getTransportBlindedValuesCount();
                        if (m != n) {
                            logger.log(INFO, "carrier listing changed during pass: " + n + " -> " + m);
                            listingChanged = true;
                            if (i >= m) break;
                        }
                    }
                    IndexOutcome outcome = downloadIndex(blocking, session.getSessionId(), i, controlOnly);
                    // A successful download consumes the session on the carrier; after an error the session state
                    // is ambiguous (expired vs file gone), so always start the next index with a fresh one.
                    session = null;
                    if (outcome == IndexOutcome.STOP) {
                        // Out of quota mid-stream: this very index may be the own bundle, so retry it control-only.
                        if (!enterControlOnly("bundle at index " + i + " does not fit the downstream quota")) {
                            return;
                        }
                        controlOnly = true;
                        k--;
                        continue;
                    }
                    if (controlOnly) {
                        // the server keeps one current bundle per client; once ours is seen there is no more to find
                        if (outcome.own) return;
                        continue; // no resume-index advance: the relayed bundle is fetched once space is freed
                    }
                    if (key != null) nextDownloadIndex.put(key, i + 1); // floorMod'd against the next listing size
                    if (outcome.listingChanged) listingChanged = true;
                    if (outcome.bundleId != null && !idsThisPass.add(outcome.bundleId)) duplicatesInPass++;
                }
                if (controlOnly || (!listingChanged && duplicatesInPass == 0)) return;
                logger.log(INFO, "pass " + pass + " may have missed bundles (listingChanged=" + listingChanged +
                        ", duplicates=" + duplicatesInPass + ")");
            }
        }

        /**
         * Records why relayed downloads stop (an error, as before: the visit did not fetch everything) and reports
         * whether the walk can go on looking for the own bundle.
         *
         * @return false if no control channel is wired, so nothing addressed to the dropbox can exist, or if the
         *         own bundle was already found by id this visit
         */
        private boolean enterControlOnly(String why) {
            boolean go = control != ControlChannel.NONE && !ownFoundThisVisit;
            error(why + (go ? "; looking only for the dropbox's own bundle" :
                         ownFoundThisVisit ? "; own bundle already found by id, stopping downloads" :
                         "; stopping downloads"));
            return go;
        }

        /**
         * {@code psiExchange} with an empty request: never reveals anything about the dropbox's holdings and costs
         * the dropbox no modPows.
         *
         * @return the response, or {@code null} if downloads must stop (non-fatal error already recorded)
         */
        private PSIResponse countingExchange(BundleExchangeServiceGrpc.BundleExchangeServiceBlockingStub blocking) {
            psiExchanges++;
            try {
                PSIResponse response = blocking.withDeadlineAfter(options.longDeadlineMs(), MILLISECONDS)
                        .psiExchange(PSIRequest.getDefaultInstance());
                carrierBundleCount = response.getTransportBlindedValuesCount();
                return response;
            } catch (StatusRuntimeException e) {
                if (e.getStatus().getCode() == io.grpc.Status.Code.UNIMPLEMENTED) {
                    // A pre-PSI transport only offers downloadBundle(id). The dropbox can derive only its own ids,
                    // which probeOwn tried if the carrier synced with our server (an unsynced carrier cannot hold
                    // them); other clients' ids are encrypted per client (R2 §4.3 fallback). Nothing more to
                    // download from it.
                    error("carrier does not implement psiExchange; download-all impossible");
                    return null;
                }
                rpcFailed(e.getStatus(), "psiExchange");
                return null;
            }
        }

        /** Downloads PSI index {@code index} of session {@code sessionId}: {@link #stageAndCommit} with no expected id. */
        private IndexOutcome downloadIndex(BundleExchangeServiceGrpc.BundleExchangeServiceBlockingStub blocking,
                                           String sessionId,
                                           int index,
                                           boolean controlOnly) {
            return stageAndCommit("index " + index,
                                  () -> blocking.withDeadlineAfter(options.longDeadlineMs(), MILLISECONDS)
                                          .psiDownloadBundle(PSIDownloadRequest.newBuilder()
                                                                     .setSessionId(sessionId)
                                                                     .setTransportIndex(index)
                                                                     .build()),
                                  null,
                                  controlOnly);
        }

        /**
         * Streams one carrier bundle into staging, names it from {@code bundle.id}, then commits or discards it.
         *
         * <p>The DOWNSTREAM quota and {@link RelayStore#MAX_BUNDLE_BYTES} are enforced per chunk, so one carrier
         * bundle cannot overshoot the capacity or fill the device (Audit m7). A full quota stops the pass at this
         * index (retried on a later visit); an oversized bundle is skipped as an error. An empty stream or a file that is
         * not a bundle jar counts as skipped, not as an error: a stock transport creates the client-bound file
         * before its own server download and leaves it empty or partial if that fails, and the next good sync
         * replaces it (Audit m6), so it must not make the whole visit "failed".
         *
         * <p>{@code controlOnly}: the quota is full, so the bundle is staged without the quota check but only up
         * to {@link #CONTROL_BUNDLE_MAX_BYTES}, and is kept only if it is the dropbox's own (see
         * {@link #downloadAll}). Relayed bundles passed over this way are not counted as skipped or as errors.
         *
         * @param what       names the bundle in logs ("index 3", "own id ...")
         * @param source     opens the server stream (deadline applied); called once
         * @param expectedId the id the bundle was requested by, which its {@code bundle.id} must match, or
         *                   {@code null} to take the id from the jar (PSI index)
         * @return the outcome; NOT_FOUND / INVALID_ARGUMENT give {@code listingChanged} (the file is gone)
         */
        private IndexOutcome stageAndCommit(String what,
                                            Supplier<Iterator<BundleDownloadResponse>> source,
                                            String expectedId,
                                            boolean controlOnly) {
            Staged staged;
            try {
                staged = store.beginStaging(Direction.DOWNSTREAM);
            } catch (IOException e) {
                throw new CarrierLost("cannot create staging file: " + e.getMessage());
            }
            long bytes = 0;
            // The blocking server-streaming iterator cannot be cancelled directly; run it in a cancellable context
            // so a local write failure does not leave the call open until its deadline.
            Context.CancellableContext context = Context.current().withCancellation();
            Context previous = context.attach();
            try (OutputStream out = staged.open()) {
                Iterator<BundleDownloadResponse> chunks = source.get();
                while (chunks.hasNext()) {
                    ByteString chunk = chunks.next().getChunk().getChunk();
                    bytes += chunk.size();
                    if (controlOnly) {
                        if (bytes > CONTROL_BUNDLE_MAX_BYTES) {
                            // too large to be a control bundle, so not ours; left for a visit with free space
                            store.abort(staged);
                            context.cancel(null);
                            return new IndexOutcome(null, false);
                        }
                        chunk.writeTo(out);
                        continue;
                    }
                    if (bytes > RelayStore.MAX_BUNDLE_BYTES) {
                        // Never storable: skip it (the resume index moves past it) rather than stopping, or every
                        // later visit would restart at this index and never reach the rest of the listing.
                        store.abort(staged);
                        context.cancel(null); // ends the server stream now instead of at its deadline
                        error("bundle at " + what + " exceeds " + RelayStore.MAX_BUNDLE_BYTES + " B; skipped");
                        return new IndexOutcome(null, false);
                    }
                    // The staged bytes written so far already count as used; add only this chunk.
                    if (!store.hasCapacityFor(Direction.DOWNSTREAM, chunk.size())) {
                        store.abort(staged);
                        context.cancel(null);
                        logger.log(INFO, "bundle at " + what + " exceeds the downstream quota after " + bytes + " B");
                        return IndexOutcome.STOP; // downloadAll records the error
                    }
                    chunk.writeTo(out);
                }
            } catch (StatusRuntimeException e) {
                store.abort(staged);
                io.grpc.Status.Code code = e.getStatus().getCode();
                if (code == io.grpc.Status.Code.NOT_FOUND || code == io.grpc.Status.Code.INVALID_ARGUMENT) {
                    // The carrier's session expired or the file vanished (T<->S sync deleted it), or a probed id is
                    // not there; not a failure of the dropbox, but the listing is different now.
                    logger.log(expectedId == null ? INFO : FINE, what + " not on carrier: " + e.getStatus());
                    return new IndexOutcome(null, true);
                }
                rpcFailed(e.getStatus(), "download of " + what);
                return new IndexOutcome(null, false);
            } catch (IOException e) {
                store.abort(staged);
                error("cannot write staged download: " + e.getMessage());
                return new IndexOutcome(null, false);
            } finally {
                context.detach(previous);
                context.cancel(null);
            }

            if (bytes == 0) {
                store.abort(staged);
                skipped++;
                logger.log(INFO, "carrier file at " + what + " is empty (its own server download failed?); skipped");
                return new IndexOutcome(null, false);
            }
            String bundleId = readJarBundleId(staged.path());
            if (bundleId == null) {
                store.abort(staged);
                skipped++;
                logger.log(INFO, "carrier file at " + what + " is not a bundle jar with a clean bundle.id " +
                        "(truncated?); skipped");
                return new IndexOutcome(null, false);
            }
            if (expectedId != null && !expectedId.equals(bundleId)) {
                store.abort(staged);
                skipped++;
                logger.log(WARNING, "carrier file " + expectedId + " holds bundle " + bundleId + "; skipped");
                return new IndexOutcome(bundleId, false);
            }
            ControlChannel.Ownership ownership = classifyOwn(bundleId);
            if (ownership != ControlChannel.Ownership.NOT_MINE) {
                // Addressed to the dropbox itself: process it in-app and never relay it (class Javadoc).
                boolean accepted = false;
                try {
                    if (ownership == ControlChannel.Ownership.MINE_NEW) {
                        if (control.accept(staged.path())) {
                            accepted = true;
                            controlProcessed++;
                            logger.log(INFO, "processed own control bundle " + bundleId + " from " + carrierId);
                        } else {
                            logger.log(WARNING, "own control bundle " + bundleId + " could not be processed");
                        }
                    } else {
                        skipped++; // the server re-offers its newest bundle until superseded
                    }
                } catch (RuntimeException e) {
                    logger.log(WARNING, "control channel failed on " + bundleId, e);
                } finally {
                    store.abort(staged);
                }
                return new IndexOutcome(bundleId, false, true, accepted);
            }
            if (controlOnly) {
                store.abort(staged); // a relayed bundle: no room for it now
                return new IndexOutcome(bundleId, false);
            }
            if (store.contains(Direction.DOWNSTREAM, bundleId)) {
                // Expected and frequent: the server re-offers the same bundle until superseded, and the carrier
                // keeps it after serving (R2 §6, R4 §4.2). Same id means same bytes, so keep the existing file,
                // but record that the server still considers it current (keeps it in the PSI snapshot, Audit M9).
                store.abort(staged);
                store.touch(Direction.DOWNSTREAM, bundleId);
                skipped++;
                return new IndexOutcome(bundleId, false);
            }
            try {
                // null claimed id: the store derives the id from bundle.id itself (single source of truth).
                store.commit(staged, null);
                downloaded++;
                logger.log(INFO, "downloaded " + bundleId + " (" + bytes + " B) from " + carrierId);
            } catch (IOException e) {
                error("commit of " + bundleId + " failed: " + e.getMessage()); // the store deleted the staged file
            }
            return new IndexOutcome(bundleId, false);
        }

        // ---------------------------------------------------------------- helpers

        /** {@link ControlChannel#classify}, treating a failing channel as "not mine" so the relay goes on. */
        private ControlChannel.Ownership classifyOwn(String bundleId) {
            try {
                ControlChannel.Ownership o = control.classify(bundleId);
                return o == null ? ControlChannel.Ownership.NOT_MINE : o;
            } catch (RuntimeException e) {
                logger.log(WARNING, "control channel failed to classify " + bundleId, e);
                return ControlChannel.Ownership.NOT_MINE;
            }
        }

        /** Between-bundle check: cancel, interrupt, or the cycle's {@code keepGoing} turning false. */
        private void checkContinue() {
            checkCancelled();
            if (!keepGoing.getAsBoolean()) throw new VisitStopped("keepGoing is false (dwell expired)");
        }

        private void checkCancelled() {
            if (cancelRequested || cancelled.getAsBoolean()) throw new VisitStopped("cancelled");
            if (Thread.currentThread().isInterrupted()) throw new VisitStopped("interrupted");
        }

        /**
         * Classifies an RPC failure: cancel/interrupt end the visit as "stopped early"; a lost connection ends it
         * with an error; anything else is counted and the visit moves on to the next bundle.
         */
        private void rpcFailed(io.grpc.Status status, String what) {
            checkCancelled();
            String message = what + " failed: " + status.getCode() +
                    (status.getDescription() == null ? "" : " " + status.getDescription());
            io.grpc.Status.Code code = status.getCode();
            if (code == io.grpc.Status.Code.UNAVAILABLE || code == io.grpc.Status.Code.CANCELLED) {
                throw new CarrierLost(message);
            }
            error(message);
        }

        private void error(String message) {
            errors++;
            lastError = message;
            logger.log(WARNING, "visit " + carrierId + ": " + message);
        }
    }

    /** Result of one index download: the id read from the jar (if any) and whether the listing changed. */
    private static final class IndexOutcome {
        /** Downloads must stop (no space); the index is retried on a later visit. */
        static final IndexOutcome STOP = new IndexOutcome(null, false);

        final String bundleId;
        final boolean listingChanged;
        /** The bundle was addressed to the dropbox itself (processed or already processed). */
        final boolean own;
        /** {@code control.accept} processed this own bundle (returned true, did not throw). */
        final boolean accepted;

        IndexOutcome(String bundleId, boolean listingChanged) {
            this(bundleId, listingChanged, false, false);
        }

        IndexOutcome(String bundleId, boolean listingChanged, boolean own, boolean accepted) {
            this.bundleId = bundleId;
            this.listingChanged = listingChanged;
            this.own = own;
            this.accepted = accepted;
        }
    }
}
