package com.emtdev.tus.core.http;

import java.io.IOException;
import java.io.InputStream;

/**
 * A binary response body streamed by the adapter, e.g. a download. Adapters write {@link #length()}
 * bytes from {@link #open()} and close the stream.
 */
public interface ResponseContent {

    /** Exact number of bytes {@link #open()} delivers; sent as {@code Content-Length}. */
    long length();

    /** Opens the bytes; called once, on a thread that may block. */
    InputStream open() throws IOException;
}
