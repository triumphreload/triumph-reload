package com.triumphinteractive.reload.engine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Extends a validated finder compilation with the unchanged part of the published application. */
final class GormFinderRedefinition {
    private GormFinderRedefinition() { }

    // Scheduling hint only. The AST, provider certificate and exact compiler output still decide.
    private static final java.util.regex.Pattern ABSTRACT = java.util.regex.Pattern.compile("\\babstract\\b");

    static boolean mayAddFinder(final Path source, final byte[] committed) {
        if (committed == null || !GormCompileScope.isServicePath(source)) {
            return false;
        }
        try {
            final String edited = Files.readString(source);
            return ABSTRACT.matcher(edited).results().count()
                > ABSTRACT.matcher(new String(committed, StandardCharsets.UTF_8)).results().count();
        } catch (final IOException unavailable) {
            return false;
        }
    }

    // The service-only preview is a projection, never a publication candidate. Repeating selection
    // with the actual generated names must prove the same ordered group and frozen inputs.
    record Pair(GormCompileScope.Selection predicted, Map<String, byte[]> control,
                ReloadEngine.CapturedCompilation edited, ReloadEngine.CapturedCompilation preview,
                ClassLoader loader, GormTransformCertificate.Certificate certificate,
                PublishedReferenceIndex index,
                java.util.function.Function<Set<String>, Set<Path>> staticImports) {
        Pair(final GormCompileScope.Selection predicted, final Map<String, byte[]> control,
             final ReloadEngine.CapturedCompilation edited, final ReloadEngine.CapturedCompilation preview) {
            this(predicted, control, edited, preview, null, null, null, null);
        }

        boolean confirmedBy(final GormCompileScope.Selection actual) {
            return actual != null && actual.certified() && actual.statelessService()
                && actual.editKind() == predicted.editKind() && predicted.changed().equals(actual.changed())
                && predicted.sources().equals(actual.sources())
                && predicted.compilerFingerprint().equals(actual.compilerFingerprint())
                && predicted.snapshot().keySet().equals(actual.snapshot().keySet())
                && predicted.snapshot().entrySet().stream()
                    .allMatch(entry -> Arrays.equals(actual.snapshot().get(entry.getKey()), entry.getValue()));
        }

        boolean matchesSnapshot(final Map<Path, byte[]> candidateSnapshot) {
            return candidateSnapshot != null
                && predicted.snapshot().keySet().equals(candidateSnapshot.keySet())
                && predicted.snapshot().entrySet().stream()
                    .allMatch(entry -> Arrays.equals(candidateSnapshot.get(entry.getKey()), entry.getValue()));
        }
    }

    static Pair pair(final GormCompileScope.Selection predicted, final Map<String, byte[]> control,
                     final ReloadEngine.CapturedCompilation edited) {
        return pair(predicted, control, edited, null, null, null, null);
    }

    static Pair pair(final GormCompileScope.Selection predicted, final Map<String, byte[]> control,
                     final ReloadEngine.CapturedCompilation edited, final ClassLoader loader,
                     final GormTransformCertificate.Certificate certificate,
                     final PublishedReferenceIndex index,
                     final java.util.function.Function<Set<String>, Set<Path>> staticImports) {
        if (!predicted.certified() || !predicted.statelessService()
            || predicted.editKind() != GormCompileScope.EditKind.GORM_SERVICE_FINDER_ADD
            || control.isEmpty() || !predicted.family().equals(control.keySet())) {
            return null;
        }
        final Path changed = predicted.changed();
        final CompilationResult result = edited.result();
        final Set<String> family = result.sourceOwnership().get(changed);
        if (!result.success() || family == null || family.isEmpty()
            || !result.sourceOwnership().keySet().equals(Set.copyOf(predicted.sources()))
            || !edited.sourceSnapshot().keySet().equals(result.sourceOwnership().keySet())
            || predicted.sources().stream().anyMatch(path ->
                !Arrays.equals(predicted.snapshot().get(path), edited.sourceSnapshot().get(path)))) {
            return null;
        }
        final Map<String, byte[]> service = new LinkedHashMap<>(result.classBytes());
        service.keySet().retainAll(family);
        if (!service.keySet().equals(family)) {
            return null;
        }
        final var preview = new CompilationResult(true, service, Map.of(changed, family),
            result.diagnostics(), result.duration());
        return new Pair(predicted, control, edited, new ReloadEngine.CapturedCompilation(
            preview, Map.of(changed, edited.sourceSnapshot().get(changed))),
            loader, certificate, index, staticImports);
    }


    // GORM numbers transaction closures in method order. Adding a finder may retire
    // several names while an old method frame still needs to resolve the old class.
    // Resolve those classes without initializing them before their files disappear.
    static boolean prepareClosures(
        final EnhancedRedefinitionRequest request, final ClassLoader loader, final Map<String, byte[]> disk,
        final java.util.function.Function<Class<?>, byte[]> rollbackBytes
    ) {
        try {
            for (final var output : request.generatedOutputChanges()) {
                final String name = output.binaryName();
                if (output.previousShape().isEmpty()) {
                    if (loader.getResource(name.replace('.', '/') + ".class") != null) {
                        return false;
                    }
                    continue;
                }
                final Class<?> retired = Class.forName(name, false, loader);
                final Class<?> host = retired.getNestHost();
                if (retired.getClassLoader() != loader || disk.get(name) == null
                    || request.classChanges().stream().noneMatch(change -> change.loadedClass().orElse(null) == host)
                    || !Arrays.equals(rollbackBytes.apply(retired), disk.get(name))) {
                    return false;
                }
            }
            return true;
        } catch (final ClassNotFoundException | RuntimeException | LinkageError failure) {
            return false;
        }
    }

    static Optional<Map<Path, Set<String>>> verifiedOwnership(
        final GormCompileScope.Selection scope, final List<Path> presentedSources,
        final Map<Path, Set<String>> committed, final Map<Path, Set<String>> emitted,
        final Map<String, byte[]> published, final Map<String, byte[]> disk, final Set<String> trusted
    ) {
        if (!scope.certified() || scope.editKind() != GormCompileScope.EditKind.GORM_SERVICE_FINDER_ADD
            || !presentedSources.equals(List.of(scope.changed()))
            || !scope.snapshot().keySet().equals(committed.keySet())
            || !emitted.keySet().equals(Set.copyOf(scope.sources())) || !emitted.containsKey(scope.changed())
            || !published.keySet().equals(disk.keySet()) || !trusted.containsAll(disk.keySet())) {
            return Optional.empty();
        }
        final Set<String> names = new HashSet<>();
        for (final var entry : committed.entrySet()) {
            final Path source = entry.getKey();
            if (entry.getValue().isEmpty() || !source.equals(scope.changed()) && emitted.containsKey(source)
                && !emitted.get(source).equals(entry.getValue())) {
                return Optional.empty();
            }
            for (final String name : entry.getValue()) {
                if (!names.add(name) || published.get(name) == null
                    || !Arrays.equals(published.get(name), disk.get(name))) {
                    return Optional.empty();
                }
            }
        }
        if (!names.equals(disk.keySet())) {
            return Optional.empty();
        }
        names.removeAll(committed.get(scope.changed()));
        final Set<String> family = emitted.get(scope.changed());
        if (family.isEmpty() || family.stream().anyMatch(names::contains)) {
            return Optional.empty();
        }
        final Map<Path, Set<String>> complete = new LinkedHashMap<>(committed);
        complete.putAll(emitted);
        return Optional.of(Map.copyOf(complete));
    }
}
