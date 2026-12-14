package com.emtdev.tus.core.spi;

import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadMetadata;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UploadInfoCodecTest {

    @Test
    void roundTripsEveryField() throws IOException {
        UploadInfo info = new UploadInfo("abc", 5, OptionalLong.of(11), UploadMetadata.parse("name aGk=,flag"),
                new UploadKind.Final(List.of("p1", "p2", "p1"), "final;/files/p1 /files/p2 /files/p1"),
                Instant.parse("2026-01-01T00:00:00Z"), Optional.of(Instant.parse("2026-01-02T00:00:00Z")));

        UploadInfoCodec.Decoded decoded = UploadInfoCodec.decode(UploadInfoCodec.encode(info, Map.of("s3.uploadId", "x=y\nz")));

        assertThat(decoded.upload()).isEqualTo(info);
        assertThat(decoded.upload().metadata().headerValue()).isEqualTo("name aGk=,flag");
        assertThat(decoded.extra()).containsExactly(Map.entry("s3.uploadId", "x=y\nz"));
    }

    @Test
    void deferredLengthAndNoExpiry() throws IOException {
        UploadInfo info = new UploadInfo("d", 0, OptionalLong.empty(), UploadMetadata.empty(), UploadKind.PARTIAL,
                Instant.EPOCH, Optional.empty());

        assertThat(UploadInfoCodec.decode(UploadInfoCodec.encode(info, Map.of())).upload()).isEqualTo(info);
    }

    @Test
    void reservedKeysAndCorruptStateAreRejected() {
        UploadInfo info = new UploadInfo("d", 0, OptionalLong.of(1), UploadMetadata.empty(), UploadKind.REGULAR,
                Instant.EPOCH, Optional.empty());

        assertThatThrownBy(() -> UploadInfoCodec.encode(info, Map.of("tus.x", "1"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> UploadInfoCodec.decode("tus.id=a".getBytes(StandardCharsets.UTF_8))).isInstanceOf(IOException.class);
    }
}
