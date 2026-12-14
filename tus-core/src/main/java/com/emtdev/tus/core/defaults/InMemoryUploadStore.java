package com.emtdev.tus.core.defaults;

import com.emtdev.tus.core.spi.ConcatenationSupport;
import com.emtdev.tus.core.spi.DeferredLengthSupport;
import com.emtdev.tus.core.spi.ExpirationSupport;
import com.emtdev.tus.core.spi.TerminationSupport;
import com.emtdev.tus.core.spi.UploadLookup;
import com.emtdev.tus.core.spi.UploadStore;
import com.emtdev.tus.core.spi.WriteSession;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadSpec;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.NoSuchFileException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Heap-backed store for tests, demos and the TCK. Keeps every byte in memory and forgets
 * everything on restart: not for production. Remembers terminated ids to answer {@code 410}.
 */
public class InMemoryUploadStore
        implements UploadStore, DeferredLengthSupport, TerminationSupport, ConcatenationSupport, ExpirationSupport,
        com.emtdev.tus.core.spi.DownloadSupport {

    private final ConcurrentHashMap<String, Entry> uploads = new ConcurrentHashMap<>();
    private final Set<String> gone = ConcurrentHashMap.newKeySet();

    @Override
    public UploadInfo create(UploadSpec spec) throws IOException {
        UploadInfo info = new UploadInfo(spec.id(), 0, spec.length(), spec.metadata(), spec.kind(),
                spec.createdAt(), spec.expiresAt());
        if (gone.contains(spec.id()) || uploads.putIfAbsent(spec.id(), new Entry(info)) != null) {
            throw new FileAlreadyExistsException(spec.id());
        }
        return info;
    }

    @Override
    public UploadLookup find(String id) {
        Entry entry = uploads.get(id);
        if (entry != null) {
            return new UploadLookup.Found(entry.info());
        }
        return gone.contains(id) ? new UploadLookup.Gone(id) : new UploadLookup.Missing(id);
    }

    @Override
    public WriteSession openWrite(UploadInfo upload) throws IOException {
        return new Session(entry(upload.id()), upload.offset());
    }

    @Override
    public UploadInfo declareLength(UploadInfo upload, long length) throws IOException {
        Entry entry = entry(upload.id());
        synchronized (entry) {
            entry.info = entry.info.withLength(length);
            return entry.info;
        }
    }

    @Override
    public void terminate(UploadInfo upload) {
        gone.add(upload.id());
        uploads.remove(upload.id());
    }

    @Override
    public UploadInfo concatenate(UploadSpec finalUpload, List<UploadInfo> partials) throws IOException {
        ByteArrayOutputStream joined = new ByteArrayOutputStream();
        for (UploadInfo partial : partials) {
            byte[] bytes = content(partial.id()).orElseThrow(() -> new NoSuchFileException(partial.id()));
            joined.write(bytes, 0, (int) partial.length().orElseThrow());
        }
        long length = joined.size();
        UploadInfo info = new UploadInfo(finalUpload.id(), length, OptionalLong.of(length), finalUpload.metadata(),
                finalUpload.kind(), finalUpload.createdAt(), finalUpload.expiresAt());
        Entry entry = new Entry(info);
        joined.writeTo(entry.data);
        if (gone.contains(info.id()) || uploads.putIfAbsent(info.id(), entry) != null) {
            throw new FileAlreadyExistsException(info.id());
        }
        return info;
    }

    @Override
    public boolean supportsUnfinishedPartials() {
        return true;
    }

    @Override
    public UploadInfo createUnfinishedFinal(UploadSpec finalUpload) throws IOException {
        return create(finalUpload);
    }

    @Override
    public List<UploadInfo> unfinishedFinalsOf(String partialId) {
        List<UploadInfo> finals = new ArrayList<>();
        for (Entry entry : uploads.values()) {
            UploadInfo info = entry.info();
            if (!info.isComplete() && info.kind() instanceof UploadKind.Final fin
                    && fin.partialIds().contains(partialId)) {
                finals.add(info);
            }
        }
        return finals;
    }

    @Override
    public UploadInfo assembleFinal(UploadInfo unfinishedFinal, List<UploadInfo> partials) throws IOException {
        Entry entry = entry(unfinishedFinal.id());
        ByteArrayOutputStream joined = new ByteArrayOutputStream();
        for (UploadInfo partial : partials) {
            byte[] bytes = content(partial.id()).orElseThrow(() -> new NoSuchFileException(partial.id()));
            joined.write(bytes, 0, (int) partial.length().orElseThrow());
        }
        synchronized (entry) {
            entry.data.reset();
            joined.writeTo(entry.data);
            long length = joined.size();
            entry.info = new UploadInfo(entry.info.id(), length, OptionalLong.of(length), entry.info.metadata(),
                    entry.info.kind(), entry.info.createdAt(), entry.info.expiresAt());
            return entry.info;
        }
    }

    @Override
    public UploadInfo updateExpiration(UploadInfo upload, Optional<Instant> expiresAt) throws IOException {
        Entry entry = entry(upload.id());
        synchronized (entry) {
            entry.info = entry.info.withExpiresAt(expiresAt);
            return entry.info;
        }
    }

    @Override
    public List<UploadInfo> findExpired(Instant now, int limit) {
        List<UploadInfo> expired = new ArrayList<>();
        for (Entry entry : uploads.values()) {
            UploadInfo info = entry.info();
            if (expired.size() < limit && !info.isComplete()
                    && info.expiresAt().filter(e -> !e.isAfter(now)).isPresent()) {
                expired.add(info);
            }
        }
        return expired;
    }

    @Override
    public void expire(UploadInfo upload) {
        terminate(upload);
    }

    @Override
    public java.io.InputStream openContent(UploadInfo upload, long from, long length) throws IOException {
        byte[] bytes = content(upload.id()).orElseThrow(() -> new NoSuchFileException(upload.id()));
        return new java.io.ByteArrayInputStream(bytes, (int) from, (int) length);
    }

    /** Committed bytes of an upload. */
    public Optional<byte[]> content(String id) {
        Entry entry = uploads.get(id);
        if (entry == null) {
            return Optional.empty();
        }
        synchronized (entry) {
            return Optional.of(entry.data.toByteArray());
        }
    }

    private Entry entry(String id) throws NoSuchFileException {
        Entry entry = uploads.get(id);
        if (entry == null) {
            throw new NoSuchFileException(id);
        }
        return entry;
    }

    private static final class Entry {
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        UploadInfo info; // guarded by this

        Entry(UploadInfo info) {
            this.info = info;
        }

        synchronized UploadInfo info() {
            return info;
        }
    }

    private static final class Session implements WriteSession {

        private final Entry entry;
        private final long startOffset;
        private final ByteArrayOutputStream staged = new ByteArrayOutputStream();
        private boolean done;

        Session(Entry entry, long startOffset) {
            this.entry = entry;
            this.startOffset = startOffset;
        }

        @Override
        public void write(ByteBuffer data) throws IOException {
            if (done) {
                throw new IOException("Write session already finished");
            }
            byte[] copy = new byte[data.remaining()];
            data.get(copy);
            staged.write(copy);
        }

        @Override
        public long commit() throws IOException {
            if (done) {
                throw new IOException("Write session already finished");
            }
            done = true;
            synchronized (entry) {
                if (entry.info.offset() != startOffset) {
                    throw new IOException("Concurrent modification of upload " + entry.info.id());
                }
                byte[] bytes = staged.toByteArray();
                entry.data.write(bytes, 0, bytes.length);
                entry.info = entry.info.withOffset(startOffset + bytes.length);
                return entry.info.offset();
            }
        }

        @Override
        public void abort() {
            done = true;
            staged.reset();
        }

        @Override
        public void close() {
            if (!done) {
                abort();
            }
        }
    }
}
