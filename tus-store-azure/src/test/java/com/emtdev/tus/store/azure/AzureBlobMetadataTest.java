package com.emtdev.tus.store.azure;

import com.azure.storage.blob.models.AccessTier;
import com.azure.storage.blob.models.BlobProperties;
import com.azure.storage.blob.options.BlockBlobCommitBlockListOptions;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadMetadata;
import com.emtdev.tus.core.upload.UploadSpec;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static com.emtdev.tus.store.azure.AzureTestSupport.BLOCK;
import static com.emtdev.tus.store.azure.AzureTestSupport.append;
import static com.emtdev.tus.store.azure.AzureTestSupport.data;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** AzureBlobCustomizer.fromTusMetadata(): content type and metadata of the finished blob. */
class AzureBlobMetadataTest {

    static String b64(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    static UploadMetadata metadata(String filetype) {
        return UploadMetadata.parse("filetype " + b64(filetype) + ",filename " + b64("résumé.pdf")
                + ",big " + b64("x".repeat(9000)) + ",My:Key " + b64("v") + ",1st " + b64("one") + ",empty");
    }

    static UploadSpec spec(String id, long length, UploadMetadata metadata) {
        return new UploadSpec(id, OptionalLong.of(length), metadata, UploadKind.REGULAR, Instant.EPOCH, Optional.empty());
    }

    @Test
    void contentTypeAndMetadataOnTheFinishedBlobOnly() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStoreBuilder().blobCustomizer(AzureBlobCustomizer.fromTusMetadata()).build();
        byte[] data = data(2 * BLOCK + 1);
        store.create(spec("f", data.length, metadata("image/png")));

        append(store, "f", data, 0, BLOCK);
        assertThat(properties(store, "f").getContentType()).as("intermediate commit").isNotEqualTo("image/png");
        assertThat(properties(store, "f").getMetadata()).isEmpty();

        append(store, "f", data, BLOCK, data.length);

        BlobProperties properties = properties(store, "f");
        assertThat(properties.getContentType()).isEqualTo("image/png");
        assertThat(properties.getMetadata()).containsOnly(
                Map.entry("filetype", "image/png"),
                Map.entry("filename", "r?sum?.pdf"),  // non-ASCII replaced
                Map.entry("my_key", "v"),             // ':' is not allowed in a C# identifier
                Map.entry("_1st", "one"));            // nor a leading digit
        // "big" (9000 bytes) does not fit in Azure's 8 KiB, "empty" has no value
    }

    @Test
    void emptyAndConcatenatedUploadsAreCustomizedToo() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStoreBuilder().blobCustomizer(AzureBlobCustomizer.fromTusMetadata()).build();
        store.create(spec("empty", 0, metadata("text/csv")));
        store.create(new UploadSpec("p", OptionalLong.of(3), UploadMetadata.empty(), UploadKind.PARTIAL, Instant.EPOCH, Optional.empty()));
        UploadInfo p = append(store, "p", new byte[]{1, 2, 3}, 0, 3);

        store.concatenate(new UploadSpec("fin", OptionalLong.of(6), metadata("application/pdf"),
                new UploadKind.Final(List.of("p", "p"), "final;/files/p /files/p"), Instant.EPOCH, Optional.empty()), List.of(p, p));

        assertThat(properties(store, "empty").getContentType()).isEqualTo("text/csv");
        assertThat(properties(store, "fin").getContentType()).isEqualTo("application/pdf");
        assertThat(properties(store, "fin").getMetadata()).containsEntry("my_key", "v");
    }

    @Test
    void invalidMediaTypeIsNotUsedAsContentType() throws Exception {
        AzureUploadStore store = AzureTestEnvironment.newStoreBuilder().blobCustomizer(AzureBlobCustomizer.fromTusMetadata()).build();
        store.create(spec("odd", 3, metadata("text/html\r\nX-Injected: 1")));

        append(store, "odd", new byte[]{1, 2, 3}, 0, 3);

        assertThat(properties(store, "odd").getContentType()).doesNotContain("html");
        assertThat(properties(store, "odd").getMetadata()).containsEntry("filetype", "text/html??X-Injected: 1");
    }

    @Test
    void customizersCombineAndKeepWhatTheOthersSet() throws Exception {
        AzureBlobCustomizer own = (upload, options) -> options.setMetadata(Map.of("Tenant", "acme"));
        AzureUploadStore store = AzureTestEnvironment.newStoreBuilder()
                .blobCustomizer(own.andThen(AzureBlobCustomizer.fromTusMetadata()).andThen(AzureBlobCustomizer.accessTier(AccessTier.COOL)))
                .build();
        store.create(spec("c", 3, UploadMetadata.empty().with("tenant", "evil").with("filetype", "text/plain")));

        append(store, "c", new byte[]{1, 2, 3}, 0, 3);

        BlobProperties properties = properties(store, "c");
        // names are case-insensitive (Azurite even returns them lower-cased): the existing entry wins
        Map<String, String> metadata = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        metadata.putAll(properties.getMetadata());
        assertThat(metadata).hasSize(2).containsEntry("tenant", "acme").containsEntry("filetype", "text/plain");
        assertThat(properties.getAccessTier()).isEqualTo(AccessTier.COOL);
    }

    @Test
    void sanitizing() {
        assertThat(TusMetadataBlobCustomizer.sanitizeName("Content-Disposition")).isEqualTo("content_disposition");
        assertThat(TusMetadataBlobCustomizer.sanitizeName("9lives")).isEqualTo("_9lives");
        assertThat(TusMetadataBlobCustomizer.sanitizeName("ünï")).isEqualTo("_n_");
        assertThat(TusMetadataBlobCustomizer.contentType(UploadMetadata.empty().with("filetype", "text/plain; charset=utf-8")))
                .contains("text/plain; charset=utf-8");
        assertThat(TusMetadataBlobCustomizer.contentType(UploadMetadata.empty().with("filetype", "a/b/c"))).isEmpty();

        UploadMetadata metadata = UploadMetadata.empty().with("a", "1234").with("b", "x".repeat(20)).with("c", "56").with("A", "dup");
        assertThat(TusMetadataBlobCustomizer.blobMetadata(metadata, 10))
                .containsExactly(Map.entry("a", "1234"), Map.entry("c", "56"));
        assertThat(TusMetadataBlobCustomizer.blobMetadata(metadata, 0)).isEmpty();
        assertThatThrownBy(() -> AzureBlobCustomizer.fromTusMetadata(8193)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void budgetCountsEntriesSetBefore() {
        BlockBlobCommitBlockListOptions options = new BlockBlobCommitBlockListOptions(List.of())
                .setMetadata(Map.of("k", "x".repeat(8180)));
        UploadInfo upload = new UploadInfo("u", 0, OptionalLong.of(1), UploadMetadata.empty().with("a", "12345678901").with("b", "1"),
                UploadKind.REGULAR, Instant.EPOCH, Optional.empty());

        AzureBlobCustomizer.fromTusMetadata().commitBlockList(upload, options);

        assertThat(options.getMetadata()).containsOnlyKeys("k", "b");
    }

    private static BlobProperties properties(AzureUploadStore store, String id) {
        return store.blockBlob(store.dataBlobName(id)).getProperties();
    }
}
