package com.emtdev.tus.core;

import com.emtdev.tus.core.customize.ExpirationPolicy;
import com.emtdev.tus.core.customize.UploadListener;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.core.spi.UploadStore;
import com.emtdev.tus.core.upload.UploadInfo;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Expiration extension: section E. */
class ExpirationTest extends TusServerTestBase {

    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2014-06-25T15:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    final MutableClock clock = new MutableClock();
    final List<String> expired = new ArrayList<>();

    @Override
    TusServer.Builder configure(TusServer.Builder builder) {
        return builder.clock(clock)
                .expirationPolicy(ExpirationPolicy.afterLastActivity(Duration.ofHours(1)))
                .addListener(new UploadListener() {
                    @Override
                    public void onExpired(UploadInfo upload) {
                        expired.add(upload.id());
                    }
                });
    }

    @Test
    void e02_e03_creationAndPatchAnnounceExpiryInImfFixdate() {
        TusResponse created = send(TestRequest.post(10));
        clock.now = clock.now.plusSeconds(60);
        TusResponse patched = send(TestRequest.patch(header(created, "Location"), 0, "abc"));

        assertThat(header(created, "Upload-Expires")).isEqualTo("Wed, 25 Jun 2014 16:00:00 GMT");
        assertThat(header(patched, "Upload-Expires")).as("sliding").isEqualTo("Wed, 25 Jun 2014 16:01:00 GMT");
        assertThat(send(TestRequest.options("/files")).headers().first("Tus-Extension").orElseThrow()).contains("expiration");
    }

    @Test
    void e01_completedUploadsDoNotExpire() {
        String location = create(3);
        TusResponse done = send(TestRequest.patch(location, 0, "abc"));
        clock.now = clock.now.plus(Duration.ofDays(2));

        assertThat(done.headers().contains("Upload-Expires")).isFalse();
        assertThat(send(TestRequest.head(location)).status()).isEqualTo(200);
        assertThat(store.findExpired(clock.now, 10)).isEmpty();
    }

    @Test
    void e04_expiredUploadIs410EvenBeforeTheSweep() {
        String location = create(10);
        clock.now = clock.now.plus(Duration.ofHours(2));

        assertThat(send(TestRequest.head(location)).status()).isEqualTo(410);
        assertThat(send(TestRequest.patch(location, 0, "a")).status()).isEqualTo(410);
    }

    @Test
    void sweepRemovesExpiredUploadsAndNotifies() throws Exception {
        String old = create(10);
        clock.now = clock.now.plus(Duration.ofMinutes(50));
        String fresh = create(10);
        clock.now = clock.now.plus(Duration.ofMinutes(20));

        int removed = server.expireUploads(100);

        assertThat(removed).isEqualTo(1);
        assertThat(expired).containsExactly(idOf(old));
        assertThat(send(TestRequest.head(old)).status()).isEqualTo(410);
        assertThat(send(TestRequest.head(fresh)).status()).isEqualTo(200);
    }

    @Test
    void policyWithoutStoreSupportFailsFast() {
        UploadStore withoutExpiration = new com.emtdev.tus.core.spi.UploadStore() {
            @Override
            public UploadInfo create(com.emtdev.tus.core.upload.UploadSpec spec) {
                throw new UnsupportedOperationException();
            }

            @Override
            public com.emtdev.tus.core.spi.UploadLookup find(String id) {
                throw new UnsupportedOperationException();
            }

            @Override
            public com.emtdev.tus.core.spi.WriteSession openWrite(UploadInfo upload) {
                throw new UnsupportedOperationException();
            }
        };

        assertThatThrownBy(() -> TusServer.builder(withoutExpiration).expirationPolicy(ExpirationPolicy.never()).build())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void withoutPolicyNothingExpires() throws Exception {
        server = TusServer.builder(store).clock(clock).build();
        String location = create(10);
        clock.now = clock.now.plus(Duration.ofDays(30));

        assertThat(server.expireUploads(10)).isZero();
        assertThat(send(TestRequest.head(location)).headers().contains("Upload-Expires")).isFalse();
    }
}
