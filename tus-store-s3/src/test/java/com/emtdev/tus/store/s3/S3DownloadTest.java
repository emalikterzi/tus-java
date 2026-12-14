package com.emtdev.tus.store.s3;

import com.emtdev.tus.core.spi.UploadLookup;
import com.emtdev.tus.core.upload.UploadInfo;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.OptionalLong;

import static com.emtdev.tus.store.s3.S3UploadStoreTest.MIB;
import static com.emtdev.tus.store.s3.S3UploadStoreTest.append;
import static com.emtdev.tus.store.s3.S3UploadStoreTest.data;
import static com.emtdev.tus.store.s3.S3UploadStoreTest.spec;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** DownloadSupport: ranged reads of the finished file. */
class S3DownloadTest {

    @Test
    void fullAndPartialRangesOfAMultipartUpload() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStore();
        byte[] data = data(5 * MIB + 10);
        store.create(spec("big", OptionalLong.of(data.length)));
        UploadInfo done = append(store, "big", data, 0, data.length);

        assertThat(read(store, done, 0, data.length)).isEqualTo(data);
        assertThat(read(store, done, 5 * MIB - 3, 8)).isEqualTo(Arrays.copyOfRange(data, 5 * MIB - 3, 5 * MIB + 5));
        assertThat(read(store, done, data.length - 1, 1)).containsExactly(data[data.length - 1]);
        assertThat(read(store, done, 7, 0)).isEmpty();
    }

    @Test
    void rangesOfASinglePutUpload() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStore();
        byte[] data = data(1000);
        store.create(spec("small", OptionalLong.of(data.length)));
        UploadInfo done = append(store, "small", data, 0, data.length);

        assertThat(read(store, done, 0, 1000)).isEqualTo(data);
        assertThat(read(store, done, 100, 50)).isEqualTo(Arrays.copyOfRange(data, 100, 150));
    }

    @Test
    void incompleteUploadsAndRangesOutsideAreRefused() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStore();
        store.create(spec("partway", OptionalLong.of(10)));
        UploadInfo partway = append(store, "partway", new byte[10], 0, 4);
        store.create(spec("done", OptionalLong.of(3)));
        UploadInfo done = append(store, "done", new byte[]{1, 2, 3}, 0, 3);

        assertThatThrownBy(() -> store.openContent(partway, 0, 4)).isInstanceOf(IOException.class)
                .hasMessageContaining("not complete");
        assertThatThrownBy(() -> store.openContent(done, 2, 2)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> store.openContent(done, -1, 1)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> store.openContent(done, 1, Long.MAX_VALUE)).isInstanceOf(IOException.class);
    }

    private static byte[] read(S3UploadStore store, UploadInfo upload, long from, long length) throws Exception {
        UploadInfo found = ((UploadLookup.Found) store.find(upload.id())).upload();
        try (InputStream in = store.openContent(found, from, length)) {
            return in.readAllBytes();
        }
    }
}
