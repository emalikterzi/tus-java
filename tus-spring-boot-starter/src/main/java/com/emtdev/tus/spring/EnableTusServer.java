package com.emtdev.tus.spring;

import org.springframework.context.annotation.Import;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Serves tus in a Spring MVC application: switches {@link TusAutoConfiguration} on. Having the
 * starter on the classpath alone does nothing; this annotation registers the marker the
 * auto-configuration waits for. Being an auto-configuration, it runs after your own configuration,
 * so your beans win over the defaults.
 *
 * <pre>{@code
 * @SpringBootApplication
 * @EnableTusServer
 * public class Application { ... }
 * }</pre>
 *
 * It also needs one {@link TusServerConfigurer} bean, which decides where uploads are stored; the
 * endpoint then serves {@code /files}, and {@code tus.*} properties ({@link TusProperties}) change
 * the protocol settings. Declaring your own {@code TusServer} bean instead replaces the configured
 * one entirely.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Import(EnableTusServer.Marker.class)
public @interface EnableTusServer {

    /** Registered by the annotation; {@link TusAutoConfiguration} is conditional on it. */
    final class Marker {
    }
}
