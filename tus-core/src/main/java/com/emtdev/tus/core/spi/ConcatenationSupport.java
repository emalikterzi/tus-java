package com.emtdev.tus.core.spi;

import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadSpec;

import java.io.IOException;
import java.util.List;

/**
 * Store capability behind {@code concatenation} and, optionally, {@code concatenation-unfinished}.
 * <p>
 * The core calls every method while holding the locks of the uploads involved.
 */
public interface ConcatenationSupport {

    /**
     * Creates a final upload from complete partials, in list order. The same partial may appear
     * more than once and may be used by other finals later, so partials must not be consumed.
     * <p>
     * The core has validated that every entry is a complete partial upload the caller may access.
     *
     * @return the final upload, complete
     */
    UploadInfo concatenate(UploadSpec finalUpload, List<UploadInfo> partials) throws IOException;

    // ------------------------------------------------------------ concatenation-unfinished

    /**
     * Whether finals may be created before their partials finish ({@code concatenation-unfinished}).
     * A store returning {@code true} must implement the three methods below.
     */
    default boolean supportsUnfinishedPartials() {
        return false;
    }

    /**
     * Records a final upload whose partials are not all complete: offset 0, length as given (empty
     * when a partial's length is still deferred), no bytes yet. Must make the final visible through
     * {@link #unfinishedFinalsOf} for each of {@code finalUpload.kind()}'s partial ids.
     */
    default UploadInfo createUnfinishedFinal(UploadSpec finalUpload) throws IOException {
        throw new UnsupportedOperationException("concatenation-unfinished is not supported");
    }

    /** Unfinished finals that list the given partial upload. */
    default List<UploadInfo> unfinishedFinalsOf(String partialId) throws IOException {
        return List.of();
    }

    /**
     * Assembles an unfinished final now that all its partials are complete (in its own order,
     * repeats included). Afterwards the final is complete, with offset and length equal to the sum.
     */
    default UploadInfo assembleFinal(UploadInfo unfinishedFinal, List<UploadInfo> partials) throws IOException {
        throw new UnsupportedOperationException("concatenation-unfinished is not supported");
    }
}
