package com.emtdev.tus.store.gcs;

import com.emtdev.tus.core.upload.UploadInfo;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

import static com.emtdev.tus.store.gcs.GcsTestSupport.KIB;
import static com.emtdev.tus.store.gcs.GcsTestSupport.append;
import static com.emtdev.tus.store.gcs.GcsTestSupport.data;
import static com.emtdev.tus.store.gcs.GcsTestSupport.find;
import static com.emtdev.tus.store.gcs.GcsTestSupport.spec;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** DownloadSupport: ranged reads of the finished file. */
class GcsDownloadTest {

    @Test
    void fullAndPartialRangesOfAComposedUpload() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStoreBuilder().chunkSize(1024 * KIB).build();
        byte[] data = data(3 * 1024 * KIB + 10); // bigger than the reader's 2 MiB buffer
        store.create(spec("big", data.length));
        append(store, "big", data, 0, 5 * KIB);
        UploadInfo done = append(store, "big", data, 5 * KIB, data.length);

        assertThat(read(store, done, 0, data.length)).isEqualTo(data);
        assertThat(read(store, done, 5 * KIB - 3, 8)).isEqualTo(Arrays.copyOfRange(data, 5 * KIB - 3, 5 * KIB + 5));
        assertThat(read(store, done, data.length - 1, 1)).containsExactly(data[data.length - 1]);
        assertThat(read(store, done, 7, 0)).isEmpty();
    }

    @Test
    void rangesOfASingleObjectUpload() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStore();
        byte[] data = data(1000);
        store.create(spec("small", data.length));
        UploadInfo done = append(store, "small", data, 0, data.length);

        assertThat(read(store, done, 0, 1000)).isEqualTo(data);
        assertThat(read(store, done, 100, 50)).isEqualTo(Arrays.copyOfRange(data, 100, 150));
    }

    @Test
    void incompleteUploadsAndRangesOutsideAreRefused() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStore();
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

    private static byte[] read(GcsUploadStore store, UploadInfo upload, long from, long length) throws Exception {
        try (InputStream in = store.openContent(find(store, upload.id()), from, length)) {
            return in.readAllBytes();
        }
    }
}
