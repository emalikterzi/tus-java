package com.emtdev.tus.store.azure;

import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobContainerClientBuilder;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadMetadata;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.OptionalLong;

import static com.emtdev.tus.store.azure.AzureTestSupport.BLOCK;
import static com.emtdev.tus.store.azure.AzureTestSupport.KIB;
import static com.emtdev.tus.store.azure.AzureTestSupport.append;
import static com.emtdev.tus.store.azure.AzureTestSupport.blobSize;
import static com.emtdev.tus.store.azure.AzureTestSupport.blocks;
import static com.emtdev.tus.store.azure.AzureTestSupport.committedIds;
import static com.emtdev.tus.store.azure.AzureTestSupport.committedSizes;
import static com.emtdev.tus.store.azure.AzureTestSupport.data;
import static com.emtdev.tus.store.azure.AzureTestSupport.find;
import static com.emtdev.tus.store.azure.AzureTestSupport.spec;
import static com.emtdev.tus.store.azure.AzureTestSupport.state;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Azure-store specifics beyond the TCK: layout, blocks, tail merging, limits, deferred length. */
class AzureUploadStoreTest {

    @Test
    void everyWriteCommitsTheBlockListAndKeepsTheLayout() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStore();
        byte[] data = data(3 * BLOCK + BLOCK / 2);
        store.create(spec("u", 4L * BLOCK));

        append(store, "u", data, 0, data.length);

