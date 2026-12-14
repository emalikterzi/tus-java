package com.emtdev.tus.store.file;

import com.emtdev.tus.core.spi.UploadLookup;
import com.emtdev.tus.core.spi.WriteSession;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadMetadata;
import com.emtdev.tus.core.upload.UploadSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** File-store specifics beyond the TCK. */
class FileUploadStoreTest {

    @TempDir
    Path directory;

    static UploadSpec spec(String id, long length) {
        return new UploadSpec(id, OptionalLong.of(length), UploadMetadata.empty(), UploadKind.REGULAR,
                Instant.EPOCH, Optional.empty());
    }

    @Test
    void stateSurvivesARestart() throws Exception {
        FileUploadStore first = new FileUploadStore(directory);
        UploadInfo upload = first.create(spec("abc", 10));
        try (WriteSession session = first.openWrite(upload)) {
            session.write(ByteBuffer.wrap("hello".getBytes(StandardCharsets.US_ASCII)));
            session.commit();
        }

        FileUploadStore restarted = new FileUploadStore(directory);

        assertThat(((UploadLookup.Found) restarted.find("abc")).upload().offset()).isEqualTo(5);
    }

    @Test
    void bytesPastTheCommittedOffsetAreDroppedOnTheNextWrite() throws Exception {
        FileUploadStore store = new FileUploadStore(directory);
        UploadInfo upload = store.create(spec("abc", 10));
        // a crash after writing data but before the offset moved
        Files.write(store.dataPath("abc"), "garbage".getBytes(StandardCharsets.US_ASCII), StandardOpenOption.APPEND);

        try (WriteSession session = store.openWrite(upload)) {
            session.write(ByteBuffer.wrap("ok".getBytes(StandardCharsets.US_ASCII)));
            session.commit();
        }

        assertThat(Files.readString(store.dataPath("abc"))).isEqualTo("ok");
    }

    /** A5: without fsync a power loss can keep the state but lose data; the offset follows the data. */
    @Test
    void offsetIsLoweredWhenTheDataFileIsShorterThanTheState() throws Exception {
        FileUploadStore store = new FileUploadStore(directory, false);
        UploadInfo upload = store.create(spec("abc", 10));
        try (WriteSession session = store.openWrite(upload)) {
            session.write(ByteBuffer.wrap("hello".getBytes(StandardCharsets.US_ASCII)));
            session.commit();
        }
        try (var channel = java.nio.channels.FileChannel.open(store.dataPath("abc"), StandardOpenOption.WRITE)) {
            channel.truncate(2); // the last 3 bytes never reached the disk
        }

        UploadInfo found = ((UploadLookup.Found) store.find("abc")).upload();
        try (WriteSession session = store.openWrite(found)) {
            session.write(ByteBuffer.wrap("llo worl".getBytes(StandardCharsets.US_ASCII))); // the client resends from 2
            session.commit();
        }

        assertThat(found.offset()).isEqualTo(2);
        assertThat(Files.readString(store.dataPath("abc"))).isEqualTo("hello worl").doesNotContain("\u0000");
    }

