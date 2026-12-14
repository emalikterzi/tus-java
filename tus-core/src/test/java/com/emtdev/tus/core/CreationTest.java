package com.emtdev.tus.core;

import com.emtdev.tus.core.customize.SizeLimitPolicy;
import com.emtdev.tus.core.customize.UploadListener;
import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.core.upload.UploadInfo;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Creation, creation-defer-length, creation-with-upload: sections CR and CU. */
class CreationTest extends TusServerTestBase {

    final List<String> events = new ArrayList<>();

    @Override
    TusServer.Builder configure(TusServer.Builder builder) {
        return builder.sizeLimit(SizeLimitPolicy.fixed(100)).addListener(new UploadListener() {
            @Override
            public void onCreated(TusRequestContext context, UploadInfo upload) {
                events.add("created");
            }

            @Override
            public void onCompleted(TusRequestContext context, UploadInfo upload) {
                events.add("completed");
            }
        });
    }

    @Test
    void cr08_createdWithRelativeLocation() {
        TusResponse response = send(TestRequest.post(10));

        assertThat(response.status()).isEqualTo(201);
        assertThat(header(response, "Location")).matches("/files/[0-9a-f]{32}");
        assertThat(events).containsExactly("created");
    }

    @Test
    void cr02_lengthOrDeferIsRequired() {
        assertThat(send(TestRequest.of("POST", "/files")).status()).isEqualTo(400);
    }

    @Test
    void cr02_lengthAndDeferAreExclusive() {
        assertThat(send(TestRequest.post(10).header("Upload-Defer-Length", "1")).status()).isEqualTo(400);
    }

    @Test
    void cr03_deferMustBeOne() {
        assertThat(send(TestRequest.of("POST", "/files").header("Upload-Defer-Length", "2")).status()).isEqualTo(400);
    }

    @Test
    void cr04_deferIsRejectedWhenDisabled() {
        server = TusServer.builder(store).disable(TusExtension.CREATION_DEFER_LENGTH).build();

        assertThat(send(TestRequest.of("POST", "/files").header("Upload-Defer-Length", "1")).status()).isEqualTo(400);
    }

    @Test
    void cr06_zeroLengthUploadIsCompleteImmediately() {
        String location = create(0);

        assertThat(events).containsExactly("created", "completed");
        TusResponse head = send(TestRequest.head(location));
        assertThat(header(head, "Upload-Offset")).isEqualTo("0");
        assertThat(header(head, "Upload-Length")).isEqualTo("0");
    }

    @Test
    void cr07_tooLargeIs413() {
        assertThat(send(TestRequest.post(101)).status()).isEqualTo(413);
    }

    @Test
    void cr09_invalidMetadataIs400() {
        assertThat(send(TestRequest.post(1).header("Upload-Metadata", "a b c")).status()).isEqualTo(400);
    }

    @Test
    void cr09_blankMetadataMeansNoMetadata() {
        TusResponse created = send(TestRequest.post(1).header("Upload-Metadata", "  "));

        assertThat(created.status()).isEqualTo(201);
        TusResponse head = send(TestRequest.head(header(created, "Location")));
        assertThat(head.headers().first("Upload-Metadata")).isEmpty();
    }

    @Test
    void cr09_emptyPairsAreStillRejected() {
        assertThat(send(TestRequest.post(1).header("Upload-Metadata", "a YQ==,,b Yg==")).status()).isEqualTo(400);
    }

    @Test
    void cr10_oversizedMetadataIs400() {
        String huge = "k " + "QUFB".repeat(2000);

        assertThat(send(TestRequest.post(1).header("Upload-Metadata", huge)).status()).isEqualTo(400);
    }

    @Test
    void cu03_creationWithUploadReturnsOffset() {
        TusResponse response = send(TestRequest.post(11).upload("hello"));

        assertThat(response.status()).isEqualTo(201);
        assertThat(header(response, "Upload-Offset")).isEqualTo("5");
        assertThat(content(header(response, "Location"))).isEqualTo("hello");
    }

    @Test
    void cu03_completeCreationWithUploadFiresCompleted() {
        send(TestRequest.post(5).upload("hello"));

        assertThat(events).containsExactly("created", "completed");
    }

    @Test
    void cu02_bodyWithWrongContentTypeIs415AndCreatesNothing() {
        TusResponse response = send(TestRequest.post(5).body(TestBody.of("hello")).header("Content-Type", "text/plain"));

        assertThat(response.status()).isEqualTo(415);
        assertThat(events).isEmpty();
    }

    @Test
    void cu04_bodyFailureStillReturnsLocationAndPartialOffset() {
        TusResponse response = send(TestRequest.post(10)
                .header("Content-Type", "application/offset+octet-stream")
                .body(TestBody.failingAfter(10, "abc")));

        assertThat(response.status()).isEqualTo(201);
        assertThat(header(response, "Location")).isNotNull();
        assertThat(header(response, "Upload-Offset")).isEqualTo("3");
    }

    @Test
    void p08_creationBodyLongerThanLengthIsRejectedBeforeCreating() {
        assertThat(send(TestRequest.post(3).upload("hello")).status()).isEqualTo(413);
        assertThat(events).isEmpty();
    }
}
