package com.emtdev.tus.examples.customizations;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.UploadUrlResolver;
import com.emtdev.tus.core.defaults.PathUploadUrlResolver;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Optional;

/**
 * {@link UploadUrlResolver} wrapping the default one: upload URLs carry an HMAC of the id
 * ({@code /files/<id>.<signature>}). A URL whose signature does not match resolves to no upload, so
 * it answers {@code 404} like an unknown id: ids cannot be guessed or edited.
 */
public class SignedUrlResolver implements UploadUrlResolver {

    private final PathUploadUrlResolver delegate;
    private final SecretKeySpec key;

    public SignedUrlResolver(PathUploadUrlResolver delegate, byte[] secret) {
        this.delegate = delegate;
        this.key = new SecretKeySpec(secret.clone(), "HmacSHA256");
    }

    @Override
    public boolean isCreationUrl(TusRequestContext context) {
        return delegate.isCreationUrl(context);
    }

    @Override
    public Optional<String> resolveUploadId(TusRequestContext context, String pathOrUrl) {
        return delegate.resolveUploadId(context, pathOrUrl).flatMap(token -> {
            int dot = token.lastIndexOf('.');
            if (dot <= 0) {
                return Optional.empty();
            }
            String id = token.substring(0, dot);
            byte[] given = token.substring(dot + 1).getBytes(StandardCharsets.US_ASCII);
            byte[] expected = sign(id).getBytes(StandardCharsets.US_ASCII);
            return MessageDigest.isEqual(given, expected) ? Optional.of(id) : Optional.empty();
        });
    }

    @Override
    public String location(TusRequestContext context, String uploadId) {
        return delegate.location(context, uploadId + "." + sign(uploadId));
    }

    private String sign(String id) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            byte[] digest = mac.doFinal(id.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest).substring(0, 22);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
