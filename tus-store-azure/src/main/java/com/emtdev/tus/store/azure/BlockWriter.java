package com.emtdev.tus.store.azure;

import com.azure.storage.blob.specialized.BlockBlobClient;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/**
 * Buffers bytes into blocks of {@code blockSize} and stages every full block at once, so memory per
 * write is at most one block. The buffer grows with the bytes actually received, so a small request
 * never allocates a whole block. Staged blocks are uncommitted: the caller records them in the state
 * (and commits the block list), or abandons them, in which case Azure discards them with the next
 * block list commit or after a week.
 * <p>
 * A block whose staging failed stays in the buffer, so {@link #flush()} can try it again.
 */
final class BlockWriter {

    private final AzureUploadStore store;
    private final BlockBlobClient blob;
    private final String uploadId;
    private final int blockSize;
    private final int maxBlocks;
    private final byte[] token;
    private final List<String> ids = new ArrayList<>();
    private long stagedBytes;
    private long lastBlockSize;
    private byte[] buffer;
    private int buffered;

    /**
     * @param maxBlocks blocks this writer may stage before the blob reaches Azure's block limit
     */
    BlockWriter(AzureUploadStore store, BlockBlobClient blob, String uploadId, int blockSize, int maxBlocks) {
        this.store = store;
        this.blob = blob;
        this.uploadId = uploadId;
        this.blockSize = blockSize;
        this.maxBlocks = maxBlocks;
        this.token = store.newRunToken();
    }

    void write(ByteBuffer data) throws IOException {
        while (data.hasRemaining()) {
            if (buffered == blockSize) {
                stage(); // a block whose staging failed before
            }
            int n = Math.min(data.remaining(), blockSize - buffered);
            ensureCapacity(buffered + n);
            data.get(buffer, buffered, n);
            buffered += n;
            if (buffered == blockSize) {
                stage();
            }
        }
    }

    void write(byte[] bytes, int offset, int length) throws IOException {
        write(ByteBuffer.wrap(bytes, offset, length));
    }

    /** Stages the buffered bytes as the next block, whatever their size. */
    void flush() throws IOException {
        if (buffered > 0) {
            stage();
        }
    }

    private void stage() throws IOException {
        if (ids.size() >= maxBlocks) {
            throw new IOException("Upload " + uploadId + " needs more blocks than Azure allows per blob ("
                    + store.maxBlocksPerBlob() + "); raise blockSize or maxUploadSize, or send larger PATCH requests");
        }
        String id = AzureUploadStore.blockId(token, ids.size());
        store.stageBlock(blob, id, ByteBuffer.wrap(buffer, 0, buffered));
        ids.add(id);
        stagedBytes += buffered;
        lastBlockSize = buffered;
        buffered = 0;
    }

    private void ensureCapacity(int needed) {
        if (buffer == null) {
            buffer = new byte[Math.min(blockSize, Math.max(needed, 64 * 1024))];
        } else if (buffer.length < needed) {
            buffer = Arrays.copyOf(buffer, (int) Math.min(blockSize, Math.max(needed, 2L * buffer.length)));
        }
    }

    /** Ids of the staged blocks, in order. */
    List<String> ids() {
        return ids;
    }

    int stagedBlocks() {
        return ids.size();
    }

    long stagedBytes() {
        return stagedBytes;
    }

    long lastBlockSize() {
        return lastBlockSize;
    }

    /** The staged blocks as a run of the state; only valid with at least one block. */
    AzureState.Run run() {
        return new AzureState.Run(Base64.getEncoder().encodeToString(token), ids.size());
    }
}
