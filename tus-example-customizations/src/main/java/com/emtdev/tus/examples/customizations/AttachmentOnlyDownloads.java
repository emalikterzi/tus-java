package com.emtdev.tus.examples.customizations;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.DownloadPolicy;
import com.emtdev.tus.core.upload.UploadInfo;

/**
 * {@link DownloadPolicy} built on the safe defaults, stricter still: every download is an
 * attachment, even images, so nothing uploaded is ever rendered on this origin.
 */
public class AttachmentOnlyDownloads implements DownloadPolicy {

    private final DownloadPolicy defaults = DownloadPolicy.safeDefaults();

    @Override
    public DownloadHeaders headers(TusRequestContext context, UploadInfo upload) {
        DownloadHeaders safe = defaults.headers(context, upload);
        return new DownloadHeaders(safe.contentType(), safe.contentDisposition().replaceFirst("^inline", "attachment"));
    }
}
