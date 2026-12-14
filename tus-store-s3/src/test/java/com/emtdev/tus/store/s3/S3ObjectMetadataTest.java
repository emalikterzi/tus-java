package com.emtdev.tus.store.s3;

import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadMetadata;
import com.emtdev.tus.core.upload.UploadSpec;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static com.emtdev.tus.store.s3.S3UploadStoreTest.MIB;
import static com.emtdev.tus.store.s3.S3UploadStoreTest.append;
import static com.emtdev.tus.store.s3.S3UploadStoreTest.data;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** S3ObjectCustomizer.fromTusMetadata(): content type and user metadata of the finished file. */
class S3ObjectMetadataTest {

    static String b64(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    static UploadMetadata metadata(String filetype) {
        return UploadMetadata.parse("filetype " + b64(filetype) + ",filename " + b64("résumé.pdf")
                + ",big " + b64("x".repeat(3000)) + ",My:Key " + b64("v"));
    }

    static UploadSpec spec(String id, long length, UploadMetadata metadata) {
        return new UploadSpec(id, OptionalLong.of(length), metadata, UploadKind.REGULAR, Instant.EPOCH, Optional.empty());
    }

    @Test
    void contentTypeAndUserMetadataOnBothPaths() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStoreBuilder().objectCustomizer(S3ObjectCustomizer.fromTusMetadata()).build();
        byte[] large = data(5 * MIB + 1);
        store.create(spec("small", 3, metadata("image/png")));
        store.create(spec("large", large.length, metadata("image/png")));

        append(store, "small", new byte[]{1, 2, 3}, 0, 3);       // single PUT
        append(store, "large", large, 0, large.length);          // multipart

        for (String id : new String[]{"small", "large"}) {
            HeadObjectResponse head = head(store, id);
            assertThat(head.contentType()).as(id).isEqualTo("image/png");
            assertThat(head.metadata()).as(id).containsOnly(
                    Map.entry("filetype", "image/png"),
                    Map.entry("filename", "r?sum?.pdf"),   // non-ASCII replaced, as tusd does
                    Map.entry("my_key", "v"));             // ':' is not allowed in a header name
            // "big" (3000 bytes) does not fit in S3's 2 KB and was left out
        }
    }

    @Test
    void invalidMediaTypeIsNotUsedAsContentType() throws Exception {
        S3UploadStore store = S3TestEnvironment.newStoreBuilder().objectCustomizer(S3ObjectCustomizer.fromTusMetadata()).build();
        store.create(spec("odd", 3, metadata("text/html\r\nX-Injected: 1")));

        append(store, "odd", new byte[]{1, 2, 3}, 0, 3);

        assertThat(head(store, "odd").contentType()).doesNotContain("html");
        assertThat(head(store, "odd").metadata()).containsEntry("filetype", "text/html??X-Injected: 1");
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

        assertThat(TusMetadataObjectCustomizer.userMetadata(metadata, 10))
                .containsExactly(Map.entry("a", "1234"), Map.entry("c", "56"));
        assertThat(TusMetadataObjectCustomizer.userMetadata(metadata, 0)).isEmpty();
        assertThatThrownBy(() -> S3ObjectCustomizer.fromTusMetadata(2049)).isInstanceOf(IllegalArgumentException.class);
    }

    private static HeadObjectResponse head(S3UploadStore store, String id) {
        return S3TestEnvironment.client().headObject(b -> b.bucket(S3TestEnvironment.bucket()).key(store.objectKey(id)));
    }
}
