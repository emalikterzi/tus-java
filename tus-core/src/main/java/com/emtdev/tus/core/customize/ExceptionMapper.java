package com.emtdev.tus.core.customize;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.http.TusResponse;

import java.util.Optional;

/**
 * Turns unexpected exceptions (store I/O, bugs in customizations) into responses. Mappers run in
 * registration order; the first non-empty result wins. The fallback answers {@code 500} without
 * leaking the exception message. {@link TusRejectException} never reaches a mapper.
 */
@FunctionalInterface
public interface ExceptionMapper {

    Optional<TusResponse> map(TusRequestContext context, Throwable error);
}
