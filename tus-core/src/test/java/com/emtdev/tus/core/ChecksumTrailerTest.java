package com.emtdev.tus.core;

import com.emtdev.tus.core.http.TusResponse;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** checksum-trailer: K-05. */
class ChecksumTrailerTest extends TusServerTestBase {

    TestRequest patchWithTrailer(String location, long offset, String data, String... trailers) {
        return TestRequest.patch(location, offset, "")
                .header("Trailer", "Upload-Checksum")
                .body(TestBody.chunked(data).withTrailers(trailers));
    }

    @Test
    void k05_matchingTrailerIsAccepted() throws Exception {
        String location = create(11);

        TusResponse response = send(patchWithTrailer(location, 0, "hello world",
                "Upload-Checksum", "sha1 Kq5sNclPz7QV2+lfQIuc6R7oRu0="));

        assertThat(response.status()).isEqualTo(204);
        assertThat(header(response, "Upload-Offset")).isEqualTo("11");
    }

    @Test
    void k05_anyRegisteredAlgorithmWorks() throws Exception {
        String location = create(11);

        TusResponse response = send(patchWithTrailer(location, 0, "hello world", "Upload-Checksum", "crc32 DUoRhQ=="));

        assertThat(response.status()).isEqualTo(204);
    }

    @Test
    void k03_mismatchingTrailerIs460AndDiscards() throws Exception {
        String location = create(11);

        TusResponse response = send(patchWithTrailer(location, 0, "hello world", "Upload-Checksum", ChecksumTest.sha1("other")));

        assertThat(response.status()).isEqualTo(460);
        assertThat(header(send(TestRequest.head(location)), "Upload-Offset")).isEqualTo("0");
    }

    @Test
    void unsupportedAlgorithmInTrailerIs400AndDiscards() {
        String location = create(3);

        TusResponse response = send(patchWithTrailer(location, 0, "abc", "Upload-Checksum", "whirlpool AAAA"));

        assertThat(response.status()).isEqualTo(400);
        assertThat(header(send(TestRequest.head(location)), "Upload-Offset")).isEqualTo("0");
    }

    @Test
    void announcedButMissingTrailerMeansNoChecksum() {
        String location = create(3);

        assertThat(send(patchWithTrailer(location, 0, "abc")).status()).isEqualTo(204);
    }

    @Test
    void undeclaredTrailerCannotBeVerifiedAndIsRefused() throws Exception {
        String location = create(3);

        TusResponse response = send(TestRequest.patch(location, 0, "")
                .body(TestBody.chunked("abc").withTrailers("Upload-Checksum", ChecksumTest.sha1("abc"))));

        assertThat(response.status()).isEqualTo(400);
        assertThat(header(send(TestRequest.head(location)), "Upload-Offset")).isEqualTo("0");
    }

    @Test
    void headerTakesPrecedenceOverTrailerMode() throws Exception {
        String location = create(3);

        TusResponse response = send(patchWithTrailer(location, 0, "abc").header("Upload-Checksum", ChecksumTest.sha1("abc")));

        assertThat(response.status()).isEqualTo(204);
    }

    @Test
    void disabledTrailersAreIgnored() throws Exception {
        server = TusServer.builder(store).disable(TusExtension.CHECKSUM_TRAILER).build();
        String location = create(3);

        TusResponse response = send(patchWithTrailer(location, 0, "abc", "Upload-Checksum", ChecksumTest.sha1("xyz")));

        assertThat(response.status()).isEqualTo(204);
        assertThat(header(send(TestRequest.options("/files")), "Tus-Extension")).doesNotContain("checksum-trailer");
    }
}
