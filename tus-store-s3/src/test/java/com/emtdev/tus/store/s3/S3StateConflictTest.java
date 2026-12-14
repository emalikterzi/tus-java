package com.emtdev.tus.store.s3;

import com.emtdev.tus.core.spi.UploadLookup;
import com.emtdev.tus.core.spi.WriteSession;
import com.emtdev.tus.core.upload.UploadInfo;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;

import static com.emtdev.tus.store.s3.S3UploadStoreTest.MIB;
import static com.emtdev.tus.store.s3.S3UploadStoreTest.append;
import static com.emtdev.tus.store.s3.S3UploadStoreTest.data;
import static com.emtdev.tus.store.s3.S3UploadStoreTest.keys;
import static com.emtdev.tus.store.s3.S3UploadStoreTest.openMultipartUploads;
import static com.emtdev.tus.store.s3.S3UploadStoreTest.spec;
import static com.emtdev.tus.store.s3.S3UploadStoreTest.state;
import static com.emtdev.tus.store.s3.S3UploadStoreTest.writeState;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** B12: state writes are compare-and-swap (If-Match), so two instances cannot overwrite each other. */
class S3StateConflictTest {

    static UploadInfo find(S3UploadStore store, String id) throws Exception {
        return ((UploadLookup.Found) store.find(id)).upload();
    }

    /** Two instances that both believe they hold the lock write the same upload. */
    @Test
    void concurrentWriteFromAnotherInstanceIsDetected() throws Exception {
        S3UploadStore.Builder builder = S3TestEnvironment.newStoreBuilder();
        S3UploadStore a = builder.build();
        S3UploadStore b = builder.build();
        byte[] data = data(12 * MIB);
        a.create(spec("u", OptionalLong.of(data.length)));
        append(a, "u", data, 0, MIB);

        WriteSession slow = a.openWrite(find(a, "u"));
        slow.write(ByteBuffer.wrap(data, MIB, 5 * MIB)); // uploads a part of its own multipart upload
        UploadInfo winner = append(b, "u", data, MIB, 2 * MIB); // b commits first

        assertThatThrownBy(slow::commit).isInstanceOf(S3UploadStore.StateConflictException.class)
                .hasMessageContaining("If-Match");

        assertThat(find(a, "u").offset()).isEqualTo(winner.offset()).isEqualTo(2 * MIB);
        assertThat(keys(a)).as("the loser's tail is gone, the winner's stays")
                .containsExactly(".tus/u.info", ".tus/u.part." + state(a, "u").tailSeq());
        assertThat(openMultipartUploads(a)).as("the loser's multipart upload was aborted").isZero();
        append(a, "u", data, 2 * MIB, data.length); // the winner's state is intact
        assertThat(S3TestEnvironment.read(a, "u")).isEqualTo(data);
    }

    /** The state object is changed between the store's read and its write. */
    @Test
    void stateModifiedBetweenReadAndWriteIsDetected() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStore();
        store.create(spec("m", OptionalLong.of(100)));
        UploadInfo upload = find(store, "m");
        writeState(store, upload.withExpiresAt(Optional.of(Instant.parse("2030-01-01T00:00:00Z"))), state(store, "m"));

        assertThatThrownBy(() -> store.updateExpiration(upload, Optional.of(Instant.EPOCH)))
                .isInstanceOf(S3UploadStore.StateConflictException.class);
        WriteSession session = store.openWrite(find(store, "m")); // a fresh read sees the change and works
        session.write(ByteBuffer.wrap(new byte[10]));
        assertThat(session.commit()).isEqualTo(10);
    }

    @Test
    void withoutConditionalWritesTheLastWriterWins() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStoreBuilder().conditionalWrites(false).build();
        store.create(spec("w", OptionalLong.of(100)));
        UploadInfo upload = find(store, "w");
        writeState(store, upload.withExpiresAt(Optional.of(Instant.parse("2030-01-01T00:00:00Z"))), state(store, "w"));

        assertThat(store.updateExpiration(upload, Optional.of(Instant.EPOCH)).expiresAt()).contains(Instant.EPOCH);
    }
}
