package com.emtdev.tus.core;

import com.emtdev.tus.core.customize.SizeLimitPolicy;
import com.emtdev.tus.core.http.TusResponse;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** Core protocol of tus 1.0.0: general headers (G), HEAD (H), PATCH (P), OPTIONS (O). */
class CoreProtocolTest extends TusServerTestBase {

    @Nested
    class Versioning {

        @Test
        void g01_unsupportedVersionIs412WithTusVersionAndNothingIsProcessed() {
            TusResponse response = send(TestRequest.post(10).header("Tus-Resumable", "0.2.2"));

            assertThat(response.status()).isEqualTo(412);
            assertThat(header(response, "Tus-Version")).isEqualTo("1.0.0");
            assertThat(header(response, "Location")).isNull();
        }

        @Test
        void g02_missingVersionIs412() {
            String location = create(10);

            assertThat(send(TestRequest.head(location).without("Tus-Resumable")).status()).isEqualTo(412);
        }

        @Test
        void o02_optionsIgnoresTusResumable() {
            TusResponse response = send(TestRequest.options("/files").header("Tus-Resumable", "0.0.1"));

            assertThat(response.status()).isEqualTo(204);
        }
    }

    @Nested
    class Options {

        @Test
        void o01_advertisesVersionAndExtensions() {
            TusResponse response = send(TestRequest.options("/files"));

            assertThat(response.status()).isEqualTo(204);
            assertThat(header(response, "Tus-Version")).isEqualTo("1.0.0");
            assertThat(header(response, "Tus-Extension"))
                    .isEqualTo("creation,creation-with-upload,creation-defer-length,checksum,checksum-trailer,termination,concatenation,concatenation-unfinished");
            assertThat(header(response, "Tus-Checksum-Algorithm")).as("K-04").isEqualTo("sha1,md5,sha256,sha512,crc32");
            assertThat(header(response, "Tus-Max-Size")).as("G-08: no limit, no header").isNull();
            assertThat(response.body()).isEmpty();
        }

        @Test
        void g07_tusExtensionIsOmittedWhenNothingIsOffered() {
            server = TusServer.builder(store)
                    .disable(TusExtension.values())
                    .build();

            assertThat(send(TestRequest.options("/files")).headers().contains("Tus-Extension")).isFalse();
        }

        @Test
        void g08_advertisesMaxSize() {
            server = TusServer.builder(store).sizeLimit(SizeLimitPolicy.fixed(1024)).build();

            assertThat(header(send(TestRequest.options("/files/abc")), "Tus-Max-Size")).isEqualTo("1024");
        }
    }

    @Nested
    class Head {

        @Test
        void h01_h02_h05_offsetLengthAndNoStore() {
            String location = create(11);

            TusResponse response = send(TestRequest.head(location));

            assertThat(response.status()).isEqualTo(200);
            assertThat(header(response, "Upload-Offset")).isEqualTo("0");
            assertThat(header(response, "Upload-Length")).isEqualTo("11");
            assertThat(header(response, "Cache-Control")).isEqualTo("no-store");
            assertThat(header(response, "Upload-Defer-Length")).as("H-06: only while deferred").isNull();
            assertThat(response.body()).as("H-08").isEmpty();
        }

        @Test
        void h01_offsetIsPresentWhenComplete() {
            String location = create(5);
            send(TestRequest.patch(location, 0, "hello"));

            TusResponse response = send(TestRequest.head(location));

            assertThat(header(response, "Upload-Offset")).isEqualTo("5");
            assertThat(header(response, "Upload-Length")).isEqualTo("5");
        }

        @Test
        void h03_unknownUploadIs404WithoutOffset() {
            TusResponse response = send(TestRequest.head("/files/doesnotexist"));

            assertThat(response.status()).isEqualTo(404);
            assertThat(response.headers().contains("Upload-Offset")).isFalse();
            assertThat(response.body()).isEmpty();
        }

