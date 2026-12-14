package com.emtdev.tus.examples.spring;

import com.emtdev.tus.spring.EnableTusServer;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * tus in a Spring Boot application: {@code @EnableTusServer}, a {@link UploadsConfigurer} that decides
 * where uploads are stored, and {@code tus.*} settings in {@code application.yml}. Uploads go to
 * {@code /files} and land in {@code ./uploads}.
 */
@SpringBootApplication
@EnableTusServer
public class TusExampleApplication {

    public static void main(String[] args) {
        SpringApplication.run(TusExampleApplication.class, args);
    }
}
