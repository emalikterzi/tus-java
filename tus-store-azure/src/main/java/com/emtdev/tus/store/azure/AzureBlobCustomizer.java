package com.emtdev.tus.store.azure;

import com.azure.storage.blob.models.AccessTier;
import com.azure.storage.blob.options.BlockBlobCommitBlockListOptions;
import com.emtdev.tus.core.upload.UploadInfo;

import java.util.Objects;

/**
 * Adjusts the block list commit that makes an upload's finished blob: content type and other HTTP
 * headers, metadata, index tags, access tier, immutability policy, legal hold. Called once per
 * upload, when it completes (also for concatenated finals and empty uploads). The block list is the
 * store's; leave the request conditions alone.
 * <p>
 * To combine customizers with {@link #andThen}, extend what is already set (e.g. the existing
 * {@code getHeaders()} object and metadata map) instead of replacing it.
 *
 * <pre>{@code
 * builder.blobCustomizer(AzureBlobCustomizer.fromTusMetadata().andThen(AzureBlobCustomizer.accessTier(AccessTier.COOL)));
 * }</pre>
 */
@FunctionalInterface
public interface AzureBlobCustomizer {

    /** Azure's limit on blob metadata: names and values of all entries together. */
    int MAX_METADATA_BYTES = 8 * 1024;

    /** Adjusts the commit of the finished blob of {@code upload}. */
    void commitBlockList(UploadInfo upload, BlockBlobCommitBlockListOptions options);

    /** This customizer, then {@code next}. */
    default AzureBlobCustomizer andThen(AzureBlobCustomizer next) {
        Objects.requireNonNull(next, "next");
        AzureBlobCustomizer first = this;
        return (upload, options) -> {
            first.commitBlockList(upload, options);
            next.commitBlockList(upload, options);
        };
    }

    /** Leaves the commit as it is: content type {@code application/octet-stream}, no metadata. */
    static AzureBlobCustomizer none() {
        return (upload, options) -> {
        };
    }

    /** Stores finished blobs in {@code tier}, e.g. {@link AccessTier#COOL}. */
    static AzureBlobCustomizer accessTier(AccessTier tier) {
        Objects.requireNonNull(tier, "tier");
        return (upload, options) -> options.setTier(tier);
    }

    /**
     * Carries the client's {@code Upload-Metadata} over to the finished blob:
     * <ul>
     *   <li>{@code Content-Type} from {@code filetype} if it is a valid media type
     *       ({@code type/subtype}, optional parameters); otherwise Azure's default.</li>
     *   <li>every entry with a non-empty value as blob metadata ({@code x-ms-meta-<name>}). Azure
     *       requires names to be C# identifiers and compares them case-insensitively, so names are
     *       lower-cased, characters other than {@code a-z 0-9 _} become {@code _}, and a leading
     *       digit gets a {@code _} prefix; the first of two entries that end up with the same name
     *       wins. Values are decoded as UTF-8; characters other than printable ASCII and tab become
     *       {@code ?}, since header values are ASCII.</li>
     *   <li>within Azure's {@value #MAX_METADATA_BYTES}-byte limit: entries that do not fit, in
     *       metadata order, are left out.</li>
     * </ul>
     * Opt in: metadata is client input, and blob metadata is returned on every {@code GET} of the blob.
     */
    static AzureBlobCustomizer fromTusMetadata() {
        return fromTusMetadata(MAX_METADATA_BYTES);
    }

    /**
     * Like {@link #fromTusMetadata()} with a smaller budget for metadata, e.g. to leave room for
     * your own entries.
     *
     * @param maxMetadataBytes 0 to {@value #MAX_METADATA_BYTES}; 0 copies only the content type
     */
    static AzureBlobCustomizer fromTusMetadata(int maxMetadataBytes) {
        return new TusMetadataBlobCustomizer(maxMetadataBytes);
    }
}
