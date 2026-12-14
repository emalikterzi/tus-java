package com.emtdev.tus.store.gcs;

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
import com.google.cloud.ReadChannel;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageException;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.NoSuchFileException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.zip.CRC32C;

/**
 * Stores uploads in Google Cloud Storage. Every commit becomes one or more chunk objects; the
 * finished file is built from them with {@code compose}, a server-side operation that moves no bytes
 * through this server.
 * <p>
 * <b>Layout.</b> The finished file is {@code <prefix><id>}. State lives under {@code <prefix>.tus/}:
 * {@code <id>.info} (state object), {@code chunks/<id>/<random>} (chunk objects),
 * {@code <id>.gone} (tombstone: terminated or expired, answers {@code 410}) and
 * {@code <partial>.awaiting/<final>} (unfinished finals waiting for a partial). Ids cannot contain
 * {@code /}, so the keys never collide. Override the {@code *Name} methods to change the layout.
 * <p>
 * <b>State object.</b> The tus state and the list of committed chunk objects are kept as custom
 * metadata of an empty object, so one metadata {@code GET} reads both the state and its generation,
 * and the expiration sweep reads every state from the listing alone. A state too large for GCS's
 * 8 KiB metadata limit (see {@link Builder#inlineStateLimit}) moves into the object's content
 * instead, read with a second request pinned to the same generation. With conditional writes every
 * write of the state carries {@code ifGenerationMatch}: {@code 0} claims an id atomically, the
 * generation it was read as makes every overwrite a compare-and-swap.
 * <p>
 * <b>Writes.</b> Bytes are buffered in memory up to {@link Builder#chunkSize} per active write; every
 * full buffer is uploaded as a chunk object at once (one request, no resumable session), and what is
 * left becomes one more chunk object at commit. Chunk objects are recorded in the state only at
 * commit, so an aborted write (checksum mismatch) leaves the offset untouched, and a crash between
 * uploading a chunk and writing the state leaves an unrecorded chunk that is never counted. If GCS
 * fails in the middle of a request, the chunks already uploaded are kept: commit records them and
 * reports that offset.
 * <p>
 * <b>Compose.</b> GCS composes at most 32 objects per request. Once more than
 * {@link Builder#maxSegments} chunks are recorded, a commit composes them into one chunk (in a tree of
 * 32-way composes when needed), so the state stays small and the final compose is a single request.
 * An upload that completes in its first commit is written with a single upload, no chunk at all.
 * Compose does not consume its sources; chunk objects are deleted once the upload is assembled.
 * <p>
 * Locking is the core's job; several instances need a distributed {@code UploadLocker}.
 */
