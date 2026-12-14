package com.emtdev.tus.core.spi;

import com.emtdev.tus.core.upload.UploadInfo;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Store capability behind {@code expiration}. */
public interface ExpirationSupport {

    /** Persists a new expiry (policies may slide it on every PATCH). */
    UploadInfo updateExpiration(UploadInfo upload, Optional<Instant> expiresAt) throws IOException;

    /** Incomplete uploads whose expiry is before {@code now}, at most {@code limit} of them. */
    List<UploadInfo> findExpired(Instant now, int limit) throws IOException;

    /**
     * Removes an expired upload. Afterwards {@link UploadStore#find} returns
     * {@link UploadLookup.Gone} (preferred) or {@link UploadLookup.Missing}.
     */
    void expire(UploadInfo upload) throws IOException;
}
