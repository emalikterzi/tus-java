package com.emtdev.tus.core;

import com.emtdev.tus.core.http.UploadBody;

/**
 * Release callback of a held upload lock (X-01). When another request wants the lock, the holder
 * stops reading, commits what it has and releases. The holder is usually blocked in
 * {@link UploadBody#next()}, so the signal wakes it through {@link UploadBody#cancel()}. Thread
 * interrupts are deliberately not used: blocking servlet streams may ignore them, and they close
 * NIO channels in the store.
 */
final class ReleaseSignal implements Runnable {

    private static final System.Logger LOG = System.getLogger(TusServer.class.getName());

    private final UploadBody body;
    private volatile boolean requested;

    ReleaseSignal(UploadBody body) {
        this.body = body;
    }

    @Override
    public void run() {
        if (requested) {
            return;
        }
        requested = true;
        try {
            body.cancel();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "UploadBody.cancel() failed", e);
        }
    }

    boolean requested() {
        return requested;
    }
}
