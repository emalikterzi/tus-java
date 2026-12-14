package com.emtdev.tus.examples.customizations;

import com.emtdev.tus.tck.RawHttpConnection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every customization of {@link AdvancedSetup}, checked over HTTP against a running advanced
 * example. The Netty and the Spring example both extend this. The server must serve {@code /files}
 * and check running uploads often (progress interval of a few nanoseconds).
 */
@Timeout(30)
public abstract class AdvancedExampleContract {

    /** Port of the running example. */
    protected abstract int port();

    /** The customizations the running example uses. */
    protected abstract AdvancedSetup setup();

    // ------------------------------------------------------------ helpers

    protected RawHttpConnection.Response send(String method, String uri, Map<String, ?> headers, byte[] body) throws Exception {
        try (RawHttpConnection connection = new RawHttpConnection("127.0.0.1", port())) {
            connection.send(method, uri, headers, body);
            return connection.read(method.equals("HEAD"));
        }
    }

    protected static Map<String, Object> as(String apiKey, Object... pairs) {
        Map<String, Object> headers = new LinkedHashMap<>();
        headers.put("Tus-Resumable", "1.0.0");
        if (apiKey != null) {
            headers.put("Authorization", "Bearer " + apiKey);
        }
        for (int i = 0; i < pairs.length; i += 2) {
            headers.put((String) pairs[i], pairs[i + 1]);
        }
        return headers;
    }

    protected static String metadata(String... pairs) {
        StringBuilder value = new StringBuilder();
        for (int i = 0; i < pairs.length; i += 2) {
            if (!value.isEmpty()) {
                value.append(',');
            }
            value.append(pairs[i]).append(' ')
                    .append(Base64.getEncoder().encodeToString(pairs[i + 1].getBytes(StandardCharsets.UTF_8)));
        }
        return value.toString();
    }

    protected RawHttpConnection.Response create(String apiKey, long length, String metadata) throws Exception {
        return send("POST", "/files", as(apiKey, "Upload-Length", length, "Upload-Metadata", metadata), new byte[0]);
    }

    protected String upload(String apiKey, byte[] data, String metadata) throws Exception {
        RawHttpConnection.Response created = send("POST", "/files", as(apiKey, "Upload-Length", data.length,
                "Upload-Metadata", metadata, "Content-Type", "application/offset+octet-stream"), data);
        assertThat(created.status()).as(created.body()).isEqualTo(201);
        return created.header("Location");
    }

