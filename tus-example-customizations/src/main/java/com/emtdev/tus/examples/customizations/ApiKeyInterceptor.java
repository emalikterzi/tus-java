package com.emtdev.tus.examples.customizations;

import com.emtdev.tus.core.context.TusOperation;
import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.TusInterceptor;
import com.emtdev.tus.core.customize.TusRejectException;
import com.emtdev.tus.core.http.TusHeaders;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.core.upload.UploadInfo;

import java.util.Map;
import java.util.Optional;

/**
 * {@link TusInterceptor}: authentication in {@code preHandle}, ownership in {@code authorize}.
 * <ul>
 *   <li>{@code Authorization: Bearer <api key>} identifies the user; {@code 401} otherwise.</li>
 *   <li>{@code OPTIONS} stays open: browsers send CORS preflights without credentials.</li>
 *   <li>Only the owner may read, write, delete or download an upload ({@code 403}).</li>
 *   <li>{@code GET /files/health} is answered here without reaching the protocol: a short-circuit.</li>
 * </ul>
 */
public class ApiKeyInterceptor implements TusInterceptor {

    private final Map<String, User> usersByKey;

    public ApiKeyInterceptor(Map<String, User> usersByKey) {
        this.usersByKey = Map.copyOf(usersByKey);
    }

    @Override
    public Optional<TusResponse> preHandle(TusRequestContext context, TusOperation operation) {
        if (operation == TusOperation.OPTIONS) {
            return Optional.empty();
        }
        String key = context.headers().first("Authorization")
                .filter(value -> value.regionMatches(true, 0, "Bearer ", 0, 7))
                .map(value -> value.substring(7).strip())
                .orElse("");
        User user = usersByKey.get(key);
        if (user == null) {
            throw new TusRejectException(401, "Missing or unknown API key",
                    TusHeaders.builder().add("WWW-Authenticate", "Bearer realm=\"uploads\"").build());
        }
        context.attributes().put(User.ATTRIBUTE, user);
        return Optional.empty();
    }

    @Override
    public void authorize(TusRequestContext context, TusOperation operation, UploadInfo upload) {
        String user = context.attributes().get(User.ATTRIBUTE).map(User::name).orElse("");
        String owner = upload.metadata().string(OwnershipListener.OWNER).orElse("");
        if (!owner.equals(user)) {
            throw new TusRejectException(403, "Upload belongs to another user");
        }
    }
}
