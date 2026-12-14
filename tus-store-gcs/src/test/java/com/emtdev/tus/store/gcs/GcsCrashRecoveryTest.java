package com.emtdev.tus.store.gcs;

import com.emtdev.tus.core.spi.WriteSession;
import com.emtdev.tus.core.upload.UploadInfo;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.StorageException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static com.emtdev.tus.store.gcs.GcsTestSupport.KIB;
import static com.emtdev.tus.store.gcs.GcsTestSupport.append;
import static com.emtdev.tus.store.gcs.GcsTestSupport.chunkNames;
import static com.emtdev.tus.store.gcs.GcsTestSupport.data;
import static com.emtdev.tus.store.gcs.GcsTestSupport.find;
import static com.emtdev.tus.store.gcs.GcsTestSupport.putRaw;
import static com.emtdev.tus.store.gcs.GcsTestSupport.spec;
import static com.emtdev.tus.store.gcs.GcsTestSupport.state;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/** Crashes and GCS failures at every step of a write: the offset never claims bytes that are not stored. */
class GcsCrashRecoveryTest {

    private final GcsTestEnvironment.Recording recording = new GcsTestEnvironment.Recording();

    private GcsUploadStore store(int chunkSize) {
        return GcsTestEnvironment.newStoreBuilder(recording.storage).chunkSize(chunkSize).build();
    }

    /** Fails {@code create} calls whose object name matches, from the {@code after}-th match on (0-based). */
    private void failCreates(Predicate<String> name, int after) {
        AtomicInteger matches = new AtomicInteger();
        recording.interceptor = (method, args) -> isCreate(method, args) && name.test(((BlobInfo) args[0]).getName())
                && matches.getAndIncrement() >= after ? new StorageException(503, "injected failure") : null;
    }

    private static boolean isCreate(Method method, Object[] args) {
        return method.getName().equals("create") && args.length > 0 && args[0] instanceof BlobInfo;
    }

    private static boolean isChunk(String name) {
        return name.contains("/.tus/chunks/");
    }

    private static boolean isState(String name) {
        return name.endsWith(".info");
    }

    @Test
    void orphanedChunksAreNeverCountedAndAreDeletedOnCompletion() throws Exception {
        GcsUploadStore store = store(4 * KIB);
        byte[] data = data(6 * KIB);
        store.create(spec("o", data.length));
        append(store, "o", data, 0, KIB);
        // a crash between uploading a chunk and writing the state leaves this behind
        putRaw(store, ".tus/chunks/o/00000000deadbeef", new byte[]{1, 2, 3});

        assertThat(find(store, "o").offset()).isEqualTo(KIB);
        append(store, "o", data, KIB, data.length);

        assertThat(GcsTestEnvironment.read(store, "o")).isEqualTo(data);
        assertThat(GcsTestEnvironment.names(store)).containsExactly(".tus/o.info", "o");
    }

    @Test
    void orphanedChunksAreDeletedOnTermination() throws Exception {
        GcsUploadStore store = store(4 * KIB);
        store.create(spec("t", 100));
        UploadInfo partway = append(store, "t", new byte[100], 0, 10);
        putRaw(store, ".tus/chunks/t/1", new byte[]{9});
        putRaw(store, ".tus/chunks/t/2", new byte[]{9});

        store.terminate(partway);

        assertThat(GcsTestEnvironment.names(store)).containsExactly(".tus/t.gone");
    }

    @Test
    void crashBetweenChunkUploadAndStateWriteLeavesTheOffset() throws Exception {
        GcsUploadStore store = store(4 * KIB);
        byte[] data = data(6 * KIB);
        store.create(spec("c", data.length));
        append(store, "c", data, 0, KIB);
        failCreates(GcsCrashRecoveryTest::isState, 0);

        assertThatThrownBy(() -> append(store, "c", data, KIB, 2 * KIB)).isInstanceOf(IOException.class);

        recording.interceptor = (method, args) -> null;
        assertThat(find(store, "c").offset()).isEqualTo(KIB);
        assertThat(chunkNames(store, "c")).as("recorded chunk + orphan").hasSize(2);
        append(store, "c", data, KIB, data.length);
        assertThat(GcsTestEnvironment.read(store, "c")).isEqualTo(data);
        assertThat(GcsTestEnvironment.names(store)).containsExactly(".tus/c.info", "c");
    }

    /** The final object was composed, then the process died before the state said so. */
    @Test
    void crashBetweenFinalComposeAndStateWriteIsRedoneByTheResend() throws Exception {
        GcsUploadStore store = store(4 * KIB);
        byte[] data = data(6 * KIB);
        store.create(spec("f", data.length));
        append(store, "f", data, 0, 5 * KIB);
        failCreates(GcsCrashRecoveryTest::isState, 0);

        assertThatThrownBy(() -> append(store, "f", data, 5 * KIB, data.length)).isInstanceOf(IOException.class);

        recording.interceptor = (method, args) -> null;
        UploadInfo after = find(store, "f");
        assertThat(after.offset()).isEqualTo(5 * KIB);
        assertThat(after.isComplete()).isFalse();
        assertThat(GcsTestEnvironment.names(store)).as("composed already, but not recorded").contains("f");
        append(store, "f", data, 5 * KIB, data.length); // the client resends the last chunk
        assertThat(GcsTestEnvironment.read(store, "f")).isEqualTo(data);
        assertThat(GcsTestEnvironment.names(store)).containsExactly(".tus/f.info", "f");
    }

