package com.emtdev.tus.store.s3;

import com.emtdev.tus.core.upload.UploadInfo;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.util.Objects;

/**
 * Adjusts the requests that create an upload's final object: content type, storage class,
 * encryption, tags, ACLs. Bucket and key are already set and must not be changed. Both methods are
 * needed: small uploads become the final object with one PUT, the others through a multipart upload
 * (also concatenation).
 *
 * <pre>{@code
 * S3ObjectCustomizer storageClass = new S3ObjectCustomizer() {
 *     public void createMultipartUpload(UploadInfo upload, CreateMultipartUploadRequest.Builder request) {
 *         request.storageClass(StorageClass.STANDARD_IA);
 *     }
 *     public void putObject(UploadInfo upload, PutObjectRequest.Builder request) {
 *         request.storageClass(StorageClass.STANDARD_IA);
 *     }
 * };
 * builder.objectCustomizer(S3ObjectCustomizer.fromTusMetadata().andThen(storageClass));
 * }</pre>
 */
public interface S3ObjectCustomizer {

    /** S3's limit on user-defined metadata: the UTF-8 bytes of all keys and values together. */
    int MAX_USER_METADATA_BYTES = 2048;

    /** Final object assembled from parts. */
    default void createMultipartUpload(UploadInfo upload, CreateMultipartUploadRequest.Builder request) {
    }

    /** Final object small enough for a single PUT (below the part size). */
    default void putObject(UploadInfo upload, PutObjectRequest.Builder request) {
    }

    /** This customizer, then {@code next}. */
    default S3ObjectCustomizer andThen(S3ObjectCustomizer next) {
        Objects.requireNonNull(next, "next");
        S3ObjectCustomizer first = this;
        return new S3ObjectCustomizer() {
            @Override
            public void createMultipartUpload(UploadInfo upload, CreateMultipartUploadRequest.Builder request) {
                first.createMultipartUpload(upload, request);
                next.createMultipartUpload(upload, request);
            }

            @Override
            public void putObject(UploadInfo upload, PutObjectRequest.Builder request) {
                first.putObject(upload, request);
                next.putObject(upload, request);
            }
        };
    }

    static S3ObjectCustomizer none() {
        return new S3ObjectCustomizer() {
        };
    }

    /**
     * Carries the client's {@code Upload-Metadata} over to the final object, like tusd does:
     * <ul>
     *   <li>{@code Content-Type} from {@code filetype} if it is a valid media type
     *       ({@code type/subtype}, optional parameters); otherwise S3's default.</li>
     *   <li>every entry as user metadata ({@code x-amz-meta-<key>}): keys lower-cased, characters
     *       not allowed in a header name replaced by {@code _}; values decoded as UTF-8, characters
     *       other than printable ASCII and tab replaced by {@code ?}, since S3 only accepts ASCII
     *       header values.</li>
     *   <li>within S3's {@value #MAX_USER_METADATA_BYTES}-byte limit: entries that do not fit, in
     *       metadata order, are left out.</li>
     * </ul>
     * Opt in: metadata is client input, and user metadata is returned on every {@code GET} of the
     * object.
     */
    static S3ObjectCustomizer fromTusMetadata() {
        return fromTusMetadata(MAX_USER_METADATA_BYTES);
    }

    /**
     * Like {@link #fromTusMetadata()} with a smaller budget for user metadata, e.g. to leave room
     * for your own entries.
     *
     * @param maxUserMetadataBytes 0 to {@value #MAX_USER_METADATA_BYTES}; 0 copies only the content type
     */
    static S3ObjectCustomizer fromTusMetadata(int maxUserMetadataBytes) {
        return new TusMetadataObjectCustomizer(maxUserMetadataBytes);
    }
}