        assertThat(AzureTestEnvironment.names(store)).containsExactly(".tus/u.info", "u");
        assertThat(committedSizes(store, "u")).containsExactly((long) BLOCK, (long) BLOCK, (long) BLOCK, (long) BLOCK / 2);
        assertThat(blocks(store, "u").getUncommittedBlocks()).isEmpty();
        assertThat(state(store, "u").runs()).hasSize(1);
        assertThat(state(store, "u").tailSize()).isEqualTo(BLOCK / 2);
        assertThat(committedIds(store, "u")).allSatisfy(id -> assertThat(Base64.getDecoder().decode(id)).hasSize(16));
    }

    @Test
    void onCompletionModeKeepsIncompleteUploadsInvisible() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStoreBuilder().commitMode(AzureUploadStore.CommitMode.ON_COMPLETION).build();
        byte[] data = data(2 * BLOCK + 10);
        store.create(spec("u", data.length));

        append(store, "u", data, 0, BLOCK + 5);
        assertThat(AzureTestEnvironment.names(store)).containsExactly(".tus/u.info");
        assertThat(blocks(store, "u").getUncommittedBlocks()).hasSize(2);

        append(store, "u", data, BLOCK + 5, data.length);

        assertThat(AzureTestEnvironment.names(store)).containsExactly(".tus/u.info", "u");
        assertThat(committedSizes(store, "u")).containsExactly((long) BLOCK, 5L, (long) BLOCK, 5L);
        assertThat(AzureTestEnvironment.read(store, "u")).isEqualTo(data);
        assertThat(state(store, "u").assembled()).isTrue();
        assertThat(state(store, "u").runs()).as("an assembled state drops the block list").isEmpty();
    }

    @Test
    void smallLastBlockIsMergedIntoTheNextWrite() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStore();
        byte[] data = data(BLOCK + 3 * KIB);
        store.create(spec("m", data.length));

        append(store, "m", data, 0, KIB);
        append(store, "m", data, KIB, 2 * KIB);
        append(store, "m", data, 2 * KIB, 3 * KIB);
        assertThat(committedSizes(store, "m")).as("three small PATCHes, one block").containsExactly(3L * KIB);
        assertThat(blocks(store, "m").getUncommittedBlocks()).isEmpty();

        append(store, "m", data, 3 * KIB, data.length);

        assertThat(committedSizes(store, "m")).containsExactly((long) BLOCK, 3L * KIB);
        assertThat(AzureTestEnvironment.read(store, "m")).isEqualTo(data);
    }

    @Test
    void mergingCanBeTurnedOff() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStoreBuilder().mergeTailBelow(0).build();
        byte[] data = data(3 * KIB);
        store.create(spec("n", data.length));

        append(store, "n", data, 0, KIB);
        append(store, "n", data, KIB, 2 * KIB);
        append(store, "n", data, 2 * KIB, 3 * KIB);

        assertThat(committedSizes(store, "n")).containsExactly((long) KIB, (long) KIB, (long) KIB);
        assertThat(AzureTestEnvironment.read(store, "n")).isEqualTo(data);
    }

    @Test
    void manySmallBlocksInOneUpload() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStoreBuilder().blockSize(KIB).build();
        byte[] data = data(1500 * KIB + 7);
        store.create(spec("many", data.length));

        UploadInfo half = append(store, "many", data, 0, 700 * KIB + 3);
        assertThat(half.offset()).isEqualTo(700 * KIB + 3);
        append(store, "many", data, 700 * KIB + 3, data.length);

        assertThat(committedSizes(store, "many")).hasSize(1501);
        assertThat(AzureTestEnvironment.read(store, "many")).isEqualTo(data);
    }

    @Test
    void manyCommitsWithoutMergingAddOneBlockEach() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStoreBuilder()
                .commitMode(AzureUploadStore.CommitMode.ON_COMPLETION).build();
        byte[] data = data(200 * 100);
        store.create(spec("c", data.length));

        for (int i = 0; i < 200; i++) {
            append(store, "c", data, i * 100, (i + 1) * 100);
        }

        assertThat(committedSizes(store, "c")).hasSize(200);
        assertThat(state(store, "c").assembled()).isTrue();
        assertThat(AzureTestEnvironment.read(store, "c")).isEqualTo(data);
    }

    /** A store whose blobs hold only a few blocks, to reach the limit quickly. */
    static AzureUploadStore withMaxBlocks(AzureUploadStore.Builder builder, int maxBlocks) {
        return new AzureUploadStore(builder) {
            @Override
            protected int maxBlocksPerBlob() {
                return maxBlocks;
            }
        };
    }

    @Test
    void knownLengthsGrowTheBlockSizeToFitTheBlockLimit() throws Exception {
        AzureUploadStore store = withMaxBlocks(AzureTestEnvironment.newStoreBuilder().blockSize(KIB), 5);
        byte[] data = data(10 * KIB);
        store.create(spec("k", data.length));

        append(store, "k", data, 0, data.length);

        assertThat(committedSizes(store, "k")).hasSizeLessThanOrEqualTo(5);
        assertThat(AzureTestEnvironment.read(store, "k")).isEqualTo(data);
    }

    @Test
    void deferredUploadBeyondTheBlockLimitFailsAndKeepsWhatFits() throws Exception {
        AzureUploadStore store = withMaxBlocks(AzureTestEnvironment.newStoreBuilder().blockSize(KIB)
                .commitMode(AzureUploadStore.CommitMode.ON_COMPLETION), 3);
        byte[] data = data(10 * KIB);
        store.create(spec("d", OptionalLong.empty()));

        var session = store.openWrite(find(store, "d"));
        assertThatThrownBy(() -> session.write(java.nio.ByteBuffer.wrap(data)))
                .isInstanceOf(IOException.class).hasMessageContaining("more blocks than Azure allows");
        assertThat(session.commit()).as("the blocks that fit are kept").isEqualTo(3L * KIB);
        assertThat(find(store, "d").offset()).isEqualTo(3L * KIB);
    }

    @Test
    void uploadsThatCannotFitAreRefusedAtCreation() {
        AzureUploadStore store = AzureTestEnvironment.newStoreBuilder().maxBlockSize(BLOCK).build();

        assertThatThrownBy(() -> store.create(spec("huge", (long) BLOCK * AzureUploadStore.MAX_BLOCKS)))
                .isInstanceOf(IOException.class).hasMessageContaining("does not fit");
        assertThatThrownBy(() -> store.create(spec("huger", AzureUploadStore.MAX_BLOB_SIZE + 1)))
                .isInstanceOf(IOException.class).hasMessageContaining("maximum blob size");
    }

    @Test
    void blockSizeGrowsForKnownLengthsAndDeferredUsesMaxUploadSize() throws Exception {
        AzureUploadStore store = AzureUploadStore.builder(dummyContainer()).build();
        long oneTib = 1L << 40;

        assertThat(store.blockSize(info(OptionalLong.of(100L << 20)), 0, 0)).isEqualTo(8 << 20);
        assertThat((long) store.blockSize(info(OptionalLong.of(oneTib)), 0, 0) * (AzureUploadStore.MAX_BLOCKS - 1))
                .isGreaterThanOrEqualTo(oneTib);
        assertThat(store.blockSize(info(OptionalLong.empty()), 0, 0)).isEqualTo(8 << 20);

        AzureUploadStore bounded = AzureUploadStore.builder(dummyContainer()).maxUploadSize(oneTib).build();
        assertThat((long) bounded.blockSize(info(OptionalLong.empty()), 0, 0) * (AzureUploadStore.MAX_BLOCKS - 1))
                .isGreaterThanOrEqualTo(oneTib);

        // after many blocks are used, the rest must still fit in the blocks left
        int used = 40_000;
        long inBlocks = used * (8L << 20);
        int size = store.blockSize(info(OptionalLong.of(oneTib)), used, inBlocks);
        assertThat(used + (oneTib - inBlocks + size - 1) / size).isLessThanOrEqualTo(AzureUploadStore.MAX_BLOCKS);

        AzureUploadStore small = AzureUploadStore.builder(dummyContainer()).blockSize(KIB).maxBlockSize(64 * KIB).build();
        assertThatThrownBy(() -> small.blockSize(info(OptionalLong.of(oneTib)), 0, 0))
                .isInstanceOf(IOException.class).hasMessageContaining("maxBlockSize");
    }

    @Test
    void deferredLengthDeclaredAfterTheDataAssemblesTheBlob() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStore();
        byte[] data = data(2 * BLOCK + 99);
        store.create(spec("deferred", OptionalLong.empty()));
        UploadInfo all = append(store, "deferred", data, 0, data.length);
        assertThat(all.isComplete()).isFalse();

        UploadInfo declared = store.declareLength(all, data.length);

        assertThat(declared.isComplete()).isTrue();
        assertThat(state(store, "deferred").assembled()).isTrue();
        assertThat(AzureTestEnvironment.read(store, "deferred")).isEqualTo(data);
    }

    @Test
    void deferredLengthDeclaredMidwayKeepsWriting() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStoreBuilder().commitMode(AzureUploadStore.CommitMode.ON_COMPLETION).build();
        byte[] data = data(BLOCK + 500);
        store.create(spec("mid", OptionalLong.empty()));
        UploadInfo first = append(store, "mid", data, 0, 300);

        store.declareLength(first, data.length);
        append(store, "mid", data, 300, data.length);

        assertThat(find(store, "mid").isComplete()).isTrue();
        assertThat(AzureTestEnvironment.read(store, "mid")).isEqualTo(data);
    }

    @Test
    void emptyUploadIsAnEmptyBlobAtOnce() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStore();

        store.create(spec("empty", 0));

        assertThat(AzureTestEnvironment.names(store)).containsExactly(".tus/empty.info", "empty");
        assertThat(blobSize(store, "empty")).isZero();
        assertThat(find(store, "empty").isComplete()).isTrue();
    }

    @Test
    void idsEndingWithADotAreRefused() {
        AzureUploadStore store = AzureTestEnvironment.newStore();

        assertThatThrownBy(() -> store.create(spec("abc.", 3))).isInstanceOf(IOException.class).hasMessageContaining("dot");
    }

    @Test
    void builderValidation() {
        assertThatThrownBy(() -> AzureUploadStore.builder(dummyContainer()).blockSize(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AzureUploadStore.builder(dummyContainer()).blockSize(2 * KIB).maxBlockSize(KIB).build())
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> AzureUploadStore.builder(dummyContainer()).maxUploadSize(AzureUploadStore.MAX_BLOB_SIZE + 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AzureUploadStore.builder(dummyContainer()).maxCopyBlockSize(AzureUploadStore.MAX_BLOCK_SIZE + 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AzureUploadStore.builder(dummyContainer()).mergeTailBelow(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void stateRoundTripsBlockIds() {
        byte[] token = new byte[12];
        token[0] = 7;
        AzureState.Run run = new AzureState.Run(Base64.getEncoder().encodeToString(token), 3);
        AzureState state = AzureState.EMPTY.append(run, 10, false)
                .append(new AzureState.Run(Base64.getEncoder().encodeToString(new byte[12]), 2), 5, true);

        AzureState decoded = AzureState.fromExtra(state.toExtra());

        assertThat(decoded).isEqualTo(state);
        assertThat(decoded.blockCount()).isEqualTo(4); // 3, minus the merged last, plus 2
        assertThat(decoded.blockIds()).doesNotHaveDuplicates().allSatisfy(id -> assertThat(id).hasSize(24));
        assertThat(decoded.blockIds().get(0)).isEqualTo(AzureUploadStore.blockId(token, 0));
    }

    static UploadInfo info(OptionalLong length) {
        return new UploadInfo("x", 0, length, UploadMetadata.empty(), UploadKind.REGULAR, Instant.EPOCH, Optional.empty());
    }

    static BlobContainerClient dummyContainer() {
        return new BlobContainerClientBuilder().endpoint("http://127.0.0.1:1/devstoreaccount1").containerName("none")
                .buildClient();
    }
}
