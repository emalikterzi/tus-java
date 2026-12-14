package com.emtdev.tus.store.gcs;

import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadMetadata;
import com.emtdev.tus.core.upload.UploadSpec;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobInfo;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.emtdev.tus.store.gcs.GcsTestSupport.KIB;
import static com.emtdev.tus.store.gcs.GcsTestSupport.append;
import static com.emtdev.tus.store.gcs.GcsTestSupport.data;
import static com.emtdev.tus.store.gcs.GcsTestSupport.find;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** GcsObjectCustomizer and fromTusMetadata(): content type and custom metadata on every path to the final object. */
class GcsObjectMetadataTest {

    private static String b64(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    static UploadMetadata metadata(String filetype) {
        return UploadMetadata.parse("filetype " + b64(filetype) + ",filename " + b64("résumé.pdf") + ",my:key " + b64("v")
                + ",ctl " + b64("a\r\nb") + ",big " + b64("x".repeat(9000)));
    }

    static UploadSpec spec(String id, long length, UploadMetadata metadata) {
        return new UploadSpec(id, OptionalLong.of(length), metadata, UploadKind.REGULAR, Instant.EPOCH, Optional.empty());
    }

    @Test
    void contentTypeAndCustomMetadataOnTheSingleObjectAndTheComposePath() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStoreBuilder().chunkSize(KIB)
                .inlineStateLimit(0) // the metadata is too large for an inline state
                .objectCustomizer(GcsObjectCustomizer.fromTusMetadata()).build();
        byte[] large = data(3 * KIB);
        store.create(spec("small", 3, metadata("image/png")));
        store.create(spec("large", large.length, metadata("image/png")));
        store.create(spec("empty", 0, metadata("image/png")));

        append(store, "small", new byte[]{1, 2, 3}, 0, 3);   // single upload
        append(store, "large", large, 0, 2 * KIB);           // chunks ...
        append(store, "large", large, 2 * KIB, large.length); // ... composed

        for (String id : new String[]{"small", "large", "empty"}) {
            Blob blob = GcsTestEnvironment.blob(store, id);
            assertThat(blob.getContentType()).as(id).isEqualTo("image/png");
            assertThat(blob.getMetadata()).as(id).containsOnly(
                    Map.entry("filetype", "image/png"),
                    Map.entry("filename", "résumé.pdf"),  // Unicode kept: GCS stores UTF-8 values
                    Map.entry("my_key", "v"),             // ':' is not allowed in a header name
                    Map.entry("ctl", "a??b"));            // control characters replaced
            // "big" (9000 bytes) does not fit in GCS's 8 KiB and was left out
        }
    }

    @Test
    void concatenatedFinalsGetTheFinalsMetadata() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStoreBuilder()
                .objectCustomizer(GcsObjectCustomizer.fromTusMetadata()).build();
        store.create(GcsTestSupport.partial("p1", 2));
        store.create(GcsTestSupport.partial("p2", 2));
        UploadInfo p1 = append(store, "p1", new byte[]{1, 2}, 0, 2);
        UploadInfo p2 = append(store, "p2", new byte[]{3, 4}, 0, 2);
        UploadSpec fin = new UploadSpec("f", OptionalLong.of(4), UploadMetadata.parse("filetype " + b64("text/csv")),
                new UploadKind.Final(List.of("p1", "p2"), "final; /files/p1 /files/p2"), Instant.EPOCH, Optional.empty());

        store.concatenate(fin, List.of(p1, p2));

