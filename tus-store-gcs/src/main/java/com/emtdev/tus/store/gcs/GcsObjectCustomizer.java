package com.emtdev.tus.store.gcs;

import com.emtdev.tus.core.upload.UploadInfo;
import com.google.cloud.storage.BlobInfo;

import java.util.Objects;

/**
 * Adjusts the objects the store creates: content type, custom metadata, cache control, storage
 * class. The store sets bucket and name after calling the customizer, so changing them has no effect.
 * <p>
 * The final object is written either with one upload (an upload that completes within its first
 * commit, an empty upload) or by composing chunk objects (everything else, and concatenation);
 * {@link #finalObject} applies to both. GCS requires every source of a compose to have the same
 * storage class: to use a storage class other than the bucket default, set it in both methods.
 *
 * <pre>{@code
 * GcsObjectCustomizer cacheControl = new GcsObjectCustomizer() {
 *     public void finalObject(UploadInfo upload, BlobInfo.Builder object) {
 *         object.setCacheControl("private, max-age=3600");
 *     }
 * };
 * builder.objectCustomizer(GcsObjectCustomizer.fromTusMetadata().andThen(cacheControl));
 * }</pre>
 */
public interface GcsObjectCustomizer {

    /** GCS's limit on custom metadata: the UTF-8 bytes of all keys and values together. */
    int MAX_CUSTOM_METADATA_BYTES = 8192;

    /** The finished file, {@link GcsUploadStore#objectName}. */
    default void finalObject(UploadInfo upload, BlobInfo.Builder object) {
    }

    /** A chunk object (bytes of one commit, or a compose of several), deleted once the upload completes. */
    default void chunkObject(UploadInfo upload, BlobInfo.Builder object) {
    }

    /** This customizer, then {@code next}. */
    default GcsObjectCustomizer andThen(GcsObjectCustomizer next) {
        Objects.requireNonNull(next, "next");
        GcsObjectCustomizer first = this;
        return new GcsObjectCustomizer() {
            @Override
            public void finalObject(UploadInfo upload, BlobInfo.Builder object) {
                first.finalObject(upload, object);
                next.finalObject(upload, object);
            }

            @Override
            public void chunkObject(UploadInfo upload, BlobInfo.Builder object) {
                first.chunkObject(upload, object);
                next.chunkObject(upload, object);
            }
        };
    }

    /** Leaves every object as GCS creates it by default. */
    static GcsObjectCustomizer none() {
        return new GcsObjectCustomizer() {
        };
    }

    /**
     * Carries the client's {@code Upload-Metadata} over to the final object:
     * <ul>
     *   <li>content type from {@code filetype} if it is a valid media type ({@code type/subtype},
     *       optional parameters); otherwise GCS's default.</li>
     *   <li>every entry as custom metadata: keys lower-cased, characters not allowed in a header
     *       name replaced by {@code _}; values decoded as UTF-8 with control characters replaced by
     *       {@code ?} (GCS stores Unicode values, but they are also served as {@code x-goog-meta-*}
     *       response headers).</li>
     *   <li>within GCS's {@value #MAX_CUSTOM_METADATA_BYTES}-byte limit: entries that do not fit, in
     *       metadata order, are left out.</li>
     * </ul>
     * Opt in: metadata is client input, and custom metadata is returned with every download.
     */
    static GcsObjectCustomizer fromTusMetadata() {
        return fromTusMetadata(MAX_CUSTOM_METADATA_BYTES);
    }

    /**
     * Like {@link #fromTusMetadata()} with a smaller budget for custom metadata, e.g. to leave room
     * for your own entries.
     *
     * @param maxCustomMetadataBytes 0 to {@value #MAX_CUSTOM_METADATA_BYTES}; 0 copies only the content type
     */
    static GcsObjectCustomizer fromTusMetadata(int maxCustomMetadataBytes) {
        return new TusMetadataObjectCustomizer(maxCustomMetadataBytes);
    }
}
