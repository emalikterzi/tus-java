package com.emtdev.tus.store.gcs;

import com.emtdev.tus.core.spi.WriteSession;
import com.emtdev.tus.core.upload.UploadInfo;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.StorageException;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.file.FileAlreadyExistsException;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.emtdev.tus.store.gcs.GcsTestSupport.KIB;
import static com.emtdev.tus.store.gcs.GcsTestSupport.append;
import static com.emtdev.tus.store.gcs.GcsTestSupport.chunkNames;
import static com.emtdev.tus.store.gcs.GcsTestSupport.data;
import static com.emtdev.tus.store.gcs.GcsTestSupport.find;
import static com.emtdev.tus.store.gcs.GcsTestSupport.spec;
import static com.emtdev.tus.store.gcs.GcsTestSupport.state;
import static com.emtdev.tus.store.gcs.GcsTestSupport.writeState;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** State writes are compare-and-swap on the generation, so two instances cannot overwrite each other. */
class GcsStateConflictTest {

    /** Two instances that both believe they hold the lock write the same upload. */
    @Test
    void concurrentWriteFromAnotherInstanceIsDetected() throws Exception {
        GcsUploadStore.Builder builder = GcsTestEnvironment.newStoreBuilder().chunkSize(KIB);
        GcsUploadStore a = builder.build();
        GcsUploadStore b = builder.build();
        byte[] data = data(8 * KIB);
        a.create(spec("u", data.length));
        append(a, "u", data, 0, KIB);

        WriteSession slow = a.openWrite(find(a, "u"));
        slow.write(ByteBuffer.wrap(data, KIB, 3 * KIB)); // uploads three chunks of its own
        UploadInfo winner = append(b, "u", data, KIB, 2 * KIB); // b commits first

        assertThatThrownBy(slow::commit).isInstanceOf(GcsUploadStore.StateConflictException.class)
                .hasMessageContaining("ifGenerationMatch");

        assertThat(find(a, "u").offset()).isEqualTo(winner.offset()).isEqualTo(2 * KIB);
        assertThat(chunkNames(a, "u")).as("the loser's chunks are gone, the winner's stay")
                .hasSameSizeAs(state(a, "u").segments()).hasSize(2);
        append(a, "u", data, 2 * KIB, data.length);
        assertThat(GcsTestEnvironment.read(a, "u")).isEqualTo(data);
    }

    /** The state object is changed between the store's read and its write. */
    @Test
    void stateModifiedBetweenReadAndWriteIsDetected() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStore();
        store.create(spec("m", 100));
        UploadInfo upload = find(store, "m");
        writeState(store, upload.withExpiresAt(Optional.of(Instant.parse("2030-01-01T00:00:00Z"))), state(store, "m"));

        assertThatThrownBy(() -> store.updateExpiration(upload, Optional.of(Instant.EPOCH)))
                .isInstanceOf(GcsUploadStore.StateConflictException.class);
        WriteSession session = store.openWrite(find(store, "m")); // a fresh read sees the change and works
        session.write(ByteBuffer.wrap(new byte[10]));
        assertThat(session.commit()).isEqualTo(10);
    }

    @Test
    void withoutConditionalWritesTheLastWriterWins() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStoreBuilder().conditionalWrites(false).build();
        store.create(spec("w", 100));
        UploadInfo upload = find(store, "w");
        writeState(store, upload.withExpiresAt(Optional.of(Instant.parse("2030-01-01T00:00:00Z"))), state(store, "w"));

        assertThat(store.updateExpiration(upload, Optional.of(Instant.EPOCH)).expiresAt()).contains(Instant.EPOCH);
        assertThatThrownBy(() -> store.create(spec("w", 100))).isInstanceOf(FileAlreadyExistsException.class);
    }

    /** With conditional writes, the id is claimed by ifGenerationMatch=0, not by a racy check. */
    @Test
    void idIsClaimedAtomically() throws Exception {
        GcsTestEnvironment.Recording recording = new GcsTestEnvironment.Recording();
        GcsUploadStore.Builder builder = GcsTestEnvironment.newStoreBuilder(recording.storage);
        GcsUploadStore a = builder.build();
        GcsUploadStore b = builder.build();
        a.create(spec("same", 10));
        recording.reset();

        assertThatThrownBy(() -> b.create(spec("same", 11))).isInstanceOf(FileAlreadyExistsException.class);
        assertThat(recording.calls()).as("tombstone check, create, then the token check")
                .containsExactly("get", "create", "get");
        assertThat(find(a, "same").length()).hasValue(10);
    }

    /** A state write succeeded, its response was lost, and the client's retry hit its own precondition. */
    @Test
    void retriedStateWriteThatHadSucceededIsRecognizedByItsToken() throws Exception {
        GcsTestEnvironment.Recording recording = new GcsTestEnvironment.Recording();
        GcsUploadStore store = GcsTestEnvironment.newStoreBuilder(recording.storage).build();
        store.create(spec("t", 100));
        AtomicBoolean once = new AtomicBoolean(true);
        recording.interceptor = (method, args) -> {
            if (method.getName().equals("create") && args.length > 0 && args[0] instanceof BlobInfo info
                    && info.getName().endsWith(".info") && once.getAndSet(false)) {
                GcsCrashRecoveryTest.invoke(method, recording.real, args);
                return new StorageException(412, "conditionNotMet (retry of a request that succeeded)");
            }
            return null;
        };

        UploadInfo after = append(store, "t", new byte[40], 0, 40);

        assertThat(after.offset()).isEqualTo(40);
        assertThat(once).isFalse();
    }
}
