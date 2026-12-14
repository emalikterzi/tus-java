package com.emtdev.tus.core.customize;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.upload.CreationRequest;

/**
 * Chooses the id of a new upload.
 * <p>
 * Guardrail: the core rejects ids that are empty, longer than 255 characters or contain anything
 * other than URL-unreserved characters ({@code A-Z a-z 0-9 - . _ ~}), so ids are always safe in
 * URLs, file names and object keys. Ids double as capabilities when the URL is the only secret:
 * make them unguessable unless authorization is enforced elsewhere.
 */
@FunctionalInterface
public interface UploadIdGenerator {

    /**
     * @param context read-only request, e.g. to derive a tenant prefix from a header or principal
     * @param request the validated creation request, after listeners ran
     */
    String generate(TusRequestContext context, CreationRequest request);
}
