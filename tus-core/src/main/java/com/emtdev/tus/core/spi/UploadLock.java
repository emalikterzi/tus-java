package com.emtdev.tus.core.spi;

/** A held {@link UploadLocker} lock; {@link #close()} releases it. Idempotent. */
public interface UploadLock extends AutoCloseable {

    @Override
    void close();
}
