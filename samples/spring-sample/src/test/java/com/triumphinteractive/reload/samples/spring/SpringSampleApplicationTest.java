package com.triumphinteractive.reload.samples.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import com.triumphinteractive.reload.spring.ContextRebuilder;
import com.triumphinteractive.reload.spring.ReloadClassLoader;
import com.triumphinteractive.reload.spring.RebuildResult;
import com.triumphinteractive.reload.spring.SpringTransactionalResourcePublisher;

class SpringSampleApplicationTest {
    private static final Path OUTPUT_DIRECTORY = Path.of("build", "classes", "java", "main")
        .toAbsolutePath().normalize();

    @Test
    void pluginOwnedAttachIsTrueOnlyForAuto() {
        final String previous = System.getProperty("triumph.reload.attach");
        try {
            System.clearProperty("triumph.reload.attach");
            assertThat(SpringSampleApplication.pluginOwnedAttach()).isFalse();
            System.setProperty("triumph.reload.attach", "auto");
            assertThat(SpringSampleApplication.pluginOwnedAttach()).isTrue();
            System.setProperty("triumph.reload.attach", "launcher");
            assertThat(SpringSampleApplication.pluginOwnedAttach()).isFalse();
        } finally {
            if (previous == null) {
                System.clearProperty("triumph.reload.attach");
            } else {
                System.setProperty("triumph.reload.attach", previous);
            }
        }
    }

    @Test
    void replacementFactoryRestoresThreadContextClassLoader() {
        final AnnotationConfigApplicationContext current = currentContext();
        final ClassLoader original = Thread.currentThread().getContextClassLoader();

        final ConfigurableApplicationContext replacement = SpringSampleApplication.replacementContext(
            current, OUTPUT_DIRECTORY, SpringSampleApplication.class.getClassLoader());

        assertThat(Thread.currentThread().getContextClassLoader()).isSameAs(original);
        replacement.close();
        current.close();
    }

    @Test
    void recoveryFactoryRestoresThreadContextClassLoaderAndKeepsLoaderIdentity() {
        final AnnotationConfigApplicationContext current = currentContext();
        final ClassLoader original = Thread.currentThread().getContextClassLoader();

        final ConfigurableApplicationContext recovery = SpringSampleApplication.recoveryContext(
            current, SpringSampleApplication.class);

        assertThat(Thread.currentThread().getContextClassLoader()).isSameAs(original);
        assertThat(recovery.getClassLoader()).isSameAs(current.getClassLoader());
        recovery.close();
        current.close();
    }

    @Test
    void failedRefreshClosesReplacementLoaderAndDoesNotPublishReplacement() {
        final AnnotationConfigApplicationContext current = currentContext();
        final AtomicReference<ConfigurableApplicationContext> published = new AtomicReference<>(current);
        final ConfigurableApplicationContext replacement = SpringSampleApplication.replacementContext(
            current, OUTPUT_DIRECTORY, SpringSampleApplication.class.getClassLoader());
        replacement.addBeanFactoryPostProcessor(beanFactory -> {
            throw new IllegalStateException("refresh failed");
        });
        final ReloadClassLoader replacementLoader = (ReloadClassLoader) replacement.getClassLoader();

        final RebuildResult result = new ContextRebuilder().rebuild(request(
            current,
            () -> replacement,
            () -> SpringSampleApplication.recoveryContext(current, SpringSampleApplication.class),
            published));

        assertThat(result.success()).isFalse();
        assertThat(published.get().isActive()).isTrue();
        assertThat(published.get()).isNotSameAs(current);
        assertThat(replacement.isActive()).isFalse();
        assertClosed(replacementLoader);
    }

