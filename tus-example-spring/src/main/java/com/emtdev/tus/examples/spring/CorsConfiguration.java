package com.emtdev.tus.examples.spring;

import com.emtdev.tus.core.http.TusHeaderNames;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * CORS stays the application's decision; the tus-specific header lists come from the library.
 * Without the exposed headers, browsers hide {@code Location} and {@code Upload-Offset} from
 * tus-js-client.
 */
@Configuration
public class CorsConfiguration implements WebMvcConfigurer {

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/files/**")
                .allowedOrigins("http://localhost:3000")
                .allowedMethods(TusHeaderNames.CORS_ALLOWED_METHODS.toArray(String[]::new))
                .allowedHeaders(TusHeaderNames.CORS_ALLOWED_HEADERS.toArray(String[]::new))
                .exposedHeaders(TusHeaderNames.CORS_EXPOSED_HEADERS.toArray(String[]::new));
    }
}