    @Test
    void terminatedIdsAreRememberedAndCannotBeReused() throws Exception {
        FileUploadStore store = new FileUploadStore(directory);
        UploadInfo upload = store.create(spec("abc", 10));

        store.terminate(upload);

        assertThat(store.find("abc")).isInstanceOf(UploadLookup.Gone.class);
        assertThat(Files.exists(store.dataPath("abc"))).isFalse();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> store.create(spec("abc", 1)))
                .isInstanceOf(java.io.IOException.class);
    }

    @Test
    void layoutCanBeCustomized() throws Exception {
        FileUploadStore sharded = new FileUploadStore(directory) {
            @Override
            public Path dataPath(String id) {
                return directory.resolve("data").resolve(id);
            }
        };
        Files.createDirectories(directory.resolve("data"));

        sharded.create(spec("abc", 0));

        assertThat(directory.resolve("data").resolve("abc")).exists();
    }

    // ------------------------------------------------------------ DownloadSupport

    static UploadInfo completeUpload(FileUploadStore store, String id, String content) throws Exception {
        byte[] bytes = content.getBytes(StandardCharsets.US_ASCII);
        UploadInfo upload = store.create(spec(id, bytes.length));
        try (WriteSession session = store.openWrite(upload)) {
            session.write(ByteBuffer.wrap(bytes));
            session.commit();
        }
        return ((UploadLookup.Found) store.find(id)).upload();
    }

    static String read(java.io.InputStream in) throws java.io.IOException {
        try (in) {
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
        }
    }

    @Test
    void openContentReadsTheWholeUpload() throws Exception {
        FileUploadStore store = new FileUploadStore(directory);
        UploadInfo upload = completeUpload(store, "abc", "hello world");

        assertThat(read(store.openContent(upload, 0, 11))).isEqualTo("hello world");
    }

    @Test
    void openContentReadsARange() throws Exception {
        FileUploadStore store = new FileUploadStore(directory);
        UploadInfo upload = completeUpload(store, "abc", "hello world");

        assertThat(read(store.openContent(upload, 6, 5))).isEqualTo("world");
        assertThat(read(store.openContent(upload, 2, 3))).isEqualTo("llo");
        assertThat(read(store.openContent(upload, 11, 0))).isEmpty();
        try (java.io.InputStream in = store.openContent(upload, 0, 5)) {
            assertThat(in.skip(1)).isEqualTo(1);
            assertThat(in.read()).isEqualTo('e');
            assertThat(in.available()).isEqualTo(3);
            assertThat(new String(in.readAllBytes(), StandardCharsets.US_ASCII)).isEqualTo("llo");
            assertThat(in.read()).isEqualTo(-1);
        }
    }

    @Test
    void openContentRefusesIncompleteUploadsAndOutOfRangeReads() throws Exception {
        FileUploadStore store = new FileUploadStore(directory);
        UploadInfo incomplete = store.create(spec("part", 10));
        UploadInfo complete = completeUpload(store, "abc", "hello");

        assertThatThrownBy(() -> store.openContent(incomplete, 0, 0)).isInstanceOf(java.io.IOException.class);
        assertThatThrownBy(() -> store.openContent(complete, 3, 3)).isInstanceOf(java.io.IOException.class);
        assertThatThrownBy(() -> store.openContent(complete, -1, 1)).isInstanceOf(java.io.IOException.class);
        store.terminate(complete);
        assertThatThrownBy(() -> store.openContent(complete, 0, 5)).isInstanceOf(NoSuchFileException.class);
    }

    // ------------------------------------------------------------ hardening

    @Test
    void worksWithDirectorySyncOnAndOff() throws Exception {
        for (boolean sync : new boolean[]{true, false}) {
            Path dir = directory.resolve("sync-" + sync);
            List<Path> synced = new ArrayList<>();
            FileUploadStore store = new FileUploadStore(FileUploadStore.builder(dir).syncDirectories(sync)) {
                @Override
                protected void syncDirectory(Path d) {
                    synced.add(d);
                    super.syncDirectory(d);
                }
            };
            UploadInfo upload = completeUpload(store, "abc", "hello");
            store.terminate(upload);

            assertThat(store.find("abc")).isInstanceOf(UploadLookup.Gone.class);
            if (sync) {
                assertThat(synced).contains(dir.toAbsolutePath());
            } else {
                assertThat(synced).isEmpty();
            }
        }
    }

    @Test
    void noDirectorySyncWithoutSyncOnCommit() throws Exception {
        List<Path> synced = new ArrayList<>();
        FileUploadStore store = new FileUploadStore(FileUploadStore.builder(directory).syncOnCommit(false)) {
            @Override
            protected void syncDirectory(Path d) {
                synced.add(d);
            }
        };

        completeUpload(store, "abc", "hello");

        assertThat(synced).isEmpty();
    }

    @Test
    void staleTempFilesAreRemovedOnStartAndOnTermination() throws Exception {
        Path stale = directory.resolve("old.info.tmp");
        Path fresh = directory.resolve("new.info.tmp");
        Files.write(stale, new byte[]{1});
        Files.write(fresh, new byte[]{1});
        Files.setLastModifiedTime(stale, java.nio.file.attribute.FileTime.from(Instant.now().minus(Duration.ofDays(1))));

        FileUploadStore store = new FileUploadStore(directory);

        assertThat(stale).doesNotExist();
        assertThat(fresh).exists(); // may belong to a write in progress of another instance
        UploadInfo upload = store.create(spec("abc", 10));
        Files.write(directory.resolve("abc.info.tmp"), new byte[]{1}); // crash between write and rename
        store.terminate(upload);
        assertThat(directory.resolve("abc.info.tmp")).doesNotExist();
        assertThat(store.removeStaleTempFiles(Duration.ZERO)).isEqualTo(1);
        assertThat(fresh).doesNotExist();
    }

    @Test
    void startUpCleanupCanBeDisabled() throws Exception {
        Path stale = directory.resolve("old.info.tmp");
        Files.write(stale, new byte[]{1});
        Files.setLastModifiedTime(stale, java.nio.file.attribute.FileTime.from(Instant.now().minus(Duration.ofDays(1))));

        FileUploadStore.builder(directory).staleTempFileAge(null).build();

        assertThat(stale).exists();
    }

    @Test
    void aStaleTempFileDoesNotBreakTheNextStateWrite() throws Exception {
        FileUploadStore store = new FileUploadStore(directory);
        UploadInfo upload = store.create(spec("abc", 10));
        Files.write(directory.resolve("abc.info.tmp"), new byte[100]); // longer garbage than the state

        try (WriteSession session = store.openWrite(upload)) {
            session.write(ByteBuffer.wrap("hi".getBytes(StandardCharsets.US_ASCII)));
            session.commit();
        }

        assertThat(((UploadLookup.Found) new FileUploadStore(directory).find("abc")).upload().offset()).isEqualTo(2);
    }

    @Test
    void aDirectoryDeletedAtRuntimeIsRecreated() throws Exception {
        Path dir = directory.resolve("uploads");
        FileUploadStore store = new FileUploadStore(dir);
        completeUpload(store, "old", "x");
        deleteRecursively(dir);

        UploadInfo upload = completeUpload(store, "abc", "hello");

        assertThat(upload.offset()).isEqualTo(5);
        assertThat(store.find("old")).isInstanceOf(UploadLookup.Missing.class);
        deleteRecursively(dir);
        store.terminate(upload); // the tombstone needs the directory too
        assertThat(store.find("abc")).isInstanceOf(UploadLookup.Gone.class);
    }

    @Test
    void configuredPermissionsAreApplied() throws Exception {
        assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Set<PosixFilePermission> files = PosixFilePermissions.fromString("rw-r-----");
        Set<PosixFilePermission> dirs = PosixFilePermissions.fromString("rwxr-x---");
        Path dir = directory.resolve("a").resolve("b");
        FileUploadStore store = FileUploadStore.builder(dir).filePermissions(files).directoryPermissions(dirs).build();

        UploadInfo upload = completeUpload(store, "abc", "hello");
        store.createUnfinishedFinal(new UploadSpec("fin", OptionalLong.empty(), UploadMetadata.empty(),
                new UploadKind.Final(List.of("p1"), "final;/files/p1"), Instant.EPOCH, Optional.empty()));
        store.terminate(upload);

        assertThat(Files.getPosixFilePermissions(dir)).isEqualTo(dirs);
        assertThat(Files.getPosixFilePermissions(dir.getParent())).isEqualTo(dirs);
        assertThat(Files.getPosixFilePermissions(dir.resolve("p1.awaiting"))).isEqualTo(dirs);
        assertThat(Files.getPosixFilePermissions(dir.resolve("p1.awaiting").resolve("fin"))).isEqualTo(files);
        assertThat(Files.getPosixFilePermissions(dir.resolve("fin.bin"))).isEqualTo(files);
        assertThat(Files.getPosixFilePermissions(dir.resolve("fin.info"))).isEqualTo(files);
        assertThat(Files.getPosixFilePermissions(dir.resolve("abc.gone"))).isEqualTo(files);
    }

    @Test
    void oldTombstonesCanBeRemoved() throws Exception {
        java.util.concurrent.atomic.AtomicReference<Instant> now = new java.util.concurrent.atomic.AtomicReference<>(Instant.now());
        java.time.Clock clock = new java.time.Clock() {
            @Override
            public java.time.ZoneId getZone() {
                return java.time.ZoneOffset.UTC;
            }

            @Override
            public java.time.Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        FileUploadStore store = FileUploadStore.builder(directory).clock(clock).build();
        store.terminate(store.create(spec("old", 1)));
        store.terminate(store.create(spec("new", 1)));
        Files.setLastModifiedTime(store.tombstonePath("old"),
                java.nio.file.attribute.FileTime.from(now.get().minus(Duration.ofDays(30))));

        int removed = store.removeTombstonesOlderThan(Duration.ofDays(7));

        assertThat(removed).isEqualTo(1);
        assertThat(store.find("old")).isInstanceOf(UploadLookup.Missing.class); // 404 from now on
        assertThat(store.find("new")).isInstanceOf(UploadLookup.Gone.class);
        now.set(now.get().plus(Duration.ofDays(8)));
        assertThat(store.removeTombstonesOlderThan(Duration.ofDays(7))).isEqualTo(1);
        assertThat(store.find("new")).isInstanceOf(UploadLookup.Missing.class);
    }

    @Test
    void builderKeepsTheDefaultsOfThePlainConstructor() throws Exception {
        FileUploadStore store = FileUploadStore.builder(directory).build();

        assertThat(store.directory()).isEqualTo(directory);
        UploadInfo upload = completeUpload(store, "abc", "hello");
        assertThat(upload.isComplete()).isTrue();
    }

    static void deleteRecursively(Path dir) throws java.io.IOException {
        try (var paths = Files.walk(dir)) {
            for (Path p : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}
