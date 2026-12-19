package com.triumphinteractive.reload.consumer;

import grails.core.GrailsApplication;
import grails.plugins.GrailsPluginManager;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.context.ConfigurableApplicationContext;
import com.triumphinteractive.reload.engine.RebuildOutcome;
import com.triumphinteractive.reload.grails.DefaultGrailsRuntime;
import com.triumphinteractive.reload.grails.GrailsContextRebuilder;
import com.triumphinteractive.reload.grails.GrailsContextReplacement;
import com.triumphinteractive.reload.grails.GrailsRuntime;

/** Compiles only against the Grails module's exported API dependencies. */
final class ConsumerApiCompilationFixture {
    private ConsumerApiCompilationFixture() {
    }

    static GrailsRuntime runtime(
        final GrailsApplication application,
        final GrailsPluginManager pluginManager
    ) {
        return new DefaultGrailsRuntime(application, pluginManager);
    }

    static GrailsContextReplacement contextReplacement() {
        return changedSources -> RebuildOutcome.failure(java.time.Duration.ZERO, "not started");
    }

    static GrailsContextReplacement contextReplacement(
        final AtomicReference<ConfigurableApplicationContext> context,
        final ClassLoader baseClassLoader
    ) {
        return new GrailsContextRebuilder(context, "example.Application", List.<Path>of(), baseClassLoader,
            Set.of("example"), new String[0]);
    }
}
