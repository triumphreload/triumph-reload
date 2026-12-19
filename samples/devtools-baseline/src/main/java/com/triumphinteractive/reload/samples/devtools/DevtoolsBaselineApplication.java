package com.triumphinteractive.reload.samples.devtools;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Runs the Spring Boot DevTools comparison application. */
@SpringBootApplication
public class DevtoolsBaselineApplication {
    /**
     * Starts the comparison application.
     *
     * @param args standard Spring Boot arguments
     */
    public static void main(final String[] args) {
        SpringApplication.run(DevtoolsBaselineApplication.class, args);
    }
}
