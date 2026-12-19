package com.triumphinteractive.reload.engine;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Chooses a bounded set of initial Groovy compiles. Ranking is never used as compiler evidence. */
final class GrailsBaselineSelection {
    private static final List<String> KINDS = List.of("Controller", "Service", "Interceptor", "Command", "TagLib");
    private static final int PER_KIND = 2;

    private GrailsBaselineSelection() { }

    static List<Path> select(final Map<Path, byte[]> sources, final Map<Path, Set<String>> ownership,
        final Function<String, Set<String>> dependents, final boolean allControllers) {
        final List<Path> selected = new ArrayList<>();
        final List<Candidate> candidates = new ArrayList<>();
        sources.forEach((path, text) -> {
            final String file = path.getFileName().toString();
            final String location = path.toString().replace('\\', '/');
            if (!file.endsWith(".groovy") || !location.contains("/grails-app/")) {
                return;
            }
            if (allControllers) {
                if (location.contains("/grails-app/controllers/")) {
                    selected.add(path);
                }
                return;
            }
            for (final String kind : KINDS) {
                if (file.endsWith(kind + ".groovy")) {
                    final Set<String> owned = ownership.getOrDefault(path, Set.of());
                    final Set<String> callers = new HashSet<>();
                    owned.forEach(name -> callers.addAll(dependents.apply(name)));
                    callers.removeAll(owned);
                    candidates.add(new Candidate(path, kind, callers.size(), text.length));
                    break;
                }
            }
        });
        // Cover different transformations. Prefer widely referenced and then larger files.
        final Comparator<Candidate> order = Comparator.comparingInt(Candidate::callers)
            .thenComparingInt(Candidate::size).reversed().thenComparing(candidate -> candidate.path().toString());
        for (final String kind : KINDS) {
            candidates.stream().filter(candidate -> candidate.kind().equals(kind)).sorted(order).limit(PER_KIND)
                .map(Candidate::path).forEach(selected::add);
        }
        selected.sort(Comparator.comparing(Path::toString));
        return List.copyOf(selected);
    }

    private record Candidate(Path path, String kind, int callers, int size) { }
}
