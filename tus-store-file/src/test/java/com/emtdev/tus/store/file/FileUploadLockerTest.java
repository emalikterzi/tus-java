package com.emtdev.tus.store.file;

import com.emtdev.tus.core.defaults.InMemoryUploadLocker;
import com.emtdev.tus.core.spi.UploadLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@SuppressWarnings("try") // locks held for their scope only
class FileUploadLockerTest {

    static final Duration SHORT = Duration.ofMillis(300);
    static final Duration LONG = Duration.ofSeconds(10);
    static final Runnable NOTHING = () -> { };

    @TempDir
    Path directory;

    final List<FileUploadLocker> lockers = new ArrayList<>();

    @AfterEach
    void closeLockers() {
        lockers.forEach(FileUploadLocker::close);
    }

    /**
     * A locker standing in for another process inside this JVM: its own in-JVM lock, so exclusion
     * comes from the file lock (the JVM's lock table) and release requests travel through stop files.
     */
    FileUploadLocker separateProcessLocker() throws IOException {
        return track(FileUploadLocker.builder(directory)
                .localLocker(new InMemoryUploadLocker())
                .retryInterval(Duration.ofMillis(10))
                .releaseCheckInterval(Duration.ofMillis(25))
                .build());
    }

    FileUploadLocker track(FileUploadLocker locker) {
        lockers.add(locker);
        return locker;
    }

    @Nested
    class InOneJvm {

        @Test
        void twoLockersOnOneDirectoryExcludeEachOther() throws Exception {
            FileUploadLocker a = separateProcessLocker();
            FileUploadLocker b = separateProcessLocker();

            UploadLock held = a.acquire("u1", LONG, false, NOTHING).orElseThrow();
            Optional<UploadLock> blocked = b.acquire("u1", SHORT, false, NOTHING);
            Optional<UploadLock> other = b.acquire("u2", SHORT, false, NOTHING);
            held.close();
            Optional<UploadLock> afterRelease = b.acquire("u1", SHORT, false, NOTHING);

            assertThat(blocked).isEmpty();
            assertThat(other).isPresent();
            assertThat(afterRelease).isPresent();
            other.get().close();
            afterRelease.get().close();
        }

        @Test
        void requestReleaseReachesTheHolderThroughAStopFile() throws Exception {
            FileUploadLocker a = separateProcessLocker();
            FileUploadLocker b = separateProcessLocker();
            AtomicReference<UploadLock> held = new AtomicReference<>();
            AtomicInteger asked = new AtomicInteger();
            held.set(a.acquire("u1", LONG, false, () -> {
                asked.incrementAndGet();
                held.get().close();
            }).orElseThrow());

            Optional<UploadLock> taken = b.acquire("u1", LONG, true, NOTHING);

            assertThat(taken).isPresent();
            assertThat(asked).hasValue(1);
            taken.get().close();
            assertThat(directory.resolve("u1.stop")).doesNotExist();
        }

        @Test
        void withoutRequestReleaseTheHolderIsNotAsked() throws Exception {
            FileUploadLocker a = separateProcessLocker();
            FileUploadLocker b = separateProcessLocker();
            AtomicInteger asked = new AtomicInteger();
            UploadLock held = a.acquire("u1", LONG, false, asked::incrementAndGet).orElseThrow();

            Optional<UploadLock> blocked = b.acquire("u1", Duration.ofMillis(200), false, NOTHING);
            Thread.sleep(100); // longer than the holder's check interval

            assertThat(blocked).isEmpty();
            assertThat(asked).hasValue(0);
            assertThat(directory.resolve("u1.stop")).doesNotExist();
            held.close();
        }

        @Test
        void aTimedOutRequesterWithdrawsItsStopFile() throws Exception {
            FileUploadLocker a = separateProcessLocker();
            FileUploadLocker b = separateProcessLocker();
            AtomicInteger asked = new AtomicInteger();
            UploadLock held = a.acquire("u1", LONG, false, asked::incrementAndGet).orElseThrow(); // ignores requests

            Optional<UploadLock> blocked = b.acquire("u1", SHORT, true, NOTHING);

            assertThat(blocked).isEmpty();
            assertThat(asked).hasValue(1); // asked exactly once although the waiter kept asking
            assertThat(directory.resolve("u1.stop")).doesNotExist();
            held.close();
        }

