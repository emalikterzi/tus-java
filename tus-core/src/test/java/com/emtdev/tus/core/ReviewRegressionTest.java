package com.emtdev.tus.core;

import com.emtdev.tus.core.context.TusOperation;
import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.TusInterceptor;
import com.emtdev.tus.core.customize.TusRejectException;
import com.emtdev.tus.core.defaults.InMemoryUploadStore;
import com.emtdev.tus.core.http.TusHeaders;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.core.spi.WriteSession;
import com.emtdev.tus.core.upload.UploadInfo;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** Regressions for findings of the first independent review. */
class ReviewRegressionTest extends TusServerTestBase {

    @Test
    void protocolHeadersFromRejectionsAreDropped() {
        server = TusServer.builder(store).addInterceptor(new TusInterceptor() {
            @Override
            public void authorize(TusRequestContext context, TusOperation operation, UploadInfo upload) {
                throw new TusRejectException(403, "no",
                        TusHeaders.builder().add("Upload-Offset", "0").add("X-Reason", "policy").build());
            }
        }).build();
        String location = create(1);

        TusResponse response = send(TestRequest.head(location));

        assertThat(response.status()).isEqualTo(403);
        assertThat(response.headers().contains("Upload-Offset")).as("H-03").isFalse();
        assertThat(header(response, "X-Reason")).isEqualTo("policy");
    }

    @Test
    void protocolHeadersFromPreHandleAreDropped() {
        server = TusServer.builder(store).addInterceptor(new TusInterceptor() {
            @Override
            public Optional<TusResponse> preHandle(TusRequestContext context, TusOperation operation) {
                return Optional.of(TusResponse.status(200).header("Upload-Offset", "42").build());
            }
        }).build();

        assertThat(send(TestRequest.head("/files/x")).headers().contains("Upload-Offset")).isFalse();
    }

    @Test
    void exceptionMapperCannotTurnAFailureIntoSuccess() {
        InMemoryUploadStore failing = new InMemoryUploadStore() {
            @Override
            public WriteSession openWrite(UploadInfo upload) throws IOException {
                throw new IOException("bucket unavailable");
            }
        };
        server = TusServer.builder(failing)
                .addExceptionMapper((context, error) -> Optional.of(TusResponse.status(204).build()))
                .build();
        store = failing;
        String location = create(5);

        assertThat(send(TestRequest.patch(location, 0, "hello")).status()).isEqualTo(500);
    }

    @Test
    void cu04_storeFailureAfterCreationStillReturnsLocation() {
        InMemoryUploadStore failing = new InMemoryUploadStore() {
            @Override
            public WriteSession openWrite(UploadInfo upload) throws IOException {
                throw new IOException("bucket unavailable");
            }
        };
        server = TusServer.builder(failing).build();

        TusResponse response = send(TestRequest.post(5).upload("hello"));

        assertThat(response.status()).isEqualTo(201);
        assertThat(header(response, "Location")).isNotNull();
        assertThat(header(response, "Upload-Offset")).isEqualTo("0");
    }

    @Test
    void headOnTheWireNeverGetsABody() {
        server = TusServer.builder(store).methodOverride(com.emtdev.tus.core.customize.MethodOverridePolicy.any()).build();
        String location = create(5);

        TusResponse response = send(TestRequest.of("HEAD", location).header("X-HTTP-Method-Override", "PATCH"));

        assertThat(response.status()).isEqualTo(415);
        assertThat(response.body()).isEmpty();
    }

    @Test
    void cr05_rejectedPatchDoesNotDeclareTheLength() {
        String location = header(send(TestRequest.of("POST", "/files").header("Upload-Defer-Length", "1")), "Location");

        TusResponse response = send(TestRequest.patch(location, 0, "toolong").header("Upload-Length", 3));
        TusResponse head = send(TestRequest.head(location));

        assertThat(response.status()).isEqualTo(413);
        assertThat(header(head, "Upload-Defer-Length")).isEqualTo("1");
        assertThat(head.headers().contains("Upload-Length")).isFalse();
    }

    @Test
    void g05_leadingZerosAreValid() {
        String location = create(5);

        TusResponse response = send(TestRequest.patch(location, 0, "hello").header("Upload-Offset", "000000000000000000000"));

        assertThat(response.status()).isEqualTo(204);
    }

    @Test
    void g01_repeatedTusResumableIs400() {
        String location = create(5);

        assertThat(send(TestRequest.head(location).addHeader("Tus-Resumable", "1.0.0")).status()).isEqualTo(400);
    }