        @Test
        void h06_deferredLengthIsAnnounced() {
            TusResponse created = send(TestRequest.of("POST", "/files").header("Upload-Defer-Length", "1"));

            TusResponse response = send(TestRequest.head(header(created, "Location")));

            assertThat(header(response, "Upload-Defer-Length")).isEqualTo("1");
            assertThat(response.headers().contains("Upload-Length")).isFalse();
        }

        @Test
        void h07_metadataIsEchoedVerbatim() {
            String metadata = "filename d29ybGRfZG9taW5hdGlvbl9wbGFuLnBkZg==,is_confidential";
            String location = header(send(TestRequest.post(1).header("Upload-Metadata", metadata)), "Location");

            assertThat(header(send(TestRequest.head(location)), "Upload-Metadata")).isEqualTo(metadata);
        }

        @Test
        void g06_postCanBecomeDelete() {
            String location = create(3);

            TusResponse response = send(TestRequest.of("POST", location).header("X-HTTP-Method-Override", "DELETE"));

            assertThat(response.status()).isEqualTo(204);
            assertThat(send(TestRequest.head(location)).status()).isEqualTo(410);
        }
    }

    @Nested
    class Patch {

        @Test
        void p04_appendsAndReturnsNewOffset() {
            String location = create(11);

            TusResponse first = send(TestRequest.patch(location, 0, "hello"));
            TusResponse second = send(TestRequest.patch(location, 5, " world"));

            assertThat(first.status()).isEqualTo(204);
            assertThat(header(first, "Upload-Offset")).isEqualTo("5");
            assertThat(header(second, "Upload-Offset")).isEqualTo("11");
            assertThat(second.body()).isEmpty();
            assertThat(content(location)).isEqualTo("hello world");
        }

        @Test
        void p01_wrongContentTypeIs415() {
            String location = create(5);

            TusResponse response = send(TestRequest.patch(location, 0, "hello").header("Content-Type", "text/plain"));

            assertThat(response.status()).isEqualTo(415);
            assertThat(content(location)).isEmpty();
        }

        @Test
        void g09_contentTypeIsCaseInsensitiveAndIgnoresParameters() {
            String location = create(5);

            TusResponse response = send(TestRequest.patch(location, 0, "hello")
                    .header("content-type", "Application/Offset+Octet-Stream; charset=binary"));

            assertThat(response.status()).isEqualTo(204);
        }

        @Test
        void p02_offsetMismatchIs409AndLeavesUploadUntouched() {
            String location = create(10);
            send(TestRequest.patch(location, 0, "abc"));

            TusResponse response = send(TestRequest.patch(location, 0, "xyz"));

            assertThat(response.status()).isEqualTo(409);
            assertThat(content(location)).isEqualTo("abc");
        }

        @Test
        void p03_missingOffsetIs400() {
            String location = create(5);

            assertThat(send(TestRequest.patch(location, 0, "hello").without("Upload-Offset")).status()).isEqualTo(400);
        }

        @ParameterizedTest
        @ValueSource(strings = {"-1", "+0", "1.0", "0x0", "1 2", "", "99999999999999999999"})
        void g05_invalidOffsetIs400(String offset) {
            String location = create(5);

            assertThat(send(TestRequest.patch(location, 0, "hello").header("Upload-Offset", offset)).status())
                    .isEqualTo(400);
        }

        @Test
        void g05_repeatedOffsetHeaderIs400() {
            String location = create(5);

            assertThat(send(TestRequest.patch(location, 0, "hello").addHeader("Upload-Offset", "0")).status())
                    .isEqualTo(400);
        }

        @Test
        void p05_unknownUploadIs404() {
            assertThat(send(TestRequest.patch("/files/nope", 0, "x")).status()).isEqualTo(404);
        }

        @Test
        void p07_bytesReceivedBeforeAConnectionDropAreKept() {
            String location = create(10);
            TestBody body = TestBody.failingAfter(10, "abc", "de");

            TusResponse response = send(TestRequest.patch(location, 0, "").body(body));

            assertThat(response.status()).as("A2: retryable").isEqualTo(500);
            assertThat(header(send(TestRequest.head(location)), "Upload-Offset")).isEqualTo("5");
            assertThat(content(location)).isEqualTo("abcde");
            assertThat(body.allReleased()).isTrue();
        }