    /** GCS fails while a request streams in: the chunks already uploaded are kept (spec: store as much as possible). */
    @Test
    void gcsFailureMidWriteKeepsTheChunksAlreadyStored() throws Exception {
        GcsUploadStore store = store(KIB);
        byte[] data = data(8 * KIB);
        store.create(spec("m", data.length));
        failCreates(GcsCrashRecoveryTest::isChunk, 2); // the third chunk upload fails

        long committed;
        try (WriteSession session = store.openWrite(find(store, "m"))) {
            assertThatThrownBy(() -> session.write(ByteBuffer.wrap(data, 0, 5 * KIB))).isInstanceOf(IOException.class);
            committed = session.commit(); // the core commits after a failed write
        }

        assertThat(committed).isEqualTo(2 * KIB);
        recording.interceptor = (method, args) -> null;
        assertThat(find(store, "m").offset()).isEqualTo(2 * KIB);
        append(store, "m", data, 2 * KIB, data.length);
        assertThat(GcsTestEnvironment.read(store, "m")).isEqualTo(data);
    }

    @Test
    void commitThatCannotStoreAnythingFailsAndKeepsTheOffset() throws Exception {
        GcsUploadStore store = store(4 * KIB);
        byte[] data = data(8 * KIB);
        store.create(spec("n", data.length));
        append(store, "n", data, 0, KIB);
        failCreates(GcsCrashRecoveryTest::isChunk, 0);

        try (WriteSession session = store.openWrite(find(store, "n"))) {
            session.write(ByteBuffer.wrap(data, KIB, KIB));
            assertThatThrownBy(session::commit).isInstanceOf(IOException.class);
        }

        recording.interceptor = (method, args) -> null;
        assertThat(find(store, "n").offset()).isEqualTo(KIB);
    }

    @Test
    void abortDeletesTheChunksItUploaded() throws Exception {
        GcsUploadStore store = store(KIB);
        store.create(spec("a", 10 * KIB));
        UploadInfo first = append(store, "a", data(10 * KIB), 0, 512);

        try (WriteSession session = store.openWrite(first)) {
            session.write(ByteBuffer.wrap(data(3 * KIB)));
            assertThat(chunkNames(store, "a")).hasSize(1 + 3);
            session.abort();
        }

        assertThat(chunkNames(store, "a")).hasSize(1);
        assertThat(find(store, "a").offset()).isEqualTo(512);
    }

    /** A chunk upload succeeded, its response was lost, the client's retry hit ifGenerationMatch=0. */
    @Test
    void retriedChunkUploadThatHadSucceededIsAccepted() throws Exception {
        GcsUploadStore store = store(KIB);
        byte[] data = data(3 * KIB);
        store.create(spec("r", data.length + 1L));
        AtomicInteger seen = new AtomicInteger();
        recording.interceptor = (method, args) -> {
            if (isCreate(method, args) && isChunk(((BlobInfo) args[0]).getName()) && seen.getAndIncrement() == 1) {
                invoke(method, recording.real, args);
                return new StorageException(412, "conditionNotMet (retry of a request that succeeded)");
            }
            return null;
        };

        UploadInfo after = append(store, "r", data, 0, data.length);

        assertThat(after.offset()).isEqualTo(data.length);
        assertThat(state(store, "r").segments()).hasSize(3);
    }

    /** A chunk object replaced behind the store's back: compose pins generations, so it fails. */
    @Test
    void composePinsChunkGenerations() throws Exception {
        assumeFalse(GcsTestEnvironment.emulator(), "fake-gcs-server ignores source generations in compose");
        GcsUploadStore store = store(KIB);
        byte[] data = data(3 * KIB);
        store.create(spec("p", data.length));
        append(store, "p", data, 0, 2 * KIB);
        GcsState.Segment first = state(store, "p").segments().get(0);
        putRaw(store, ".tus/chunks/p/" + first.suffix(), new byte[KIB]);

        assertThatThrownBy(() -> append(store, "p", data, 2 * KIB, data.length)).isInstanceOf(IOException.class);
        assertThat(find(store, "p").offset()).isEqualTo(2 * KIB);
        assertThat(Arrays.equals(GcsTestEnvironment.read(store, ".tus/chunks/p/" + first.suffix()), new byte[KIB])).isTrue();
    }

    static void invoke(Method method, Object target, Object[] args) {
        try {
            method.invoke(target, args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
