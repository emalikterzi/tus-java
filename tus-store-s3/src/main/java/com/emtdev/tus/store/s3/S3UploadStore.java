package com.emtdev.tus.store.s3;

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
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.NoSuchUploadException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.UploadPartCopyRequest;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.NoSuchFileException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Stores uploads in Amazon S3, or an S3-compatible service, through multipart uploads.
 * <p>
 * <b>Layout.</b> The finished file is {@code <prefix><id>}. State lives under {@code <prefix>.tus/}:
 * {@code <id>.info} (tus state plus multipart bookkeeping), {@code <id>.part.<n>} (the tail: bytes
 * not yet forming a full part), {@code <id>.gone} (terminated or expired, answers {@code 410}) and
 * {@code <partial>.awaiting/<final>} (unfinished finals waiting for a partial). Ids cannot contain
 * {@code /}, so state keys never collide with data keys. Override the {@code *Key} methods to change
 * the layout.
 * <p>
 * <b>Writes.</b> Bytes are buffered in memory up to one part and every full part is uploaded at
 * once, so memory is one part per active write. What is left at commit becomes the tail object and is
 * prepended to the next write. Parts are recorded only at commit, so an aborted write (checksum
 * mismatch) leaves the offset untouched. When the upload completes, the remaining bytes become the
 * last part; an upload that never fills a part is stored with a single PUT and no multipart upload.
 * <p>
 * <b>Requests.</b> Within one request the core reads the state ({@code find}) and then writes it
 * ({@code openWrite}, {@code commit}, {@code updateExpiration}) on the same thread while holding the
 * upload's lock. The store remembers, per thread, the state it last read or wrote and reuses it for
 * the next step of the same upload instead of reading the {@code .info} object again, as long as it
 * still describes the upload the core passes in (see {@link Builder#stateReuseWindow}). With
 * conditional writes every overwrite of the state carries {@code If-Match} with the ETag it was read
 * as, so a stale or concurrent state is never written over a newer one.
 * <p>
 * <b>Part size.</b> S3 accepts at most 10,000 parts of at least 5 MiB (except the last). For a known
 * length the part size grows as needed; for a deferred length it is chosen from {@code maxUploadSize}
 * when set, otherwise the configured part size caps the upload at about 10,000 parts.
 * <p>
 * <b>Concatenation</b> copies partials inside S3 ({@code UploadPartCopy}) when every partial but the
 * last is at least 5 MiB, and otherwise streams them through this server.
 * <p>
 * <b>Downloads</b> ({@link DownloadSupport}) are ranged {@code GetObject} requests on the finished file.
 * <p>
 * Locking is the core's job; several instances need a distributed {@code UploadLocker}. Add a bucket
 * lifecycle rule that aborts incomplete multipart uploads after a few days, to collect parts orphaned
 * by crashes.
 */
public class S3UploadStore implements UploadStore, DeferredLengthSupport, TerminationSupport,
        ConcatenationSupport, ExpirationSupport, DownloadSupport {

    /** Smallest part S3 accepts (except for the last part). */
    public static final int MIN_PART_SIZE = 5 * 1024 * 1024;
    /** Most parts in one multipart upload. */
    public static final int MAX_PARTS = 10_000;
    /** Largest object S3 stores. */
    public static final long MAX_OBJECT_SIZE = 5L * 1024 * 1024 * 1024 * 1024;
    private static final long MAX_COPY_PART_SIZE = 5L * 1024 * 1024 * 1024;

    private final S3Client client;
    private final String bucket;
    private final String prefix;
    private final int partSize;
    private final long maxUploadSize;
    private final int maxPartSize;
    private final boolean conditionalWrites;
    private final S3ObjectCustomizer customizer;
    private final long stateReuseNanos;
    /** State this thread read or wrote last; see {@link #current}. */
    private final ThreadLocal<Recent> recent = new ThreadLocal<>();
    /** infoKey -> what findExpired needs to know, valid while the object's ETag is unchanged. */
    private final Map<String, Summary> summaries;

    protected S3UploadStore(Builder builder) {
        this.client = builder.client;
        this.bucket = builder.bucket;
        this.prefix = builder.prefix;
        this.partSize = builder.partSize;
        this.maxUploadSize = builder.maxUploadSize;
        this.maxPartSize = builder.maxPartSize;
        this.conditionalWrites = builder.conditionalWrites;
        this.customizer = builder.customizer;
        this.stateReuseNanos = builder.stateReuseWindow.toNanos();
        int cacheSize = builder.stateSummaryCacheSize;
        this.summaries = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Summary> eldest) {
                return size() > cacheSize;
            }
        });
    }

    public static Builder builder(S3Client client, String bucket) {
        return new Builder(client, bucket);
    }

    // ------------------------------------------------------------ layout (override to customize)

    /** Key of the finished file; exists once the upload is complete. */
    public String objectKey(String id) {
        return prefix + id;
    }

    protected String infoKey(String id) {
        return prefix + ".tus/" + id + ".info";
    }

    /** Key of a tail object; must be {@link #tailPrefix} followed by the sequence number. */
    protected String tailKey(String id, long sequence) {
        return tailPrefix(id) + sequence;
    }

    /** Prefix of every tail object of an upload, listed to delete stale tails. */
    protected String tailPrefix(String id) {
        return prefix + ".tus/" + id + ".part.";
    }

    protected String tombstoneKey(String id) {
        return prefix + ".tus/" + id + ".gone";
    }

    /** Prefix of the markers of unfinished finals waiting for {@code partialId}. */
    protected String awaitingPrefix(String partialId) {
        return prefix + ".tus/" + partialId + ".awaiting/";
    }

    /** Prefix listed by {@link #findExpired}; must contain every {@link #infoKey}. */
    protected String infoPrefix() {
        return prefix + ".tus/";
    }

    /**
     * Delimiter for listing {@link #infoPrefix}: with {@code "/"} (default) S3 folds the
     * {@code .awaiting/} markers into one entry per partial instead of listing each. Return
     * {@code null} if {@link #infoKey} puts state objects below further {@code /} levels.
     */
    protected String infoListingDelimiter() {
        return "/";
    }

    /** Whether a key listed under {@link #infoPrefix} is a state object. */
    protected boolean isInfoKey(String key) {
        return key.endsWith(".info") && key.indexOf('/', infoPrefix().length()) < 0;
    }

    /**
     * Part size for an upload: the configured size, raised so the upload fits in 10,000 parts. A
     * deferred upload is sized for {@code maxUploadSize} when set.
     */
    protected int partSize(UploadInfo upload) {
        return partSize(upload, 0, 0);
    }

    /**
     * Part size for the rest of an upload of which {@code partsUsed} parts holding {@code bytesInParts}
     * are already uploaded, so that what remains still fits in the parts left.
     *
     * @throws UncheckedPartSizeException if that would need parts larger than {@code maxPartSize}
     */
    int partSize(UploadInfo upload, int partsUsed, long bytesInParts) throws UncheckedPartSizeException {
        long expected = upload.length().orElse(maxUploadSize);
        long remaining = Math.max(0, expected - bytesInParts);
        int partsLeft = Math.max(1, MAX_PARTS - partsUsed - 1);
        long needed = remaining == 0 ? 0 : (remaining + partsLeft - 1) / partsLeft;
        if (needed > maxPartSize) {
            throw new UncheckedPartSizeException("Upload " + upload.id() + " of " + expected
                    + " bytes needs parts of " + needed + " bytes, above maxPartSize " + maxPartSize);
        }
        return (int) Math.max(partSize, needed);
    }

    /**
     * Sequence number of the next tail object. Random rather than counting up, so two writers that
     * read the same state (a broken distributed lock) never write the same tail key: the one whose
     * state write loses the {@code If-Match} race cannot have overwritten the winner's tail.
     */
    protected long nextTailSequence(long current) {
        long next;
        do {
            next = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        } while (next == current);
        return next;
    }

    /** A part size beyond {@code maxPartSize}; surfaces as an {@link IOException} from the store. */
    static final class UncheckedPartSizeException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        UncheckedPartSizeException(String message) {
            super(message);
        }
    }

    /**
     * The state object changed between this store reading it and writing it ({@code If-Match}
     * failed): another instance wrote the same upload at the same time, which a distributed
     * {@code UploadLocker} should have prevented. Nothing of this write was recorded.
     */
    public static final class StateConflictException extends IOException {
        private static final long serialVersionUID = 1L;

        StateConflictException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    S3Client client() {
        return client;
    }

    String bucket() {
        return bucket;
    }

    S3ObjectCustomizer customizer() {
        return customizer;
    }

    // ------------------------------------------------------------ UploadStore

    @Override
    public UploadInfo create(UploadSpec spec) throws IOException {
        String id = spec.id();
        if (spec.length().isPresent() && spec.length().getAsLong() > MAX_OBJECT_SIZE) {
            throw new IOException("Upload " + id + " of " + spec.length().getAsLong()
                    + " bytes exceeds the S3 maximum object size of " + MAX_OBJECT_SIZE);
        }
        if (exists(tombstoneKey(id)) || (!conditionalWrites && exists(infoKey(id)))) {
            throw new FileAlreadyExistsException(id);
        }
        UploadInfo info = new UploadInfo(id, 0, spec.length(), spec.metadata(), spec.kind(), spec.createdAt(),
                spec.expiresAt());
        if (info.isComplete()) {
            putFinalObject(info, new byte[0]); // Upload-Length: 0
        }
        putState(info, info.isComplete() ? S3State.ASSEMBLED : S3State.EMPTY, null, true);
        return info;
    }

    @Override
    public UploadLookup find(String id) throws IOException {
        Optional<Stored> state = readState(id);
        if (state.isPresent()) {
            return new UploadLookup.Found(finishInterruptedCompletion(state.get()).upload());
        }
        return exists(tombstoneKey(id)) ? new UploadLookup.Gone(id) : new UploadLookup.Missing(id);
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
     * Opens bytes {@code [from, from + length)} of the finished file with a ranged {@code GetObject}.
     * Closing the stream before its end aborts the HTTP connection to S3.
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
        String key = objectKey(upload.id());
        try {
            return client.getObject(GetObjectRequest.builder().bucket(bucket).key(key)
                    .range("bytes=" + from + "-" + (from + length - 1)).build());
        } catch (NoSuchKeyException e) {
            throw new NoSuchFileException(key);
        } catch (SdkException e) {
            throw new IOException("Reading " + key + " failed: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------ creation-defer-length

    @Override
    public UploadInfo declareLength(UploadInfo upload, long length) throws IOException {
        Stored stored = current(upload);
        UploadInfo updated = stored.upload().withLength(length);
        if (updated.isComplete() && !stored.state().assembled()) {
            // all bytes already arrived: the tail becomes the last part
            assemble(updated, stored, newWriter(updated, stored.state()), true);
        } else {
            putState(updated, stored.state(), stored.etag(), false);
        }
        return updated;
    }

    // ------------------------------------------------------------ termination

    @Override
    public void terminate(UploadInfo upload) throws IOException {
        String id = upload.id();
        putBytes(tombstoneKey(id), new byte[0]); // first: the id must never be reused
        forget(id);
        Optional<Stored> stored = readState(id);
        UploadKind kind = stored.map(s -> s.upload().kind()).orElse(upload.kind());
        if (stored.isPresent()) {
            S3State state = stored.get().state();
            if (state.multipartId() != null) {
                try {
                    call(() -> client.abortMultipartUpload(AbortMultipartUploadRequest.builder()
                            .bucket(bucket).key(objectKey(id)).uploadId(state.multipartId()).build()));
                } catch (IOException e) {
                    if (!(e.getCause() instanceof NoSuchUploadException)) {
                        throw e;
                    }
                }
            }
        }
        deleteStaleTails(id); // the current one and any left by a crash
        for (String marker : list(awaitingPrefix(id))) { // finals waiting for this partial
            delete(marker);
        }
        if (kind instanceof UploadKind.Final fin) { // this final's markers under its partials
            deleteMarkersOf(id, fin);
        }
        delete(objectKey(id));
        delete(infoKey(id));
        summaries.remove(infoKey(id));
    }

    // ------------------------------------------------------------ concatenation

    @Override
    public UploadInfo concatenate(UploadSpec finalUpload, List<UploadInfo> partials) throws IOException {
        if (exists(tombstoneKey(finalUpload.id()))) {
            throw new FileAlreadyExistsException(finalUpload.id());
        }
        UploadInfo info = assembleFrom(new UploadInfo(finalUpload.id(), 0, finalUpload.length(), finalUpload.metadata(),
                finalUpload.kind(), finalUpload.createdAt(), finalUpload.expiresAt()), partials);
        putState(info, S3State.ASSEMBLED, null, true);
        return info;
    }

    @Override
    public boolean supportsUnfinishedPartials() {
        return true;
    }

    @Override
    public UploadInfo createUnfinishedFinal(UploadSpec finalUpload) throws IOException {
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
        putState(assembled, S3State.ASSEMBLED, current.etag(), false);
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

    /** Writes the final object from partials, in order; returns the info with offset = length = sum. */
    private UploadInfo assembleFrom(UploadInfo target, List<UploadInfo> partials) throws IOException {
        long total = 0;
        for (UploadInfo partial : partials) {
            total += partial.length().orElseThrow();
        }
        UploadInfo complete = new UploadInfo(target.id(), total, OptionalLong.of(total), target.metadata(),
                target.kind(), target.createdAt(), target.expiresAt());
        if (total == 0) {
            putFinalObject(complete, new byte[0]);
        } else if (canCopyServerSide(partials)) {
            copyServerSide(complete, partials);
        } else {
            streamThroughServer(complete, partials);
        }
        return complete;
    }

    private static boolean canCopyServerSide(List<UploadInfo> partials) {
        if (partials.size() > MAX_PARTS) {
            return false;
        }
        for (int i = 0; i < partials.size(); i++) {
            long length = partials.get(i).length().orElseThrow();
            boolean last = i == partials.size() - 1;
            if (length == 0 || length > MAX_COPY_PART_SIZE || (!last && length < MIN_PART_SIZE)) {
                return false;
            }
        }
        return true;
    }

    private void copyServerSide(UploadInfo info, List<UploadInfo> partials) throws IOException {
        CreateMultipartUploadRequest.Builder create = CreateMultipartUploadRequest.builder()
                .bucket(bucket).key(objectKey(info.id()));
        customizer.createMultipartUpload(info, create);
        String uploadId = call(() -> client.createMultipartUpload(create.build()).uploadId());
        try {
            List<CompletedPart> parts = new ArrayList<>();
            for (int i = 0; i < partials.size(); i++) {
                int number = i + 1;
                String source = objectKey(partials.get(i).id());
                String etag = call(() -> client.uploadPartCopy(UploadPartCopyRequest.builder()
                        .sourceBucket(bucket).sourceKey(source)
                        .destinationBucket(bucket).destinationKey(objectKey(info.id()))
                        .uploadId(uploadId).partNumber(number).build()).copyPartResult().eTag());
                parts.add(CompletedPart.builder().partNumber(number).eTag(etag).build());
            }
            call(() -> client.completeMultipartUpload(CompleteMultipartUploadRequest.builder()
                    .bucket(bucket).key(objectKey(info.id())).uploadId(uploadId)
                    .multipartUpload(CompletedMultipartUpload.builder().parts(parts).build()).build()));
        } catch (IOException | RuntimeException e) {
            call(() -> client.abortMultipartUpload(AbortMultipartUploadRequest.builder()
                    .bucket(bucket).key(objectKey(info.id())).uploadId(uploadId).build()));
            throw e;
        }
    }

    private void streamThroughServer(UploadInfo info, List<UploadInfo> partials) throws IOException {
        PartWriter writer = new PartWriter(this, info, partSize(info), null, 1);
        try {
            byte[] chunk = new byte[64 * 1024];
            for (UploadInfo partial : partials) {
                long length = partial.length().orElseThrow();
                if (length == 0) {
                    continue;
                }
                try (InputStream in = openObject(objectKey(partial.id()))) {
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
            writer.complete(List.of());
        } catch (IOException | RuntimeException e) {
            writer.abandon();
            throw e;
        }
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
     * Lists the state objects under {@link #infoPrefix} page by page and stops at {@code limit}. A
     * state object is read only if its ETag differs from the one this store last saw for it, so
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
            for (S3Object object : client.listObjectsV2Paginator(ListObjectsV2Request.builder().bucket(bucket)
                    .prefix(infoPrefix()).delimiter(infoListingDelimiter()).build()).contents()) {
                if (!isInfoKey(object.key())) {
                    continue;
                }
                Summary known = summaries.get(object.key());
                if (known != null && known.etag().equals(object.eTag()) && !known.expiredAt(now)) {
                    continue; // unchanged since we last saw it, and not expired
                }
                Optional<ResponseBytes<GetObjectResponse>> bytes = getBytes(object.key());
                if (bytes.isEmpty()) {
                    continue; // removed meanwhile
                }
                UploadInfo info = UploadInfoCodec.decode(bytes.get().asByteArray()).upload();
                Summary summary = Summary.of(info, bytes.get().response().eTag());
                remember(object.key(), summary);
                if (summary.expiredAt(now)) {
                    expired.add(info);
                    if (expired.size() >= limit) {
                        break;
                    }
                }
            }
        } catch (SdkException e) {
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
        private final S3State state;
        private final PartWriter writer;
        private long staged;
        private boolean finished;

        Session(Stored stored) throws IOException {
            this.stored = stored;
            this.upload = stored.upload();
            this.state = stored.state();
            this.writer = newWriter(upload, state);
            if (state.tailSize() > 0) {
                byte[] tail = requireTail(upload.id(), state);
                writer.write(tail, 0, tail.length); // already counted in the offset
            }
        }

        @Override
        public void write(ByteBuffer data) throws IOException {
            if (finished) {
                throw new IOException("Write session already finished");
            }
            staged += data.remaining();
            writer.write(data);
        }

        @Override
        public long commit() throws IOException {
            if (finished) {
                throw new IOException("Write session already finished");
            }
            finished = true;
            if (staged == 0 || state.assembled()) {
                return upload.offset();
            }
            // what is really held (parts + buffer), not what was handed in: after a failed write
            // the commit keeps exactly the bytes that made it (WriteSession contract)
            long held = state.parts().stream().mapToLong(S3State.Part::size).sum() + writer.bytesHeld();
            UploadInfo updated = upload.withOffset(held);
            if (updated.isComplete()) {
                assemble(updated, stored, writer, false);
            } else {
                long sequence = nextTailSequence(state.tailSeq());
                byte[] tail = writer.bufferedBytes();
                if (tail.length > 0) {
                    putBytes(tailKey(upload.id(), sequence), tail);
                }
                List<S3State.Part> parts = new ArrayList<>(state.parts());
                parts.addAll(writer.newParts());
                try {
                    putState(updated, new S3State(writer.multipartId(), parts, sequence, tail.length, false, false),
                            stored.etag(), false);
                } catch (StateConflictException e) {
                    // definitely not recorded: drop what only this write created
                    if (tail.length > 0) {
                        deleteQuietly(tailKey(upload.id(), sequence), e);
                    }
                    try {
                        writer.abandon();
                    } catch (IOException cleanup) {
                        e.addSuppressed(cleanup);
                    }
                    throw e;
                }
                if (state.tailSize() > 0) {
                    delete(tailKey(upload.id(), state.tailSeq()));
                }
            }
            return updated.offset();
        }

        @Override
        public void abort() throws IOException {
            if (finished) {
                return;
            }
            finished = true;
            writer.abandon();
        }

        @Override
        public void close() throws IOException {
            abort();
        }
    }

    /** Builds the final object from the state's parts plus what {@code writer} holds, then records it. */
    private void assemble(UploadInfo complete, Stored stored, PartWriter writer, boolean loadTail) throws IOException {
        S3State state = stored.state();
        if (loadTail && state.tailSize() > 0) {
            byte[] tail = requireTail(complete.id(), state);
            writer.write(tail, 0, tail.length);
        }
        String etag = stored.etag();
        boolean multipart = !state.parts().isEmpty() || !writer.newParts().isEmpty() || writer.multipartId() != null;
        if (multipart) {
            // Upload the last part, then record "completing" with every part before completing the
            // multipart upload: if the process dies right after the completion, the next find()
            // finishes the job instead of retrying parts on an upload that no longer exists.
            writer.flushPart();
            List<S3State.Part> parts = new ArrayList<>(state.parts());
            parts.addAll(writer.newParts());
            etag = putState(complete, new S3State(writer.multipartId(), parts, state.tailSeq(), state.tailSize(),
                    false, true), etag, false).etag();
            completeMultipart(complete, writer.multipartId(), parts);
        } else {
            writer.complete(List.of()); // single PUT; repeating it after a crash writes the same bytes
        }
        putState(complete, S3State.ASSEMBLED, etag, false);
        deleteStaleTails(complete.id());
    }

    private PartWriter newWriter(UploadInfo upload, S3State state) throws IOException {
        int size;
        try {
            size = partSize(upload, state.parts().size(), state.parts().stream().mapToLong(S3State.Part::size).sum());
        } catch (UncheckedPartSizeException e) {
            throw new IOException(e.getMessage(), e);
        }
        return new PartWriter(this, upload, size, state.multipartId(), state.parts().size() + 1);
    }

    /** Completes a multipart upload; already completed (e.g. by an earlier attempt) counts as done. */
    private void completeMultipart(UploadInfo upload, String multipartId, List<S3State.Part> parts) throws IOException {
        List<CompletedPart> completed = new ArrayList<>();
        for (S3State.Part part : parts) {
            completed.add(CompletedPart.builder().partNumber(part.number()).eTag(part.etag()).build());
        }
        try {
            client.completeMultipartUpload(CompleteMultipartUploadRequest.builder()
                    .bucket(bucket).key(objectKey(upload.id())).uploadId(multipartId)
                    .multipartUpload(CompletedMultipartUpload.builder().parts(completed).build()).build());
        } catch (NoSuchUploadException e) {
            OptionalLong size = objectSize(objectKey(upload.id()));
            if (size.isEmpty() || size.getAsLong() != upload.length().orElse(-1)) {
                throw new IOException("Multipart upload of " + upload.id() + " vanished before completion", e);
            }
        } catch (SdkException e) {
            throw new IOException("Completing upload " + upload.id() + " failed: " + e.getMessage(), e);
        }
    }

    /** A state left in "completing" by a crash: complete (or confirm) and record the result. */
    private Stored finishInterruptedCompletion(Stored stored) throws IOException {
        S3State state = stored.state();
        if (!state.completing()) {
            return stored;
        }
        UploadInfo upload = stored.upload();
        completeMultipart(upload, state.multipartId(), state.parts());
        Stored done;
        try {
            done = putState(upload, S3State.ASSEMBLED, stored.etag(), false);
        } catch (StateConflictException e) {
            // a concurrent lookup (HEAD runs without the lock) finished it first
            Optional<Stored> fresh = readState(upload.id());
            if (fresh.isPresent() && !fresh.get().state().completing()) {
                return fresh.get();
            }
            throw e;
        }
        deleteStaleTails(upload.id());
        return done;
    }

    private OptionalLong objectSize(String key) throws IOException {
        try {
            return OptionalLong.of(client.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build()).contentLength());
        } catch (NoSuchKeyException e) {
            return OptionalLong.empty();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return OptionalLong.empty();
            }
            throw new IOException("Checking " + key + " failed: " + e.getMessage(), e);
        } catch (SdkException e) {
            throw new IOException("Checking " + key + " failed: " + e.getMessage(), e);
        }
    }

    void putFinalObject(UploadInfo upload, byte[] bytes) throws IOException {
        PutObjectRequest.Builder request = PutObjectRequest.builder().bucket(bucket).key(objectKey(upload.id()))
                .contentLength((long) bytes.length);
        customizer.putObject(upload, request);
        call(() -> client.putObject(request.build(), RequestBody.fromBytes(bytes)));
    }

    /**
     * Deletes every tail object of an upload: the current one and any a crash left behind (between
     * writing the state and deleting the previous tail). Called once the upload is assembled or
     * terminated, never on each commit, so it costs one {@code ListObjectsV2} per upload.
     */
    protected void deleteStaleTails(String id) throws IOException {
        String tails = tailPrefix(id);
        for (String key : list(tails)) {
            String suffix = key.substring(tails.length());
            // "<id>.part." is also a prefix of the keys of an id like "<id>.part.7"; skip those
            if (!suffix.isEmpty() && suffix.chars().allMatch(c -> c >= '0' && c <= '9')) {
                delete(key);
            }
        }
    }

    // ------------------------------------------------------------ state

    /** State as stored, with the ETag of the {@code .info} object it was read from or written as. */
    private record Stored(UploadInfo upload, S3State state, String etag) {
    }

    private record Recent(Stored stored, long at) {
    }

    /** What {@link #findExpired} needs to decide without reading the state again. */
    private record Summary(String etag, boolean complete, Optional<Instant> expiresAt) {

        static Summary of(UploadInfo info, String etag) {
            return new Summary(etag, info.isComplete(), info.expiresAt());
        }

        boolean expiredAt(Instant now) {
            return !complete && expiresAt.filter(e -> !e.isAfter(now)).isPresent();
        }
    }

    /**
     * The state of {@code upload}: what this thread last read or wrote for it if that still
     * describes exactly {@code upload} and is recent (the core's find, openWrite, commit,
     * updateExpiration sequence under the upload's lock), otherwise a fresh read. Reusing it is safe
     * because the core verified the state under the lock, and with conditional writes the next write
     * is conditional on this ETag anyway.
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
            remember(infoKey(stored.upload().id()), Summary.of(stored.upload(), stored.etag()));
        }
    }

    private void remember(String infoKey, Summary summary) {
        if (summary.etag() != null) {
            summaries.put(infoKey, summary);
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
        Optional<ResponseBytes<GetObjectResponse>> bytes = getBytes(infoKey(id));
        if (bytes.isEmpty()) {
            forget(id);
            return Optional.empty();
        }
        UploadInfoCodec.Decoded decoded = UploadInfoCodec.decode(bytes.get().asByteArray());
        Stored stored = new Stored(decoded.upload(), S3State.fromExtra(decoded.extra()), bytes.get().response().eTag());
        remember(stored);
        return Optional.of(stored);
    }

    /**
     * Writes the state object.
     *
     * @param ifMatch    ETag of the state being replaced; with conditional writes the write fails with
     *                   {@link StateConflictException} if the object changed since. {@code null}: unconditional
     * @param createOnly the object must not exist yet ({@code If-None-Match: *} with conditional writes)
     */
    private Stored putState(UploadInfo info, S3State state, String ifMatch, boolean createOnly) throws IOException {
        byte[] bytes = UploadInfoCodec.encode(info, state.toExtra());
        PutObjectRequest.Builder request = PutObjectRequest.builder().bucket(bucket).key(infoKey(info.id()))
                .contentType("text/plain; charset=utf-8");
        boolean conditional = false;
        if (conditionalWrites && createOnly) {
            request.ifNoneMatch("*"); // atomic claim of the id
        } else if (conditionalWrites && ifMatch != null) {
            request.ifMatch(ifMatch); // compare-and-swap against the state this write is based on
            conditional = true;
        }
        PutObjectResponse response;
        try {
            response = client.putObject(request.build(), RequestBody.fromBytes(bytes));
        } catch (S3Exception e) {
            forget(info.id());
            boolean failed = e.statusCode() == 412 || e.statusCode() == 409;
            if (createOnly && failed) {
                throw new FileAlreadyExistsException(info.id());
            }
            if (conditional && failed) {
                throw new StateConflictException("State of upload " + info.id() + " was changed by someone else"
                        + " since it was read (If-Match failed); is the UploadLocker shared by all instances?", e);
            }
            throw new IOException("Writing state of " + info.id() + " failed: " + e.getMessage(), e);
        } catch (SdkException e) {
            forget(info.id());
            throw new IOException("Writing state of " + info.id() + " failed: " + e.getMessage(), e);
        }
        Stored stored = new Stored(info, state, response.eTag());
        remember(stored);
        return stored;
    }

    // ------------------------------------------------------------ S3 primitives

    private byte[] requireTail(String id, S3State state) throws IOException {
        return getBytes(tailKey(id, state.tailSeq()))
                .orElseThrow(() -> new IOException("Tail of upload " + id + " is missing"))
                .asByteArray();
    }

    private Optional<ResponseBytes<GetObjectResponse>> getBytes(String key) throws IOException {
        try {
            return Optional.of(client.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key).build()));
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return Optional.empty();
            }
            throw new IOException("Reading " + key + " failed: " + e.getMessage(), e);
        } catch (SdkException e) {
            throw new IOException("Reading " + key + " failed: " + e.getMessage(), e);
        }
    }

    private ResponseInputStream<GetObjectResponse> openObject(String key) throws IOException {
        return call(() -> client.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build()));
    }

    private void putBytes(String key, byte[] bytes) throws IOException {
        call(() -> client.putObject(PutObjectRequest.builder().bucket(bucket).key(key).build(), RequestBody.fromBytes(bytes)));
    }

    private boolean exists(String key) throws IOException {
        try {
            client.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build());
            return true;
        } catch (NoSuchKeyException e) {
            return false;
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return false;
            }
            throw new IOException("Checking " + key + " failed: " + e.getMessage(), e);
        } catch (SdkException e) {
            throw new IOException("Checking " + key + " failed: " + e.getMessage(), e);
        }
    }

    private List<String> list(String keyPrefix) throws IOException {
        try {
            List<String> keys = new ArrayList<>();
            for (S3Object object : client.listObjectsV2Paginator(ListObjectsV2Request.builder()
                    .bucket(bucket).prefix(keyPrefix).build()).contents()) {
                keys.add(object.key());
            }
            return keys;
        } catch (SdkException e) {
            throw new IOException("Listing " + keyPrefix + " failed: " + e.getMessage(), e);
        }
    }

    private void delete(String key) throws IOException {
        call(() -> client.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build()));
    }

    private void deleteQuietly(String key, Exception primary) {
        try {
            delete(key);
        } catch (IOException e) {
            primary.addSuppressed(e);
        }
    }

    /** Runs an S3 call, turning SDK failures into {@link IOException}s for the core. */
    <T> T call(SdkCall<T> call) throws IOException {
        try {
            return call.run();
        } catch (SdkException e) {
            throw new IOException("S3 request failed: " + e.getMessage(), e);
        }
    }

    @FunctionalInterface
    interface SdkCall<T> {
        T run();
    }

    // ------------------------------------------------------------ builder

    public static class Builder {

        private final S3Client client;
        private final String bucket;
        private String prefix = "";
        private int partSize = 8 * 1024 * 1024;
        private long maxUploadSize;
        private int maxPartSize = 1024 * 1024 * 1024;
        private boolean conditionalWrites = true;
        private S3ObjectCustomizer customizer = S3ObjectCustomizer.none();
        private Duration stateReuseWindow = Duration.ofSeconds(10);
        private int stateSummaryCacheSize = 10_000;

        protected Builder(S3Client client, String bucket) {
            this.client = Objects.requireNonNull(client, "client");
            this.bucket = Objects.requireNonNull(bucket, "bucket");
        }

        /** Key prefix for every object, e.g. {@code "uploads/"}. */
        public Builder prefix(String prefix) {
            this.prefix = Objects.requireNonNull(prefix, "prefix");
            return this;
        }

        /**
         * Bytes buffered in memory per active write before a part is uploaded; at least
         * {@link #MIN_PART_SIZE}. Larger parts mean fewer requests and more memory per upload.
         */
        public Builder partSize(int partSize) {
            if (partSize < MIN_PART_SIZE) {
                throw new IllegalArgumentException("partSize must be at least " + MIN_PART_SIZE + " (S3 minimum)");
            }
            this.partSize = partSize;
            return this;
        }

        /**
         * Largest upload expected, typically your {@code Tus-Max-Size}. Only used to size the parts of
         * uploads whose length is deferred, so they fit in S3's 10,000 parts; uploads with a known
         * length are sized from it. Without it, a deferred upload is limited to about
         * {@code partSize x 10,000} bytes.
         */
        public Builder maxUploadSize(long maxUploadSize) {
            if (maxUploadSize < 0 || maxUploadSize > MAX_OBJECT_SIZE) {
                throw new IllegalArgumentException("maxUploadSize must be between 0 and " + MAX_OBJECT_SIZE + " (S3 maximum)");
            }
            this.maxUploadSize = maxUploadSize;
            return this;
        }

        /**
         * Largest part buffered in memory for one write (default 1 GiB, enough for 5 TiB objects in
         * 10,000 parts). Uploads that would need larger parts fail when written. Lower it to bound
         * memory; set a {@code SizeLimitPolicy} on the server to refuse such uploads up front.
         */
        public Builder maxPartSize(int maxPartSize) {
            if (maxPartSize < MIN_PART_SIZE) {
                throw new IllegalArgumentException("maxPartSize must be at least " + MIN_PART_SIZE);
            }
            this.maxPartSize = maxPartSize;
            return this;
        }

        /**
         * Conditional writes of the state object (default on): {@code If-None-Match: *} claims ids
         * atomically, and {@code If-Match} with the ETag the state was read as makes every overwrite a
         * compare-and-swap, so two instances writing the same upload (a broken distributed lock) fail
         * with {@link StateConflictException} instead of overwriting each other's parts. Amazon S3
         * supports both. Disable for services without them; the store then checks before creating,
         * which is racy across instances, and overwrites unconditionally.
         */
        public Builder conditionalWrites(boolean conditionalWrites) {
            this.conditionalWrites = conditionalWrites;
            return this;
        }

        /** Adjusts the requests creating the finished file, e.g. {@link S3ObjectCustomizer#fromTusMetadata()}. */
        public Builder objectCustomizer(S3ObjectCustomizer customizer) {
            this.customizer = Objects.requireNonNull(customizer, "customizer");
            return this;
        }

        /**
         * How long the state this thread just read or wrote may stand in for reading the
         * {@code .info} object again in the next step of the same request (default 10 seconds; the
         * steps follow each other immediately). It is reused only for exactly the upload the core
         * passes in, which the core verified under the upload's lock. Saves one {@code GetObject} in
         * {@code openWrite} and one in {@code updateExpiration} per PATCH. {@link Duration#ZERO}
         * disables it.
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
         * State objects whose expiry {@link #build() the store} remembers by ETag (default 10,000,
         * about 1 MB), so the expiration sweep does not read state objects that did not change since
         * it, or this instance, last saw them. 0 disables it: every sweep reads every state object.
         */
        public Builder stateSummaryCacheSize(int entries) {
            if (entries < 0) {
                throw new IllegalArgumentException("stateSummaryCacheSize must not be negative");
            }
            this.stateSummaryCacheSize = entries;
            return this;
        }

        public S3UploadStore build() {
            return new S3UploadStore(this);
        }
    }
}
