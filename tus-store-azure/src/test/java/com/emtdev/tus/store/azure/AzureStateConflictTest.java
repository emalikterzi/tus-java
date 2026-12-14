package com.emtdev.tus.store.azure;

import com.emtdev.tus.core.spi.WriteSession;
import com.emtdev.tus.core.upload.UploadInfo;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.file.FileAlreadyExistsException;
import java.time.Instant;
import java.util.Optional;

import static com.emtdev.tus.store.azure.AzureTestSupport.BLOCK;
import static com.emtdev.tus.store.azure.AzureTestSupport.append;
import static com.emtdev.tus.store.azure.AzureTestSupport.data;
import static com.emtdev.tus.store.azure.AzureTestSupport.find;
import static com.emtdev.tus.store.azure.AzureTestSupport.spec;
import static com.emtdev.tus.store.azure.AzureTestSupport.state;
import static com.emtdev.tus.store.azure.AzureTestSupport.writeState;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** State writes are compare-and-swap (If-Match), so two instances cannot overwrite each other. */
class AzureStateConflictTest {

    /** Two instances that both believe they hold the lock write the same upload. */
    @Test
    void concurrentWriteFromAnotherInstanceIsDetected() throws Exception {
        AzureUploadStore.Builder builder = AzureTestEnvironment.newStoreBuilder();
        AzureUploadStore a = builder.build();
        AzureUploadStore b = builder.build();
        byte[] data = data(4 * BLOCK);
        a.create(spec("u", data.length));
        append(a, "u", data, 0, BLOCK);

        WriteSession slow = a.openWrite(find(a, "u"));
        slow.write(ByteBuffer.wrap(new byte[BLOCK + 5])); // stages blocks of its own run
        UploadInfo winner = append(b, "u", data, BLOCK, 2 * BLOCK); // b commits first

        assertThatThrownBy(slow::commit).isInstanceOf(AzureUploadStore.StateConflictException.class)
                .hasMessageContaining("If-Match");

        assertThat(find(a, "u").offset()).isEqualTo(winner.offset()).isEqualTo(2L * BLOCK);
        assertThat(state(a, "u").blockCount()).as("the loser's blocks were never recorded").isEqualTo(2);
        append(a, "u", data, 2 * BLOCK, data.length); // the winner's state is intact
        assertThat(AzureTestEnvironment.read(a, "u")).isEqualTo(data);
    }

    /** The state blob is changed between the store's read and its write. */
    @Test
    void stateModifiedBetweenReadAndWriteIsDetected() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStore();
        store.create(spec("m", 100));
        UploadInfo upload = find(store, "m");
        writeState(store, upload.withExpiresAt(Optional.of(Instant.parse("2030-01-01T00:00:00Z"))), state(store, "m"));

        assertThatThrownBy(() -> store.updateExpiration(upload, Optional.of(Instant.EPOCH)))
                .isInstanceOf(AzureUploadStore.StateConflictException.class);
        WriteSession session = store.openWrite(find(store, "m")); // a fresh read sees the change and works
        session.write(ByteBuffer.wrap(new byte[10]));
        assertThat(session.commit()).isEqualTo(10);
    }

    @Test
    void idsAreClaimedAtomically() throws Exception {
        AzureUploadStore.Builder builder = AzureTestEnvironment.newStoreBuilder();
        builder.build().create(spec("same", 10));

        assertThatThrownBy(() -> builder.build().create(spec("same", 10))).isInstanceOf(FileAlreadyExistsException.class);
    }

    @Test
    void withoutConditionalWritesTheLastWriterWins() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStoreBuilder().conditionalWrites(false).build();
        store.create(spec("w", 100));
        UploadInfo upload = find(store, "w");
        writeState(store, upload.withExpiresAt(Optional.of(Instant.parse("2030-01-01T00:00:00Z"))), state(store, "w"));

        assertThat(store.updateExpiration(upload, Optional.of(Instant.EPOCH)).expiresAt()).contains(Instant.EPOCH);
        assertThatThrownBy(() -> store.create(spec("w", 100))).isInstanceOf(FileAlreadyExistsException.class);
    }
}
