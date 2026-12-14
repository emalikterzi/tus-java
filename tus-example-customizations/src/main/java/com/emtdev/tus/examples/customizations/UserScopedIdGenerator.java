package com.emtdev.tus.examples.customizations;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.UploadIdGenerator;
import com.emtdev.tus.core.upload.CreationRequest;

import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * {@link UploadIdGenerator}: {@code <user>-<random>}, so uploads can be traced to their owner in the
 * store. Ids must stay URL-safe; the core checks that.
 */
public class UserScopedIdGenerator implements UploadIdGenerator {

    private final SecureRandom random = new SecureRandom();

    @Override
    public String generate(TusRequestContext context, CreationRequest request) {
        String user = context.attributes().get(User.ATTRIBUTE).map(User::name).orElse("anonymous");
        byte[] bytes = new byte[12];
        random.nextBytes(bytes);
        return user + "-" + HexFormat.of().formatHex(bytes);
    }
}
