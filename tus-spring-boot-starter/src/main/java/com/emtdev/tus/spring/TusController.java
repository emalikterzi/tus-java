package com.emtdev.tus.spring;

import com.emtdev.tus.core.TusServer;
import com.emtdev.tus.core.context.AttributeKey;
import com.emtdev.tus.core.context.Attributes;
import com.emtdev.tus.core.http.TusHeaders;
import com.emtdev.tus.core.http.TusRequest;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.core.http.UploadBody;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * The tus endpoint: every request under {@code tus.path} goes to the {@link TusServer}.
 * <p>
 * Each request switches to async mode and runs the core on a virtual thread, reading the body with
 * non-blocking servlet I/O, so a container thread is never held and a newer request can take an
 * upload over from a stalled connection at once. The answer is written back on a container thread
 * through an async dispatch to this same handler, as Spring does for {@code DeferredResult}: the
 * response is never touched by two threads. Spring MVC's CORS handling applies as usual.
 * Replace it by declaring a bean of this type (e.g. a subclass).
 */
@Controller
@RequestMapping(path = {"${tus.path:/files}", "${tus.path:/files}/**"}, method = {RequestMethod.GET,
        RequestMethod.HEAD, RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE,
        RequestMethod.OPTIONS})
public class TusController {

    /** The servlet request, for customization points ({@code TusRequestContext.attributes()}). */
    public static final AttributeKey<HttpServletRequest> SERVLET_REQUEST =
            AttributeKey.of("servlet.request", HttpServletRequest.class);

    private static final System.Logger LOG = System.getLogger(TusController.class.getName());

    /** Carries the core's answer from the worker to the async dispatch that writes it. */
    private static final String ANSWER = TusController.class.getName() + ".answer";
    private static final String CONTENT = TusController.class.getName() + ".content";

    private final TusServer server;
    private final TusProperties.Body body;
    private final ExecutorService executor;

    public TusController(TusServer server, TusProperties.Body body) {
        this(server, body, Executors.newVirtualThreadPerTaskExecutor());
    }

    public TusController(TusServer server, TusProperties.Body body, ExecutorService executor) {
        this.server = Objects.requireNonNull(server, "server");
        this.body = Objects.requireNonNull(body, "body");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    @RequestMapping
    public void handle(HttpServletRequest request, HttpServletResponse response) {
        if (request.getDispatcherType() == DispatcherType.ASYNC && request.getAttribute(ANSWER) instanceof TusResponse answer) {
            if (request.getAttribute(CONTENT) instanceof java.io.InputStream content) {
                stream(request, response, answer, content); // a download: copied off the container thread
                return;
            }
            write(response, answer, request.getMethod()); // second pass, on a container thread
            return;
        }
        AsyncContext async = request.startAsync(request, response);
        async.setTimeout(0); // the body idle timeout governs stalls
        ServletUploadBody uploadBody = new ServletUploadBody(request, body.getIdleTimeout(),
                body.getHighWatermark().toBytes(), body.getLowWatermark().toBytes());
        async.addListener(new AsyncListener() {
            @Override
            public void onError(AsyncEvent event) {
                uploadBody.fail(event.getThrowable() != null ? event.getThrowable() : new IOException("Connection failed"));
            }

            @Override
            public void onTimeout(AsyncEvent event) {
                uploadBody.fail(new IOException("Request timed out"));
            }

            @Override
            public void onComplete(AsyncEvent event) {
            }

            @Override
            public void onStartAsync(AsyncEvent event) {
            }
        });
        TusRequest tusRequest = toTusRequest(request, uploadBody);
        try {
            executor.execute(() -> run(tusRequest, request, async));
        } catch (RejectedExecutionException e) {
            answer(request, async, server.errorResponse(tusRequest, 503, "Server is shutting down"));
        }
    }

    private void run(TusRequest tusRequest, HttpServletRequest request, AsyncContext async) {
        TusResponse answer;
        try {
            answer = server.handle(tusRequest);
        } catch (Throwable t) { // handle() never throws by contract; an Error still must not strand the request
            LOG.log(System.Logger.Level.ERROR, "TusServer.handle failed", t);
            answer = TusResponse.status(500).header("Tus-Resumable", TusServer.PROTOCOL_VERSION)
                    .body("Internal server error").build();
        }
        if (answer.content() != null && !"HEAD".equalsIgnoreCase(request.getMethod())) {
            try {
                request.setAttribute(CONTENT, answer.content().open()); // blocking: here, not on a container thread
            } catch (IOException | RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Download could not be opened", e);
                answer = server.errorResponse(tusRequest, 500, "Content could not be read");
            }
        }
        answer(request, async, answer);
    }

    /** Streams a download with blocking writes on the executor; the container thread returns at once. */
    private void stream(HttpServletRequest request, HttpServletResponse response, TusResponse answer,
                        java.io.InputStream content) {
        response.setStatus(answer.status());
        for (String name : answer.headers().names()) {
            for (String value : answer.headers().all(name)) {
                response.addHeader(name, value);
            }
        }
        long length = answer.content().length();
        response.setContentLengthLong(length);
        AsyncContext async = request.startAsync(request, response);
        async.setTimeout(0);
        try {
            executor.execute(() -> copy(async, response, content, length));
        } catch (RejectedExecutionException e) {
            closeQuietly(content);
            async.complete();
        }
    }

    private static void copy(AsyncContext async, HttpServletResponse response, java.io.InputStream content, long length) {
        try (content; OutputStream out = response.getOutputStream()) {
            byte[] chunk = new byte[64 * 1024];
            long left = length;
            while (left > 0) {
                int read = content.read(chunk, 0, (int) Math.min(chunk.length, left));
                if (read < 0) {
                    throw new IOException("Content ended " + left + " bytes early");
                }
                out.write(chunk, 0, read);
                left -= read;
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "Download stopped: {0}", e.toString());
        } finally {
            async.complete();
        }
    }

    private static void closeQuietly(java.io.InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // nothing to do
        }
    }

