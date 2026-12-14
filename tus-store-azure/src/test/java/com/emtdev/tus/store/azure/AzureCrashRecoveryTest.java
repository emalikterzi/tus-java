package com.emtdev.tus.store.azure;

import com.azure.core.util.BinaryData;
import com.azure.storage.blob.models.BlobRequestConditions;
import com.azure.storage.blob.options.BlockBlobCommitBlockListOptions;
import com.azure.storage.blob.specialized.BlockBlobClient;
import com.emtdev.tus.core.spi.WriteSession;
import com.emtdev.tus.core.upload.UploadInfo;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;

import static com.emtdev.tus.store.azure.AzureTestSupport.BLOCK;
import static com.emtdev.tus.store.azure.AzureTestSupport.append;
import static com.emtdev.tus.store.azure.AzureTestSupport.blobSize;
import static com.emtdev.tus.store.azure.AzureTestSupport.blocks;
import static com.emtdev.tus.store.azure.AzureTestSupport.committedSizes;
import static com.emtdev.tus.store.azure.AzureTestSupport.data;
import static com.emtdev.tus.store.azure.AzureTestSupport.find;
import static com.emtdev.tus.store.azure.AzureTestSupport.spec;
import static com.emtdev.tus.store.azure.AzureTestSupport.state;
import static com.emtdev.tus.store.azure.AzureTestSupport.writeState;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Crashes, failures and orphaned blocks: the offset never claims bytes Azure does not hold. */
class AzureCrashRecoveryTest {

    /** A store whose {@code Put Block} fails from the {@code failFrom}-th call on, {@code times} times. */
    static AzureUploadStore failingStage(AzureUploadStore.Builder builder, int failFrom, int times) {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        return new AzureUploadStore(builder) {
            @Override
            protected void stageBlock(BlockBlobClient blob, String blockId, ByteBuffer data) throws IOException {
                if (calls.incrementAndGet() >= failFrom && failures.get() < times) {
                    failures.incrementAndGet();
                    throw new IOException("injected Put Block failure");
                }
                super.stageBlock(blob, blockId, data);
            }
        };
    }

    /** The process died while writing: blocks were staged, the state never saw them. */
    @Test
    void blocksStagedByACrashedWriteAreNeitherCountedNorKept() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStore();
        byte[] data = data(3 * BLOCK);
        store.create(spec("c", data.length));
        append(store, "c", data, 0, BLOCK);

        WriteSession crashed = store.openWrite(find(store, "c"));
        crashed.write(ByteBuffer.wrap(new byte[2 * BLOCK])); // two blocks staged; then the process dies
        assertThat(blocks(store, "c").getUncommittedBlocks()).hasSize(2);

        AzureUploadStore restarted = AzureTestEnvironment.newStoreBuilder().prefix(store.dataBlobName("")).build();
        assertThat(find(restarted, "c").offset()).isEqualTo(BLOCK);
        append(restarted, "c", data, BLOCK, data.length);