        assertThat(GcsTestEnvironment.blob(store, "f").getContentType()).isEqualTo("text/csv");
        assertThat(GcsTestEnvironment.read(store, "f")).containsExactly(1, 2, 3, 4);
    }

    @Test
    void chunkCustomizerAppliesToEveryChunkAndTheStoreKeepsTheNames() throws Exception {
        List<String> chunks = new CopyOnWriteArrayList<>();
        GcsObjectCustomizer customizer = new GcsObjectCustomizer() {
            @Override
            public void chunkObject(UploadInfo upload, BlobInfo.Builder object) {
                chunks.add(upload.id());
                object.setContentType("application/x-tus-chunk").setBlobId(com.google.cloud.storage.BlobId.of("x", "y"));
            }

            @Override
            public void finalObject(UploadInfo upload, BlobInfo.Builder object) {
                object.setContentType("application/x-final").setBlobId(com.google.cloud.storage.BlobId.of("x", "y"));
            }
        };
        GcsUploadStore store = GcsTestEnvironment.newStoreBuilder().chunkSize(KIB).objectCustomizer(customizer).build();
        byte[] data = data(3 * KIB);
        store.create(spec("c", data.length, UploadMetadata.empty()));
        append(store, "c", data, 0, 2 * KIB);
        assertThat(GcsTestSupport.chunkNames(store, "c")).hasSize(2);
        assertThat(GcsTestEnvironment.blob(store, GcsTestSupport.chunkNames(store, "c").get(0)).getContentType())
                .isEqualTo("application/x-tus-chunk");

        append(store, "c", data, 2 * KIB, data.length);

        assertThat(chunks).hasSize(3).containsOnly("c");
        // content type rather than e.g. cache control: fake-gcs-server drops cacheControl
        assertThat(GcsTestEnvironment.blob(store, "c").getContentType()).isEqualTo("application/x-final");
        assertThat(find(store, "c").isComplete()).isTrue();
    }

    @Test
    void invalidMediaTypeIsNotUsedAsContentType() throws Exception {
        GcsUploadStore store = GcsTestEnvironment.newStoreBuilder().objectCustomizer(GcsObjectCustomizer.fromTusMetadata()).build();
        store.create(spec("odd", 3, UploadMetadata.parse("filetype " + b64("text/html\r\nX-Injected: 1"))));

        append(store, "odd", new byte[]{1, 2, 3}, 0, 3);

        assertThat(GcsTestEnvironment.blob(store, "odd").getContentType()).doesNotContain("html");
        assertThat(GcsTestEnvironment.blob(store, "odd").getMetadata()).containsEntry("filetype", "text/html??X-Injected: 1");
    }

    @Test
    void mediaTypeValidation() {
        assertThat(TusMetadataObjectCustomizer.contentType(UploadMetadata.empty().with("filetype", "text/plain; charset=utf-8")))
                .contains("text/plain; charset=utf-8");
        assertThat(TusMetadataObjectCustomizer.contentType(UploadMetadata.empty().with("filetype", "application/vnd.api+json")))
                .contains("application/vnd.api+json");
        assertThat(TusMetadataObjectCustomizer.contentType(UploadMetadata.empty().with("filetype", "text"))).isEmpty();
        assertThat(TusMetadataObjectCustomizer.contentType(UploadMetadata.empty().with("filetype", "a/b/c"))).isEmpty();
        assertThat(TusMetadataObjectCustomizer.contentType(UploadMetadata.empty())).isEmpty();
    }

    @Test
    void entriesThatDoNotFitAreDroppedAndLaterOnesMayStillFit() {
        UploadMetadata metadata = UploadMetadata.empty().with("a", "1234").with("b", "x".repeat(20)).with("c", "56");

        assertThat(TusMetadataObjectCustomizer.customMetadata(metadata, 10))
                .containsExactly(Map.entry("a", "1234"), Map.entry("c", "56"));
        assertThat(TusMetadataObjectCustomizer.customMetadata(metadata, 0)).isEmpty();
        assertThat(TusMetadataObjectCustomizer.customMetadata(UploadMetadata.empty().with("k", "é"), 2))
                .as("the budget counts UTF-8 bytes").isEmpty();
        assertThatThrownBy(() -> GcsObjectCustomizer.fromTusMetadata(8193)).isInstanceOf(IllegalArgumentException.class);
    }
}