public class GcsUploadStore implements UploadStore, DeferredLengthSupport, TerminationSupport,
        ConcatenationSupport, ExpirationSupport, DownloadSupport {

    /** Largest object GCS stores, composed or not. */
    public static final long MAX_OBJECT_SIZE = 5L * 1024 * 1024 * 1024 * 1024;
    /** Most source objects GCS accepts in one compose request. */
    public static final int MAX_COMPOSE_SOURCES = 32;
    /** Smallest {@link Builder#chunkSize}. */
    public static final int MIN_CHUNK_SIZE = 1024;

    /** Metadata key of a state object whose state lives in its content. */
    static final String STATE_IN_CONTENT = "gcs.stateInContent";
    /** Random value written with every state, to recognize our own write when a retry hits a precondition. */
    static final String WRITE_TOKEN = "gcs.writeToken";
    private static final List<String> SUMMARY_KEYS = List.of("tus.id", "tus.offset", "tus.length", "tus.expiresAt");
    private static final int DELETE_BATCH = 100;
    private static final System.Logger LOG = System.getLogger(GcsUploadStore.class.getName());

    private final Storage storage;
    private final String bucket;
    private final String prefix;
    private final int chunkSize;
    private final int maxSegments;
    private final boolean conditionalWrites;
    private final GcsObjectCustomizer customizer;
    private final long stateReuseNanos;
    private final int inlineStateLimit;
    /** State this thread read or wrote last; see {@link #current}. */
    private final ThreadLocal<Recent> recent = new ThreadLocal<>();

    protected GcsUploadStore(Builder builder) {
        this.storage = builder.storage;
        this.bucket = builder.bucket;
        this.prefix = builder.prefix;
        this.chunkSize = builder.chunkSize;
        this.maxSegments = builder.maxSegments;
        this.conditionalWrites = builder.conditionalWrites;
        this.customizer = builder.customizer;
        this.stateReuseNanos = builder.stateReuseWindow.toNanos();
        this.inlineStateLimit = builder.inlineStateLimit;
    }

    /** A builder for a store in {@code bucket}, using {@code storage} for every request. */
    public static Builder builder(Storage storage, String bucket) {
        return new Builder(storage, bucket);
    }

    // ------------------------------------------------------------ layout (override to customize)

    /** Name of the finished file; exists once the upload is complete. */
    public String objectName(String id) {
        return prefix + id;
    }

    /** Name of the state object. */
    protected String stateName(String id) {
        return prefix + ".tus/" + id + ".info";
    }

    /** Prefix of every chunk object of an upload; must end in a character an id cannot contain. */
    protected String chunkPrefix(String id) {
        return prefix + ".tus/chunks/" + id + "/";
    }

    protected String tombstoneName(String id) {
        return prefix + ".tus/" + id + ".gone";
    }

    /** Prefix of the markers of unfinished finals waiting for {@code partialId}. */
    protected String awaitingPrefix(String partialId) {
        return prefix + ".tus/" + partialId + ".awaiting/";
    }

    /** Prefix listed by {@link #findExpired}; must contain every {@link #stateName}. */
    protected String statePrefix() {
        return prefix + ".tus/";
    }

    /**
     * Delimiter for listing {@link #statePrefix}: with {@code "/"} (default) GCS folds chunk objects
     * and {@code .awaiting/} markers into one entry per folder instead of listing each. Return
     * {@code null} if {@link #stateName} puts state objects below further {@code /} levels.
     */
    protected String stateListingDelimiter() {
        return "/";
    }

    /** Whether an object listed under {@link #statePrefix} is a state object. */
    protected boolean isStateName(String name) {
        return name.endsWith(".info") && name.indexOf('/', statePrefix().length()) < 0;
    }

    /**
     * Name of a new chunk object below {@link #chunkPrefix}: random, so two writers that read the same
     * state (a broken distributed lock) never write the same chunk, and the loser of the state's
     * compare-and-swap cannot have overwritten a chunk the winner recorded.
     */
    protected String newChunkSuffix() {
        return HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextLong());
    }

    /**
     * The state object changed between this store reading it and writing it
     * ({@code ifGenerationMatch} failed): another instance wrote the same upload at the same time,
     * which a distributed {@code UploadLocker} should have prevented. Nothing of this write was recorded.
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
        if (spec.length().isPresent() && spec.length().getAsLong() > MAX_OBJECT_SIZE) {
            throw new IOException("Upload " + id + " of " + spec.length().getAsLong()
                    + " bytes exceeds the GCS maximum object size of " + MAX_OBJECT_SIZE);
        }
        if (exists(tombstoneName(id)) || (!conditionalWrites && exists(stateName(id)))) {
            throw new FileAlreadyExistsException(id);
        }
        UploadInfo info = new UploadInfo(id, 0, spec.length(), spec.metadata(), spec.kind(), spec.createdAt(),
                spec.expiresAt());
        if (info.isComplete()) {
            putFinalObject(info, new byte[0], 0); // Upload-Length: 0
        }
        putState(info, info.isComplete() ? GcsState.ASSEMBLED : GcsState.EMPTY, null, true);
        return info;
    }

    @Override
    public UploadLookup find(String id) throws IOException {
        Optional<Stored> state = readState(id);
        if (state.isPresent()) {
            return new UploadLookup.Found(state.get().upload());
        }
        return exists(tombstoneName(id)) ? new UploadLookup.Gone(id) : new UploadLookup.Missing(id);
    }

    @Override
    public WriteSession openWrite(UploadInfo upload) throws IOException {
        Stored stored = current(upload);
        if (stored.upload().offset() != upload.offset()) {
            throw new IOException("Upload " + upload.id() + " is at offset " + stored.upload().offset()
                    + ", not " + upload.offset());
        }
        return new Session(stored);
    }

    // ------------------------------------------------------------ download

    /**
     * Opens bytes {@code [from, from + length)} of the finished file with a ranged read. The object's
     * generation is pinned after the first response, so a concurrent rewrite cannot mix two versions.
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
        ReadChannel channel = call(() -> storage.reader(BlobId.of(bucket, objectName(upload.id()))));
        try {
            channel.seek(from);
            channel.limit(from + length);
        } catch (IOException e) {
            channel.close();
            throw e;
        }
        return Channels.newInputStream(channel);
    }

    // ------------------------------------------------------------ creation-defer-length

    @Override
    public UploadInfo declareLength(UploadInfo upload, long length) throws IOException {
        if (length > MAX_OBJECT_SIZE) {
            throw new IOException("Upload " + upload.id() + " of " + length
                    + " bytes exceeds the GCS maximum object size of " + MAX_OBJECT_SIZE);
        }
        Stored stored = current(upload);
        UploadInfo updated = stored.upload().withLength(length);
        if (updated.isComplete() && !stored.state().assembled()) {
            if (stored.state().segments().isEmpty()) {
                putFinalObject(updated, new byte[0], 0); // declared 0 with nothing written
                putState(updated, GcsState.ASSEMBLED, stored.generation(), false);
            } else {
                assemble(updated, stored, stored.state().segments(), List.of());
            }
        } else {
            putState(updated, stored.state(), stored.generation(), false);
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
        List<String> garbage = new ArrayList<>(listNames(chunkPrefix(id))); // recorded chunks and orphans
        garbage.addAll(listNames(awaitingPrefix(id)));                      // finals waiting for this partial
        if (kind instanceof UploadKind.Final fin) {                         // this final's markers
            for (String partialId : new LinkedHashSet<>(fin.partialIds())) {
                garbage.add(awaitingPrefix(partialId) + id);
            }
        }
        deleteObjects(garbage);
        delete(objectName(id));
        delete(stateName(id));
        forget(id);
    }

    // ------------------------------------------------------------ concatenation

    /** Composes the partials' finished files into the final object, inside GCS. Partials are kept. */
    @Override
    public UploadInfo concatenate(UploadSpec finalUpload, List<UploadInfo> partials) throws IOException {
        if (exists(tombstoneName(finalUpload.id())) || exists(stateName(finalUpload.id()))) {
            throw new FileAlreadyExistsException(finalUpload.id()); // before composing over its object
        }
        UploadInfo info = assembleFrom(new UploadInfo(finalUpload.id(), 0, finalUpload.length(), finalUpload.metadata(),
                finalUpload.kind(), finalUpload.createdAt(), finalUpload.expiresAt()), partials);
        putState(info, GcsState.ASSEMBLED, null, true);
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
        for (String marker : listNames(markers)) {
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
        putState(assembled, GcsState.ASSEMBLED, current.generation(), false);
        if (assembled.kind() instanceof UploadKind.Final fin) {
            List<String> markers = new ArrayList<>();
            for (String partialId : new LinkedHashSet<>(fin.partialIds())) {
                markers.add(awaitingPrefix(partialId) + assembled.id()); // nothing waits any more
            }
            deleteObjects(markers);
        }
        return assembled;
    }

    /** Composes the partials' objects into the target's object; returns the info with offset = length = sum. */
    private UploadInfo assembleFrom(UploadInfo target, List<UploadInfo> partials) throws IOException {
        long total = 0;
        List<Source> sources = new ArrayList<>();
        for (UploadInfo partial : partials) {
            long length = partial.length().orElseThrow();
            total += length;
            if (length > 0) {
                sources.add(new Source(objectName(partial.id()), null));
            }
        }
        if (total > MAX_OBJECT_SIZE) {
            throw new IOException("Final upload " + target.id() + " of " + total
                    + " bytes exceeds the GCS maximum object size of " + MAX_OBJECT_SIZE);
        }
        UploadInfo complete = new UploadInfo(target.id(), total, OptionalLong.of(total), target.metadata(),
                target.kind(), target.createdAt(), target.expiresAt());
        if (sources.isEmpty()) {
            putFinalObject(complete, new byte[0], 0);
        } else {
            compose(complete, sources, finalObjectInfo(complete));
        }
        return complete;
    }

    // ------------------------------------------------------------ expiration

    @Override
    public UploadInfo updateExpiration(UploadInfo upload, Optional<Instant> expiresAt) throws IOException {
        Stored stored = current(upload);
        UploadInfo updated = stored.upload().withExpiresAt(expiresAt);
        putState(updated, stored.state(), stored.generation(), false);
        return updated;
    }

    /**
     * Lists the state objects under {@link #statePrefix} page by page and stops at {@code limit}. The
     * listing carries every state object's metadata, which holds the state (or, for a state stored in
     * the content, its offset, length and expiry), so no state object is read unless it expired and its
     * state lives in the content.
     */
    @Override
    public List<UploadInfo> findExpired(Instant now, int limit) throws IOException {
        List<UploadInfo> expired = new ArrayList<>();
        if (limit <= 0) {
            return expired;
        }
        List<Storage.BlobListOption> options = new ArrayList<>();
        options.add(Storage.BlobListOption.prefix(statePrefix()));
        if (stateListingDelimiter() != null) {
            options.add(Storage.BlobListOption.delimiter(stateListingDelimiter()));
        }
        try {
            for (Blob blob : storage.list(bucket, options.toArray(Storage.BlobListOption[]::new)).iterateAll()) {
                if (blob.isDirectory() || !isStateName(blob.getName())) {
                    continue;
                }
                Map<String, String> metadata = metadataOf(blob);
                if (!expiredAt(metadata, now)) {
                    continue;
                }
                Optional<UploadInfo> info = metadata.containsKey(STATE_IN_CONTENT)
                        ? readState(metadata.getOrDefault("tus.id", "")).map(Stored::upload)
                        : Optional.of(decodeInline(metadata).upload());
                if (info.isPresent() && !info.get().isComplete()
                        && info.get().expiresAt().filter(e -> !e.isAfter(now)).isPresent()) {
                    expired.add(info.get());
                    if (expired.size() >= limit) {
                        break;
                    }
                }
            }
        } catch (StorageException e) {
            throw translate("Listing " + statePrefix(), e);
        }
        return expired;
    }

    /** Whether the summary in a state object's metadata says incomplete and expired. */
    private static boolean expiredAt(Map<String, String> metadata, Instant now) {
        String expiry = metadata.get("tus.expiresAt");
        if (expiry == null) {
            return false;
        }
        try {
            String length = metadata.get("tus.length");
            if (length != null && length.equals(metadata.get("tus.offset"))) {
                return false; // complete
            }
            return !Instant.parse(expiry).isAfter(now);
        } catch (RuntimeException e) {
            return true; // let the full decode decide (and report corruption)
        }
    }

    @Override
    public void expire(UploadInfo upload) throws IOException {
        terminate(upload);
    }

    // ------------------------------------------------------------ writing

    private final class Session implements WriteSession {

        private final Stored stored;
        private final UploadInfo upload;
        private final GcsState state;
        private final List<GcsState.Segment> newSegments = new ArrayList<>();
        private long newBytes;
        private byte[] buffer;
        private int buffered;
        private boolean finished;
        private IOException failure;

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
            if (failure != null) {
                throw new IOException("An earlier write of this session failed", failure);
            }
            if (upload.offset() + newBytes + buffered + data.remaining() > MAX_OBJECT_SIZE) {
                throw new IOException("Upload " + upload.id() + " would exceed the GCS maximum object size of "
                        + MAX_OBJECT_SIZE);
            }
            while (data.hasRemaining()) {
                int n = Math.min(data.remaining(), chunkSize - buffered);
                ensureCapacity(buffered + n);
                data.get(buffer, buffered, n);
                buffered += n;
                if (buffered == chunkSize) {
                    try {
                        flush();
                    } catch (IOException e) {
                        failure = e;
                        throw e;
                    }
                }
            }
        }

        /** Uploads the buffer as the next chunk object; on failure the buffer is kept for a retry. */
        private void flush() throws IOException {
            if (buffered == 0) {
                return;
            }
            GcsState.Segment segment = uploadChunk(upload, buffer, buffered);
            newSegments.add(segment);
            newBytes += segment.size();
            buffered = 0;
        }

        private void ensureCapacity(int needed) {
            if (buffer == null) {
                buffer = new byte[Math.min(chunkSize, Math.max(needed, 64 * 1024))];
            } else if (buffer.length < needed) {
                buffer = Arrays.copyOf(buffer, (int) Math.min(chunkSize, Math.max(needed, 2L * buffer.length)));
            }
        }

        @Override
        public long commit() throws IOException {
            if (finished) {
                throw new IOException("Write session already finished");
            }
            finished = true;
            try {
                if (state.assembled() || newBytes + buffered == 0) {
                    return upload.offset();
                }
                UploadInfo everything = upload.withOffset(upload.offset() + newBytes + buffered);
                if (everything.isComplete() && state.segments().isEmpty() && newSegments.isEmpty()) {
                    // the whole upload arrived in this commit: one upload, no chunk, no compose
                    putFinalObject(everything, buffer, buffered);
                    putState(everything, GcsState.ASSEMBLED, stored.generation(), false);
                    return everything.offset();
                }
                try {
                    flush();
                } catch (IOException e) {
                    if (newSegments.isEmpty()) {
                        throw e; // nothing of this session is stored
                    }
                    // keep the chunks that made it (WriteSession contract); the client resends the rest
                    LOG.log(System.Logger.Level.WARNING, "Upload {0}: last chunk could not be stored, keeping {1} bytes: {2}",
                            upload.id(), newBytes, e.getMessage());
                }
                UploadInfo updated = upload.withOffset(upload.offset() + newBytes);
                List<GcsState.Segment> segments = new ArrayList<>(state.segments());
                segments.addAll(newSegments);
                List<String> created = new ArrayList<>();
                for (GcsState.Segment segment : newSegments) {
                    created.add(chunkPrefix(upload.id()) + segment.suffix());
                }
                if (updated.isComplete()) {
                    assemble(updated, stored, segments, created);
                } else {
                    record(updated, stored, segments, created);
                }
                return updated.offset();
            } finally {
                buffer = null;
                buffered = 0;
            }
        }

        @Override
        public void abort() throws IOException {
            if (finished) {
                return;
            }
            finished = true;
            buffer = null;
            buffered = 0;
            List<String> created = new ArrayList<>();
            for (GcsState.Segment segment : newSegments) {
                created.add(chunkPrefix(upload.id()) + segment.suffix());
            }
            deleteObjects(created); // never recorded; failures leave orphans for the cleanup on completion
        }

        @Override
        public void close() throws IOException {
            abort();
        }
    }

    /**
     * Records {@code segments} as the state of an incomplete upload, composing them into one chunk
     * first when there are more than {@code maxSegments}.
     *
     * @param created chunk objects this write created; deleted if the state cannot be written
     */
    private void record(UploadInfo updated, Stored stored, List<GcsState.Segment> segments, List<String> created)
            throws IOException {
        List<GcsState.Segment> recorded = segments;
        List<GcsState.Segment> replaced = List.of();
        if (segments.size() > maxSegments) {
            try {
                GcsState.Segment compacted = compactSegments(updated, segments);
                created.add(chunkPrefix(updated.id()) + compacted.suffix());
                recorded = List.of(compacted);
                replaced = segments;
            } catch (IOException e) {
                // not fatal: the chunks are stored, the next commit or the final compose joins them
                LOG.log(System.Logger.Level.WARNING, "Upload {0}: compacting {1} chunks failed: {2}",
                        updated.id(), segments.size(), e.getMessage());
            }
        }
        try {
            putState(updated, new GcsState(recorded, false), stored.generation(), false);
        } catch (StateConflictException e) {
            deleteQuietly(created, e); // definitely not recorded: drop what only this write created
            throw e;
        }
        List<String> obsolete = new ArrayList<>();
        for (GcsState.Segment segment : replaced) {
            obsolete.add(chunkPrefix(updated.id()) + segment.suffix());
        }
        deleteQuietly(obsolete, null);
    }

    /** Composes all segments into one new chunk object. */
    private GcsState.Segment compactSegments(UploadInfo upload, List<GcsState.Segment> segments) throws IOException {
        String suffix = newChunkSuffix();
        Blob blob = compose(upload, sourcesOf(upload.id(), segments), chunkObjectInfo(upload, chunkPrefix(upload.id()) + suffix));
        long size = 0;
        for (GcsState.Segment segment : segments) {
            size += segment.size();
        }
        return new GcsState.Segment(suffix, size, blob.getGeneration());
    }

    /**
     * Composes {@code segments} into the finished file, records the upload as assembled, then deletes
     * every chunk object of the upload (also orphans). A crash before the state is written leaves the
     * old state, so the client resends and the next completion composes again over the object.
     */
    private void assemble(UploadInfo complete, Stored stored, List<GcsState.Segment> segments, List<String> created)
            throws IOException {
        compose(complete, sourcesOf(complete.id(), segments), finalObjectInfo(complete));
        try {
            putState(complete, GcsState.ASSEMBLED, stored.generation(), false);
        } catch (StateConflictException e) {
            deleteQuietly(created, e);
            throw e;
        }
        try {
            deleteObjects(listNames(chunkPrefix(complete.id())));
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Upload {0}: deleting chunks after completion failed: {1}",
                    complete.id(), e.getMessage());
        }
    }

    private List<Source> sourcesOf(String id, List<GcsState.Segment> segments) {
        List<Source> sources = new ArrayList<>(segments.size());
        for (GcsState.Segment segment : segments) {
            sources.add(new Source(chunkPrefix(id) + segment.suffix(), segment.generation()));
        }
        return sources;
    }

    /** A compose source; {@code generation} pins it when known. */
    private record Source(String name, Long generation) {
    }

    /**
     * Composes {@code sources}, in order, into {@code target}: directly when there are at most
     * {@value #MAX_COMPOSE_SOURCES}, otherwise first into intermediate chunk objects of 32 sources each
     * (repeated until 32 or fewer remain), which are deleted afterwards. Compose is a metadata
     * operation inside GCS: no bytes pass through this server, whatever the size.
     */
    private Blob compose(UploadInfo upload, List<Source> sources, BlobInfo target) throws IOException {
        List<String> intermediates = new ArrayList<>();
        try {
            List<Source> level = sources;
            while (level.size() > MAX_COMPOSE_SOURCES) {
                List<Source> next = new ArrayList<>();
                for (int i = 0; i < level.size(); i += MAX_COMPOSE_SOURCES) {
                    List<Source> group = level.subList(i, Math.min(level.size(), i + MAX_COMPOSE_SOURCES));
                    if (group.size() == 1) {
                        next.add(group.get(0));
                        continue;
                    }
                    String name = chunkPrefix(upload.id()) + newChunkSuffix();
                    intermediates.add(name); // before the call: also deleted if the outcome is unknown
                    Blob blob = composeOnce(group, chunkObjectInfo(upload, name));
                    next.add(new Source(name, blob.getGeneration()));
                }
                level = next;
            }
            return composeOnce(level, target);
        } finally {
            deleteQuietly(intermediates, null);
        }
    }

    private Blob composeOnce(List<Source> sources, BlobInfo target) throws IOException {
        Storage.ComposeRequest.Builder request = Storage.ComposeRequest.newBuilder().setTarget(target);
        for (Source source : sources) {
            if (source.generation() != null) {
                request.addSource(source.name(), source.generation());
            } else {
                request.addSource(source.name());
            }
        }
        try {
            return storage.compose(request.build());
        } catch (StorageException e) {
            throw translate("Composing " + target.getName() + " from " + sources.size() + " objects", e);
        }
    }

    /** Uploads one chunk object with a single request, claiming its random name ({@code ifGenerationMatch=0}). */
    private GcsState.Segment uploadChunk(UploadInfo upload, byte[] bytes, int length) throws IOException {
        String suffix = newChunkSuffix();
        BlobInfo info = chunkObjectInfo(upload, chunkPrefix(upload.id()) + suffix);
        try {
            Blob blob = storage.create(info, bytes, 0, length, Storage.BlobTargetOption.doesNotExist());
            return new GcsState.Segment(suffix, length, blob.getGeneration());
        } catch (StorageException e) {
            if (e.getCode() == 412) {
                // a retry of an upload that had succeeded: accept it if it holds exactly these bytes
                Blob existing = get(info.getName());
                if (existing != null && existing.getSize() != null && existing.getSize() == length
                        && crc32c(bytes, length).equals(existing.getCrc32c())) {
                    return new GcsState.Segment(suffix, length, existing.getGeneration());
                }
            }
            throw translate("Uploading chunk of " + upload.id(), e);
        }
    }

    private static String crc32c(byte[] bytes, int length) {
        CRC32C crc = new CRC32C();
        crc.update(bytes, 0, length);
        byte[] value = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt((int) crc.getValue()).array();
        return Base64.getEncoder().encodeToString(value);
    }

    private BlobInfo finalObjectInfo(UploadInfo upload) {
        BlobInfo.Builder builder = BlobInfo.newBuilder(bucket, objectName(upload.id()));
        customizer.finalObject(upload, builder);
        return builder.setBlobId(BlobId.of(bucket, objectName(upload.id()))).build();
    }

    private BlobInfo chunkObjectInfo(UploadInfo upload, String name) {
        BlobInfo.Builder builder = BlobInfo.newBuilder(bucket, name);
        customizer.chunkObject(upload, builder);
        return builder.setBlobId(BlobId.of(bucket, name)).build();
    }

    /** Writes the finished file with a single upload (no preconditions: repeating it writes the same bytes). */
    private void putFinalObject(UploadInfo upload, byte[] bytes, int length) throws IOException {
        BlobInfo info = finalObjectInfo(upload);
        call(() -> storage.create(info, bytes == null ? new byte[0] : bytes, 0, length));
    }

    // ------------------------------------------------------------ state

    /** State as stored, with the generation of the state object it was read from or written as. */
    private record Stored(UploadInfo upload, GcsState state, long generation) {
    }

    private record Recent(Stored stored, long at) {
    }

    /**
     * The state of {@code upload}: what this thread last read or wrote for it if that still
     * describes exactly {@code upload} and is recent (the core's find, openWrite, commit,
     * updateExpiration sequence under the upload's lock), otherwise a fresh read. Reusing it is safe
     * because the core verified the state under the lock, and with conditional writes the next write
     * is conditional on this generation anyway.
     */
    private Stored current(UploadInfo upload) throws IOException {
        Recent last = recent.get();
        if (last != null && last.stored().upload().equals(upload) && System.nanoTime() - last.at() <= stateReuseNanos) {
            return last.stored();
        }
        return readState(upload.id()).orElseThrow(() -> new NoSuchFileException(upload.id()));
    }

    private void remember(Stored stored) {
        if (stateReuseNanos > 0) {
            recent.set(new Recent(stored, System.nanoTime()));
        } else {
            recent.remove();
        }
    }

    private void forget(String id) {
        Recent last = recent.get();
        if (last != null && last.stored().upload().id().equals(id)) {
            recent.remove();
        }
    }

    private Optional<Stored> readState(String id) throws IOException {
        String name = stateName(id);
        for (int attempt = 0; attempt < 5; attempt++) {
            Blob blob = get(name);
            if (blob == null) {
                forget(id);
                return Optional.empty();
            }
            Map<String, String> metadata = metadataOf(blob);
            UploadInfoCodec.Decoded decoded;
            if (metadata.containsKey(STATE_IN_CONTENT)) {
                byte[] content;
                try {
                    content = storage.readAllBytes(BlobId.of(bucket, name, blob.getGeneration()));
                } catch (StorageException e) {
                    if (e.getCode() == 404) {
                        continue; // replaced or deleted since the metadata read: read again
                    }
                    throw translate("Reading " + name, e);
                }
                decoded = UploadInfoCodec.decode(content);
            } else {
                decoded = decodeInline(metadata);
            }
            Stored stored = new Stored(decoded.upload(), GcsState.fromExtra(decoded.extra()), blob.getGeneration());
            remember(stored);
            return Optional.of(stored);
        }
        throw new IOException("State of upload " + id + " keeps changing while being read");
    }

    private static UploadInfoCodec.Decoded decodeInline(Map<String, String> metadata) throws IOException {
        Properties properties = new Properties();
        properties.putAll(metadata);
        StringWriter writer = new StringWriter();
        properties.store(writer, null);
        return UploadInfoCodec.decode(writer.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** State as written: metadata entries, plus content when it does not fit in the metadata. */
    private record Encoded(Map<String, String> metadata, byte[] content) {
    }

    /**
     * Encodes a state with {@link UploadInfoCodec} and spreads its entries over the state object's
     * custom metadata, one entry per key (all values are ASCII). Larger than
     * {@code inlineStateLimit}: the encoded state becomes the content, and the metadata keeps a
     * summary for the expiration sweep.
     */
    private Encoded encodeState(UploadInfo info, GcsState state, String token) throws IOException {
        Map<String, String> extra = state.toExtra();
        extra.put(WRITE_TOKEN, token);
        byte[] bytes = UploadInfoCodec.encode(info, extra);
        Properties properties = new Properties();
        properties.load(new StringReader(new String(bytes, StandardCharsets.UTF_8)));
        Map<String, String> entries = new TreeMap<>();
        int size = 0;
        for (String key : properties.stringPropertyNames()) {
            String value = properties.getProperty(key);
            entries.put(key, value);
            size += key.getBytes(StandardCharsets.UTF_8).length + value.getBytes(StandardCharsets.UTF_8).length;
        }
        if (size <= inlineStateLimit) {
            return new Encoded(entries, new byte[0]);
        }
        Map<String, String> summary = new LinkedHashMap<>();
        summary.put(STATE_IN_CONTENT, "true");
        summary.put(WRITE_TOKEN, token);
        for (String key : SUMMARY_KEYS) {
            if (entries.containsKey(key)) {
                summary.put(key, entries.get(key));
            }
        }
        return new Encoded(summary, bytes);
    }

    /**
     * Writes the state object.
     *
     * @param ifGeneration generation of the state being replaced; with conditional writes the write
     *                     fails with {@link StateConflictException} if the object changed since.
     *                     {@code null}: unconditional
     * @param createOnly   the object must not exist yet ({@code ifGenerationMatch=0} with conditional writes)
     */
    private Stored putState(UploadInfo info, GcsState state, Long ifGeneration, boolean createOnly) throws IOException {
        String token = HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextLong());
        Encoded encoded = encodeState(info, state, token);
        BlobInfo object = BlobInfo.newBuilder(bucket, stateName(info.id()))
                .setContentType("text/plain; charset=utf-8")
                .setMetadata(encoded.metadata())
                .build();
        List<Storage.BlobTargetOption> options = new ArrayList<>();
        boolean conditional = false;
        if (conditionalWrites && createOnly) {
            options.add(Storage.BlobTargetOption.doesNotExist()); // atomic claim of the id
            conditional = true;
        } else if (conditionalWrites && ifGeneration != null) {
            options.add(Storage.BlobTargetOption.generationMatch(ifGeneration)); // compare-and-swap
            conditional = true;
        }
        Blob written;
        try {
            written = storage.create(object, encoded.content(), options.toArray(Storage.BlobTargetOption[]::new));
        } catch (StorageException e) {
            forget(info.id());
            if (conditional && e.getCode() == 412) {
                // the client retries conditional writes; a retry of a write that had succeeded fails
                // its own precondition. Our token in the object means the write is ours.
                Blob now = get(stateName(info.id()));
                if (now != null && token.equals(metadataOf(now).get(WRITE_TOKEN))) {
                    written = now;
                } else if (createOnly) {
                    throw new FileAlreadyExistsException(info.id());
                } else {
                    throw new StateConflictException("State of upload " + info.id() + " was changed by someone else"
                            + " since it was read (ifGenerationMatch failed); is the UploadLocker shared by all instances?", e);
                }
            } else {
                throw translate("Writing state of " + info.id(), e);
            }
        }
        Stored stored = new Stored(info, state, written.getGeneration());
        remember(stored);
        return stored;
    }

    // ------------------------------------------------------------ GCS primitives

    private static Map<String, String> metadataOf(BlobInfo blob) {
        Map<String, String> metadata = blob.getMetadata();
        return metadata == null ? Map.of() : metadata;
    }

    private Blob get(String name) throws IOException {
        try {
            return storage.get(BlobId.of(bucket, name));
        } catch (StorageException e) {
            if (e.getCode() == 404) {
                return null;
            }
            throw translate("Reading " + name, e);
        }
    }

    private boolean exists(String name) throws IOException {
        return get(name) != null;
    }

    private void putBytes(String name, byte[] bytes) throws IOException {
        call(() -> storage.create(BlobInfo.newBuilder(bucket, name).build(), bytes));
    }

    private List<String> listNames(String namePrefix) throws IOException {
        try {
            List<String> names = new ArrayList<>();
            for (Blob blob : storage.list(bucket, Storage.BlobListOption.prefix(namePrefix)).iterateAll()) {
                names.add(blob.getName());
            }
            return names;
        } catch (StorageException e) {
            throw translate("Listing " + namePrefix, e);
        }
    }

    private void delete(String name) throws IOException {
        call(() -> storage.delete(BlobId.of(bucket, name)));
    }

    /**
     * Deletes objects; missing ones count as deleted. Uses batch requests of up to 100 deletes, then
     * checks the ones the batch did not confirm and deletes those one by one, so a failure surfaces
     * as an {@link IOException}. Override to change how objects are deleted, e.g. to keep them.
     */
    protected void deleteObjects(List<String> names) throws IOException {
        if (names.isEmpty()) {
            return;
        }
        List<String> unconfirmed = new ArrayList<>();
        for (int i = 0; i < names.size(); i += DELETE_BATCH) {
            List<String> batch = names.subList(i, Math.min(names.size(), i + DELETE_BATCH));
            List<BlobId> ids = batch.stream().map(name -> BlobId.of(bucket, name)).toList();
            List<Boolean> results;
            try {
                results = ids.size() == 1 ? List.of(storage.delete(ids.get(0))) : storage.delete(ids);
            } catch (StorageException e) {
                results = List.of();
            }
            for (int j = 0; j < batch.size(); j++) {
                if (j >= results.size() || !Boolean.TRUE.equals(results.get(j))) {
                    unconfirmed.add(batch.get(j)); // missing, or the batch entry failed
                }
            }
        }
        for (String name : unconfirmed) {
            delete(name); // false (missing) is fine; a real failure throws
        }
    }

    /** Best-effort delete of objects nothing refers to; failures only leave orphans. */
    private void deleteQuietly(List<String> names, Exception primary) {
        try {
            deleteObjects(names);
        } catch (IOException e) {
            if (primary != null) {
                primary.addSuppressed(e);
            } else {
                LOG.log(System.Logger.Level.DEBUG, "Deleting unreferenced objects failed: {0}", e.getMessage());
            }
        }
    }

    private static IOException translate(String what, StorageException e) {
        return new IOException(what + " failed: " + e.getMessage(), e);
    }

    /** Runs a GCS call, turning client failures into {@link IOException}s for the core. */
    private static <T> T call(GcsCall<T> call) throws IOException {
        try {
            return call.run();
        } catch (StorageException e) {
            throw translate("GCS request", e);
        }
    }

    @FunctionalInterface
    private interface GcsCall<T> {
        T run();
    }

    // ------------------------------------------------------------ builder

    /** Configures a {@link GcsUploadStore}; every option has a default. */
    public static class Builder {

        private final Storage storage;
        private final String bucket;
        private String prefix = "";
        private int chunkSize = 8 * 1024 * 1024;
        private int maxSegments = MAX_COMPOSE_SOURCES;
        private boolean conditionalWrites = true;
        private GcsObjectCustomizer customizer = GcsObjectCustomizer.none();
        private Duration stateReuseWindow = Duration.ofSeconds(10);
        private int inlineStateLimit = 7 * 1024;

        protected Builder(Storage storage, String bucket) {
            this.storage = Objects.requireNonNull(storage, "storage");
            this.bucket = Objects.requireNonNull(bucket, "bucket");
        }

        /** Name prefix for every object, e.g. {@code "uploads/"}. */
        public Builder prefix(String prefix) {
            this.prefix = Objects.requireNonNull(prefix, "prefix");
            return this;
        }

        /**
         * Bytes buffered in memory per active write before they are uploaded as one chunk object
         * (default 8 MiB, at least {@value #MIN_CHUNK_SIZE}). Larger chunks mean fewer requests and
         * compose sources, and more memory per upload; every chunk is one single-request upload,
         * resent whole if the GCS client retries it.
         */
        public Builder chunkSize(int chunkSize) {
            if (chunkSize < MIN_CHUNK_SIZE) {
                throw new IllegalArgumentException("chunkSize must be at least " + MIN_CHUNK_SIZE);
            }
            this.chunkSize = chunkSize;
            return this;
        }

        /**
         * Most chunk objects recorded per upload before a commit composes them into one (default and
         * maximum 32, GCS's compose limit, so completing an upload is always a single compose).
         * Lower values compose more often and keep the state object smaller.
         */
        public Builder maxSegments(int maxSegments) {
            if (maxSegments < 2 || maxSegments > MAX_COMPOSE_SOURCES) {
                throw new IllegalArgumentException("maxSegments must be between 2 and " + MAX_COMPOSE_SOURCES);
            }
            this.maxSegments = maxSegments;
            return this;
        }

        /**
         * Conditional writes of the state object (default on): {@code ifGenerationMatch=0} claims ids
         * atomically, and {@code ifGenerationMatch} with the generation the state was read as makes
         * every overwrite a compare-and-swap, so two instances writing the same upload (a broken
         * distributed lock) fail with {@link StateConflictException} instead of overwriting each
         * other's chunk list. Disable only for emulators without preconditions; the store then checks
         * before creating, which is racy across instances, and overwrites unconditionally.
         */
        public Builder conditionalWrites(boolean conditionalWrites) {
            this.conditionalWrites = conditionalWrites;
            return this;
        }

        /** Adjusts the objects the store creates, e.g. {@link GcsObjectCustomizer#fromTusMetadata()}. */
        public Builder objectCustomizer(GcsObjectCustomizer customizer) {
            this.customizer = Objects.requireNonNull(customizer, "customizer");
            return this;
        }

        /**
         * How long the state this thread just read or wrote may stand in for reading the state
         * object again in the next step of the same request (default 10 seconds; the steps follow each
         * other immediately). It is reused only for exactly the upload the core passes in, which the
         * core verified under the upload's lock. Saves one read in {@code openWrite} and one in
         * {@code updateExpiration} per PATCH. {@link Duration#ZERO} disables it.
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
         * Largest state, in UTF-8 bytes of keys and values, kept in the state object's custom metadata
         * (default 7 KiB, below GCS's 8 KiB limit). A larger state, e.g. with long
         * {@code Upload-Metadata}, is stored in the object's content instead, which costs one more
         * read per lookup. 0 always uses the content.
         */
        public Builder inlineStateLimit(int bytes) {
            if (bytes < 0 || bytes > GcsObjectCustomizer.MAX_CUSTOM_METADATA_BYTES) {
                throw new IllegalArgumentException("inlineStateLimit must be between 0 and "
                        + GcsObjectCustomizer.MAX_CUSTOM_METADATA_BYTES);
            }
            this.inlineStateLimit = bytes;
            return this;
        }

        public GcsUploadStore build() {
            return new GcsUploadStore(this);
        }
    }
}
