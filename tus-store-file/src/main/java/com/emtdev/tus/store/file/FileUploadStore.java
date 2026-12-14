package com.emtdev.tus.store.file;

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
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Stores uploads in a local (or mounted) directory.
 * <p>
 * Layout per upload: {@code <id>.bin} holds the bytes, {@code <id>.info} the state (replaced
 * atomically through {@code <id>.info.tmp}), {@code <id>.gone} marks a terminated or expired upload
 * so the server can answer {@code 410}, and the directory {@code <id>.awaiting/} holds one empty
 * marker file per unfinished final waiting for that partial ({@code concatenation-unfinished});
 * markers are created atomically and idempotently, so a crash can never corrupt the index. Override
 * the {@code *Path} methods to change the layout, e.g. to shard directories.
 * <p>
 * Writes go straight to the data file at the committed offset. A commit forces the data to disk
 * (unless disabled) before the offset in {@code .info} moves, so a crash never reports bytes that
 * are not stored; with {@link Builder#syncDirectories directory sync} the directory entries created
 * or renamed are forced too. Bytes past the committed offset (an aborted or crashed write) are cut
 * away when the next write opens.
 * <p>
 * If the directory disappears at runtime it is recreated as soon as a file must be created in it.
 * Uploads that were inside it are gone, of course.
 * <p>
 * Locking is the core's job ({@code UploadLocker}). Several server instances or JVMs on a shared
 * directory need a cross-process locker such as {@link FileUploadLocker}.
 * <p>
 * Configure with {@link #builder(Path)}; the plain constructors remain for the common cases.
 */
public class FileUploadStore implements UploadStore, DeferredLengthSupport, TerminationSupport,
        ConcatenationSupport, ExpirationSupport, DownloadSupport {

    private static final System.Logger LOG = System.getLogger(FileUploadStore.class.getName());

    /** Default minimum age of a {@code .info.tmp} file before the start-up cleanup removes it. */
    public static final Duration DEFAULT_STALE_TEMP_FILE_AGE = Duration.ofHours(1);

    private static final String TEMP_SUFFIX = ".tmp";

    private final Path directory;
    private final boolean syncOnCommit;
    private final boolean syncDirectories;
    private final Set<PosixFilePermission> filePermissions;
    private final Set<PosixFilePermission> directoryPermissions;
    private final Clock clock;
    private final boolean posix;
    private final AtomicBoolean directorySyncWarned = new AtomicBoolean();

    /** A store in {@code directory} with every default (see {@link Builder}). */
    public FileUploadStore(Path directory) throws IOException {
        this(builder(directory));
    }

    /**
     * @param syncOnCommit force data to disk on every commit. Turning it off is faster, but a
     *                     power loss may then lose bytes the server already acknowledged.
     */
    public FileUploadStore(Path directory, boolean syncOnCommit) throws IOException {
        this(builder(directory).syncOnCommit(syncOnCommit));
    }

    /**
     * Creates the store from a builder; for subclasses, which pass their own configured
     * {@link Builder}. Creates the directory if needed and removes stale {@code .info.tmp} files in
     * it (see {@link Builder#staleTempFileAge}).
     */
    protected FileUploadStore(Builder builder) throws IOException {
        Objects.requireNonNull(builder, "builder");
        this.syncOnCommit = builder.syncOnCommit;
        this.syncDirectories = builder.syncDirectories;
        this.filePermissions = builder.filePermissions;
        this.directoryPermissions = builder.directoryPermissions;
        this.clock = builder.clock;
        this.posix = builder.directory.getFileSystem().supportedFileAttributeViews().contains("posix");
        this.directory = builder.directory;
        createBaseDirectory(directory, posix ? directoryPermissions : null); // no overridable hooks here
        if (builder.staleTempFileAge != null) {
            // the base directory, not infoDirectory(): overridable methods must not run in a constructor
            removeStaleTempFiles(directory, builder.staleTempFileAge);
        }
    }

    /** Starts configuring a store in {@code directory}. */
    public static Builder builder(Path directory) {
        return new Builder(directory);
    }

    /** The base directory of this store. */
    public Path directory() {
        return directory;
    }

    // ------------------------------------------------------------ layout (override to customize)

    /** File with the upload's bytes; complete once the upload is complete. */
    public Path dataPath(String id) {
        return directory.resolve(id + ".bin");
    }

    protected Path infoPath(String id) {
        return directory.resolve(id + ".info");
    }

    /** Temporary file the next state is written to before it is renamed over {@link #infoPath}. */
    protected Path infoTempPath(String id) {
        Path target = infoPath(id);
        return target.resolveSibling(target.getFileName() + TEMP_SUFFIX);
    }

    protected Path tombstonePath(String id) {
        return directory.resolve(id + ".gone");
    }

    /** Directory of marker files, one per unfinished final waiting for the partial {@code id}. */
    protected Path awaitingPath(String id) {
        return directory.resolve(id + ".awaiting");
    }

    /** Directory scanned by {@link #findExpired}; must contain every {@link #infoPath}. */
    protected Path infoDirectory() {
        return directory;
    }

    /**
     * Directory scanned by {@link #removeTombstonesOlderThan}; must contain every
     * {@link #tombstonePath}, whose file names end with {@code .gone}.
     */
    protected Path tombstoneDirectory() {
        return directory;
    }

    // ------------------------------------------------------------ UploadStore

    @Override
    public UploadInfo create(UploadSpec spec) throws IOException {
        String id = spec.id();
        if (Files.exists(tombstonePath(id))) {
            throw new FileAlreadyExistsException(tombstonePath(id).toString());
        }
        Path data = dataPath(id);
        inParentDirectory(data, () -> Files.createFile(data)); // atomic claim of the id
        UploadInfo info = new UploadInfo(id, 0, spec.length(), spec.metadata(), spec.kind(), spec.createdAt(),
                spec.expiresAt());
        try {
            applyPermissions(data, false);
            syncParentUnlessSameAs(data, infoPath(id)); // writeInfo syncs the info's directory
            writeInfo(info);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(data);
            throw e;
        }
        return info;
    }

    @Override
    public UploadLookup find(String id) throws IOException {
        Optional<UploadInfo> info = readInfo(id);
        if (info.isPresent()) {
            return new UploadLookup.Found(checkDataLength(info.get()));
        }
        return Files.exists(tombstonePath(id)) ? new UploadLookup.Gone(id) : new UploadLookup.Missing(id);
    }

    @Override
    public WriteSession openWrite(UploadInfo upload) throws IOException {
        UploadInfo current = readInfo(upload.id()).orElseThrow(() -> new NoSuchFileException(upload.id()));
        if (current.offset() != upload.offset()) {
            throw new IOException("Upload " + upload.id() + " is at offset " + current.offset()
                    + ", not " + upload.offset());
        }
        FileChannel channel = FileChannel.open(dataPath(upload.id()), StandardOpenOption.WRITE);
        try {
            channel.truncate(current.offset()); // drop bytes of an earlier aborted or crashed write
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
        return new Session(current, channel);
    }

    // ------------------------------------------------------------ capabilities

    @Override
    public UploadInfo declareLength(UploadInfo upload, long length) throws IOException {
        UploadInfo current = readInfo(upload.id()).orElseThrow(() -> new NoSuchFileException(upload.id()));
        UploadInfo updated = current.withLength(length);
        writeInfo(updated);
        return updated;
    }

    @Override
    public void terminate(UploadInfo upload) throws IOException {
        String id = upload.id();
        Path tombstone = tombstonePath(id);
        inParentDirectory(tombstone, () -> Files.write(tombstone, new byte[0])); // first: the id must never be reused
        applyPermissions(tombstone, false);
        syncParents(tombstone);
        Files.deleteIfExists(infoPath(id));
        Files.deleteIfExists(infoTempPath(id));
        Files.deleteIfExists(dataPath(id));
        deleteMarkers(awaitingPath(id));
        syncParents(infoPath(id), dataPath(id)); // a lost delete would bring the upload back after a crash
    }

    @Override
    public UploadInfo concatenate(UploadSpec finalUpload, List<UploadInfo> partials) throws IOException {
        String id = finalUpload.id();
        if (Files.exists(tombstonePath(id))) {
            throw new FileAlreadyExistsException(tombstonePath(id).toString());
        }
        Path target = dataPath(id);
        long total;
        try (FileChannel out = inParentDirectory(target, () -> FileChannel.open(target,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            applyPermissions(target, false);
            total = copyPartials(out, partials);
        } catch (FileAlreadyExistsException e) {
            throw e; // not ours to delete
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(target);
            throw e;
        }
        syncParentUnlessSameAs(target, infoPath(id));
        UploadInfo info = new UploadInfo(id, total, OptionalLong.of(total), finalUpload.metadata(), finalUpload.kind(),
                finalUpload.createdAt(), finalUpload.expiresAt());
        writeInfo(info);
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
            Path markers = awaitingPath(partialId);
            createDirectoriesIfMissing(markers);
            Path marker = markers.resolve(finalUpload.id());
            try {
                inParentDirectory(marker, () -> Files.createFile(marker));
                applyPermissions(marker, false);
            } catch (FileAlreadyExistsException e) {
                // idempotent
            }
            syncParents(marker, markers);
        }
        return create(finalUpload);
    }

    @Override
    public List<UploadInfo> unfinishedFinalsOf(String partialId) throws IOException {
        List<UploadInfo> finals = new ArrayList<>();
        try (DirectoryStream<Path> markers = Files.newDirectoryStream(awaitingPath(partialId))) {
            for (Path marker : markers) {
                readInfo(marker.getFileName().toString()).filter(info -> !info.isComplete()).ifPresent(finals::add);
            }
        } catch (NoSuchFileException e) {
            return List.of();
        }
        return finals;
    }

    @Override
    public UploadInfo assembleFinal(UploadInfo unfinishedFinal, List<UploadInfo> partials) throws IOException {
        long total;
        try (FileChannel out = FileChannel.open(dataPath(unfinishedFinal.id()), StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            total = copyPartials(out, partials);
        }
        UploadInfo current = readInfo(unfinishedFinal.id()).orElseThrow(() -> new NoSuchFileException(unfinishedFinal.id()));
        UploadInfo assembled = new UploadInfo(current.id(), total, OptionalLong.of(total), current.metadata(),
                current.kind(), current.createdAt(), current.expiresAt());
        writeInfo(assembled);
        return assembled;
    }

    private static void deleteMarkers(Path markers) throws IOException {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(markers)) {
            for (Path file : files) {
                Files.deleteIfExists(file);
            }
        } catch (NoSuchFileException e) {
            return;
        }
        Files.deleteIfExists(markers);
    }

    private long copyPartials(FileChannel out, List<UploadInfo> partials) throws IOException {
        long total = 0;
        for (UploadInfo partial : partials) {
            long length = partial.length().orElseThrow();
            try (FileChannel in = FileChannel.open(dataPath(partial.id()), StandardOpenOption.READ)) {
                if (in.size() < length) {
                    throw new IOException("Partial upload " + partial.id() + " is shorter than its length");
                }
                long copied = 0;
                while (copied < length) {
                    copied += in.transferTo(copied, length - copied, out);
                }
            }
            total += length;
        }
        if (syncOnCommit) {
            out.force(false);
        }
        return total;
    }

    @Override
    public UploadInfo updateExpiration(UploadInfo upload, Optional<Instant> expiresAt) throws IOException {
        UploadInfo current = readInfo(upload.id()).orElseThrow(() -> new NoSuchFileException(upload.id()));
        UploadInfo updated = current.withExpiresAt(expiresAt);
        writeInfo(updated);
        return updated;
    }

    @Override
    public List<UploadInfo> findExpired(Instant now, int limit) throws IOException {
        List<UploadInfo> expired = new ArrayList<>();
        try (DirectoryStream<Path> infos = Files.newDirectoryStream(infoDirectory(), "*.info")) {
            for (Path path : infos) {
                if (expired.size() >= limit) {
                    break;
                }
                UploadInfo info;
                try {
                    info = UploadInfoCodec.decode(Files.readAllBytes(path)).upload();
                } catch (NoSuchFileException e) {
                    continue; // removed meanwhile
                }
                if (!info.isComplete() && info.expiresAt().filter(e -> !e.isAfter(now)).isPresent()) {
                    expired.add(info);
                }
            }
        }
        return expired;
    }

    @Override
    public void expire(UploadInfo upload) throws IOException {
        terminate(upload);
    }

    /**
     * Streams bytes {@code [from, from + length)} of a complete upload straight from
     * {@link #dataPath}. The state is re-read, so an upload that is incomplete, unknown or terminated
     * fails with an {@link IOException} ({@link NoSuchFileException} when it does not exist), as does
     * a range outside the upload.
     */
    @Override
    public InputStream openContent(UploadInfo upload, long from, long length) throws IOException {
        String id = upload.id();
        UploadInfo current = readInfo(id).orElseThrow(() -> new NoSuchFileException(id));
        if (!current.isComplete()) {
            throw new IOException("Upload " + id + " is not complete");
        }
        long size = current.length().orElseThrow();
        if (from < 0 || length < 0 || from > size || length > size - from) {
            throw new IOException("Range " + from + "+" + length + " is outside upload " + id + " of " + size
                    + " bytes");
        }
        FileChannel channel = FileChannel.open(dataPath(id), StandardOpenOption.READ);
        try {
            if (channel.size() < from + length) {
                throw new IOException("Data file of upload " + id + " is shorter than its length");
            }
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
        return new RangeInputStream(channel, from, from + length);
    }

    // ------------------------------------------------------------ housekeeping

    /**
     * Deletes tombstones ({@code <id>.gone}) last modified more than {@code age} ago. Afterwards
     * those ids answer {@code 404 Not Found} instead of {@code 410 Gone}, and an id could in
     * principle be created again (random ids make that practically impossible). Safe to call while
     * the server runs, also from several instances.
     *
     * @return the number of tombstones deleted
     */
    public int removeTombstonesOlderThan(Duration age) throws IOException {
        return removeOlderThan(tombstoneDirectory(), "*.gone", age);
    }

    /**
     * Deletes {@code .info.tmp} files in {@link #infoDirectory()} last modified more than {@code age}
     * ago. They are left behind only when a process died between writing and renaming a state file;
     * a later state write of the same upload overwrites them anyway, and termination deletes them.
     * Keep {@code age} well above the time one state write takes: on a directory shared by several
     * instances a younger temp file may belong to a write in progress.
     *
     * @return the number of files deleted
     */
    public int removeStaleTempFiles(Duration age) throws IOException {
        return removeStaleTempFiles(infoDirectory(), age);
    }

    private int removeStaleTempFiles(Path dir, Duration age) throws IOException {
        return removeOlderThan(dir, "*.info" + TEMP_SUFFIX, age);
    }

    private int removeOlderThan(Path dir, String glob, Duration age) throws IOException {
        Objects.requireNonNull(age, "age");
        Instant cutoff = clock.instant().minus(age);
        int removed = 0;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, glob)) {
            for (Path file : files) {
                try {
                    if (Files.getLastModifiedTime(file).toInstant().isBefore(cutoff) && Files.deleteIfExists(file)) {
                        removed++;
                    }
                } catch (NoSuchFileException e) {
                    // removed meanwhile
                }
            }
        } catch (NoSuchFileException e) {
            return 0;
        }
        return removed;
    }

    /**
     * The state may claim more bytes than the data file holds: without {@code syncOnCommit} a power
     * loss can keep the renamed state but lose unflushed data. Then the offset is lowered to what is
     * really stored, so the client resends the rest instead of the next write leaving a hole of
     * zeros behind the end of the file.
     */
    private UploadInfo checkDataLength(UploadInfo upload) throws IOException {
        long size;
        try {
            size = Files.size(dataPath(upload.id()));
        } catch (NoSuchFileException e) {
            size = 0;
        }
        if (size >= upload.offset()) {
            return upload;
        }
        LOG.log(System.Logger.Level.WARNING,
                "Upload {0} claims {1} bytes but its data file holds {2}; lowering the offset",
                upload.id(), upload.offset(), size);
        UploadInfo repaired = upload.withOffset(size);
        writeInfo(repaired);
        return repaired;
    }

    // ------------------------------------------------------------ state

    protected Optional<UploadInfo> readInfo(String id) throws IOException {
        try {
            return Optional.of(UploadInfoCodec.decode(Files.readAllBytes(infoPath(id))).upload());
        } catch (NoSuchFileException e) {
            return Optional.empty();
        }
    }

    /**
     * Writes a temp file and renames it over the old state, so readers never see half a file. A
     * stale temp file of the same upload is overwritten.
     */
    protected void writeInfo(UploadInfo info) throws IOException {
        Path target = infoPath(info.id());
        Path temp = infoTempPath(info.id());
        try (FileChannel channel = inParentDirectory(temp, () -> FileChannel.open(temp, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING))) {
            applyPermissions(temp, false);
            ByteBuffer bytes = ByteBuffer.wrap(UploadInfoCodec.encode(info, Map.of()));
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            if (syncOnCommit) {
                channel.force(false);
            }
        }
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        syncParents(target);
    }

    // ------------------------------------------------------------ file system helpers

    /**
     * Forces a directory's entries (files created, renamed or deleted in it) to disk. Called only
     * when both {@code syncOnCommit} and {@code syncDirectories} are on. Platforms that cannot open
     * a directory (Windows) or force it fail with an {@link IOException}; the default logs that once
     * and goes on, since the data and state files themselves are already forced. Override to fail
     * instead, or to use a platform-specific mechanism.
     */
    protected void syncDirectory(Path dir) {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            if (directorySyncWarned.compareAndSet(false, true)) {
                LOG.log(System.Logger.Level.WARNING, "Cannot force directory " + dir + " to disk ("
                        + e + "); directory entries are not synced on this platform", e);
            }
        }
    }

    /**
     * Applies the configured {@link Builder#filePermissions file} or
     * {@link Builder#directoryPermissions directory} permissions to a path this store just created.
     * Does nothing when none are configured or the file system has no POSIX permissions.
     */
    protected void applyPermissions(Path path, boolean isDirectory) throws IOException {
        Set<PosixFilePermission> permissions = isDirectory ? directoryPermissions : filePermissions;
        if (permissions != null && posix) {
            Files.setPosixFilePermissions(path, permissions);
        }
    }

    private void syncParents(Path... files) {
        if (!syncOnCommit || !syncDirectories) {
            return;
        }
        Set<Path> parents = new LinkedHashSet<>();
        for (Path file : files) {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                parents.add(parent);
            }
        }
        parents.forEach(this::syncDirectory);
    }

    private void syncParentUnlessSameAs(Path file, Path other) {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null && !parent.equals(other.toAbsolutePath().getParent())) {
            syncParents(file);
        }
    }

    /** Constructor-safe: creates the base directory and its missing ancestors with the given permissions. */
    private static void createBaseDirectory(Path dir, Set<PosixFilePermission> permissions) throws IOException {
        if (Files.isDirectory(dir)) {
            return;
        }
        Deque<Path> missing = new ArrayDeque<>();
        for (Path p = dir.toAbsolutePath(); p != null && !Files.exists(p); p = p.getParent()) {
            missing.push(p);
        }
        Files.createDirectories(dir);
        if (permissions != null) {
            for (Path created : missing) {
                Files.setPosixFilePermissions(created, permissions);
            }
        }
    }

    /** Creates {@code dir} and missing ancestors, applying directory permissions to each one created. */
    private void createDirectoriesIfMissing(Path dir) throws IOException {
        if (Files.isDirectory(dir)) {
            return;
        }
        Deque<Path> missing = new ArrayDeque<>();
        for (Path p = dir.toAbsolutePath(); p != null && !Files.exists(p); p = p.getParent()) {
            missing.push(p);
        }
        Files.createDirectories(dir);
        for (Path created : missing) {
            applyPermissions(created, true);
        }
        if (!missing.isEmpty()) {
            syncParents(missing.peekFirst());
        }
    }

    /**
     * Runs an action that creates {@code file}; if it fails because the parent directory vanished
     * (deleted at runtime), recreates the directory and tries once more.
     */
    private <T> T inParentDirectory(Path file, IoAction<T> action) throws IOException {
        try {
            return action.run();
        } catch (NoSuchFileException e) {
            Path parent = file.toAbsolutePath().getParent();
            if (parent == null || Files.isDirectory(parent)) {
                throw e;
            }
            LOG.log(System.Logger.Level.WARNING, "Directory {0} is missing; recreating it", parent);
            createDirectoriesIfMissing(parent);
            return action.run();
        }
    }

    @FunctionalInterface
    private interface IoAction<T> {
        T run() throws IOException;
    }

    // ------------------------------------------------------------ builder

    /**
     * Configures a {@link FileUploadStore}. Every option has a production-sensible default.
     */
    public static class Builder {

        private final Path directory;
        private boolean syncOnCommit = true;
        private boolean syncDirectories = true;
        private Set<PosixFilePermission> filePermissions;
        private Set<PosixFilePermission> directoryPermissions;
        private Duration staleTempFileAge = DEFAULT_STALE_TEMP_FILE_AGE;
        private Clock clock = Clock.systemUTC();

        /** @param directory the base directory; created if it does not exist */
        protected Builder(Path directory) {
            this.directory = Objects.requireNonNull(directory, "directory");
        }

        /**
         * Force data and state to disk on every commit (default {@code true}). Turning it off is
         * faster, but a power loss may then lose bytes the server already acknowledged.
         */
        public Builder syncOnCommit(boolean syncOnCommit) {
            this.syncOnCommit = syncOnCommit;
            return this;
        }

        /**
         * Also force the directory after a state rename, file creation, tombstone write or
         * termination (default {@code true}; effective only with {@link #syncOnCommit}). Costs one
         * extra fsync per commit; without it a power loss shortly after a commit may lose the
         * rename on some file systems (the data stays, the offset falls back to the previous state).
         * Ignored, with one warning, where the platform cannot sync directories.
         */
        public Builder syncDirectories(boolean syncDirectories) {
            this.syncDirectories = syncDirectories;
            return this;
        }

        /**
         * POSIX permissions for every file the store creates, set exactly (not filtered by the
         * umask). Default {@code null}: the process umask decides. Ignored on file systems without
         * POSIX permissions.
         */
        public Builder filePermissions(Set<PosixFilePermission> permissions) {
            this.filePermissions = permissions == null ? null : Set.copyOf(permissions);
            return this;
        }

        /**
         * POSIX permissions for every directory the store creates (the base directory and missing
         * ancestors when absent, marker directories). Default {@code null}: the process umask
         * decides. Ignored on file systems without POSIX permissions.
         */
        public Builder directoryPermissions(Set<PosixFilePermission> permissions) {
            this.directoryPermissions = permissions == null ? null : Set.copyOf(permissions);
            return this;
        }

        /**
         * On start, delete {@code .info.tmp} files in the base directory older than this (default
         * 1 hour); {@code null} disables the start-up cleanup. See
         * {@link FileUploadStore#removeStaleTempFiles(Duration)}.
         */
        public Builder staleTempFileAge(Duration age) {
            if (age != null && age.isNegative()) {
                throw new IllegalArgumentException("age must not be negative");
            }
            this.staleTempFileAge = age;
            return this;
        }

        /** Time source for the age of tombstones and temp files (default system UTC). */
        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        /** Creates the store; creates the directory if needed. */
        public FileUploadStore build() throws IOException {
            return new FileUploadStore(this);
        }
    }

    // ------------------------------------------------------------ streams and sessions

    /** Reads a byte range with positional reads; owns and closes the channel. */
    private static final class RangeInputStream extends InputStream {

        private final FileChannel channel;
        private final long end;
        private long position;

        RangeInputStream(FileChannel channel, long from, long end) {
            this.channel = channel;
            this.position = from;
            this.end = end;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                return 0;
            }
            if (position >= end) {
                return -1;
            }
            int n = (int) Math.min(len, end - position);
            int read = channel.read(ByteBuffer.wrap(b, off, n), position);
            if (read < 0) {
                throw new IOException("Data file ended " + (end - position) + " bytes early");
            }
            position += read;
            return read;
        }

        @Override
        public long skip(long n) {
            long skipped = Math.max(0, Math.min(n, end - position));
            position += skipped;
            return skipped;
        }

        @Override
        public int available() {
            return (int) Math.min(Integer.MAX_VALUE, end - position);
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }

    private final class Session implements WriteSession {

        private final UploadInfo upload;
        private final FileChannel channel;
        private long position;
        private boolean finished;

        Session(UploadInfo upload, FileChannel channel) {
            this.upload = upload;
            this.channel = channel;
            this.position = upload.offset();
        }

        @Override
        public void write(ByteBuffer data) throws IOException {
            if (finished) {
                throw new IOException("Write session already finished");
            }
            while (data.hasRemaining()) {
                position += channel.write(data, position);
            }
        }

        @Override
        public long commit() throws IOException {
            if (finished) {
                throw new IOException("Write session already finished");
            }
            finished = true;
            try {
                if (syncOnCommit) {
                    channel.force(false); // data first, then the offset that points at it
                }
                writeInfo(upload.withOffset(position));
                return position;
            } finally {
                channel.close();
            }
        }

        @Override
        public void abort() throws IOException {
            if (finished) {
                return;
            }
            finished = true;
            try {
                channel.truncate(upload.offset());
            } finally {
                channel.close();
            }
        }

        @Override
        public void close() throws IOException {
            abort();
        }
    }
}