        @Test
        void p08_declaredBodyLongerThanUploadIsRejectedBeforeReading() {
            String location = create(3);
            TestBody body = TestBody.of("toolong");

            TusResponse response = send(TestRequest.patch(location, 0, "").body(body));

            assertThat(response.status()).isEqualTo(413);
            assertThat(body.nextCalls).hasValue(0);
        }

        @Test
        void p08_chunkedBodyIsCutAtUploadLength() {
            String location = create(3);
            TestBody body = TestBody.chunked("ab", "cdef");

            TusResponse response = send(TestRequest.patch(location, 0, "").body(body));

            assertThat(response.status()).isEqualTo(413);
            assertThat(content(location)).isEqualTo("abc");
            assertThat(body.allReleased()).isTrue();
        }

        @Test
        void p10_emptyPatchIsAccepted() {
            String location = create(3);

            TusResponse response = send(TestRequest.patch(location, 0, ""));

            assertThat(response.status()).isEqualTo(204);
            assertThat(header(response, "Upload-Offset")).isEqualTo("0");
        }

        @Test
        void chunksAreReleasedExactlyOnce() {
            String location = create(9);
            TestBody body = TestBody.of("abc", "def", "ghi");

            send(TestRequest.patch(location, 0, "").body(body));

            assertThat(body.handedOut).hasValue(3);
            assertThat(body.allReleased()).isTrue();
        }
    }

    @Nested
    class DeferredLength {

        String createDeferred() {
            return header(send(TestRequest.of("POST", "/files").header("Upload-Defer-Length", "1")), "Location");
        }

        @Test
        void p10_cr05_lengthCanBeDeclaredWithAnEmptyPatch() {
            String location = createDeferred();
            send(TestRequest.patch(location, 0, "abc"));

            TusResponse response = send(TestRequest.patch(location, 3, "").header("Upload-Length", 5));

            assertThat(response.status()).isEqualTo(204);
            assertThat(header(send(TestRequest.head(location)), "Upload-Length")).isEqualTo("5");
        }

        @Test
        void cr05_lengthCannotChangeOnceSet() {
            String location = createDeferred();
            send(TestRequest.patch(location, 0, "").header("Upload-Length", 5));

            assertThat(send(TestRequest.patch(location, 0, "").header("Upload-Length", 6)).status()).isEqualTo(400);
        }

        @Test
        void cr05_repeatingAKnownLengthIs400AsInTusd() {
            String known = header(send(TestRequest.post(5)), "Location");

            TusResponse response = send(TestRequest.patch(known, 0, "abc").header("Upload-Length", 5));

            assertThat(response.status()).isEqualTo(400);
            assertThat(send(TestRequest.head(known)).headers().first("Upload-Offset")).hasValue("0");
        }

        @Test
        void cr05_lengthBelowOffsetIs400() {
            String location = createDeferred();
            send(TestRequest.patch(location, 0, "abcd"));

            assertThat(send(TestRequest.patch(location, 4, "").header("Upload-Length", 2)).status()).isEqualTo(400);
        }

        @Test
        void p09_sizeLimitIsEnforcedWhileStreamingADeferredUpload() {
            server = TusServer.builder(store).sizeLimit(SizeLimitPolicy.fixed(4)).build();
            String location = createDeferred();

            TusResponse response = send(TestRequest.patch(location, 0, "").body(TestBody.chunked("abc", "def")));

            assertThat(response.status()).isEqualTo(413);
            assertThat(content(location)).isEqualTo("abcd");
        }
    }

    @Nested
    class Routing {

        @Test
        void unknownPathIs404() {
            assertThat(send(TestRequest.head("/elsewhere/abc")).status()).isEqualTo(404);
        }

        @Test
        void wrongMethodIs405WithAllow() {
            String location = create(1);

            TusResponse response = send(TestRequest.of("GET", location));

            assertThat(response.status()).isEqualTo(405);
            assertThat(header(response, "Allow")).isEqualTo("HEAD, PATCH, DELETE, OPTIONS");
        }
    }
}
