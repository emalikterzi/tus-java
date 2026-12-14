package com.emtdev.tus.core.customize;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * A checksum algorithm for the {@code checksum} extension. Register extra algorithms on the server
 * builder; {@code sha1} is always present (spec 514).
 */
public interface ChecksumAlgorithm {

    /** Name used in {@code Upload-Checksum} and {@code Tus-Checksum-Algorithm}: lower-case ASCII. */
    String name();

    /** A fresh, single-use hasher. */
    Hasher newHasher();

    interface Hasher {

        /** Consumes the remaining bytes of {@code data} without changing its position. */
        void update(ByteBuffer data);

        byte[] digest();
    }

    /** Algorithm backed by a JCA {@link MessageDigest}, e.g. {@code jca("sha256", "SHA-256")}. */
    static ChecksumAlgorithm jca(String tusName, String jcaName) {
        validateName(tusName);
        try {
            MessageDigest.getInstance(jcaName);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalArgumentException("JCA algorithm not available: " + jcaName, e);
        }
        return new ChecksumAlgorithm() {
            @Override
            public String name() {
                return tusName;
            }

            @Override
            public Hasher newHasher() {
                MessageDigest digest;
                try {
                    digest = MessageDigest.getInstance(jcaName);
                } catch (NoSuchAlgorithmException e) {
                    throw new IllegalStateException(e);
                }
                return new Hasher() {
                    @Override
                    public void update(ByteBuffer data) {
                        digest.update(data.duplicate());
                    }

                    @Override
                    public byte[] digest() {
                        return digest.digest();
                    }
                };
            }
        };
    }

    static ChecksumAlgorithm sha1() {
        return jca("sha1", "SHA-1");
    }

    /** CRC-32, digest as 4 big-endian bytes. */
    static ChecksumAlgorithm crc32() {
        return new ChecksumAlgorithm() {
            @Override
            public String name() {
                return "crc32";
            }

            @Override
            public Hasher newHasher() {
                CRC32 crc = new CRC32();
                return new Hasher() {
                    @Override
                    public void update(ByteBuffer data) {
                        crc.update(data.duplicate());
                    }

                    @Override
                    public byte[] digest() {
                        return ByteBuffer.allocate(4).putInt((int) crc.getValue()).array();
                    }
                };
            }
        };
    }

    private static void validateName(String name) {
        Objects.requireNonNull(name, "name");
        if (name.isEmpty() || !name.chars().allMatch(c -> c > 0x20 && c < 0x7f && !Character.isUpperCase(c) && c != ',')) {
            throw new IllegalArgumentException("Checksum algorithm name must be non-empty lower-case ASCII without commas: " + name);
        }
    }
}
