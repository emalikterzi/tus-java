package com.emtdev.tus.examples.customizations;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.TusRejectException;
import com.emtdev.tus.core.customize.UploadListener;
import com.emtdev.tus.core.upload.CreationRequest;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * {@link UploadListener}: validates and amends new uploads in {@code beforeCreate}, and keeps an
 * event log of the lifecycle (what an application would turn into messages or database rows).
 * <ul>
 *   <li>Regular uploads need a {@code filename} ({@code 400}); some file types are refused
 *       ({@code 415}).</li>
 *   <li>The owner is stamped into the metadata from the authenticated user; a client cannot
 *       choose it.</li>
 * </ul>
 */
public class OwnershipListener implements UploadListener {

    public static final String OWNER = "owner";

    private final Set<String> blockedTypes;
    private final List<String> events = new CopyOnWriteArrayList<>();

    public OwnershipListener(Set<String> blockedTypes) {
        this.blockedTypes = Set.copyOf(blockedTypes);
    }

    @Override
    public CreationRequest beforeCreate(TusRequestContext context, CreationRequest request) {
        if (request.kind() instanceof UploadKind.Regular && !request.metadata().contains("filename")) {
            throw new TusRejectException(400, "Upload-Metadata must contain a filename");
        }
        request.metadata().string("filetype").filter(blockedTypes::contains).ifPresent(type -> {
            throw new TusRejectException(415, "File type " + type + " is not accepted");
        });
        String owner = context.attributes().get(User.ATTRIBUTE).map(User::name).orElse("anonymous");
        return request.withMetadata(request.metadata().with(OWNER, owner));
    }

    @Override
    public void onCreated(TusRequestContext context, UploadInfo upload) {
        events.add("created " + upload.id());
    }

    @Override
    public void onCompleted(TusRequestContext context, UploadInfo upload) {
        events.add("completed " + upload.id());
    }

    @Override
    public void onTerminated(TusRequestContext context, UploadInfo upload) {
        events.add("terminated " + upload.id());
    }

    @Override
    public void onExpired(UploadInfo upload) {
        events.add("expired " + upload.id());
    }

    /** The lifecycle so far, oldest first. */
    public List<String> events() {
        return List.copyOf(events);
    }
}
