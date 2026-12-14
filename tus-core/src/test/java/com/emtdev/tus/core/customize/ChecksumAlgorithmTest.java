package com.emtdev.tus.core.customize;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ChecksumAlgorithmTest {

    @Test
    void sha1MatchesSpecExample() {
        ChecksumAlgorithm.Hasher hasher = ChecksumAlgorithm.sha1().newHasher();
        ByteBuffer hello = ByteBuffer.wrap("hello ".getBytes(StandardCharsets.US_ASCII));
        hasher.update(hello);
        hasher.update(ByteBuffer.wrap("world".getBytes(StandardCharsets.US_ASCII)));

        assertThat(Base64.getEncoder().encodeToString(hasher.digest())).isEqualTo("Kq5sNclPz7QV2+lfQIuc6R7oRu0=");
        assertThat(hello.position()).as("update must not consume the caller's buffer").isZero();
    }

    @Test
    void crc32IsFourBigEndianBytes() {
        ChecksumAlgorithm.Hasher hasher = ChecksumAlgorithm.crc32().newHasher();
        hasher.update(ByteBuffer.wrap("hello world".getBytes(StandardCharsets.US_ASCII)));

        assertThat(hasher.digest()).containsExactly(0x0d, 0x4a, 0x11, 0x85);
    }

    @Test
    void rejectsUpperCaseNames() {
        assertThatThrownBy(() -> ChecksumAlgorithm.jca("SHA256", "SHA-256")).isInstanceOf(IllegalArgumentException.class);
    }
}