    private static void answer(HttpServletRequest request, AsyncContext async, TusResponse answer) {
        request.setAttribute(ANSWER, answer);
        try {
            async.dispatch(); // back to this handler once the first dispatch has fully returned
        } catch (IllegalStateException e) {
            LOG.log(System.Logger.Level.DEBUG, "Request already completed: {0}", e.toString());
        }
    }

    /** Writes a core response; override to adapt, e.g. for container-specific headers. */
    protected void write(HttpServletResponse response, TusResponse answer, String method) {
        try {
            response.setStatus(answer.status());
            for (String name : answer.headers().names()) {
                for (String value : answer.headers().all(name)) {
                    response.addHeader(name, value);
                }
            }
            byte[] content = answer.body().getBytes(StandardCharsets.UTF_8);
            if (content.length > 0 && !"HEAD".equalsIgnoreCase(method) && answer.status() != 204) {
                response.setContentType("text/plain;charset=UTF-8");
                response.setContentLength(content.length);
                try (OutputStream out = response.getOutputStream()) {
                    out.write(content);
                }
            } else {
                response.flushBuffer();
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "Could not write the tus response: {0}", e.toString());
        }
    }

    private static TusRequest toTusRequest(HttpServletRequest request, UploadBody uploadBody) {
        TusHeaders.Builder headers = TusHeaders.builder();
        for (String name : Collections.list(request.getHeaderNames())) {
            for (String value : Collections.list(request.getHeaders(name))) {
                headers.add(name, value);
            }
        }
        TusHeaders tusHeaders = headers.build();
        String uri = request.getQueryString() == null ? request.getRequestURI()
                : request.getRequestURI() + "?" + request.getQueryString();
        Attributes attributes = new Attributes();
        attributes.put(SERVLET_REQUEST, request);
        Optional<InetSocketAddress> remote = Optional.ofNullable(request.getRemoteAddr())
                .map(address -> InetSocketAddress.createUnresolved(address, request.getRemotePort()));
        String method = request.getMethod();
        String scheme = request.getScheme(); // honours forwarded headers when server.forward-headers-strategy is set
        return new TusRequest() {
            @Override
            public String method() {
                return method;
            }

            @Override
            public String uri() {
                return uri;
            }

            @Override
            public TusHeaders headers() {
                return tusHeaders;
            }

            @Override
            public String scheme() {
                return scheme;
            }

            @Override
            public Optional<InetSocketAddress> remoteAddress() {
                return remote;
            }

            @Override
            public Attributes attributes() {
                return attributes;
            }

            @Override
            public UploadBody body() {
                return uploadBody;
            }
        };
    }

}
