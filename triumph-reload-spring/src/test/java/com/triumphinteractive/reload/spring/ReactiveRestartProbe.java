package com.triumphinteractive.reload.spring;

import com.triumphinteractive.reload.engine.ReloadEngine;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.context.ConfigurableApplicationContext;

/** Attaches an engine the way the run listener does, without requiring the JetBrains Runtime. */
public final class ReactiveRestartProbe {
    private ReactiveRestartProbe() {
    }

    public static ReloadEngine attach(
        final ConfigurableApplicationContext context,
        final Path directory,
        final String mainClassName,
        final String[] arguments
    ) {
        System.setProperty("triumph.reload.attach", "auto");
        final Path javaRoot = directory.resolve("src/main/java");
        try {
            Files.createDirectories(javaRoot);
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        }
        System.setProperty("triumph.reload.source-roots", javaRoot + ";" + directory.resolve("src/main/resources"));
        System.setProperty("triumph.reload.output-directory", directory.resolve("build/classes/java/main").toString());
        System.setProperty("triumph.reload.resource-output-directory",
            directory.resolve("build/resources/main").toString());
        System.setProperty("triumph.reload.application-main-class", mainClassName);
        return SpringReloadAttacher.attachIfConfigured(context, arguments, () -> { }).orElseThrow();
    }
}
