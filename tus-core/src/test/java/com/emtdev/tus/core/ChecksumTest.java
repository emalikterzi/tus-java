package com.emtdev.tus.core;

import com.emtdev.tus.core.http.TusResponse;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/** Checksum extension: section K. */
class ChecksumTest extends TusServerTestBase {

    static String sha1(String data) throws Exception {
        return "sha1 " + Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1").digest(data.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void k02_matchingChecksumIsAccepted() throws Exception {
        String location = create(11);

        TusResponse response = send(TestRequest.patch(location, 0, "hello world")
                .header("Upload-Checksum", "sha1 Kq5sNclPz7QV2+lfQIuc6R7oRu0="));

        assertThat(response.status()).isEqualTo(204);
        assertThat(header(response, "Upload-Offset")).isEqualTo("11");
    }

    @Test
    void k03_mismatchIs460AndTheChunkIsDiscarded() throws Exception {
        String location = create(10);
        send(TestRequest.patch(location, 0, "abc"));

        TusResponse response = send(TestRequest.patch(location, 3, "def").header("Upload-Checksum", sha1("xyz")));

        assertThat(response.status()).isEqualTo(460);
        assertThat(header(send(TestRequest.head(location)), "Upload-Offset")).isEqualTo("3");
        assertThat(content(location)).isEqualTo("abc");
        assertThat(send(TestRequest.patch(location, 3, "def").header("Upload-Checksum", sha1("def"))).status())
                .isEqualTo(204);
    }

    @Test
    void k03_brokenConnectionWithChecksumKeepsNothing() throws Exception {
        String location = create(10);

        TusResponse response = send(TestRequest.patch(location, 0, "")
                .header("Upload-Checksum", sha1("abcdef"))
                .body(TestBody.failingAfter(6, "abc")));

        assertThat(response.status()).isEqualTo(500);
        assertThat(header(send(TestRequest.head(location)), "Upload-Offset")).isEqualTo("0");
    }

    @Test
    void k02_unsupportedAlgorithmIs400BeforeReading() {
        String location = create(5);
        TestBody body = TestBody.of("hello");

        TusResponse response = send(TestRequest.patch(location, 0, "").body(body).header("Upload-Checksum", "whirlpool AAAA"));

        assertThat(response.status()).isEqualTo(400);
        assertThat(body.nextCalls).hasValue(0);
    }

    @Test
    void malformedChecksumIs400() {
        String location = create(5);

        assertThat(send(TestRequest.patch(location, 0, "hello").header("Upload-Checksum", "sha1")).status()).isEqualTo(400);
        assertThat(send(TestRequest.patch(location, 0, "hello").header("Upload-Checksum", "sha1 !!!")).status()).isEqualTo(400);
    }

    @Test
    void customAlgorithmsCanBeAddedAndRemoved() {
        server = TusServer.builder(store).removeChecksumAlgorithm("md5").removeChecksumAlgorithm("crc32").build();

        assertThat(header(send(TestRequest.options("/files")), "Tus-Checksum-Algorithm")).isEqualTo("sha1,sha256,sha512");
    }

    @Test
    void disabledChecksumIgnoresTheHeader() throws Exception {
        server = TusServer.builder(store).disable(TusExtension.CHECKSUM).build();
        String location = create(3);

        TusResponse response = send(TestRequest.patch(location, 0, "abc").header("Upload-Checksum", sha1("xyz")));

        assertThat(response.status()).isEqualTo(204);
        assertThat(send(TestRequest.options("/files")).headers().contains("Tus-Checksum-Algorithm")).isFalse();
    }
}