    @Test
    void twoRebuildsCloseOldContextsAndLoadersAndPublishOnlyActiveContext() {
        final AnnotationConfigApplicationContext initial = currentContext();
        final AtomicReference<ConfigurableApplicationContext> published = new AtomicReference<>(initial);
        final ClassLoader baseLoader = SpringSampleApplication.class.getClassLoader();
        final ContextRebuilder rebuilder = new ContextRebuilder();

        final RebuildResult firstResult = rebuilder.rebuild(request(initial,
            () -> SpringSampleApplication.replacementContext(initial, OUTPUT_DIRECTORY, baseLoader), null, published));
        final ConfigurableApplicationContext first = published.get();
        final ReloadClassLoader firstLoader = (ReloadClassLoader) first.getClassLoader();
        final RebuildResult secondResult = rebuilder.rebuild(request(first,
            () -> SpringSampleApplication.replacementContext(first, OUTPUT_DIRECTORY, baseLoader), null, published));
        final ConfigurableApplicationContext second = published.get();

        assertThat(firstResult.success()).isTrue();
        assertThat(secondResult.success()).isTrue();
        assertThat(initial.isActive()).isFalse();
        assertThat(first.isActive()).isFalse();
        assertClosed(firstLoader);
        assertThat(second).isNotSameAs(first);
        assertThat(second.isActive()).isTrue();
        second.close();
        assertClosed((ReloadClassLoader) second.getClassLoader());
    }

    @Test
    void failedCandidateRecoverySeesExactPreReloadOutput(@TempDir final Path temporaryDirectory) throws IOException {
        final Path sourceRoot = Files.createDirectories(temporaryDirectory.resolve("source"));
        final Path resourceRoot = Files.createDirectories(temporaryDirectory.resolve("resources"));
        final Path resourceOutput = Files.createDirectories(temporaryDirectory.resolve("resource-output"));
        final Path resource = resourceRoot.resolve("messages.properties");
        final Path publishedResource = resourceOutput.resolve("messages.properties");
        Files.writeString(resource, "message=candidate");
        Files.writeString(publishedResource, "message=old");
        final Path outputDirectory = Files.createDirectories(temporaryDirectory.resolve("output"));
        final Path source = sourceRoot.resolve("sample/ReloadedType.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package sample; public class ReloadedType { public String value() { return \"old\"; } }");
        compile(source, outputDirectory);
        final byte[] originalOutput = Files.readAllBytes(outputDirectory.resolve("sample/ReloadedType.class"));
        Files.writeString(source,
            "package sample; public class ReloadedType { public String value() { return \"candidate\"; } public String added() { return \"new\"; } }");

        final AnnotationConfigApplicationContext current = currentContext();
        final AtomicReference<byte[]> recoveryOutput = new AtomicReference<>();
        final AtomicReference<String> replacementResource = new AtomicReference<>();
        final AtomicReference<String> recoveryResource = new AtomicReference<>();
        final var handler = new com.triumphinteractive.reload.spring.SpringContextRebuildHandler(
            new ContextRebuilder(), changedSources -> new ContextRebuilder.RebuildRequest(
                current,
                () -> {
                    replacementResource.set(readString(publishedResource));
                    return failingRefreshContext();
                },
                () -> {
                    try {
                        recoveryOutput.set(Files.readAllBytes(outputDirectory.resolve("sample/ReloadedType.class")));
                    } catch (final IOException exception) {
                        throw new IllegalStateException(exception);
                    }
                    recoveryResource.set(readString(publishedResource));
                    return currentContext();
                },
                List.of(outputDirectory),
                false,
                ignored -> { }));
        final com.triumphinteractive.reload.engine.ReloadEngine engine = new com.triumphinteractive.reload.engine.ReloadEngine(
            com.triumphinteractive.reload.engine.EngineConfig.of(List.of(sourceRoot, resourceRoot), outputDirectory),
            new com.triumphinteractive.reload.core.ReloadListener() { },
            handler,
            changed -> com.triumphinteractive.reload.engine.EvictionOutcome.success(0, java.time.Duration.ZERO, "unused"),
            changed -> com.triumphinteractive.reload.engine.PostRedefinitionOutcome.success(java.time.Duration.ZERO, "unused"),
            new SpringTransactionalResourcePublisher(List.of(resourceRoot), resourceOutput));

        try {
            assertThat(engine.reloadNow(List.of(source, resource)).applied()).isFalse();
            assertThat(replacementResource.get()).isEqualTo("message=candidate");
            assertThat(recoveryOutput.get()).containsExactly(originalOutput);
            assertThat(recoveryResource.get()).isEqualTo("message=old");
            assertThat(Files.readAllBytes(outputDirectory.resolve("sample/ReloadedType.class"))).containsExactly(originalOutput);
            assertThat(Files.readString(publishedResource)).isEqualTo("message=old");
        } finally {
            engine.close();
            if (current.isActive()) {
                current.close();
            }
        }
    }

