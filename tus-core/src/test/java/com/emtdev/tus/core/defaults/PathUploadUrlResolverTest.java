package com.emtdev.tus.core.defaults;

import com.emtdev.tus.core.TestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class PathUploadUrlResolverTest {

    private final PathUploadUrlResolver resolver = new PathUploadUrlResolver("files/");
    private final TestContext post = TestContext.of("POST", "/files", "Host", "tus.example.org");

    @Test
    void recognisesCreationUrlWithOrWithoutTrailingSlashAndQuery() {
        assertThat(resolver.isCreationUrl(post)).isTrue();
        assertThat(resolver.isCreationUrl(TestContext.of("POST", "/files/?a=1"))).isTrue();
        assertThat(resolver.isCreationUrl(TestContext.of("POST", "/files/abc"))).isFalse();
    }

    @Test
    void locationIsRelativeByDefaultAndRoundTrips() {
        String location = resolver.location(post, "24e533e0");

        assertThat(location).isEqualTo("/files/24e533e0");
        assertThat(resolver.resolveUploadId(post, location)).contains("24e533e0");
    }

    @Test
    void resolvesAbsoluteConcatUrls() {
        assertThat(resolver.resolveUploadId(post, "https://tus.example.org/files/a")).contains("a");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/files", "/files/", "/other/a", "/files/a/b", "/files/..", "/files/a%2Fb", "::bad"})
    void rejectsUrlsThatAreNotUploadsOfThisServer(String url) {
        assertThat(resolver.resolveUploadId(post, url)).isEmpty();
    }

    @Test
    void absoluteLocationUsesForwardedHeadersOnlyWhenTrusted() {
        TestContext proxied = TestContext.of("POST", "/files",
                "Host", "internal:8080", "X-Forwarded-Proto", "https", "X-Forwarded-Host", "tus.example.org");

        assertThat(resolver.absolute(false).location(proxied, "a")).isEqualTo("http://internal:8080/files/a");
        assertThat(resolver.absolute(true).location(proxied, "a")).isEqualTo("https://tus.example.org/files/a");
    }

    @Test
    void a10_tlsConnectionGivesHttps() {
        TestContext overTls = TestContext.of("POST", "/files", "Host", "tus.example.org:443").https();

        assertThat(resolver.absolute(false).location(overTls, "a")).isEqualTo("https://tus.example.org/files/a");
    }

    @Test
    void a10_rfc7239ForwardedWinsWhenTrusted() {
        TestContext proxied = TestContext.of("POST", "/files", "Host", "internal:8080",
                "Forwarded", "for=192.0.2.60;proto=https;host=\"uploads.example.com\", for=10.0.0.1;proto=http",
                "X-Forwarded-Proto", "http");

        assertThat(resolver.absolute(true).location(proxied, "a")).isEqualTo("https://uploads.example.com/files/a");
        assertThat(resolver.absolute(false).location(proxied, "a")).isEqualTo("http://internal:8080/files/a");
    }

    @Test
    void a10_invalidProxyValuesAreIgnored() {
        TestContext forged = TestContext.of("POST", "/files", "Host", "tus.example.org",
                "X-Forwarded-Proto", "javascript", "X-Forwarded-Host", "evil.example/<script>");

        assertThat(resolver.absolute(true).location(forged, "a")).isEqualTo("http://tus.example.org/files/a");
    }

    @Test
    void a10_defaultPortsAreDropped() {
        TestContext plain = TestContext.of("POST", "/files", "Host", "tus.example.org:80");

        assertThat(resolver.absolute(false).location(plain, "a")).isEqualTo("http://tus.example.org/files/a");
        assertThat(resolver.absolute(false).location(TestContext.of("POST", "/files", "Host", "h:8443").https(), "a"))
                .isEqualTo("https://h:8443/files/a");
    }

    @Test
    void a10_publicBaseUrlBehindAPathRewritingProxy() {
        PathUploadUrlResolver behindProxy = resolver.publicBaseUrl("https://example.com/api/");

        String location = behindProxy.location(post, "abc");

        assertThat(location).isEqualTo("https://example.com/api/files/abc");
        assertThat(behindProxy.resolveUploadId(post, location)).as("Upload-Concat with the public URL").contains("abc");
        assertThat(behindProxy.resolveUploadId(post, "/files/abc")).contains("abc");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> resolver.publicBaseUrl("ftp://x"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void subclassCanChangeOnePiece() {
        PathUploadUrlResolver tenantAware = new PathUploadUrlResolver("/files") {
            @Override
            public String location(com.emtdev.tus.core.context.TusRequestContext context, String uploadId) {
                String tenant = context.headers().first("X-Tenant").orElse("default");
                return super.location(context, uploadId) + "?tenant=" + tenant;
            }
        };

        String location = tenantAware.location(TestContext.of("POST", "/files", "X-Tenant", "acme"), "a");

        assertThat(location).isEqualTo("/files/a?tenant=acme");
        assertThat(tenantAware.resolveUploadId(post, location)).contains("a");
    }
}