        @Test
        void lockFilesAreRemovedOnRelease() throws Exception {
            FileUploadLocker locker = separateProcessLocker();

            locker.acquire("u1", LONG, false, NOTHING).orElseThrow().close();

            try (var files = Files.list(directory)) {
                assertThat(files).isEmpty();
            }
        }

        @Test
        void lockFilesStayWhenDeletionIsOff() throws Exception {
            FileUploadLocker locker = track(FileUploadLocker.builder(directory).deleteLockFiles(false).build());

            locker.acquire("u1", LONG, false, NOTHING).orElseThrow().close();
            UploadLock again = locker.acquire("u1", SHORT, false, NOTHING).orElseThrow();

            assertThat(directory.resolve("u1.lock")).exists().isEmptyFile();
            again.close();
        }

        /** The OS frees the lock of a dead process; its stop file left behind must not hit the next holder. */
        @Test
        void aLockLeftByACrashedHolderCanBeTaken() throws Exception {
            Path lockFile = directory.resolve("u1.lock");
            FileChannel crashed = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock lock = crashed.tryLock();
            assertThat(lock).isNotNull();
            crashed.close(); // what the OS does when the process dies
            Files.createFile(directory.resolve("u1.stop"));
            AtomicInteger asked = new AtomicInteger();

            Optional<UploadLock> taken = separateProcessLocker().acquire("u1", SHORT, false, asked::incrementAndGet);
            Thread.sleep(100);

            assertThat(taken).isPresent();
            assertThat(asked).hasValue(0);
            taken.get().close();
        }

        /** The last holder died after marking its lock file dead but before deleting it. */
        @Test
        void aHalfDeletedLockFileIsCleanedUpAndTaken() throws Exception {
            Files.write(directory.resolve("u1.lock"), new byte[]{'D'});

            Optional<UploadLock> taken = separateProcessLocker().acquire("u1", SHORT, false, NOTHING);

            assertThat(taken).isPresent();
            assertThat(directory.resolve("u1.lock")).isEmptyFile();
            taken.get().close();
        }

        @Test
        void lockersWithTheDefaultLocalLockShareItAndForwardReleaseRequests() throws Exception {
            FileUploadLocker a = track(new FileUploadLocker(directory));
            FileUploadLocker b = track(new FileUploadLocker(directory));
            AtomicReference<UploadLock> held = new AtomicReference<>();
            held.set(a.acquire("u1", LONG, false, () -> held.get().close()).orElseThrow());

            Optional<UploadLock> blocked = b.acquire("u1", SHORT, false, NOTHING);
            Optional<UploadLock> taken = b.acquire("u1", LONG, true, NOTHING);

            assertThat(blocked).isEmpty();
            assertThat(taken).isPresent();
            taken.get().close();
        }

