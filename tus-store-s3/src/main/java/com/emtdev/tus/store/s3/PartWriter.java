package com.emtdev.tus.store.s3;

import com.emtdev.tus.core.upload.UploadInfo;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Buffers bytes into parts of {@code partSize} and uploads each full part at once, so memory per
 * write is at most one part. The buffer grows with the bytes actually received, so a small request
 * never allocates a whole part. Parts uploaded here are not committed: the caller records them in the state, or
 * abandons them (the next write overwrites those part numbers; completion ignores unlisted parts).
 */
final class PartWriter {

    private final S3UploadStore store;
    private final UploadInfo upload;
    private final int partSize;
    private final int firstPartNumber;
    private final List<S3State.Part> newParts = new ArrayList<>();
    private byte[] buffer;
    private int buffered;
    private String multipartId;
    private boolean createdMultipart;

    PartWriter(S3UploadStore store, UploadInfo upload, int partSize, String existingMultipartId, int firstPartNumber) {
        this.store = store;
        this.upload = upload;
        this.partSize = partSize;
        this.multipartId = existingMultipartId;
        this.firstPartNumber = firstPartNumber;
    }

    void write(ByteBuffer data) throws IOException {
        while (data.hasRemaining()) {
            int n = Math.min(data.remaining(), partSize - buffered);
            ensureCapacity(buffered + n);
            data.get(buffer, buffered, n);
            buffered += n;
            if (buffered == partSize) {
                flushPart();
            }
        }
    }

    void write(byte[] bytes, int offset, int length) throws IOException {
        write(ByteBuffer.wrap(bytes, offset, length));
    }

    /** Uploads the buffered bytes as the next part, whatever their size. */
    void flushPart() throws IOException {
        if (buffered == 0) {
            return;
        }
        ensureMultipart();
        int number = firstPartNumber + newParts.size();
        if (number > S3UploadStore.MAX_PARTS) {
            throw new IOException("Upload " + upload.id() + " needs more than " + S3UploadStore.MAX_PARTS
                    + " parts; raise partSize or maxUploadSize");
        }
        byte[] bytes = buffer;
        int length = buffered;
        String etag = store.call(() -> store.client().uploadPart(UploadPartRequest.builder()
                        .bucket(store.bucket()).key(store.objectKey(upload.id()))
                        .uploadId(multipartId).partNumber(number).contentLength((long) length).build(),
                RequestBody.fromContentProvider(() -> new ByteArrayInputStream(bytes, 0, length), length,
                        "application/octet-stream")).eTag());
        newParts.add(new S3State.Part(number, length, etag));
        buffered = 0;
    }

    /**
     * Assembles the final object from {@code committed} parts plus everything written here. Without
     * any part, the buffer becomes the object through a single PUT (no multipart upload at all).
     */
    void complete(List<S3State.Part> committed) throws IOException {
        if (committed.isEmpty() && newParts.isEmpty()) {
            store.putFinalObject(upload, bufferedBytes());
            if (multipartId != null) {
                abortMultipart();
            }
            return;
        }
        flushPart(); // the last part may be smaller than the minimum
        List<CompletedPart> parts = new ArrayList<>();
        for (S3State.Part part : committed) {
            parts.add(CompletedPart.builder().partNumber(part.number()).eTag(part.etag()).build());
        }
        for (S3State.Part part : newParts) {
            parts.add(CompletedPart.builder().partNumber(part.number()).eTag(part.etag()).build());
        }
        String id = multipartId;
        store.call(() -> store.client().completeMultipartUpload(CompleteMultipartUploadRequest.builder()
                .bucket(store.bucket()).key(store.objectKey(upload.id())).uploadId(id)
                .multipartUpload(CompletedMultipartUpload.builder().parts(parts).build()).build()));
    }

    /** Drops a multipart upload this writer created; parts of an existing one stay unrecorded. */
    void abandon() throws IOException {
        if (createdMultipart) {
            abortMultipart();
        }
    }

    List<S3State.Part> newParts() {
        return newParts;
    }

    /** Bytes held here: uploaded in new parts plus buffered. */
    long bytesHeld() {
        long total = buffered;
        for (S3State.Part part : newParts) {
            total += part.size();
        }
        return total;
    }

    private void ensureCapacity(int needed) {
        if (buffer == null) {
            buffer = new byte[Math.min(partSize, Math.max(needed, 64 * 1024))];
        } else if (buffer.length < needed) {
            buffer = Arrays.copyOf(buffer, (int) Math.min(partSize, Math.max(needed, 2L * buffer.length)));
        }
    }

    String multipartId() {
        return multipartId;
    }

    byte[] bufferedBytes() {
        return buffered == 0 ? new byte[0] : Arrays.copyOf(buffer, buffered);
    }

    private void ensureMultipart() throws IOException {
        if (multipartId != null) {
            return;
        }
        CreateMultipartUploadRequest.Builder request = CreateMultipartUploadRequest.builder()
                .bucket(store.bucket()).key(store.objectKey(upload.id()));
        store.customizer().createMultipartUpload(upload, request);
        multipartId = store.call(() -> store.client().createMultipartUpload(request.build()).uploadId());
        createdMultipart = true;
    }

    private void abortMultipart() throws IOException {
        String id = multipartId;
        store.call(() -> store.client().abortMultipartUpload(AbortMultipartUploadRequest.builder()
                .bucket(store.bucket()).key(store.objectKey(upload.id())).uploadId(id).build()));
    }
}
