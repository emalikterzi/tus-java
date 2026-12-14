package com.emtdev.tus.examples.customizations;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.UploadListener;
import com.emtdev.tus.core.customize.UploadTransfer;
import com.emtdev.tus.core.upload.UploadInfo;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link UploadListener} using {@code onTransfer}: stops a running upload as soon as its owner's
 * total storage would exceed the quota, and removes it ({@code 413}). Completed uploads count
 * against the quota; terminated and expired ones are given back. (In memory: an application keeps
 * this in its database.)
 */
public class QuotaListener implements UploadListener {

    private final Map<String, Long> used = new ConcurrentHashMap<>();

    @Override
    public void onTransfer(TusRequestContext context, UploadTransfer transfer) {
        context.attributes().get(User.ATTRIBUTE).ifPresent(user -> {
            if (usedBy(user.name()) + transfer.offset() > user.quota()) {
                transfer.stop(413, "Storage quota of " + user.quota() + " bytes exceeded", true);
            }
        });
    }

    @Override
    public void onCompleted(TusRequestContext context, UploadInfo upload) {
        owner(upload).ifPresent(owner -> used.merge(owner, upload.offset(), Long::sum));
    }

    @Override
    public void onTerminated(TusRequestContext context, UploadInfo upload) {
        release(upload);
    }

    @Override
    public void onExpired(UploadInfo upload) {
        release(upload);
    }

    public long usedBy(String user) {
        return used.getOrDefault(user, 0L);
    }

    private void release(UploadInfo upload) {
        if (upload.isComplete()) {
            owner(upload).ifPresent(owner -> used.merge(owner, -upload.offset(), Long::sum));
        }
    }

    private static java.util.Optional<String> owner(UploadInfo upload) {
        return upload.metadata().string(OwnershipListener.OWNER);
    }
}