        @Test
        @Timeout(30)
        void concurrentRequestsAreSerialized() throws Exception {
            FileUploadLocker a = separateProcessLocker();
            FileUploadLocker b = separateProcessLocker();
            AtomicInteger inside = new AtomicInteger();
            AtomicInteger maxInside = new AtomicInteger();
            AtomicInteger done = new AtomicInteger();
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < 40; i++) {
                    FileUploadLocker locker = i % 2 == 0 ? a : b;
                    futures.add(pool.submit(() -> {
                        try (UploadLock ignored = locker.acquire("u1", LONG, false, NOTHING).orElseThrow()) {
                            maxInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
                            Thread.sleep(2);
                            inside.decrementAndGet();
                            done.incrementAndGet();
                        }
                        return null;
                    }));
                }
                for (Future<?> f : futures) {
                    f.get();
                }
            }
            assertThat(done).hasValue(40);
            assertThat(maxInside).hasValue(1);
        }

        @Test
        void interruptedWaiterGivesUpAndReleasesItsLocalLock() throws Exception {
            FileUploadLocker a = separateProcessLocker();
            InMemoryUploadLocker local = new InMemoryUploadLocker();
            FileUploadLocker b = track(FileUploadLocker.builder(directory).localLocker(local)
                    .retryInterval(Duration.ofMillis(10)).build());
            UploadLock held = a.acquire("u1", LONG, false, NOTHING).orElseThrow();
            CountDownLatch started = new CountDownLatch(1);
            AtomicReference<Throwable> outcome = new AtomicReference<>();
            Thread waiter = Thread.ofVirtual().start(() -> {
                started.countDown();
                try {
                    b.acquire("u1", LONG, false, NOTHING);
                } catch (Throwable t) {
                    outcome.set(t);
                }
            });
            started.await();
            Thread.sleep(50);
            waiter.interrupt();
            waiter.join(5000);

            assertThat(outcome.get()).isInstanceOf(InterruptedException.class);
            assertThat(local.activeLocks()).isZero();
            held.close();
        }
    }

    /**
     * Real OS file locks between two JVMs: the second "server" runs {@link LockerChildProcess} in a
     * child JVM with this test's class path.
     */
    @Nested
    @Timeout(60)
    class AcrossProcesses {

        final List<Child> children = new ArrayList<>();

        @AfterEach
        void killChildren() {
            children.forEach(c -> c.process.destroyForcibly());
        }

        Child start(String... args) throws IOException {
            List<String> command = new ArrayList<>(List.of(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"),
                    LockerChildProcess.class.getName()));
            command.addAll(List.of(args));
            Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            Child child = new Child(process);
            children.add(child);
            return child;
        }

        @Test
        void aLockHeldByAnotherProcessExcludesThisOne() throws Exception {
            Child child = start("hold", directory.toString(), "u1", "false");
            child.expect("LOCKED");
            FileUploadLocker locker = separateProcessLocker();

            Optional<UploadLock> blocked = locker.acquire("u1", SHORT, false, NOTHING);
            child.send("release");
            child.expect("RELEASED");
            Optional<UploadLock> afterRelease = locker.acquire("u1", LONG, false, NOTHING);

            assertThat(blocked).isEmpty();
            assertThat(afterRelease).isPresent();
            afterRelease.get().close();
        }

        @Test
        void aLockHeldHereExcludesTheOtherProcess() throws Exception {
            UploadLock held = separateProcessLocker().acquire("u1", LONG, false, NOTHING).orElseThrow();

            Child child = start("try", directory.toString(), "u1", "300", "false");

            child.expect("TIMEOUT");
            held.close();
            start("try", directory.toString(), "u1", "5000", "false").expect("LOCKED");
        }

        @Test
        void requestReleaseReachesTheHolderInTheOtherProcess() throws Exception {
            Child child = start("hold", directory.toString(), "u1", "true");
            child.expect("LOCKED");

            Optional<UploadLock> taken = separateProcessLocker().acquire("u1", LONG, true, NOTHING);

            child.expect("RELEASE_REQUESTED");
            child.expect("RELEASED");
            assertThat(taken).isPresent();
            taken.get().close();
        }

        @Test
        void withoutRequestReleaseTheOtherProcessIsNotAsked() throws Exception {
            Child child = start("hold", directory.toString(), "u1", "true");
            child.expect("LOCKED");

            Optional<UploadLock> blocked = separateProcessLocker().acquire("u1", Duration.ofMillis(500), false, NOTHING);
            child.send("release");

            assertThat(blocked).isEmpty();
            assertThat(child.nextLine()).isEqualTo("RELEASED"); // and no RELEASE_REQUESTED before it
        }

        @Test
        void aLockOfACrashedProcessCanBeTaken() throws Exception {
            Child child = start("hold", directory.toString(), "u1", "false");
            child.expect("LOCKED");

            child.send("crash");
            assertThat(child.process.waitFor(10, TimeUnit.SECONDS)).isTrue();
            Optional<UploadLock> taken = separateProcessLocker().acquire("u1", LONG, false, NOTHING);

            assertThat(taken).isPresent();
            taken.get().close();
        }
    }

    static final class Child {

        final Process process;
        final Writer stdin;
        final BlockingQueue<String> lines = new LinkedBlockingQueue<>();

        Child(Process process) {
            this.process = process;
            this.stdin = new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8);
            Thread.ofPlatform().daemon().start(() -> {
                try (BufferedReader out = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    for (String line; (line = out.readLine()) != null; ) {
                        lines.add(line);
                    }
                } catch (IOException ignored) {
                    // process gone
                }
            });
        }

        void send(String command) throws IOException {
            stdin.write(command + "\n");
            stdin.flush();
        }

        String nextLine() throws InterruptedException {
            String line = lines.poll(20, TimeUnit.SECONDS);
            assertThat(line).as("line from child process").isNotNull();
            return line;
        }

        void expect(String expected) throws InterruptedException {
            assertThat(nextLine()).isEqualTo(expected);
        }
    }
}
