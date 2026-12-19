package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class LoadedClassLookupTest {
    @Test
    void expandedOutputsUseOneAdditionalBatchAndMissesExpireWithThePhase() {
        final var batches = new ArrayList<Set<String>>();
        final var lookup = LoadedClassLookup.batch((names, loader) -> {
            batches.add(names);
            return Map.of();
        });
        final var snapshot = lookup.snapshot(Set.of("original"), getClass().getClassLoader());
        assertTrue(snapshot.find("original").isEmpty());
        snapshot.prefetch(Set.of("original", "expanded", "companion"));
        assertTrue(snapshot.find("expanded").isEmpty());
        assertTrue(snapshot.find("companion").isEmpty());
        assertEquals(java.util.List.of(Set.of("original"), Set.of("expanded", "companion")), batches);
        lookup.snapshot(Set.of("expanded"), getClass().getClassLoader()).find("expanded");
        assertEquals(3, batches.size());
    }
}
