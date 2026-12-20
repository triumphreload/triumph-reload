package com.triumphinteractive.reload.engine;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One speculative, jointly compiled control. Never used to choose the actual reload scope. */
record FinderBaseline(List<Path> sources, Map<Path, byte[]> text, ClassLoader loader, long generation,
                      IsolatedBaselines.OutputStamp stamp, Set<String> fingerprint,
                      Map<String, String> compilerProperties, Map<String, byte[]> bytes) {
    FinderBaseline(final List<Path> sources, final Map<Path, byte[]> text, final ClassLoader loader,
                   final long generation, final IsolatedBaselines.OutputStamp stamp,
                   final Set<String> fingerprint, final Map<String, byte[]> bytes) {
        this(sources, text, loader, generation, stamp, fingerprint,
            StagedGroovyWorker.snapshotCompilerProperties(), bytes);
    }

    private static final int LIMIT = 6;

    // Predict direct callers only. Additional transitive, source-only or static import edges
    // discovered during authoritative selection cause a miss, as does any difference in order.
    static List<Path> predict(final Map<Path, byte[]> candidates, final Map<Path, Set<String>> ownership,
                              final PublishedReferenceIndex index) {
        if (index == null) {
            return List.of();
        }
        candidatesLoop: for (final var entry : candidates.entrySet()) {
            final Path service = entry.getKey();
            if (!GormCompileScope.isServicePath(service)
                || !new String(entry.getValue(), StandardCharsets.UTF_8).contains("abstract class ")) {
                continue;
            }
            final Map<String, Set<Path>> owners = new HashMap<>();
            ownership.forEach((path, names) -> names.forEach(name ->
                owners.computeIfAbsent(name, ignored -> new HashSet<>()).add(path)));
            final Set<String> callers = new LinkedHashSet<>();
            for (final String name : ownership.getOrDefault(service, Set.of())) {
                callers.addAll(index.compileDependentsOf(name, owners));
                callers.addAll(index.subclassesOf(name));
            }
            final Set<Path> group = new LinkedHashSet<>();
            group.add(service);
            for (final String name : callers) {
                final Set<Path> paths = owners.getOrDefault(name, Set.of());
                if (paths.size() != 1) {
                    continue candidatesLoop;
                }
                group.addAll(paths);
            }
            if (group.size() > 1 && group.size() <= LIMIT
                && group.stream().allMatch(path -> path.toString().endsWith(".groovy"))) {
                return List.copyOf(group);
            }
        }
        return List.of();
    }

    static boolean sameOutput(final Path directory, final Map<String, byte[]> published) throws java.io.IOException {
        final var disk = PublishedClassBytes.scan(directory, java.nio.file.Files::readAllBytes);
        return sameOutput(disk, published);
    }

    static boolean sameOutput(final PublishedClassBytes disk, final Map<String, byte[]> published)
        throws java.io.IOException {
        if (!disk.keySet().equals(published.keySet())) {
            return false;
        }
        disk.preloadAll();
        return published.entrySet().stream()
            .allMatch(item -> Arrays.equals(item.getValue(), disk.get(item.getKey())));
    }

    boolean matches(final GormCompileScope.Selection selection, final Map<Path, byte[]> committed,
                    final ClassLoader currentLoader, final long currentGeneration,
                    final IsolatedBaselines.OutputStamp currentStamp) {
        return generation == currentGeneration && loader == currentLoader && stamp.equals(currentStamp)
            && compilerProperties.equals(StagedGroovyWorker.snapshotCompilerProperties())
            && selection.certified() && selection.statelessService()
            && selection.editKind() == GormCompileScope.EditKind.GORM_SERVICE_FINDER_ADD
            && sources.equals(selection.sources()) && bytes.keySet().equals(selection.family())
            && fingerprint.equals(selection.compilerFingerprint())
            && sources.stream().allMatch(path -> Arrays.equals(text.get(path), committed.get(path)));
    }
}
