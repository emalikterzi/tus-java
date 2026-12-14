package com.emtdev.tus.store.azure;

import com.azure.core.exception.AzureException;
import com.azure.core.util.BinaryData;
import com.azure.core.util.Context;
import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.models.BlobDownloadContentResponse;
import com.azure.storage.blob.models.BlobErrorCode;
import com.azure.storage.blob.models.BlobHttpHeaders;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.BlobRange;
import com.azure.storage.blob.models.BlobRequestConditions;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.BlockBlobItem;
import com.azure.storage.blob.models.DeleteSnapshotsOptionType;
import com.azure.storage.blob.models.ListBlobsOptions;
import com.azure.storage.blob.options.BlobInputStreamOptions;
import com.azure.storage.blob.options.BlockBlobCommitBlockListOptions;
import com.azure.storage.blob.options.BlockBlobSimpleUploadOptions;
import com.azure.storage.blob.options.BlockBlobStageBlockFromUrlOptions;
import com.azure.storage.blob.options.BlockBlobStageBlockOptions;
import com.azure.storage.blob.sas.BlobSasPermission;
import com.azure.storage.blob.sas.BlobServiceSasSignatureValues;
import com.azure.storage.blob.specialized.BlockBlobClient;
import com.emtdev.tus.core.spi.ConcatenationSupport;
import com.emtdev.tus.core.spi.DeferredLengthSupport;
import com.emtdev.tus.core.spi.DownloadSupport;
import com.emtdev.tus.core.spi.ExpirationSupport;
import com.emtdev.tus.core.spi.TerminationSupport;
import com.emtdev.tus.core.spi.UploadInfoCodec;
import com.emtdev.tus.core.spi.UploadLookup;
import com.emtdev.tus.core.spi.UploadStore;
import com.emtdev.tus.core.spi.WriteSession;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadSpec;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.NoSuchFileException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Stores uploads in Azure Blob Storage as block blobs.
 * <p>
 * <b>Layout.</b> The finished file is the block blob {@code <prefix><id>}. State lives under
 * {@code <prefix>.tus/}: {@code <id>.info} (tus state plus the block list), {@code <id>.gone}
 * (terminated or expired, answers {@code 410}) and {@code <partial>.awaiting/<final>} (unfinished
 * finals waiting for a partial). Ids cannot contain {@code /}, so state blobs never collide with
 * data blobs. Override the {@code *Name} methods to change the layout.
 * <p>
 * <b>Writes.</b> Bytes are buffered in memory up to one block, and every full block is staged
 * ({@code Put Block}) at once, so memory is one block per active write. At commit the rest is
 * staged as a last, smaller block (Azure has no minimum block size), the block ids are recorded in
 * the state blob, and then, with {@link CommitMode#EVERY_WRITE} (default), the block list is
 * committed ({@code Put Block List}) so the bytes are part of the blob. The state is written
 * before the block list is committed: it is the authority on the offset, it only lists blocks
 * Azure acknowledged, and a crash before the block list commit leaves staged blocks that the next
 * commit includes. Blocks staged by an aborted write are never recorded and are discarded by Azure
 * with the next block list commit.
 * <p>
 * <b>Block limits.</b> A blob holds at most 50,000 committed blocks of up to 4000 MiB. Every commit
 * adds at least one block, so a small last block (below {@link Builder#mergeTailBelow}) is read
 * back and merged into the first block of the next write (with {@code EVERY_WRITE} only). For a
 * known length the block size grows as needed; for a deferred length it is chosen from
 * {@code maxUploadSize} when set.
 * <p>
 * <b>Uncommitted blocks</b> are discarded by Azure when a blob sees no block write for a week, and a
 * blob holds at most 100,000 of them. With {@link CommitMode#ON_COMPLETION} every block stays
 * uncommitted until the upload completes, so an upload paused for more than a week loses its data
 * (completing it then fails); keep expiration below a week in that mode.
 * <p>
 * <b>Requests.</b> Within one request the core reads the state ({@code find}) and then writes it
 * ({@code openWrite}, {@code commit}, {@code updateExpiration}) on the same thread while holding the
 * upload's lock. The store remembers, per thread, the state it last read or wrote and reuses it for
 * the next step of the same upload (see {@link Builder#stateReuseWindow}). With conditional writes
 * every overwrite of the state carries {@code If-Match} with the ETag it was read as, so a stale or
 * concurrent state is never written over a newer one.
 * <p>
 * <b>Concatenation</b> copies partials inside Azure ({@code Put Block From URL}, authorized with a
 * short-lived read SAS) when the container client has a shared key; otherwise, or if Azure refuses
 * the copy, it streams them through this server.
 * <p>
 * <b>Downloads</b> ({@link DownloadSupport}) are ranged reads of the finished blob.
 * <p>
 * Locking is the core's job; several instances need a distributed {@code UploadLocker}.
 */
public class AzureUploadStore implements UploadStore, DeferredLengthSupport, TerminationSupport,
        ConcatenationSupport, ExpirationSupport, DownloadSupport {

    /** Most committed blocks in one block blob. */
    public static final int MAX_BLOCKS = 50_000;
    /** Largest block Azure accepts. */
    public static final long MAX_BLOCK_SIZE = 4000L * 1024 * 1024;
    /** Largest block blob Azure stores: 50,000 blocks of 4000 MiB. */
    public static final long MAX_BLOB_SIZE = MAX_BLOCKS * MAX_BLOCK_SIZE;
    /** Largest block this store buffers: what fits in a Java array. */
    static final int MAX_BUFFER_SIZE = Integer.MAX_VALUE - 8;

    private static final System.Logger LOG = System.getLogger(AzureUploadStore.class.getName());
    private static final SecureRandom RANDOM = new SecureRandom();

    /** When staged blocks become part of the blob. */
    public enum CommitMode {
        /**
         * Commit the block list after every write (default). Committed blocks are kept for as long
         * as the blob exists, so paused uploads never lose data, and small last blocks are merged
         * into the next write. Costs one {@code Put Block List} per PATCH, and incomplete uploads
         * are visible as blobs under their final name.
         */
        EVERY_WRITE,
        /**
         * Commit the block list once, when the upload completes. One request less per PATCH, and
         * incomplete uploads stay invisible in listings, but Azure discards uncommitted blocks after
         * a week without writes, and every PATCH adds at least one block to the 50,000 a blob can hold.
         */
        ON_COMPLETION
    }

    private final BlobContainerClient container;
    private final String prefix;
    private final CommitMode commitMode;
    private final int blockSize;
    private final int maxBlockSize;
    private final long maxUploadSize;
    private final int mergeTailBelow;
    private final boolean conditionalWrites;
    private final AzureBlobCustomizer customizer;
    private final boolean serverSideCopy;
    private final Duration copySasValidity;
    private final long maxCopyBlockSize;
    private final int downloadBlockSize;
    private final long stateReuseNanos;
    /** State this thread read or wrote last; see {@link #current}. */
    private final ThreadLocal<Recent> recent = new ThreadLocal<>();
    /** state blob name -> what findExpired needs to know, valid while the blob's ETag is unchanged. */
    private final Map<String, Summary> summaries;

    protected AzureUploadStore(Builder builder) {
        this.container = builder.container;
        this.prefix = builder.prefix;
        this.commitMode = builder.commitMode;
        this.blockSize = builder.blockSize;
        this.maxBlockSize = builder.maxBlockSize;
        this.maxUploadSize = builder.maxUploadSize;
        this.mergeTailBelow = builder.mergeTailBelow;
        this.conditionalWrites = builder.conditionalWrites;
        this.customizer = builder.customizer;
        this.serverSideCopy = builder.serverSideCopy;
        this.copySasValidity = builder.copySasValidity;
        this.maxCopyBlockSize = builder.maxCopyBlockSize;
        this.downloadBlockSize = builder.downloadBlockSize;
        this.stateReuseNanos = builder.stateReuseWindow.toNanos();
        int cacheSize = builder.stateSummaryCacheSize;
        this.summaries = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Summary> eldest) {
                return size() > cacheSize;
            }
        });
    }

    /** A builder for a store in {@code container}, which must exist. */
    public static Builder builder(BlobContainerClient container) {
        return new Builder(container);
    }

    /** The container this store writes to. */
    public BlobContainerClient container() {
        return container;
    }

    // ------------------------------------------------------------ layout (override to customize)

    /** Name of the block blob holding an upload's bytes; the finished file once it is complete. */
    public String dataBlobName(String id) {
        return prefix + id;
    }

    protected String infoName(String id) {
        return prefix + ".tus/" + id + ".info";
    }

    protected String tombstoneName(String id) {
        return prefix + ".tus/" + id + ".gone";
    }

    /** Prefix of the markers of unfinished finals waiting for {@code partialId}. */
    protected String awaitingPrefix(String partialId) {
        return prefix + ".tus/" + partialId + ".awaiting/";
    }

    /** Prefix listed by {@link #findExpired}; must contain every {@link #infoName}. */
    protected String infoPrefix() {
        return prefix + ".tus/";
    }

    /**
     * Delimiter for listing {@link #infoPrefix}: with {@code "/"} (default) Azure folds the
     * {@code .awaiting/} markers into one entry per partial. Return {@code null} if
     * {@link #infoName} puts state blobs below further {@code /} levels.
     */
    protected String infoListingDelimiter() {
        return "/";
    }

    /** Whether a blob listed under {@link #infoPrefix} is a state blob. */
    protected boolean isInfoName(String name) {
        return name.endsWith(".info") && name.indexOf('/', infoPrefix().length()) < 0;
    }

    /**
     * Refuses ids that do not make safe blob names. Azure advises against names (and path segments)
     * ending in a dot, which some HTTP stacks strip, so {@code "a."} could reach the blob {@code "a"}.
     */
    protected void validateId(String id) throws IOException {
        if (id.isEmpty() || id.endsWith(".")) {
            throw new IOException("Upload id '" + id + "' is not a safe Azure blob name (it ends with a dot)");
        }
    }

    /** Most committed blocks per blob; {@link #MAX_BLOCKS}. Lower only for tests. */
    protected int maxBlocksPerBlob() {
        return MAX_BLOCKS;
    }

    /** Random token of a write session's block ids: 12 bytes, so every block id is 16 bytes. */
    protected byte[] newRunToken() {
        byte[] token = new byte[12];
        RANDOM.nextBytes(token);
        return token;
    }

    /**
     * Block size for the rest of an upload of which {@code blocksUsed} blocks holding
     * {@code bytesInBlocks} exist: the configured size, raised so what remains fits in the blocks
     * left (one kept free for the last, partial block). A deferred upload is sized for
     * {@code maxUploadSize} when set.
     *
     * @throws IOException if that would need blocks larger than {@code maxBlockSize}
     */
    protected int blockSize(UploadInfo upload, int blocksUsed, long bytesInBlocks) throws IOException {
        long expected = upload.length().orElse(maxUploadSize);
        long remaining = Math.max(0, expected - bytesInBlocks);
        int blocksLeft = Math.max(1, maxBlocksPerBlob() - blocksUsed - 1);
        long needed = remaining == 0 ? 0 : (remaining + blocksLeft - 1) / blocksLeft;
        if (needed > maxBlockSize) {
            throw new IOException("Upload " + upload.id() + " of " + expected + " bytes needs blocks of "
                    + needed + " bytes, above maxBlockSize " + maxBlockSize);
        }
        return (int) Math.max(blockSize, needed);
    }

    /**
     * Stages one block. Override to add a transactional MD5 or other options; {@code data} is only
     * valid during the call.
     */
    protected void stageBlock(BlockBlobClient blob, String blockId, ByteBuffer data) throws IOException {
        call(() -> blob.stageBlockWithResponse(new BlockBlobStageBlockOptions(blockId, BinaryData.fromByteBuffer(data)),
                null, Context.NONE));
    }

    /**
     * Adjusts the block list commits of incomplete uploads ({@link CommitMode#EVERY_WRITE}), which
     * make the bytes so far visible as the blob; e.g. set metadata marking it incomplete. The
     * finished blob's commit goes through the {@link AzureBlobCustomizer} instead.
     */
    protected void customizeIntermediateCommit(UploadInfo upload, BlockBlobCommitBlockListOptions options) {
    }

    /**
     * URL from which Azure may read {@code source} for {@code Put Block From URL}, or empty to
     * stream the bytes through this server. Default: the blob URL plus a read-only service SAS valid
     * for {@code copySasValidity}, which needs a container client with a shared key credential.
     * Override for user delegation SAS or other setups.
     */
    protected Optional<String> copySourceUrl(BlobClient source) {
        if (!serverSideCopy) {
            return Optional.empty();
        }
        try {
            String sas = source.generateSas(new BlobServiceSasSignatureValues(
                    OffsetDateTime.now(ZoneOffset.UTC).plus(copySasValidity), new BlobSasPermission().setReadPermission(true)));
            return Optional.of(source.getBlobUrl() + "?" + sas);
        } catch (RuntimeException e) {
            return Optional.empty(); // no shared key: the bytes go through this server instead
        }
    }

    /**
     * The state blob changed between this store reading it and writing it ({@code If-Match}
     * failed): another instance wrote the same upload at the same time, which a distributed
     * {@code UploadLocker} should have prevented. Nothing of this write was recorded; its staged
     * blocks stay uncommitted until Azure discards them.
     */
    public static final class StateConflictException extends IOException {
        private static final long serialVersionUID = 1L;

        StateConflictException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    // ------------------------------------------------------------ UploadStore

    @Override
    public UploadInfo create(UploadSpec spec) throws IOException {
        String id = spec.id();
        validateId(id);
        if (spec.length().isPresent()) {
            long length = spec.length().getAsLong();
            if (length > MAX_BLOB_SIZE) {
                throw new IOException("Upload " + id + " of " + length + " bytes exceeds the Azure maximum blob size of "
                        + MAX_BLOB_SIZE);
            }
            if (length > (long) maxBlockSize * (maxBlocksPerBlob() - 1)) {
                throw new IOException("Upload " + id + " of " + length + " bytes does not fit in "
                        + maxBlocksPerBlob() + " blocks of maxBlockSize " + maxBlockSize);
            }
        }
        if (exists(tombstoneName(id)) || (!conditionalWrites && exists(infoName(id)))) {
            throw new FileAlreadyExistsException(id);
        }
        UploadInfo info = new UploadInfo(id, 0, spec.length(), spec.metadata(), spec.kind(), spec.createdAt(),
                spec.expiresAt());
        if (info.isComplete()) {
            commitFinal(info, List.of()); // Upload-Length: 0
        }
        putState(info, info.isComplete() ? AzureState.ASSEMBLED : AzureState.EMPTY, null, true);
        return info;
    }

    @Override
    public UploadLookup find(String id) throws IOException {
        Optional<Stored> state = readState(id);
        if (state.isPresent()) {
            return new UploadLookup.Found(finishInterruptedCompletion(state.get()).upload());
        }
        return exists(tombstoneName(id)) ? new UploadLookup.Gone(id) : new UploadLookup.Missing(id);
    }

    @Override
    public WriteSession openWrite(UploadInfo upload) throws IOException {
        Stored stored = finishInterruptedCompletion(current(upload));
        UploadInfo current = stored.upload();
        if (current.offset() != upload.offset()) {
            throw new IOException("Upload " + upload.id() + " is at offset " + current.offset() + ", not " + upload.offset());
        }
        return new Session(stored);
    }

    // ------------------------------------------------------------ download

    /**
     * Opens bytes {@code [from, from + length)} of the finished blob. The stream reads ranges of
     * {@code downloadBlockSize} on demand and fails if the blob changes meanwhile.
     *
     * @throws IOException if the upload is not complete or the range lies outside it
     */
    @Override
    public InputStream openContent(UploadInfo upload, long from, long length) throws IOException {
        if (!upload.isComplete()) {
            throw new IOException("Upload " + upload.id() + " is not complete");
        }
        long size = upload.length().orElseThrow();
        if (from < 0 || length < 0 || from > size || length > size - from) {
            throw new IOException("Range " + from + "+" + length + " lies outside upload " + upload.id()
                    + " of " + size + " bytes");
        }
        if (length == 0) {
            return InputStream.nullInputStream();
        }
        String name = dataBlobName(upload.id());
        try {
            return container.getBlobClient(name).openInputStream(new BlobInputStreamOptions()
                    .setRange(new BlobRange(from, length)).setBlockSize(downloadBlockSize));
        } catch (BlobStorageException e) {
            if (e.getStatusCode() == 404) {
                throw new NoSuchFileException(name);
            }
            throw new IOException("Reading " + name + " failed: " + e.getMessage(), e);
        } catch (AzureException | UncheckedIOException e) {
            throw new IOException("Reading " + name + " failed: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------ creation-defer-length

    @Override
    public UploadInfo declareLength(UploadInfo upload, long length) throws IOException {
        Stored stored = current(upload);
        UploadInfo updated = stored.upload().withLength(length);
        // the state first: offset == length without "assembled" makes the next lookup finish the job
        Stored written = putState(updated, stored.state(), stored.etag(), false);
        if (updated.isComplete() && !stored.state().assembled()) {
            finishCompletion(written); // all bytes already arrived
        }
        return updated;
    }

    // ------------------------------------------------------------ termination

    @Override
    public void terminate(UploadInfo upload) throws IOException {
        String id = upload.id();
        putBytes(tombstoneName(id), new byte[0]); // first: the id must never be reused
        forget(id);
        Optional<Stored> stored = readState(id);
        UploadKind kind = stored.map(s -> s.upload().kind()).orElse(upload.kind());
        boolean uncommitted = stored.map(s -> !s.state().assembled() && !s.state().runs().isEmpty()).orElse(true);
        deleteDataBlob(id, uncommitted);
        for (String marker : list(awaitingPrefix(id))) { // finals waiting for this partial
            delete(marker);
        }
        if (kind instanceof UploadKind.Final fin) { // this final's markers under its partials
            deleteMarkersOf(id, fin);
        }
        delete(infoName(id));
        summaries.remove(infoName(id));
    }

    /**
     * Deletes the data blob with its snapshots. A blob that has only uncommitted blocks does not
     * exist for {@code Delete Blob}; committing an empty block list first discards those blocks at
     * once instead of after a week.
     */
    private void deleteDataBlob(String id, boolean mayHaveUncommittedBlocks) throws IOException {
        BlockBlobClient blob = blockBlob(dataBlobName(id));
        boolean deleted = call(() -> blob.deleteIfExistsWithResponse(DeleteSnapshotsOptionType.INCLUDE, null, null,
                Context.NONE).getValue());
        if (!deleted && mayHaveUncommittedBlocks) {
            try {
                call(() -> blob.commitBlockList(List.of(), true));
                call(() -> blob.deleteIfExists());
            } catch (IOException e) {
                LOG.log(System.Logger.Level.DEBUG, "Discarding uncommitted blocks of " + id + " failed", e);
            }
        }
    }

    // ------------------------------------------------------------ concatenation

    @Override
    public UploadInfo concatenate(UploadSpec finalUpload, List<UploadInfo> partials) throws IOException {
        validateId(finalUpload.id());
        if (exists(tombstoneName(finalUpload.id()))) {
            throw new FileAlreadyExistsException(finalUpload.id());
        }
        UploadInfo info = assembleFrom(new UploadInfo(finalUpload.id(), 0, finalUpload.length(), finalUpload.metadata(),
                finalUpload.kind(), finalUpload.createdAt(), finalUpload.expiresAt()), partials);
        putState(info, AzureState.ASSEMBLED, null, true);
        return info;
    }

    @Override
    public boolean supportsUnfinishedPartials() {
        return true;
    }

    @Override
    public UploadInfo createUnfinishedFinal(UploadSpec finalUpload) throws IOException {
        validateId(finalUpload.id());
        // markers first: a crash before the final exists leaves markers pointing at nothing, which
        // unfinishedFinalsOf skips; the other order could leave a final nobody finds
        for (String partialId : new LinkedHashSet<>(((UploadKind.Final) finalUpload.kind()).partialIds())) {
            putBytes(awaitingPrefix(partialId) + finalUpload.id(), new byte[0]);
        }
        return create(finalUpload);
    }

    @Override
    public List<UploadInfo> unfinishedFinalsOf(String partialId) throws IOException {
        List<UploadInfo> finals = new ArrayList<>();
        String markers = awaitingPrefix(partialId);
        for (String marker : list(markers)) {
            readState(marker.substring(markers.length()))
                    .map(Stored::upload)
                    .filter(info -> !info.isComplete())
                    .ifPresent(finals::add);
        }
        return finals;
    }

    @Override
    public UploadInfo assembleFinal(UploadInfo unfinishedFinal, List<UploadInfo> partials) throws IOException {
        Stored current = current(unfinishedFinal);
        UploadInfo assembled = assembleFrom(current.upload(), partials);
        putState(assembled, AzureState.ASSEMBLED, current.etag(), false);
        if (assembled.kind() instanceof UploadKind.Final fin) {
            deleteMarkersOf(assembled.id(), fin); // nothing waits any more
        }
        return assembled;
    }

    private void deleteMarkersOf(String finalId, UploadKind.Final fin) throws IOException {
        for (String partialId : new LinkedHashSet<>(fin.partialIds())) {
            delete(awaitingPrefix(partialId) + finalId);
        }
    }

    /** Writes the final blob from partials, in order; returns the info with offset = length = sum. */
    private UploadInfo assembleFrom(UploadInfo target, List<UploadInfo> partials) throws IOException {
        long total = 0;
        for (UploadInfo partial : partials) {
            total += partial.length().orElseThrow();
        }
        UploadInfo complete = new UploadInfo(target.id(), total, OptionalLong.of(total), target.metadata(),
                target.kind(), target.createdAt(), target.expiresAt());
        if (total == 0) {
            commitFinal(complete, List.of());
            return complete;
        }
        Optional<List<String>> copied = copyServerSide(complete, partials);
        commitFinal(complete, copied.isPresent() ? copied.get() : streamThroughServer(complete, partials));
        return complete;
    }

    /**
     * Stages every partial (in ranges of at most {@code maxCopyBlockSize}) into the final blob with
     * {@code Put Block From URL}; empty if a partial has no {@link #copySourceUrl}, the blocks would
     * not fit, or Azure refuses the copy.
     */
    private Optional<List<String>> copyServerSide(UploadInfo info, List<UploadInfo> partials) throws IOException {
        if (!serverSideCopy) {
            return Optional.empty();
        }
        long blocks = 0;
        List<String> sources = new ArrayList<>(partials.size());
        for (UploadInfo partial : partials) {
            long length = partial.length().orElseThrow();
            blocks += (length + maxCopyBlockSize - 1) / maxCopyBlockSize;
            Optional<String> url = length == 0 ? Optional.of("") : copySourceUrl(container.getBlobClient(dataBlobName(partial.id())));
            if (url.isEmpty()) {
                return Optional.empty();
            }
            sources.add(url.get());
        }
        if (blocks > maxBlocksPerBlob()) {
            return Optional.empty();
        }
        BlockBlobClient target = blockBlob(dataBlobName(info.id()));
        byte[] token = newRunToken();
        List<String> ids = new ArrayList<>();
        try {
            for (int i = 0; i < partials.size(); i++) {
                long length = partials.get(i).length().orElseThrow();
                for (long from = 0; from < length; from += maxCopyBlockSize) {
                    String id = blockId(token, ids.size());
                    BlobRange range = new BlobRange(from, Math.min(maxCopyBlockSize, length - from));
                    String source = sources.get(i);
                    target.stageBlockFromUrlWithResponse(new BlockBlobStageBlockFromUrlOptions(id, source)
                            .setSourceRange(range), null, Context.NONE);
                    ids.add(id);
                }
            }
        } catch (BlobStorageException e) {
            LOG.log(System.Logger.Level.INFO, "Server-side copy for " + info.id() + " refused ("
                    + e.getErrorCode() + "); streaming the partials instead");
            return Optional.empty();
        } catch (AzureException | UncheckedIOException e) {
            throw new IOException("Copying partials into " + info.id() + " failed: " + e.getMessage(), e);
        }
        return Optional.of(ids);
    }

    private List<String> streamThroughServer(UploadInfo info, List<UploadInfo> partials) throws IOException {
        BlockWriter writer = new BlockWriter(this, blockBlob(dataBlobName(info.id())), info.id(),
                blockSize(info, 0, 0), maxBlocksPerBlob());
        byte[] chunk = new byte[64 * 1024];
        for (UploadInfo partial : partials) {
            long length = partial.length().orElseThrow();
            if (length == 0) {
                continue;
            }
            try (InputStream in = openContent(partial, 0, length)) {
                long copied = 0;
                while (copied < length) {
                    int n = in.read(chunk, 0, (int) Math.min(chunk.length, length - copied));
                    if (n < 0) {
                        throw new IOException("Partial upload " + partial.id() + " is shorter than its length");
                    }
                    writer.write(chunk, 0, n);
                    copied += n;
                }
            }
        }
        writer.flush();
        return writer.ids();
    }

    // ------------------------------------------------------------ expiration

    @Override
    public UploadInfo updateExpiration(UploadInfo upload, Optional<Instant> expiresAt) throws IOException {
        Stored stored = current(upload);
        UploadInfo updated = stored.upload().withExpiresAt(expiresAt);
        putState(updated, stored.state(), stored.etag(), false);
        return updated;
    }

    /**
     * Lists the state blobs under {@link #infoPrefix} page by page and stops at {@code limit}. A
     * state blob is read only if its ETag differs from the one this store last saw for it, so
     * complete uploads, and incomplete ones whose expiry is still ahead, cost no request once known
     * (see {@link Builder#stateSummaryCacheSize}).
     */
    @Override
    public List<UploadInfo> findExpired(Instant now, int limit) throws IOException {
        List<UploadInfo> expired = new ArrayList<>();
        if (limit <= 0) {
            return expired;
        }
        try {
            ListBlobsOptions options = new ListBlobsOptions().setPrefix(infoPrefix());
            Iterable<BlobItem> items = infoListingDelimiter() == null
                    ? container.listBlobs(options, null)
                    : container.listBlobsByHierarchy(infoListingDelimiter(), options, null);
            for (BlobItem item : items) {
                if (Boolean.TRUE.equals(item.isPrefix()) || !isInfoName(item.getName())) {
                    continue;
                }
                Summary known = summaries.get(item.getName());
                if (known != null && known.etag().equals(normalize(item.getProperties().getETag())) && !known.expiredAt(now)) {
                    continue; // unchanged since we last saw it, and not expired
                }
                Optional<Downloaded> bytes = download(item.getName(), null);
                if (bytes.isEmpty()) {
                    continue; // removed meanwhile
                }
                UploadInfo info = UploadInfoCodec.decode(bytes.get().bytes()).upload();
                Summary summary = Summary.of(info, bytes.get().etag());
                remember(item.getName(), summary);
                if (summary.expiredAt(now)) {
                    expired.add(info);
                    if (expired.size() >= limit) {
                        break;
                    }
                }
            }
        } catch (AzureException | UncheckedIOException e) {
            throw new IOException("Listing " + infoPrefix() + " failed: " + e.getMessage(), e);
        }
        return expired;
    }

    @Override
    public void expire(UploadInfo upload) throws IOException {
        terminate(upload);
    }

    // ------------------------------------------------------------ writing

    private final class Session implements WriteSession {

        private final Stored stored;
        private final UploadInfo upload;
        private final AzureState state;
        private BlockWriter writer;
        /** The first block of this session replaces the list's last block, whose bytes it starts with. */
        private boolean mergedTail;
        private long tailBytes;
        private long written;
        private boolean finished;

        Session(Stored stored) {
            this.stored = stored;
            this.upload = stored.upload();
            this.state = stored.state();
        }

        @Override
        public void write(ByteBuffer data) throws IOException {
            if (finished) {
                throw new IOException("Write session already finished");
            }
            if (!data.hasRemaining()) {
                return;
            }
            if (writer == null) {
                start();
            }
            written += data.remaining();
            writer.write(data);
        }

        /** Sizes the blocks and, if the last block is small, reads it back to merge it. */
        private void start() throws IOException {
            int used = state.blockCount();
            long inBlocks = upload.offset();
            byte[] tail = null;
            if (shouldMergeTail(upload, state)) {
                tail = readCommittedTail(upload, state.tailSize()).orElse(null);
            }
            if (tail != null) {
                used--;
                inBlocks -= tail.length;
            }
            writer = new BlockWriter(AzureUploadStore.this, blockBlob(dataBlobName(upload.id())), upload.id(),
                    blockSize(upload, used, inBlocks), maxBlocksPerBlob() - used);
            if (tail != null) {
                mergedTail = true;
                tailBytes = tail.length;
                writer.write(tail, 0, tail.length); // already counted in the offset
            }
        }

        @Override
        public long commit() throws IOException {
            if (finished) {
                throw new IOException("Write session already finished");
            }
            finished = true;
            if (written == 0 || state.assembled()) {
                return upload.offset();
            }
            // what Azure acknowledged, not what was handed in: after a failed write (or a failed
            // last block) the commit keeps exactly the blocks that made it (WriteSession contract)
            IOException flushFailure = null;
            try {
                writer.flush();
            } catch (IOException e) {
                flushFailure = e;
            }
            if (writer.stagedBlocks() == 0) {
                if (flushFailure != null) {
                    throw flushFailure;
                }
                return upload.offset();
            }
            long offset = upload.offset() - (mergedTail ? tailBytes : 0) + writer.stagedBytes();
            UploadInfo updated = upload.withOffset(offset);
            AzureState next = state.append(writer.run(), writer.lastBlockSize(), mergedTail);
            Stored recorded = putState(updated, next, stored.etag(), false);
            if (updated.isComplete()) {
                finishCompletion(recorded);
            } else if (commitMode == CommitMode.EVERY_WRITE) {
                commitIntermediate(recorded);
            }
            if (flushFailure != null) {
                LOG.log(System.Logger.Level.DEBUG, "Upload " + upload.id() + " kept " + offset
                        + " bytes; staging the rest failed", flushFailure);
            }
            return offset;
        }

        @Override
        public void abort() {
            finished = true;
            writer = null; // staged blocks stay unrecorded; Azure discards them
        }

        @Override
        public void close() {
            abort();
        }
    }

    private boolean shouldMergeTail(UploadInfo upload, AzureState state) {
        return commitMode == CommitMode.EVERY_WRITE && !state.assembled() && !state.runs().isEmpty()
                && state.tailSize() > 0 && state.tailSize() < Math.min(mergeTailBelow, blockSize);
    }

    /**
     * The last {@code size} bytes of the committed blob, if it holds exactly the upload's offset (a
     * crash between writing the state and committing the block list leaves it shorter; then the
     * tail is not merged).
     */
    private Optional<byte[]> readCommittedTail(UploadInfo upload, long size) {
        try {
            Optional<Downloaded> tail = download(dataBlobName(upload.id()), new BlobRange(upload.offset() - size, size));
            if (tail.isEmpty() || tail.get().bytes().length != size
                    || totalLength(tail.get().contentRange()) != upload.offset()) {
                return Optional.empty();
            }
            return Optional.of(tail.get().bytes());
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "Reading the tail of " + upload.id() + " failed; not merging it", e);
            return Optional.empty();
        }
    }

    private static long totalLength(String contentRange) {
        if (contentRange == null) {
            return -1;
        }
        int slash = contentRange.lastIndexOf('/');
        try {
            return slash < 0 ? -1 : Long.parseLong(contentRange.substring(slash + 1).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Commits the recorded block list of an incomplete upload. A failure does not fail the write:
     * the blocks are staged and recorded, and the next commit includes them.
     */
    private void commitIntermediate(Stored recorded) {
        BlockBlobCommitBlockListOptions options = new BlockBlobCommitBlockListOptions(recorded.state().blockIds());
        customizeIntermediateCommit(recorded.upload(), options);
        try {
            call(() -> blockBlob(dataBlobName(recorded.upload().id())).commitBlockListWithResponse(options, null, Context.NONE));
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Committing the block list of " + recorded.upload().id()
                    + " failed; the next write retries", e);
        }
    }

    /**
     * Commits the final block list with the customizer, then records the upload as assembled. A
     * lookup without the lock (HEAD) may finish the same upload at the same time; repeating the
     * commit is harmless, and losing the state write to it is fine.
     */
    private Stored finishCompletion(Stored recorded) throws IOException {
        commitFinal(recorded.upload(), recorded.state().blockIds());
        try {
            return putState(recorded.upload(), AzureState.ASSEMBLED, recorded.etag(), false);
        } catch (StateConflictException e) {
            Optional<Stored> fresh = readState(recorded.upload().id());
            if (fresh.isPresent() && fresh.get().state().assembled() && fresh.get().upload().isComplete()) {
                return fresh.get();
            }
            throw e;
        }
    }

    /** Commits the finished blob of {@code upload} from {@code blockIds}, through the customizer. */
    private void commitFinal(UploadInfo upload, List<String> blockIds) throws IOException {
        BlockBlobCommitBlockListOptions options = new BlockBlobCommitBlockListOptions(blockIds);
        customizer.commitBlockList(upload, options);
        BlockBlobClient blob = blockBlob(dataBlobName(upload.id()));
        try {
            blob.commitBlockListWithResponse(options, null, Context.NONE);
        } catch (BlobStorageException e) {
            if (BlobErrorCode.INVALID_BLOCK_LIST.equals(e.getErrorCode())) {
                throw new IOException("Blocks of upload " + upload.id() + " are missing; Azure discards uncommitted"
                        + " blocks of a blob after a week without writes", e);
            }
            throw new IOException("Committing upload " + upload.id() + " failed: " + e.getMessage(), e);
        } catch (AzureException | UncheckedIOException e) {
            throw new IOException("Committing upload " + upload.id() + " failed: " + e.getMessage(), e);
        }
    }

    /**
     * A state with every byte (offset = length) that is not assembled: a crash, or a failure, hit
     * between recording the last write and committing the finished blob. Commit it now; repeating
     * the commit is harmless.
     */
    private Stored finishInterruptedCompletion(Stored stored) throws IOException {
        if (stored.state().assembled() || !stored.upload().isComplete()) {
            return stored;
        }
        return finishCompletion(stored);
    }

    /** Block id {@code i} of a run: {@code base64(token + i)}, 16 bytes, so all ids have one length. */
    static String blockId(byte[] token, int index) {
        byte[] raw = new byte[token.length + 4];
        System.arraycopy(token, 0, raw, 0, token.length);
        raw[token.length] = (byte) (index >>> 24);
        raw[token.length + 1] = (byte) (index >>> 16);
        raw[token.length + 2] = (byte) (index >>> 8);
        raw[token.length + 3] = (byte) index;
        return Base64.getEncoder().encodeToString(raw);
    }

    // ------------------------------------------------------------ state

    /** State as stored, with the (raw) ETag of the {@code .info} blob it was read from or written as. */
    private record Stored(UploadInfo upload, AzureState state, String etag) {
    }

    private record Recent(Stored stored, long at) {
    }

    private record Downloaded(byte[] bytes, String etag, String contentRange) {
    }

    /** What {@link #findExpired} needs to decide without reading the state again. */
    private record Summary(String etag, boolean complete, Optional<Instant> expiresAt) {

        static Summary of(UploadInfo info, String etag) {
            return new Summary(normalize(etag), info.isComplete(), info.expiresAt());
        }

        boolean expiredAt(Instant now) {
            return !complete && expiresAt.filter(e -> !e.isAfter(now)).isPresent();
        }
    }

    /** ETags come quoted in headers and unquoted in listings. */
    private static String normalize(String etag) {
        if (etag == null) {
            return "";
        }
        return etag.length() >= 2 && etag.startsWith("\"") && etag.endsWith("\"") ? etag.substring(1, etag.length() - 1) : etag;
    }

    /**
     * The state of {@code upload}: what this thread last read or wrote for it if that still
     * describes exactly {@code upload} and is recent (the core's find, openWrite, commit,
     * updateExpiration sequence under the upload's lock), otherwise a fresh read.
     */
    private Stored current(UploadInfo upload) throws IOException {
        Recent last = recent.get();
        if (last != null && last.stored().upload().equals(upload) && System.nanoTime() - last.at() <= stateReuseNanos) {
            return last.stored();
        }
        return requireState(upload.id());
    }

    private void remember(Stored stored) {
        if (stateReuseNanos > 0 && stored.etag() != null) {
            recent.set(new Recent(stored, System.nanoTime()));
        } else {
            recent.remove();
        }
        if (stored.etag() != null) {
            remember(infoName(stored.upload().id()), Summary.of(stored.upload(), stored.etag()));
        }
    }

    private void remember(String infoName, Summary summary) {
        if (!summary.etag().isEmpty()) {
            summaries.put(infoName, summary);
        }
    }

    private void forget(String id) {
        Recent last = recent.get();
        if (last != null && last.stored().upload().id().equals(id)) {
            recent.remove();
        }
    }

    private Stored requireState(String id) throws IOException {
        return readState(id).orElseThrow(() -> new NoSuchFileException(id));
    }

    private Optional<Stored> readState(String id) throws IOException {
        Optional<Downloaded> bytes = download(infoName(id), null);
        if (bytes.isEmpty()) {
            forget(id);
            return Optional.empty();
        }
        UploadInfoCodec.Decoded decoded = UploadInfoCodec.decode(bytes.get().bytes());
        Stored stored = new Stored(decoded.upload(), AzureState.fromExtra(decoded.extra()), bytes.get().etag());
        remember(stored);
        return Optional.of(stored);
    }

    /**
     * Writes the state blob.
     *
     * @param ifMatch    ETag of the state being replaced; with conditional writes the write fails with
     *                   {@link StateConflictException} if the blob changed since. {@code null}: unconditional
     * @param createOnly the blob must not exist yet ({@code If-None-Match: *} with conditional writes)
     */
    private Stored putState(UploadInfo info, AzureState state, String ifMatch, boolean createOnly) throws IOException {
        byte[] bytes = UploadInfoCodec.encode(info, state.toExtra());
        BlockBlobSimpleUploadOptions options = new BlockBlobSimpleUploadOptions(BinaryData.fromBytes(bytes))
                .setHeaders(new BlobHttpHeaders().setContentType("text/plain; charset=utf-8"));
        boolean conditional = false;
        if (conditionalWrites && createOnly) {
            options.setRequestConditions(new BlobRequestConditions().setIfNoneMatch("*")); // atomic claim of the id
        } else if (conditionalWrites && ifMatch != null) {
            options.setRequestConditions(new BlobRequestConditions().setIfMatch(ifMatch)); // compare-and-swap
            conditional = true;
        }
        BlockBlobItem item;
        try {
            item = blockBlob(infoName(info.id())).uploadWithResponse(options, null, Context.NONE).getValue();
        } catch (BlobStorageException e) {
            forget(info.id());
            boolean failed = e.getStatusCode() == 412 || e.getStatusCode() == 409;
            if (createOnly && failed) {
                throw new FileAlreadyExistsException(info.id());
            }
            if (conditional && failed) {
                throw new StateConflictException("State of upload " + info.id() + " was changed by someone else"
                        + " since it was read (If-Match failed); is the UploadLocker shared by all instances?", e);
            }
            throw new IOException("Writing state of " + info.id() + " failed: " + e.getMessage(), e);
        } catch (AzureException | UncheckedIOException e) {
            forget(info.id());
            throw new IOException("Writing state of " + info.id() + " failed: " + e.getMessage(), e);
        }
        Stored stored = new Stored(info, state, item.getETag());
        remember(stored);
        return stored;
    }

    // ------------------------------------------------------------ Azure primitives

    BlockBlobClient blockBlob(String name) {
        return container.getBlobClient(name).getBlockBlobClient();
    }

    private Optional<Downloaded> download(String name, BlobRange range) throws IOException {
        try {
            BlobDownloadContentResponse response = container.getBlobClient(name)
                    .downloadContentWithResponse(null, null, range, false, null, Context.NONE);
            return Optional.of(new Downloaded(response.getValue().toBytes(), response.getDeserializedHeaders().getETag(),
                    response.getDeserializedHeaders().getContentRange()));
        } catch (BlobStorageException e) {
            if (e.getStatusCode() == 404 || e.getStatusCode() == 416) {
                return Optional.empty();
            }
            throw new IOException("Reading " + name + " failed: " + e.getMessage(), e);
        } catch (AzureException | UncheckedIOException e) {
            throw new IOException("Reading " + name + " failed: " + e.getMessage(), e);
        }
    }

    private void putBytes(String name, byte[] bytes) throws IOException {
        call(() -> blockBlob(name).upload(BinaryData.fromBytes(bytes), true));
    }

    private boolean exists(String name) throws IOException {
        return call(() -> container.getBlobClient(name).exists());
    }

    private List<String> list(String namePrefix) throws IOException {
        return call(() -> {
            List<String> names = new ArrayList<>();
            for (BlobItem item : container.listBlobs(new ListBlobsOptions().setPrefix(namePrefix), null)) {
                names.add(item.getName());
            }
            return names;
        });
    }

    private void delete(String name) throws IOException {
        call(() -> container.getBlobClient(name).deleteIfExists());
    }

    /** Runs an Azure call, turning SDK failures into {@link IOException}s for the core. */
    <T> T call(AzureCall<T> call) throws IOException {
        try {
            return call.run();
        } catch (AzureException | UncheckedIOException e) {
            throw new IOException("Azure request failed: " + e.getMessage(), e);
        }
    }

    @FunctionalInterface
    interface AzureCall<T> {
        T run();
    }

    // ------------------------------------------------------------ builder

    /** Configuration of an {@link AzureUploadStore}; every setting has a default. */
    public static class Builder {

        private final BlobContainerClient container;
        private String prefix = "";
        private CommitMode commitMode = CommitMode.EVERY_WRITE;
        private int blockSize = 8 * 1024 * 1024;
        private int maxBlockSize = 1024 * 1024 * 1024;
        private long maxUploadSize;
        private int mergeTailBelow = 1024 * 1024;
        private boolean conditionalWrites = true;
        private AzureBlobCustomizer customizer = AzureBlobCustomizer.none();
        private boolean serverSideCopy = true;
        private Duration copySasValidity = Duration.ofHours(1);
        private long maxCopyBlockSize = 100L * 1024 * 1024;
        private int downloadBlockSize = 4 * 1024 * 1024;
        private Duration stateReuseWindow = Duration.ofSeconds(10);
        private int stateSummaryCacheSize = 10_000;

        protected Builder(BlobContainerClient container) {
            this.container = Objects.requireNonNull(container, "container");
        }

        /** Name prefix for every blob, e.g. {@code "uploads/"}. */
        public Builder prefix(String prefix) {
            this.prefix = Objects.requireNonNull(prefix, "prefix");
            return this;
        }

        /** When staged blocks are committed; default {@link CommitMode#EVERY_WRITE}. */
        public Builder commitMode(CommitMode commitMode) {
            this.commitMode = Objects.requireNonNull(commitMode, "commitMode");
            return this;
        }

        /**
         * Bytes buffered in memory per active write before a block is staged (default 8 MiB). Larger
         * blocks mean fewer requests and more memory per upload; Azure has no minimum.
         */
        public Builder blockSize(int blockSize) {
            if (blockSize < 1 || blockSize > MAX_BUFFER_SIZE) {
                throw new IllegalArgumentException("blockSize must be between 1 and " + MAX_BUFFER_SIZE);
            }
            this.blockSize = blockSize;
            return this;
        }

        /**
         * Largest block buffered in memory for one write (default 1 GiB, enough for about 48 TiB in
         * 50,000 blocks). Uploads that would need larger blocks are refused at creation (known
         * length) or fail when written (deferred length). At most 4000 MiB (Azure) and what fits in
         * a Java array.
         */
        public Builder maxBlockSize(int maxBlockSize) {
            if (maxBlockSize < 1 || maxBlockSize > MAX_BUFFER_SIZE) {
                throw new IllegalArgumentException("maxBlockSize must be between 1 and " + MAX_BUFFER_SIZE);
            }
            this.maxBlockSize = maxBlockSize;
            return this;
        }

        /**
         * Largest upload expected, typically your {@code Tus-Max-Size}. Only used to size the blocks
         * of uploads whose length is deferred, so they fit in 50,000 blocks; uploads with a known
         * length are sized from it. Without it, a deferred upload is limited to about
         * {@code blockSize x 50,000} bytes.
         */
        public Builder maxUploadSize(long maxUploadSize) {
            if (maxUploadSize < 0 || maxUploadSize > MAX_BLOB_SIZE) {
                throw new IllegalArgumentException("maxUploadSize must be between 0 and " + MAX_BLOB_SIZE + " (Azure maximum)");
            }
            this.maxUploadSize = maxUploadSize;
            return this;
        }

        /**
         * With {@link CommitMode#EVERY_WRITE}, a last block smaller than this (default 1 MiB) is read
         * back and merged into the first block of the next write, so the block count follows the
         * upload's size rather than its number of PATCH requests: one ranged read and up to this
         * many bytes uploaded again per PATCH. 0 never merges.
         */
        public Builder mergeTailBelow(int bytes) {
            if (bytes < 0) {
                throw new IllegalArgumentException("mergeTailBelow must not be negative");
            }
            this.mergeTailBelow = bytes;
            return this;
        }

        /**
         * Conditional writes of the state blob (default on): {@code If-None-Match: *} claims ids
         * atomically, and {@code If-Match} with the ETag the state was read as makes every overwrite
         * a compare-and-swap, so two instances writing the same upload (a broken distributed lock)
         * fail with {@link StateConflictException} instead of overwriting each other's block lists.
         */
        public Builder conditionalWrites(boolean conditionalWrites) {
            this.conditionalWrites = conditionalWrites;
            return this;
        }

        /** Adjusts the commit of the finished blob, e.g. {@link AzureBlobCustomizer#fromTusMetadata()}. */
        public Builder blobCustomizer(AzureBlobCustomizer customizer) {
            this.customizer = Objects.requireNonNull(customizer, "customizer");
            return this;
        }

        /**
         * Whether concatenation copies partials inside Azure ({@code Put Block From URL}; default
         * on). Needs a source URL Azure can read, see {@link AzureUploadStore#copySourceUrl}; off,
         * partials are streamed through this server.
         */
        public Builder serverSideCopy(boolean serverSideCopy) {
            this.serverSideCopy = serverSideCopy;
            return this;
        }

        /** Validity of the read SAS for server-side copies (default 1 hour). */
        public Builder copySasValidity(Duration validity) {
            Objects.requireNonNull(validity, "validity");
            if (validity.isNegative() || validity.isZero()) {
                throw new IllegalArgumentException("copySasValidity must be positive");
            }
            this.copySasValidity = validity;
            return this;
        }

        /**
         * Largest range copied with one {@code Put Block From URL} (default 100 MiB, at most 4000 MiB).
         * Larger ranges mean fewer requests but longer server-side calls.
         */
        public Builder maxCopyBlockSize(long bytes) {
            if (bytes < 1 || bytes > MAX_BLOCK_SIZE) {
                throw new IllegalArgumentException("maxCopyBlockSize must be between 1 and " + MAX_BLOCK_SIZE);
            }
            this.maxCopyBlockSize = bytes;
            return this;
        }

        /** Bytes fetched per ranged read when downloading (default 4 MiB). */
        public Builder downloadBlockSize(int bytes) {
            if (bytes < 1) {
                throw new IllegalArgumentException("downloadBlockSize must be positive");
            }
            this.downloadBlockSize = bytes;
            return this;
        }

        /**
         * How long the state this thread just read or wrote may stand in for reading the
         * {@code .info} blob again in the next step of the same request (default 10 seconds). It is
         * reused only for exactly the upload the core passes in, which the core verified under the
         * upload's lock. Saves one read in {@code openWrite} and one in {@code updateExpiration} per
         * PATCH. {@link Duration#ZERO} disables it.
         */
        public Builder stateReuseWindow(Duration window) {
            Objects.requireNonNull(window, "window");
            if (window.isNegative()) {
                throw new IllegalArgumentException("stateReuseWindow must not be negative");
            }
            this.stateReuseWindow = window;
            return this;
        }

        /**
         * State blobs whose expiry the store remembers by ETag (default 10,000, about 1 MB), so the
         * expiration sweep does not read state blobs that did not change since it, or this
         * instance, last saw them. 0 disables it: every sweep reads every state blob.
         */
        public Builder stateSummaryCacheSize(int entries) {
            if (entries < 0) {
                throw new IllegalArgumentException("stateSummaryCacheSize must not be negative");
            }
            this.stateSummaryCacheSize = entries;
            return this;
        }

        /** @throws IllegalStateException if {@code blockSize} exceeds {@code maxBlockSize} */
        public AzureUploadStore build() {
            if (blockSize > maxBlockSize) {
                throw new IllegalStateException("blockSize " + blockSize + " exceeds maxBlockSize " + maxBlockSize);
            }
            return new AzureUploadStore(this);
        }
    }
}