        assertThat(blocks(restarted, "c").getUncommittedBlocks()).as("discarded by the block list commit").isEmpty();
        assertThat(AzureTestEnvironment.read(restarted, "c")).isEqualTo(data);
    }

    @Test
    void abortedWriteLeavesTheOffsetAndItsBlocksAreDiscardedLater() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStoreBuilder().commitMode(AzureUploadStore.CommitMode.ON_COMPLETION).build();
        byte[] data = data(2 * BLOCK);
        store.create(spec("a", data.length));

        try (WriteSession session = store.openWrite(find(store, "a"))) {
            session.write(ByteBuffer.wrap(new byte[BLOCK + 1]));
            session.abort(); // checksum mismatch
        }
        assertThat(find(store, "a").offset()).isZero();
        append(store, "a", data, 0, data.length);

        assertThat(committedSizes(store, "a")).containsExactly((long) BLOCK, (long) BLOCK);
        assertThat(blocks(store, "a").getUncommittedBlocks()).isEmpty();
        assertThat(AzureTestEnvironment.read(store, "a")).isEqualTo(data);
    }

    /** The process died after recording the blocks, before committing the block list. */
    @Test
    void recordedButUncommittedBlocksAreCommittedByTheNextWrite() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStore();
        byte[] data = data(BLOCK + 300);
        store.create(spec("r", data.length));
        UploadInfo first = append(store, "r", data, 0, 100);   // committed: one 100-byte block
        AzureState before = state(store, "r");

        // stage the next 100 bytes and record them, as the crashed write did; no block list commit
        byte[] token = new byte[12];
        token[0] = 1;
        store.blockBlob(store.dataBlobName("r")).stageBlock(AzureUploadStore.blockId(token, 0),
                BinaryData.fromBytes(Arrays.copyOfRange(data, 100, 200)));
        writeState(store, first.withOffset(200),
                before.append(new AzureState.Run(Base64.getEncoder().encodeToString(token), 1), 100, false));
        assertThat(blobSize(store, "r")).isEqualTo(100);

        UploadInfo found = find(store, "r");
        assertThat(found.offset()).isEqualTo(200);
        append(store, "r", data, 200, data.length); // tail not merged (blob shorter than the offset)

        assertThat(AzureTestEnvironment.read(store, "r")).isEqualTo(data);
    }

    /** The process died after recording every byte, before committing the finished blob. */
    @Test
    void completedButUncommittedUploadIsFinishedByTheNextLookup() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStoreBuilder().commitMode(AzureUploadStore.CommitMode.ON_COMPLETION).build();
        byte[] data = data(BLOCK + 10);
        store.create(spec("f", OptionalLong.empty()));
        UploadInfo written = append(store, "f", data, 0, data.length);
        writeState(store, written.withLength(data.length), state(store, "f")); // length declared, crash

        UploadInfo found = find(store, "f");

        assertThat(found.isComplete()).isTrue();
        assertThat(state(store, "f").assembled()).isTrue();
        assertThat(AzureTestEnvironment.read(store, "f")).isEqualTo(data);
    }

    @Test
    void failedWriteKeepsTheBlocksStagedBeforeIt() throws Exception {
        // the 3rd Put Block fails, and so does the retry at commit: two blocks are kept
        AzureUploadStore store = failingStage(AzureTestEnvironment.newStoreBuilder(), 3, 2);
        byte[] data = data(4 * BLOCK);
        store.create(spec("w", data.length));

        WriteSession session = store.openWrite(find(store, "w"));
        assertThatThrownBy(() -> session.write(ByteBuffer.wrap(data))).hasMessageContaining("injected");
        assertThat(session.commit()).isEqualTo(2L * BLOCK);

        assertThat(find(store, "w").offset()).isEqualTo(2L * BLOCK);
        append(store, "w", data, 2 * BLOCK, data.length);
        assertThat(AzureTestEnvironment.read(store, "w")).isEqualTo(data);
    }

    @Test
    void blockThatFailedDuringTheWriteIsRetriedAtCommit() throws Exception {
        AzureUploadStore store = failingStage(AzureTestEnvironment.newStoreBuilder(), 2, 1);
        byte[] data = data(3 * BLOCK);
        store.create(spec("t", data.length));

        WriteSession session = store.openWrite(find(store, "t"));
        assertThatThrownBy(() -> session.write(ByteBuffer.wrap(data))).hasMessageContaining("injected");
        // the failed block is still buffered: commit stages it, so everything handed in so far is kept
        assertThat(session.commit()).isEqualTo(2L * BLOCK);
        append(store, "t", data, 2 * BLOCK, data.length);
        assertThat(AzureTestEnvironment.read(store, "t")).isEqualTo(data);
    }

    @Test
    void failureOfEveryBlockFailsTheCommitAndKeepsTheOffset() throws Exception {
        AzureUploadStore store = failingStage(AzureTestEnvironment.newStoreBuilder(), 1, Integer.MAX_VALUE);
        store.create(spec("x", 100));

        WriteSession session = store.openWrite(find(store, "x"));
        session.write(ByteBuffer.wrap(new byte[50]));
        assertThatThrownBy(session::commit).hasMessageContaining("injected");

        assertThat(find(store, "x").offset()).isZero();
    }

    @Test
    void failedMergeWriteKeepsTheOldLastBlock() throws Exception {
        byte[] data = data(1000);
        AzureUploadStore.Builder builder = AzureTestEnvironment.newStoreBuilder();
        AzureUploadStore plain = builder.build();
        plain.create(spec("g", data.length));
        append(plain, "g", data, 0, 100); // a small last block, merged by the next write

        AzureUploadStore failing = failingStage(builder, 1, Integer.MAX_VALUE);
        WriteSession session = failing.openWrite(find(failing, "g"));
        session.write(ByteBuffer.wrap(data, 100, 100));
        assertThatThrownBy(session::commit).hasMessageContaining("injected");

        assertThat(find(plain, "g").offset()).isEqualTo(100);
        append(plain, "g", data, 100, data.length);
        assertThat(AzureTestEnvironment.read(plain, "g")).isEqualTo(data);
    }

    /** A failed block list commit does not fail the write; the next one includes the blocks. */
    @Test
    void failedIntermediateCommitIsRepairedByTheNextWrite() throws Exception {
        AtomicInteger commits = new AtomicInteger();
        AzureUploadStore store = new AzureUploadStore(AzureTestEnvironment.newStoreBuilder()) {
            @Override
            protected void customizeIntermediateCommit(UploadInfo upload, BlockBlobCommitBlockListOptions options) {
                if (commits.incrementAndGet() == 2) { // make the second commit fail with 412
                    options.setRequestConditions(new BlobRequestConditions().setIfMatch("\"0x0\""));
                }
            }
        };
        byte[] data = data(3 * BLOCK);
        store.create(spec("i", data.length));
        append(store, "i", data, 0, BLOCK);

        UploadInfo second = append(store, "i", data, BLOCK, 2 * BLOCK);
        assertThat(second.offset()).isEqualTo(2L * BLOCK);
        assertThat(blobSize(store, "i")).as("block list not committed").isEqualTo(BLOCK);

        append(store, "i", data, 2 * BLOCK, data.length);
        assertThat(AzureTestEnvironment.read(store, "i")).isEqualTo(data);
    }

    /** ON_COMPLETION: Azure discarded the uncommitted blocks of an upload paused for over a week. */
    @Test
    void completionFailsClearlyWhenUncommittedBlocksAreGone() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStoreBuilder().commitMode(AzureUploadStore.CommitMode.ON_COMPLETION).build();
        store.create(spec("old", OptionalLong.empty()));
        UploadInfo written = append(store, "old", new byte[100], 0, 100);
        // what remains after garbage collection: the state lists blocks that no longer exist
        writeState(store, written, new AzureState(List.of(new AzureState.Run(
                Base64.getEncoder().encodeToString(new byte[12]), 1)), 100, false));

        assertThatThrownBy(() -> store.declareLength(find(store, "old"), 100))
                .isInstanceOf(IOException.class).hasMessageContaining("discards uncommitted blocks");
    }
}
