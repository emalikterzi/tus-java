package com.emtdev.tus.store.azure;

import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.BlockListType;
import com.emtdev.tus.core.spi.UploadLookup;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadMetadata;
import com.emtdev.tus.core.upload.UploadSpec;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static com.emtdev.tus.store.azure.AzureConcatenationTest.finalSpec;
import static com.emtdev.tus.store.azure.AzureConcatenationTest.partialSpec;
import static com.emtdev.tus.store.azure.AzureTestSupport.BLOCK;
import static com.emtdev.tus.store.azure.AzureTestSupport.append;
import static com.emtdev.tus.store.azure.AzureTestSupport.data;
import static com.emtdev.tus.store.azure.AzureTestSupport.spec;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Termination, markers of unfinished finals, and what the expiration sweep reads. */
class AzureCleanupTest {

    @Test
    void terminationRemovesEverythingButTheTombstone() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStore();
        byte[] data = data(BLOCK + 10);
        store.create(spec("abc", 2L * data.length));
        UploadInfo partway = append(store, "abc", data, 0, data.length);

        store.terminate(partway);

        assertThat(AzureTestEnvironment.names(store)).containsExactly(".tus/abc.gone");
        assertThat(store.find("abc")).isInstanceOf(UploadLookup.Gone.class);
        assertThatThrownBy(() -> store.create(spec("abc", 1))).isInstanceOf(java.nio.file.FileAlreadyExistsException.class);
    }

    @Test
    void terminationDiscardsUncommittedBlocksAtOnce() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStoreBuilder().commitMode(AzureUploadStore.CommitMode.ON_COMPLETION).build();
        store.create(spec("t", 3L * BLOCK));
        UploadInfo partway = append(store, "t", data(BLOCK + 1), 0, BLOCK + 1); // only uncommitted blocks

        store.terminate(partway);

        assertThat(AzureTestEnvironment.names(store)).containsExactly(".tus/t.gone");
        assertThatThrownBy(() -> store.blockBlob(store.dataBlobName("t")).listBlocks(BlockListType.ALL))
                .isInstanceOf(BlobStorageException.class);
    }

    @Test
    void terminatingAnUnfinishedFinalRemovesItsMarkers() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStore();
        store.create(partialSpec("p1", 5));
        store.create(partialSpec("p2", 5));
        UploadInfo fin = store.createUnfinishedFinal(finalSpec("f", "p1", "p2"));
        assertThat(AzureTestEnvironment.names(store)).contains(".tus/p1.awaiting/f", ".tus/p2.awaiting/f");

        store.terminate(fin);

        assertThat(AzureTestEnvironment.names(store)).containsExactlyInAnyOrder(".tus/p1.info", ".tus/p2.info", ".tus/f.gone");
    }

    @Test
    void terminatingAPartialRemovesTheMarkersWaitingForIt() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStore();
        UploadInfo p1 = store.create(partialSpec("p1", 5));
        store.createUnfinishedFinal(finalSpec("f", "p1"));

        store.terminate(p1);

        assertThat(AzureTestEnvironment.names(store)).containsExactlyInAnyOrder(".tus/p1.gone", ".tus/f.info");
        assertThat(store.unfinishedFinalsOf("p1")).isEmpty();
    }

    @Test
    void assemblingAFinalRemovesItsMarkers() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStore();
        store.create(partialSpec("p1", 3));
        store.create(partialSpec("p2", 3));
        UploadInfo fin = store.createUnfinishedFinal(finalSpec("f", "p1", "p2", "p1"));
        UploadInfo p1 = append(store, "p1", new byte[]{1, 2, 3}, 0, 3);
        UploadInfo p2 = append(store, "p2", new byte[]{4, 5, 6}, 0, 3);

        store.assembleFinal(fin, List.of(p1, p2, p1));

        assertThat(AzureTestEnvironment.names(store)).noneMatch(n -> n.contains(".awaiting/"));
        assertThat(AzureTestEnvironment.read(store, "f")).containsExactly(1, 2, 3, 4, 5, 6, 1, 2, 3);
    }

    @Test
    void expirationSweepReadsOnlyStateThatChangedOrExpired() throws Exception {
        AzureTestEnvironment.RequestRecorder recorder = new AzureTestEnvironment.RequestRecorder();
        String prefix = AzureTestEnvironment.newPrefix();
        AzureUploadStore.Builder builder = AzureUploadStore.builder(AzureTestEnvironment.containerWith(recorder))
                .prefix(prefix).blockSize(BLOCK);
        AzureUploadStore store = builder.build();
        Instant now = Instant.parse("2026-06-01T00:00:00Z");
        store.create(expiring("old", now.minusSeconds(1)));
        store.create(expiring("later", now.plusSeconds(3600)));
        store.create(spec("done", 3));
        append(store, "done", new byte[3], 0, 3);
        store.create(partialSpec("x.info", 3));            // its markers end in ".info" too
        store.createUnfinishedFinal(finalSpec("y.info", "x.info"));
        store.terminate(store.create(spec("gone", 3)));     // a tombstone is listed, never read

        // another instance (fresh cache) reads every state blob once
        AzureUploadStore other = builder.build();
        recorder.reset();
        assertThat(other.findExpired(now, 10)).extracting(UploadInfo::id).containsExactly("old");
        assertThat(recorder.count("GET")).isEqualTo(5); // old, later, done, x.info, y.info; no marker, no tombstone

        recorder.reset();
        assertThat(other.findExpired(now, 10)).extracting(UploadInfo::id).containsExactly("old");
        assertThat(recorder.operations()).containsExactly("GET list", "GET"); // only the expired one

        // the instance that wrote them knows them already
        recorder.reset();
        assertThat(store.findExpired(now, 10)).extracting(UploadInfo::id).containsExactly("old");
        assertThat(recorder.operations()).containsExactly("GET list", "GET");

        store.expire(AzureTestSupport.find(store, "old"));
        assertThat(store.find("old")).isInstanceOf(UploadLookup.Gone.class);
        assertThat(store.findExpired(now, 10)).isEmpty();
    }

    static UploadSpec expiring(String id, Instant expiresAt) {
        return new UploadSpec(id, OptionalLong.of(10), UploadMetadata.empty(), UploadKind.REGULAR, Instant.EPOCH,
                Optional.of(expiresAt));
    }
}
