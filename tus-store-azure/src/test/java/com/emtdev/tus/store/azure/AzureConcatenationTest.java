package com.emtdev.tus.store.azure;

import com.azure.storage.blob.BlobClient;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadMetadata;
import com.emtdev.tus.core.upload.UploadSpec;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static com.emtdev.tus.store.azure.AzureTestSupport.BLOCK;
import static com.emtdev.tus.store.azure.AzureTestSupport.append;
import static com.emtdev.tus.store.azure.AzureTestSupport.committedSizes;
import static com.emtdev.tus.store.azure.AzureTestSupport.data;
import static org.assertj.core.api.Assertions.assertThat;

/** Concatenation: server-side copies (Put Block From URL) and the streaming fallback. */
class AzureConcatenationTest {

    private final AzureTestEnvironment.RequestRecorder recorder = new AzureTestEnvironment.RequestRecorder();

    private AzureUploadStore.Builder builder() {
        return AzureUploadStore.builder(AzureTestEnvironment.containerWith(recorder))
                .prefix(AzureTestEnvironment.newPrefix()).blockSize(BLOCK);
    }

    static UploadSpec partialSpec(String id, long length) {
        return new UploadSpec(id, OptionalLong.of(length), UploadMetadata.empty(), UploadKind.PARTIAL, Instant.EPOCH, Optional.empty());
    }

    static UploadSpec finalSpec(String id, String... partials) {
        StringBuilder header = new StringBuilder("final;");
        for (String partial : partials) {
            header.append(" /files/").append(partial);
        }
        return new UploadSpec(id, OptionalLong.empty(), UploadMetadata.empty(),
                new UploadKind.Final(List.of(partials), header.toString()), Instant.EPOCH, Optional.empty());
    }

    static UploadInfo partial(AzureUploadStore store, String id, byte[] data) throws Exception {
        store.create(partialSpec(id, data.length));
        return data.length == 0 ? AzureTestSupport.find(store, id) : append(store, id, data, 0, data.length);
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    @Test
    void partialsAreCopiedInsideAzureInRanges() throws Exception {
        AzureUploadStore store = builder().maxCopyBlockSize(50_000).build();
        byte[] a = data(BLOCK + 1);
        byte[] b = new byte[0];
        byte[] c = data(7);
        UploadInfo pa = partial(store, "a", a);
        UploadInfo pb = partial(store, "b", b);
        UploadInfo pc = partial(store, "c", c);
        recorder.reset();

        store.concatenate(finalSpec("f", "a", "b", "c", "a"), List.of(pa, pb, pc, pa));

        assertThat(recorder.count("PUT block fromurl")).as("2 ranges of a, none of b, 1 of c, 2 of a").isEqualTo(5);
        assertThat(recorder.count("PUT block")).as("nothing streamed").isZero();
        assertThat(committedSizes(store, "f")).containsExactly(50_000L, (long) a.length - 50_000, 7L, 50_000L, (long) a.length - 50_000);
        assertThat(AzureTestEnvironment.read(store, "f")).isEqualTo(concat(a, b, c, a));
        assertThat(AzureTestEnvironment.read(store, "a")).as("partials are kept").isEqualTo(a);
    }

    @Test
    void withoutServerSideCopyPartialsAreStreamed() throws Exception {
        AzureUploadStore store = builder().serverSideCopy(false).build();
        byte[] a = data(BLOCK + 1);
        byte[] c = data(7);
        UploadInfo pa = partial(store, "a", a);
        UploadInfo pc = partial(store, "c", c);
        recorder.reset();

        store.concatenate(finalSpec("f", "a", "c"), List.of(pa, pc));

        assertThat(recorder.count("PUT block fromurl")).isZero();
        assertThat(committedSizes(store, "f")).containsExactly((long) BLOCK, 8L);
        assertThat(AzureTestEnvironment.read(store, "f")).isEqualTo(concat(a, c));
    }

    @Test
    void refusedCopyFallsBackToStreaming() throws Exception {
        AzureUploadStore store = new AzureUploadStore(builder()) {
            @Override
            protected Optional<String> copySourceUrl(BlobClient source) {
                return Optional.of(source.getBlobUrl()); // no SAS: Azure cannot read the private source
            }
        };
        byte[] a = data(100);
        UploadInfo pa = partial(store, "a", a);
        recorder.reset();

        store.concatenate(finalSpec("f", "a", "a"), List.of(pa, pa));

        assertThat(recorder.count("PUT block fromurl")).isEqualTo(1);
        assertThat(recorder.count("PUT block")).isEqualTo(1);
        assertThat(AzureTestEnvironment.read(store, "f")).isEqualTo(concat(a, a));
    }

    @Test
    void unfinishedFinalIsCopiedWhenItsPartialsComplete() throws Exception {
        AzureUploadStore store = builder().build();
        store.create(partialSpec("p1", 3));
        store.create(partialSpec("p2", 2));
        UploadInfo fin = store.createUnfinishedFinal(finalSpec("f", "p1", "p2"));
        UploadInfo p1 = append(store, "p1", new byte[]{1, 2, 3}, 0, 3);
        UploadInfo p2 = append(store, "p2", new byte[]{4, 5}, 0, 2);
        recorder.reset();

        store.assembleFinal(fin, List.of(p1, p2));

        assertThat(recorder.count("PUT block fromurl")).isEqualTo(2);
        assertThat(AzureTestEnvironment.read(store, "f")).containsExactly(1, 2, 3, 4, 5);
    }
}
