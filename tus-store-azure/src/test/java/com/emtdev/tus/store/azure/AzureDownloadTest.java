package com.emtdev.tus.store.azure;

import com.emtdev.tus.core.upload.UploadInfo;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

import static com.emtdev.tus.store.azure.AzureTestSupport.BLOCK;
import static com.emtdev.tus.store.azure.AzureTestSupport.append;
import static com.emtdev.tus.store.azure.AzureTestSupport.data;
import static com.emtdev.tus.store.azure.AzureTestSupport.find;
import static com.emtdev.tus.store.azure.AzureTestSupport.spec;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** DownloadSupport: ranged reads of the finished blob. */
class AzureDownloadTest {

    @Test
    void fullAndPartialRangesAcrossBlocks() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStoreBuilder().downloadBlockSize(10_000).build();
        byte[] data = data(3 * BLOCK + 10);
        store.create(spec("big", data.length));
        UploadInfo done = append(store, "big", data, 0, data.length);

        assertThat(read(store, done, 0, data.length)).isEqualTo(data); // many ranged reads of 10,000
        assertThat(read(store, done, BLOCK - 3, 8)).isEqualTo(Arrays.copyOfRange(data, BLOCK - 3, BLOCK + 5));
        assertThat(read(store, done, data.length - 1, 1)).containsExactly(data[data.length - 1]);
        assertThat(read(store, done, 7, 0)).isEmpty();
    }

    @Test
    void incompleteUploadsAndRangesOutsideAreRefused() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStore();
        store.create(spec("partway", 10));
        UploadInfo partway = append(store, "partway", new byte[10], 0, 4);
        store.create(spec("done", 3));
        UploadInfo done = append(store, "done", new byte[]{1, 2, 3}, 0, 3);

        assertThatThrownBy(() -> store.openContent(partway, 0, 4)).isInstanceOf(IOException.class)
                .hasMessageContaining("not complete");
        assertThatThrownBy(() -> store.openContent(done, 2, 2)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> store.openContent(done, -1, 1)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> store.openContent(done, 1, Long.MAX_VALUE)).isInstanceOf(IOException.class);
    }

    private static byte[] read(AzureUploadStore store, UploadInfo upload, long from, long length) throws Exception {
        try (InputStream in = store.openContent(find(store, upload.id()), from, length)) {
            return in.readAllBytes();
        }
    }
}
