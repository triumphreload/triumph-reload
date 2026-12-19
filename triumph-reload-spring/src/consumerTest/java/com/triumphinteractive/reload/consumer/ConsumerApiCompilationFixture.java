package com.triumphinteractive.reload.consumer;

import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.context.ConfigurableApplicationContext;
import com.triumphinteractive.reload.engine.ContextRebuildHandler;
import com.triumphinteractive.reload.spring.ContextRebuilder;
import com.triumphinteractive.reload.spring.SpringContextRebuildHandler;
import com.triumphinteractive.reload.spring.SpringResourceEvictionHandler;

/** Compiles only against the Spring module's exported API dependencies. */
final class ConsumerApiCompilationFixture {
    private ConsumerApiCompilationFixture() {
    }

    static ContextRebuildHandler contextRebuildHandler(
        final ContextRebuilder rebuilder,
        final Function<List<java.nio.file.Path>, ContextRebuilder.RebuildRequest> requestFactory
    ) {
        return new SpringContextRebuildHandler(rebuilder, requestFactory);
    }

    static SpringResourceEvictionHandler resourceEvictionHandler(
        final Supplier<ConfigurableApplicationContext> contextSupplier,
        final java.nio.file.Path sourceRoot,
        final java.nio.file.Path outputDirectory
    ) {
        return new SpringResourceEvictionHandler(contextSupplier, List.of(sourceRoot), outputDirectory);
    }

    static ContextRebuilder.RebuildRequest rebuildRequest(
        final ConfigurableApplicationContext context,
        final Supplier<ConfigurableApplicationContext> contextFactory
    ) {
        return new ContextRebuilder.RebuildRequest(context, contextFactory, List.of(), false);
    }
}