    @Test
    void c14_finalLengthAppearsOnceADeferredPartialDeclaresIt() {
        String a = header(send(TestRequest.post(2).header("Upload-Concat", "partial")), "Location");
        String b = header(send(TestRequest.of("POST", "/files").header("Upload-Concat", "partial")
                .header("Upload-Defer-Length", "1")), "Location");
        String fin = header(send(TestRequest.of("POST", "/files").header("Upload-Concat", "final;" + a + " " + b)), "Location");

        send(TestRequest.patch(b, 0, "c").header("Upload-Length", 3)); // declared, not complete

        assertThat(header(send(TestRequest.head(fin)), "Upload-Length")).isEqualTo("5");
    }

    @Test
    void deferredPartialCannotPushAWaitingFinalOverTheLimit() {
        server = TusServer.builder(store).sizeLimit(com.emtdev.tus.core.customize.SizeLimitPolicy.fixed(10)).build();
        String a = header(send(TestRequest.post(8).header("Upload-Concat", "partial")), "Location");
        String b = header(send(TestRequest.of("POST", "/files").header("Upload-Concat", "partial")
                .header("Upload-Defer-Length", "1")), "Location");
        send(TestRequest.of("POST", "/files").header("Upload-Concat", "final;" + a + " " + b));

        assertThat(send(TestRequest.patch(b, 0, "").header("Upload-Length", 5)).status()).isEqualTo(413);
    }

    @Test
    void unfinishedFinalsDoNotExpire() {
        server = TusServer.builder(store).expirationPolicy(com.emtdev.tus.core.customize.ExpirationPolicy
                .afterCreation(java.time.Duration.ofMinutes(1))).build();
        String a = header(send(TestRequest.post(2).header("Upload-Concat", "partial")), "Location");
        String fin = header(send(TestRequest.of("POST", "/files").header("Upload-Concat", "final;" + a)), "Location");

        assertThat(send(TestRequest.head(fin)).headers().contains("Upload-Expires")).isFalse();
    }

    @Test
    void assemblyCanRunInTheBackground() throws Exception {
        java.util.concurrent.ExecutorService background = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            server = TusServer.builder(store).assemblyExecutor(background).build();
            String a = header(send(TestRequest.post(2).header("Upload-Concat", "partial")), "Location");
            String fin = header(send(TestRequest.of("POST", "/files").header("Upload-Concat", "final;" + a)), "Location");

            assertThat(send(TestRequest.patch(a, 0, "ab")).status()).isEqualTo(204);
            background.submit(() -> { }).get(); // wait for the queued assembly

            assertThat(header(send(TestRequest.head(fin)), "Upload-Offset")).isEqualTo("2");
        } finally {
            background.shutdownNow();
        }
    }

    @Test
    void trailerChecksumIsRefusedWhenTheAdapterCannotDeliverTrailers() {
        String location = create(3);
        com.emtdev.tus.core.http.UploadBody withoutTrailers = com.emtdev.tus.core.http.UploadBody.empty(); // no trailers

        TusResponse response = send(TestRequest.patch(location, 0, "").header("Trailer", "Upload-Checksum").body(withoutTrailers));

        assertThat(response.status()).isEqualTo(400);
    }

    @Test
    void checksumAppliesToCreationWithUpload() throws Exception {
        TusResponse mismatch = send(TestRequest.post(3).upload("abc").header("Upload-Checksum", ChecksumTest.sha1("xyz")));
        TusResponse match = send(TestRequest.post(3).upload("abc").header("Upload-Checksum", ChecksumTest.sha1("abc")));

        assertThat(mismatch.status()).isEqualTo(201);
        assertThat(header(mismatch, "Upload-Offset")).as("discarded, client resends").isEqualTo("0");
        assertThat(header(match, "Upload-Offset")).isEqualTo("3");
    }

    @Test
    void trailerAlgorithmsCanBeRestricted() {
        server = TusServer.builder(store).trailerChecksumAlgorithms("crc32").build();
        String location = create(11);

        TusResponse sha1 = send(TestRequest.patch(location, 0, "").header("Trailer", "Upload-Checksum")
                .body(TestBody.chunked("hello world").withTrailers("Upload-Checksum", "sha1 Kq5sNclPz7QV2+lfQIuc6R7oRu0=")));
        TusResponse crc = send(TestRequest.patch(location, 0, "").header("Trailer", "Upload-Checksum")
                .body(TestBody.chunked("hello world").withTrailers("Upload-Checksum", "crc32 DUoRhQ==")));

        assertThat(sha1.status()).isEqualTo(400);
        assertThat(crc.status()).isEqualTo(204);
    }

    @Test
    void concatenationHoldsPartialLocks() {
        TusResponse created = send(TestRequest.post(2).header("Upload-Concat", "partial"));
        String partial = header(created, "Location");
        send(TestRequest.patch(partial, 0, "ab"));

        TusResponse response = send(TestRequest.of("POST", "/files").header("Upload-Concat", "final;" + partial + " " + partial));

        assertThat(response.status()).isEqualTo(201);
        assertThat(content(header(response, "Location"))).isEqualTo("abab");
    }
}