    private static Instant expires(RawHttpConnection.Response response) {
        return ZonedDateTime.parse(response.header("Upload-Expires"), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
    }

    // ------------------------------------------------------------ TusInterceptor

    @Test
    void requestsWithoutAnApiKeyAre401ButPreflightsPass() throws Exception {
        RawHttpConnection.Response anonymous = create(null, 3, metadata("filename", "a.txt"));
        RawHttpConnection.Response options = send("OPTIONS", "/files", Map.of(), new byte[0]);

        assertThat(anonymous.status()).isEqualTo(401);
        assertThat(anonymous.header("WWW-Authenticate")).startsWith("Bearer");
        assertThat(options.status()).isEqualTo(204);
    }

    @Test
    void onlyTheOwnerReachesAnUpload() throws Exception {
        String location = create("alice-key", 3, metadata("filename", "a.txt")).header("Location");

        assertThat(send("HEAD", location, as("bob-key"), new byte[0]).status()).isEqualTo(403);
        assertThat(send("HEAD", location, as("alice-key"), new byte[0]).status()).isEqualTo(200);
    }

    // ------------------------------------------------------------ UploadUrlResolver, UploadIdGenerator

    @Test
    void uploadUrlsAreSignedAndIdsCarryTheUser() throws Exception {
        String location = create("alice-key", 3, metadata("filename", "a.txt")).header("Location");
        String token = location.substring(location.lastIndexOf('/') + 1);
        String tampered = location.substring(0, location.length() - 1) + (location.endsWith("A") ? "B" : "A");

        assertThat(token).matches("alice-[0-9a-f]{24}\\.[A-Za-z0-9_-]{22}");
        assertThat(send("HEAD", tampered, as("alice-key"), new byte[0]).status()).isEqualTo(404);
        assertThat(send("HEAD", location.substring(0, location.lastIndexOf('.')), as("alice-key"), new byte[0]).status())
                .as("unsigned id").isEqualTo(404);
    }

    // ------------------------------------------------------------ UploadListener.beforeCreate

    @Test
    void newUploadsAreValidatedAndStampedWithTheirOwner() throws Exception {
        RawHttpConnection.Response noName = create("alice-key", 3, metadata("filetype", "text/plain"));
        RawHttpConnection.Response blocked = create("alice-key", 3,
                metadata("filename", "x.exe", "filetype", "application/x-msdownload"));
        RawHttpConnection.Response forged = create("alice-key", 3, metadata("filename", "a.txt", "owner", "bob"));
        RawHttpConnection.Response head = send("HEAD", forged.header("Location"), as("alice-key"), new byte[0]);

        assertThat(noName.status()).isEqualTo(400);
        assertThat(blocked.status()).isEqualTo(415);
        assertThat(head.header("Upload-Metadata")).contains("owner " + Base64.getEncoder().encodeToString("alice".getBytes()));
    }

    // ------------------------------------------------------------ SizeLimitPolicy, UploadListener.onTransfer

    @Test
    void eachUserHasItsOwnSizeLimitAndQuota() throws Exception {
        RawHttpConnection.Response options = send("OPTIONS", "/files", Map.of(), new byte[0]);
        RawHttpConnection.Response tooLarge = create("bob-key", 2L << 20, metadata("filename", "big.bin"));
        String first = upload("bob-key", new byte[1024], metadata("filename", "one.bin"));

        RawHttpConnection.Response second = send("POST", "/files", as("bob-key", "Upload-Length", 1024,
                "Upload-Metadata", metadata("filename", "two.bin"), "Content-Type", "application/offset+octet-stream"),
                new byte[1024]);

        assertThat(options.header("Tus-Max-Size")).isEqualTo(String.valueOf(64L << 20));
        assertThat(tooLarge.status()).as("bob may upload 1 MiB").isEqualTo(413);
        assertThat(first).isNotNull();
        assertThat(second.status()).as("quota of 1536 bytes").isEqualTo(413);
        assertThat(second.body()).contains("quota");
        assertThat(setup().quota.usedBy("bob")).isEqualTo(1024);
    }

    // ------------------------------------------------------------ ExpirationPolicy

    @Test
    void partialUploadsExpireSoonerThanOthers() throws Exception {
        RawHttpConnection.Response regular = create("alice-key", 3, metadata("filename", "a.txt"));
        RawHttpConnection.Response partial = send("POST", "/files", as("alice-key", "Upload-Length", 3,
                "Upload-Concat", "partial"), new byte[0]);

        Instant now = Instant.now();
        assertThat(Duration.between(now, expires(regular))).isBetween(Duration.ofHours(23), Duration.ofHours(25));
        assertThat(Duration.between(now, expires(partial))).isBetween(Duration.ofMinutes(55), Duration.ofMinutes(65));
    }

    // ------------------------------------------------------------ ChecksumAlgorithm, extensions

    @Test
    void checksumAlgorithmsAndExtensionsAreCustomized() throws Exception {
        RawHttpConnection.Response options = send("OPTIONS", "/files", Map.of(), new byte[0]);

        assertThat(options.header("Tus-Checksum-Algorithm")).contains("sha384").doesNotContain("md5");
        assertThat(options.header("Tus-Extension")).doesNotContain("creation-defer-length");
        byte[] data = "abc".getBytes();
        String location = create("alice-key", 3, metadata("filename", "a.txt")).header("Location");
        String sha384 = Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-384").digest(data));
        RawHttpConnection.Response patch = send("PATCH", location, as("alice-key", "Upload-Offset", 0,
                "Content-Type", "application/offset+octet-stream", "Upload-Checksum", "sha384 " + sha384), data);
        assertThat(patch.status()).isEqualTo(204);
    }

    // ------------------------------------------------------------ ResponseCustomizer, request id, TusObserver

    @Test
    void responsesCarrySecurityHeadersAndTheCorrelationId() throws Exception {
        RawHttpConnection.Response response = send("OPTIONS", "/files", Map.of("X-Correlation-ID", "trace-7"), new byte[0]);
        RawHttpConnection.Response error = create(null, 3, metadata("filename", "a.txt"));

        assertThat(response.header("X-Frame-Options")).isEqualTo("DENY");
        assertThat(response.header("X-Correlation-ID")).isEqualTo("trace-7");
        assertThat(error.header("X-Frame-Options")).as("errors too").isEqualTo("DENY");
    }

    @Test
    void observerAndLockerCountRequests() throws Exception {
        long patchesBefore = setup().metrics.get("requests.PATCH.204");
        long locksBefore = setup().metrics.get("locks.acquired");
        String location = create("alice-key", 3, metadata("filename", "a.txt")).header("Location");

        send("PATCH", location, as("alice-key", "Upload-Offset", 0, "Content-Type", "application/offset+octet-stream"),
                "abc".getBytes());

        assertThat(setup().metrics.get("requests.PATCH.204")).isEqualTo(patchesBefore + 1);
        assertThat(setup().metrics.get("locks.acquired")).isGreaterThan(locksBefore);
        assertThat(setup().metrics.get("bytes.received")).isGreaterThanOrEqualTo(3);
        assertThat(setup().ownership.events()).contains("completed " + location.substring(location.lastIndexOf('/') + 1,
                location.lastIndexOf('.')));
    }

    // ------------------------------------------------------------ MethodOverridePolicy

    @Test
    void aPostMayBecomePatchButNotDelete() throws Exception {
        String location = create("alice-key", 3, metadata("filename", "a.txt")).header("Location");

        RawHttpConnection.Response delete = send("POST", location, as("alice-key", "X-HTTP-Method-Override", "DELETE"),
                new byte[0]);
        RawHttpConnection.Response patch = send("POST", location, as("alice-key", "X-HTTP-Method-Override", "PATCH",
                "Upload-Offset", 0, "Content-Type", "application/offset+octet-stream"), "abc".getBytes());

        assertThat(delete.status()).as("POST on an upload URL").isEqualTo(405);
        assertThat(patch.status()).isEqualTo(204);
    }

    // ------------------------------------------------------------ DownloadPolicy

    @Test
    void downloadsAreAlwaysAttachments() throws Exception {
        String location = upload("alice-key", "png!".getBytes(), metadata("filename", "a.png", "filetype", "image/png"));

        RawHttpConnection.Response download = send("GET", location, Map.of("Authorization", "Bearer alice-key"), new byte[0]);
        RawHttpConnection.Response stranger = send("GET", location, Map.of("Authorization", "Bearer bob-key"), new byte[0]);

        assertThat(download.status()).isEqualTo(200);
        assertThat(download.header("Content-Disposition")).startsWith("attachment; filename=\"a.png\"");
        assertThat(download.body()).isEqualTo("png!");
        assertThat(stranger.status()).isEqualTo(403);
    }

    // ------------------------------------------------------------ ExceptionMapper

    @Test
    void aFullDiskIsReportedAs507() throws Exception {
        setup().diskSpace.minFreeBytes(Long.MAX_VALUE);
        try {
            RawHttpConnection.Response response = create("alice-key", 3, metadata("filename", "a.txt"));

            assertThat(response.status()).isEqualTo(507);
            assertThat(response.header("Retry-After")).isEqualTo("600");
        } finally {
            setup().diskSpace.minFreeBytes(0);
        }
    }

    // ------------------------------------------------------------ termination

    @Test
    void terminationIsReported() throws Exception {
        String location = create("alice-key", 3, metadata("filename", "a.txt")).header("Location");

        assertThat(send("DELETE", location, as("alice-key"), new byte[0]).status()).isEqualTo(204);
        assertThat(setup().ownership.events()).anyMatch(event -> event.startsWith("terminated alice-"));
    }
}
