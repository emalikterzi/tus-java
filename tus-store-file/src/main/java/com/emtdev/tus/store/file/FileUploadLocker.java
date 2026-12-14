package com.emtdev.tus.store.file;

import com.emtdev.tus.core.defaults.InMemoryUploadLocker;
import com.emtdev.tus.core.spi.UploadLock;
import com.emtdev.tus.core.spi.UploadLocker;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link UploadLocker} that excludes across processes through OS file locks, for several server
 * instances sharing one directory (a network file system with working locks, e.g. NFSv4) or several
 * JVMs on one host.
 * <p>
 * <b>How it works.</b> A request first takes an in-JVM lock (shared by all {@code FileUploadLocker}s
 * of this JVM by default), then an exclusive {@link FileChannel#tryLock() OS lock} on
 * {@code <dir>/<id>.lock}, retrying every {@link Builder#retryInterval retry interval} until its
 * timeout. The OS drops the lock when the process dies, so a crash never leaves a stale lock.
 * <p>
 * <b>Release requests</b> work like tusd's filelocker: a waiter with {@code requestRelease} creates
 * {@code <id>.stop}; the holder checks for it every {@link Builder#releaseCheckInterval release
 * check interval} and runs its {@code onReleaseRequested} once. A new holder deletes a leftover stop
 * file, and the holder deletes it on release; waiters that still want the lock create it again.
 * Within one JVM release requests go through the in-JVM lock directly. {@code onReleaseRequested}
 * runs on the locker's scheduler thread and should return quickly.
 * <p>
 * <b>Lock files are cleaned up</b> on release (unless {@link Builder#deleteLockFiles disabled}):
 * the holder marks the file dead by writing one byte into it, deletes it, then unlocks. A waiter
 * that locks a non-empty file knows it holds a deleted (or half-deleted) file and starts over;
 * live lock files are always empty. This keeps two processes from ever holding locks on different
 * files under the same name.
 * <p>
 * <b>Requirements and limits.</b> The file system must support {@code fcntl}/{@code flock}-style
 * locks across all hosts (NFS needs lock support, e.g. NFSv4 or NLM; some FUSE and SMB mounts do
 * not lock reliably). On NFS, attribute caching may delay when a holder sees a stop file. Within
 * one JVM, POSIX releases every lock of the process on a file when any descriptor of it is closed;
 * the shared in-JVM lock guarantees only one descriptor per lock file per JVM, so keep the default
 * {@link Builder#localLocker local locker} unless every lock directory is used by one
 * {@code FileUploadLocker} only.
 * <p>
 * Close the locker on shutdown to stop its scheduler thread (a daemon).
 */
public class FileUploadLocker implements UploadLocker, AutoCloseable {

    private static final System.Logger LOG = System.getLogger(FileUploadLocker.class.getName());

    /** Default pause between two lock attempts of a waiter. */
    public static final Duration DEFAULT_RETRY_INTERVAL = Duration.ofMillis(50);

    /** Default pause between two checks of the holder for a stop file. */
    public static final Duration DEFAULT_RELEASE_CHECK_INTERVAL = Duration.ofMillis(250);

    /** One in-JVM lock per lock file, shared by all instances; keys are absolute lock file paths. */
    private static final InMemoryUploadLocker JVM_LOCKS = new InMemoryUploadLocker();

    private static final ByteBuffer DEAD_MARKER = ByteBuffer.wrap(new byte[]{'D'}).asReadOnlyBuffer();

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Path directory;
    private final Duration retryInterval;
    private final Duration releaseCheckInterval;
    private final UploadLocker localLocker;
    private final ScheduledExecutorService scheduler;
    private final boolean ownsScheduler;
    private final boolean deleteLockFiles;
    private final Set<PosixFilePermission> filePermissions;
    private final boolean posix;

    /** A locker with lock files in {@code directory} and every default (see {@link Builder}). */
    public FileUploadLocker(Path directory) throws IOException {
        this(builder(directory));
    }

    /** Creates the locker from a builder; for subclasses. Creates the directory if needed. */
    protected FileUploadLocker(Builder builder) throws IOException {
        Objects.requireNonNull(builder, "builder");
        this.directory = Files.createDirectories(builder.directory).toRealPath();
        this.retryInterval = builder.retryInterval;
        this.releaseCheckInterval = builder.releaseCheckInterval;
        this.localLocker = builder.localLocker != null ? builder.localLocker : JVM_LOCKS;
        this.deleteLockFiles = builder.deleteLockFiles;
        this.filePermissions = builder.filePermissions;
        this.posix = directory.getFileSystem().supportedFileAttributeViews().contains("posix");
        if (builder.scheduler != null) {
            this.scheduler = builder.scheduler;
            this.ownsScheduler = false;
        } else {
            this.scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "tus-file-locker");
                thread.setDaemon(true);
                return thread;
            });
            this.ownsScheduler = true;
        }
    }

    /** Starts configuring a locker whose lock files live in {@code directory}. */
    public static Builder builder(Path directory) {
        return new Builder(directory);
    }

    /** Directory of the lock files (resolved to its real path). */
    public Path directory() {
        return directory;
    }

    /** The lock file of an upload; must be unique per upload and the same in every process. */
    protected Path lockPath(String uploadId) {
        return directory.resolve(uploadId + ".lock");
    }

    /** The file a waiter creates to ask the holder of {@code uploadId} to release. */
    protected Path stopPath(String uploadId) {
        return directory.resolve(uploadId + ".stop");
    }

    /** Key of the in-JVM lock; the absolute lock file path, so lockers sharing a directory agree. */
    protected String localKey(String uploadId) {
        return lockPath(uploadId).toAbsolutePath().normalize().toString();
    }

    @Override
    public Optional<UploadLock> acquire(String uploadId, Duration timeout, boolean requestRelease,
                                        Runnable onReleaseRequested) throws InterruptedException {
        Objects.requireNonNull(uploadId, "uploadId");
        Objects.requireNonNull(onReleaseRequested, "onReleaseRequested");
        long start = System.nanoTime();
        long timeoutNanos = saturatedNanos(timeout);
        Hold hold = new Hold(uploadId, onReleaseRequested);
        Optional<UploadLock> local = localLocker.acquire(localKey(uploadId), timeout, requestRelease,
                hold::releaseRequested);
        if (local.isEmpty()) {
            return Optional.empty();
        }
        hold.local = local.get();
        boolean acquired = false;
        try {
            acquired = lockFile(hold, start, timeoutNanos, requestRelease);
            if (acquired) {
                hold.start();
                return Optional.of(hold);
            }
            return Optional.empty();
        } catch (IOException e) {
            if (Thread.interrupted()) {
                InterruptedException interrupted = new InterruptedException("Interrupted while locking " + uploadId);
                interrupted.initCause(e);
                throw interrupted;
            }
            throw new UncheckedIOException("Cannot lock upload " + uploadId, e);
        } finally {
            if (!acquired) {
                hold.local.close();
            } else if (hold.watcher == null) { // start() failed
                hold.close();
            }
        }
    }

    /** Stops the scheduler if this locker created it. Locks still held stay valid but are no longer asked to release. */
    @Override
    public void close() {
        if (ownsScheduler) {
            scheduler.shutdownNow();
        }
    }

    private boolean lockFile(Hold hold, long start, long timeoutNanos, boolean requestRelease)
            throws IOException, InterruptedException {
        Path lockPath = lockPath(hold.id);
        Path stopPath = stopPath(hold.id);
        boolean askedToStop = false;
        FileChannel channel = null;
        try {
            while (true) {
                boolean retryNow = false;
                if (channel == null) {
                    channel = openLockFile(lockPath);
                }
                if (channel != null) {
                    FileLock lock = tryLock(channel);
                    if (lock != null) {
                        if (channel.size() == 0) {
                            hold.channel = channel;
                            channel = null;
                            return true;
                        }
                        removeIfDead(channel, lockPath); // the file was deleted by its last holder
                        channel.close();
                        channel = null;
                        retryNow = true;
                    }
                }
                if (requestRelease || hold.askedWhileWaiting) {
                    requestStop(stopPath);
                    askedToStop = true;
                }
                long left = timeoutNanos - (System.nanoTime() - start);
                if (left <= 0) {
                    if (askedToStop) {
                        deleteQuietly(stopPath); // nobody here wants it any more; other waiters ask again
                    }
                    return false;
                }
                if (!retryNow) {
                    TimeUnit.NANOSECONDS.sleep(Math.min(left, retryInterval.toNanos()));
                }
            }
        } finally {
            if (channel != null) {
                closeQuietly(channel);
            }
        }
    }

    /** Opens (creating if needed) the lock file, or returns {@code null} if it cannot be opened right now. */
    private FileChannel openLockFile(Path lockPath) throws IOException {
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                FileChannel created = FileChannel.open(lockPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                applyPermissions(lockPath);
                return created;
            } catch (FileAlreadyExistsException e) {
                try {
                    return FileChannel.open(lockPath, StandardOpenOption.WRITE);
                } catch (NoSuchFileException deleted) {
                    // released and deleted in between; create it
                }
            } catch (NoSuchFileException e) {
                Files.createDirectories(lockPath.toAbsolutePath().getParent()); // directory deleted at runtime
            } catch (AccessDeniedException e) {
                return null; // e.g. Windows: deleted but still open elsewhere
            }
        }
        return null;
    }

    private static FileLock tryLock(FileChannel channel) throws IOException {
        try {
            return channel.tryLock();
        } catch (OverlappingFileLockException e) {
            return null; // held by another channel of this JVM (a locker with its own local lock)
        }
    }

    /**
     * Called holding the lock of a non-empty, hence dead, lock file. If the path still names this
     * very file (its last holder died between marking and deleting it), delete the path: nobody can
     * change it meanwhile, since only a holder of this file may delete it and we hold it.
     */
    private static void removeIfDead(FileChannel channel, Path lockPath) {
        try {
            byte[] nonce = new byte[16];
            RANDOM.nextBytes(nonce);
            channel.truncate(0);
            channel.write(ByteBuffer.wrap(nonce), 0);
            byte[] current = Files.readAllBytes(lockPath);
            if (Arrays.equals(current, nonce)) {
                Files.deleteIfExists(lockPath);
            }
        } catch (IOException e) {
            // path gone, replaced or unreadable: nothing to clean up
        }
    }

    private void requestStop(Path stopPath) {
        try {
            Files.createFile(stopPath);
            applyPermissions(stopPath);
        } catch (FileAlreadyExistsException e) {
            // already requested
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "Cannot create stop file " + stopPath, e);
        }
    }

    /**
     * Applies the configured {@link Builder#filePermissions permissions} to a lock or stop file this
     * locker just created; does nothing without POSIX support or configured permissions.
     */
    protected void applyPermissions(Path file) throws IOException {
        if (filePermissions != null && posix) {
            Files.setPosixFilePermissions(file, filePermissions);
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "Cannot delete " + path, e);
        }
    }

    private static void closeQuietly(FileChannel channel) {
        try {
            channel.close();
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "Cannot close lock file", e);
        }
    }

    private static long saturatedNanos(Duration duration) {
        if (duration.isNegative()) {
            return 0;
        }
        try {
            return duration.toNanos();
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
    }

    /** One acquisition: the in-JVM lock, the OS lock and the stop-file watcher. */
    private final class Hold implements UploadLock {

        final String id;
        final Runnable onReleaseRequested;
        final AtomicBoolean fired = new AtomicBoolean();
        final AtomicBoolean closed = new AtomicBoolean();
        volatile UploadLock local;
        volatile FileChannel channel;
        volatile boolean held;
        volatile boolean askedWhileWaiting;
        volatile ScheduledFuture<?> watcher;

        Hold(String id, Runnable onReleaseRequested) {
            this.id = id;
            this.onReleaseRequested = onReleaseRequested;
        }

        /** From the in-JVM lock: another request of this JVM wants the upload. */
        void releaseRequested() {
            askedWhileWaiting = true; // then read held; start() writes held, then reads this flag
            if (held) {
                fire();
            }
        }

        void start() {
            deleteQuietly(stopPath(id)); // a leftover request meant for an earlier holder; waiters ask again
            held = true;
            if (askedWhileWaiting) {
                fire();
            }
            long period = releaseCheckInterval.toNanos();
            watcher = scheduler.scheduleWithFixedDelay(this::checkStopFile, period, period, TimeUnit.NANOSECONDS);
        }

        private void checkStopFile() {
            if (Files.exists(stopPath(id))) {
                fire();
                ScheduledFuture<?> w = watcher;
                if (w != null) {
                    w.cancel(false); // asked once; nothing more to watch
                }
            }
        }

        private void fire() {
            if (!closed.get() && fired.compareAndSet(false, true)) {
                try {
                    onReleaseRequested.run();
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "onReleaseRequested of upload " + id + " failed", e);
                }
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            ScheduledFuture<?> w = watcher;
            if (w != null) {
                w.cancel(false);
            }
            FileChannel c = channel;
            try {
                deleteQuietly(stopPath(id));
                if (deleteLockFiles && c != null) {
                    try {
                        c.write(DEAD_MARKER.duplicate(), 0); // first mark dead, so a waiter on this file starts over
                        Files.deleteIfExists(lockPath(id));
                    } catch (IOException e) {
                        LOG.log(System.Logger.Level.DEBUG, "Cannot remove lock file of upload " + id, e);
                    }
                }
            } finally {
                if (c != null) {
                    closeQuietly(c); // releases the OS lock
                }
                local.close();
            }
        }
    }

    /** Configures a {@link FileUploadLocker}. */
    public static class Builder {

        private final Path directory;
        private Duration retryInterval = DEFAULT_RETRY_INTERVAL;
        private Duration releaseCheckInterval = DEFAULT_RELEASE_CHECK_INTERVAL;
        private UploadLocker localLocker;
        private ScheduledExecutorService scheduler;
        private boolean deleteLockFiles = true;
        private Set<PosixFilePermission> filePermissions;

        /** @param directory directory of the lock files, the same for every process; created if absent */
        protected Builder(Path directory) {
            this.directory = Objects.requireNonNull(directory, "directory");
        }

        /** Pause between two lock attempts while another process holds the lock (default 50 ms). */
        public Builder retryInterval(Duration interval) {
            this.retryInterval = positive(interval, "retryInterval");
            return this;
        }

        /**
         * How often a holder checks for a stop file (default 250 ms; tusd uses 5 s). Shorter means
         * faster takeovers by resuming clients, longer means fewer file system lookups (one per
         * held lock per interval).
         */
        public Builder releaseCheckInterval(Duration interval) {
            this.releaseCheckInterval = positive(interval, "releaseCheckInterval");
            return this;
        }

        /**
         * The in-JVM lock taken before the file lock. Default: one {@link InMemoryUploadLocker}
         * shared by every {@code FileUploadLocker} in the JVM, keyed by {@link #localKey}. Replace
         * it only if no other locker in this JVM uses the same lock files (see the class notes on
         * POSIX lock semantics).
         */
        public Builder localLocker(UploadLocker localLocker) {
            this.localLocker = Objects.requireNonNull(localLocker, "localLocker");
            return this;
        }

        /**
         * Scheduler that polls for stop files and runs {@code onReleaseRequested}. Default: a
         * single daemon thread owned (and shut down on {@link FileUploadLocker#close()}) by the
         * locker. A scheduler given here is not shut down by the locker.
         */
        public Builder scheduler(ScheduledExecutorService scheduler) {
            this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
            return this;
        }

        /**
         * Delete the lock file on every release (default {@code true}). Turn off on file systems
         * that cannot delete open files (Windows) or to save two file operations per lock; then
         * one empty {@code .lock} file stays per upload ever locked.
         */
        public Builder deleteLockFiles(boolean deleteLockFiles) {
            this.deleteLockFiles = deleteLockFiles;
            return this;
        }

        /**
         * POSIX permissions for lock and stop files this locker creates, set exactly. Default
         * {@code null}: the umask decides. Every process must be able to open the files for writing.
         */
        public Builder filePermissions(Set<PosixFilePermission> permissions) {
            this.filePermissions = permissions == null ? null : Set.copyOf(permissions);
            return this;
        }

        /** Creates the locker; creates the directory if needed. */
        public FileUploadLocker build() throws IOException {
            return new FileUploadLocker(this);
        }

        private static Duration positive(Duration value, String name) {
            Objects.requireNonNull(value, name);
            if (value.isNegative() || value.isZero()) {
                throw new IllegalArgumentException(name + " must be positive");
            }
            return value;
        }
    }
}
