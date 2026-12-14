package com.emtdev.tus.examples.customizations;

import com.emtdev.tus.core.context.TusAttributes;
import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.TusObserver;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * {@link TusObserver}: request counters per operation and status, bytes received, and an access log
 * line with the request id. {@link TimedUploadLocker} adds lock statistics. A real application
 * would hand these to Micrometer or OpenTelemetry.
 */
public class Metrics implements TusObserver {

    private static final System.Logger ACCESS_LOG = System.getLogger("tus.access");

    private final Map<String, LongAdder> counters = new ConcurrentHashMap<>();

    @Override
    public void requestCompleted(TusRequestContext context, RequestOutcome outcome) {
        String operation = outcome.operation().map(Enum::name).orElse("UNROUTED");
        increment("requests." + operation + "." + outcome.status());
        add("bytes.received", outcome.bytesReceived());
        ACCESS_LOG.log(System.Logger.Level.INFO, "{0} {1} {2} {3} bytes in {4} ms [{5}]", context.method(),
                context.path(), outcome.status(), outcome.bytesReceived(), outcome.duration().toMillis(),
                context.attributes().get(TusAttributes.REQUEST_ID).orElse("-"));
    }

    public void increment(String name) {
        add(name, 1);
    }

    public void add(String name, long amount) {
        counters.computeIfAbsent(name, n -> new LongAdder()).add(amount);
    }

    public long get(String name) {
        LongAdder counter = counters.get(name);
        return counter == null ? 0 : counter.sum();
    }

    /** All counters, sorted by name. */
    public Map<String, Long> snapshot() {
        Map<String, Long> snapshot = new TreeMap<>();
        counters.forEach((name, value) -> snapshot.put(name, value.sum()));
        return snapshot;
    }
}
