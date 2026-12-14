package com.emtdev.tus.store.azure;

import com.azure.core.util.BinaryData;
import com.azure.storage.blob.models.Block;
import com.azure.storage.blob.models.BlockList;
import com.azure.storage.blob.models.BlockListType;
import com.emtdev.tus.core.spi.UploadInfoCodec;
import com.emtdev.tus.core.spi.UploadLookup;
import com.emtdev.tus.core.spi.WriteSession;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadMetadata;
import com.emtdev.tus.core.upload.UploadSpec;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;

/** Shared helpers of the focused tests. */
final class AzureTestSupport {

    static final int KIB = 1024;
    static final int BLOCK = AzureTestEnvironment.TCK_BLOCK_SIZE;

    private AzureTestSupport() {
    }

    static UploadSpec spec(String id, OptionalLong length) {
        return new UploadSpec(id, length, UploadMetadata.parse("filetype dGV4dC9wbGFpbg=="), UploadKind.REGULAR,
                Instant.EPOCH, Optional.empty());
    }

    static UploadSpec spec(String id, long length) {
        return spec(id, OptionalLong.of(length));
    }

    static byte[] data(int size) {
        byte[] bytes = new byte[size];
        new Random(42).nextBytes(bytes);
        return bytes;
    }

    static UploadInfo find(AzureUploadStore store, String id) throws Exception {
        return ((UploadLookup.Found) store.find(id)).upload();
    }

    /** One session writing {@code data[from, to)} and committing; returns the upload after it. */
    static UploadInfo append(AzureUploadStore store, String id, byte[] data, int from, int to) throws Exception {
        try (WriteSession session = store.openWrite(find(store, id))) {
            session.write(ByteBuffer.wrap(data, from, to - from));
            session.commit();
        }
        return find(store, id);
    }

    static AzureState state(AzureUploadStore store, String id) throws Exception {
        byte[] bytes = store.blockBlob(store.infoName(id)).downloadContent().toBytes();
        return AzureState.fromExtra(UploadInfoCodec.decode(bytes).extra());
    }

    /** Overwrites the state blob, as a crash or another instance could leave it. */
    static void writeState(AzureUploadStore store, UploadInfo info, AzureState state) {
        store.blockBlob(store.infoName(info.id()))
                .upload(BinaryData.fromBytes(UploadInfoCodec.encode(info, state.toExtra())), true);
    }

    static BlockList blocks(AzureUploadStore store, String id) {
        return store.blockBlob(store.dataBlobName(id)).listBlocks(BlockListType.ALL);
    }

    static List<Long> committedSizes(AzureUploadStore store, String id) {
        return blocks(store, id).getCommittedBlocks().stream().map(Block::getSizeLong).toList();
    }

    static List<String> committedIds(AzureUploadStore store, String id) {
        return blocks(store, id).getCommittedBlocks().stream().map(Block::getName).toList();
    }

    static long blobSize(AzureUploadStore store, String id) {
        return store.blockBlob(store.dataBlobName(id)).getProperties().getBlobSize();
    }
}
