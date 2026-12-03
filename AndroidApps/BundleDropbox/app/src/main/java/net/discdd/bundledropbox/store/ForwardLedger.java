package net.discdd.bundledropbox.store;

/**
 * Remembers which UPSTREAM bundles have already been handed to which carrier (BundleTransport), so a
 * visit only uploads what that carrier does not have yet.
 *
 * <p>Upstream bundles stay until a server retention plan (or the operator) deletes them, so without this
 * ledger every visit would re-upload the whole queue. Different carriers are tracked separately because each one
 * reaches the server independently; uploading to all of them maximizes delivery odds.
 *
 * <p>The carrier id is the peer ID of the TLS key the carrier presented ({@code SecurityUtils.peerIdForTlsKey}), never
 * its advertised DNS-SD {@code transportId}: any device can advertise another carrier's {@code transportId}, and keying
 * by it would let a look-alike make the dropbox skip the real carrier. Implementations must be thread-safe and persistent across restarts ({@code store/JsonForwardLedger}).
 */
public interface ForwardLedger {
    /**
     * @param bundleId  encrypted bundle id of an UPSTREAM bundle
     * @param carrierId the carrier's peer ID
     * @return true if {@link #recordForwarded} was called for this pair
     */
    boolean wasForwardedTo(String bundleId, String carrierId);

    /**
     * Records that the carrier acknowledged the upload ({@code BundleUploadResponse} status SUCCESS).
     * Call only after the acknowledgement, never before, so failed uploads are retried.
     *
     * @param bundleId  encrypted bundle id of an UPSTREAM bundle
     * @param carrierId the carrier's peer ID
     * @param atMillis  wall-clock time of the acknowledgement
     */
    void recordForwarded(String bundleId, String carrierId, long atMillis);
}
