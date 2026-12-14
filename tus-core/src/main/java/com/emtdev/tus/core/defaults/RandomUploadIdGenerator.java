package com.emtdev.tus.core.defaults;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.UploadIdGenerator;
import com.emtdev.tus.core.upload.CreationRequest;

import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Default: 128 random bits from {@link SecureRandom}, as 32 lower-case hex characters.
 * Subclass or wrap it to add a prefix (tenant, date) while keeping the random part.
 */
public class RandomUploadIdGenerator implements UploadIdGenerator {

    private static final int BYTES = 16;

    private final SecureRandom random = new SecureRandom();

    @Override
    public String generate(TusRequestContext context, CreationRequest request) {
        byte[] bytes = new byte[BYTES];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