    @Test
    void configurationResourceOnlyRebuildObservesPublishedResource(@TempDir final Path directory) throws IOException {
        final Path sourceRoot = Files.createDirectories(directory.resolve("resources"));
        final Path output = Files.createDirectories(directory.resolve("output"));
        final Path source = sourceRoot.resolve("application.yml");
        final Path target = output.resolve("application.yml");
        Files.writeString(source, "feature: new");
        Files.writeString(target, "feature: old");
        final AtomicReference<String> observed = new AtomicReference<>();
        try (com.triumphinteractive.reload.engine.ReloadEngine engine = new com.triumphinteractive.reload.engine.ReloadEngine(
            com.triumphinteractive.reload.engine.EngineConfig.of(List.of(sourceRoot), directory.resolve("classes")),
            new com.triumphinteractive.reload.core.ReloadListener() { },
            changed -> {
                observed.set(readString(target));
                return com.triumphinteractive.reload.engine.RebuildOutcome.success(java.time.Duration.ZERO, "rebuilt");
            },
            changed -> com.triumphinteractive.reload.engine.EvictionOutcome.success(0, java.time.Duration.ZERO, "unused"),
            changed -> com.triumphinteractive.reload.engine.PostRedefinitionOutcome.success(java.time.Duration.ZERO, "unused"),
            new SpringTransactionalResourcePublisher(List.of(sourceRoot), output))) {
            assertThat(engine.reloadNow(List.of(source)).applied()).isTrue();
            assertThat(observed.get()).isEqualTo("feature: new");
            assertThat(Files.readString(target)).isEqualTo("feature: new");
        }
    }

    private static ContextRebuilder.RebuildRequest request(
        final ConfigurableApplicationContext current,
        final java.util.function.Supplier<ConfigurableApplicationContext> factory,
        final java.util.function.Supplier<ConfigurableApplicationContext> recoveryFactory,
        final AtomicReference<ConfigurableApplicationContext> published
    ) {
        return new ContextRebuilder.RebuildRequest(current, factory, recoveryFactory, List.of(), false, published::set);
    }

    private static AnnotationConfigApplicationContext currentContext() {
        final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(
            new org.springframework.core.env.MapPropertySource("test", java.util.Map.of("server.port", "0")));
        context.refresh();
        return context;
    }

    private static void assertClosed(final ReloadClassLoader loader) {
        assertThatThrownBy(() -> loader.loadClass("java.lang.String"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("after close");
    }

    private static AnnotationConfigApplicationContext failingRefreshContext() {
        return new AnnotationConfigApplicationContext() {
            @Override
            public void refresh() {
                throw new IllegalStateException("candidate refresh failed");
            }
        };
    }

    private static void compile(final Path source, final Path outputDirectory) throws IOException {
        final var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).as("test JVM compiler").isNotNull();
        final int exitCode = compiler.run(null, null, null,
            "-d", outputDirectory.toString(), source.toString());
        assertThat(exitCode).isZero();
    }

    private static String readString(final Path path) {
        try {
            return Files.readString(path);
        } catch (final IOException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
