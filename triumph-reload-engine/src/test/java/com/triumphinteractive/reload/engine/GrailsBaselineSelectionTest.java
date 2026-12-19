package com.triumphinteractive.reload.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class GrailsBaselineSelectionTest {
    private static final Path ROOT = Path.of("sample/grails-app");

    @Test
    void boundsStartupAndRanksIndependentCallersAheadOfSourceSizeAndSelfReferences() {
        final Map<Path, byte[]> sources = new HashMap<>();
        final Map<Path, Set<String>> owners = new HashMap<>();
        for (final String kind : List.of("Controller", "Service", "Interceptor", "Command", "TagLib")) {
            for (int i = 0; i < 20; i++) {
                final String name = "File" + i + kind;
                final Path source = ROOT.resolve("example/" + name + ".groovy");
                sources.put(source, new byte[i + 1]);
                owners.put(source, Set.of(name, name + "$Helper"));
            }
        }
        sources.put(Path.of("src/main/groovy/OtherController.groovy"), new byte[400]);
        sources.put(ROOT.resolve("controllers/DifferentController.java"), new byte[400]);
        final List<Path> selected = GrailsBaselineSelection.select(sources, owners,
            name -> name.startsWith("File0") ? Set.of("Caller")
                : name.startsWith("File1Controller") ? Set.of("File1Controller$Helper", "File1Controller") : Set.of(),
            false);
        assertEquals(10, selected.size());
        assertTrue(selected.contains(ROOT.resolve("example/File0Controller.groovy")));
        assertTrue(selected.contains(ROOT.resolve("example/File19Controller.groovy")));
        assertFalse(selected.contains(ROOT.resolve("example/File1Controller.groovy")));
        assertTrue(selected.contains(ROOT.resolve("example/File0Service.groovy")));
        assertTrue(selected.contains(ROOT.resolve("example/File19TagLib.groovy")));
    }

    @Test
    void onlyGrailsViewsAndMessageBundlesCanSettleEarly() {
        final Path root = Path.of("app", "grails-app");
        assertEquals(true, ReloadEngine.isolatedGrailsResource(root.resolve("views/orders/page.gsp")));
        assertEquals(true, ReloadEngine.isolatedGrailsResource(root.resolve("i18n/messages_en.properties")));
        assertEquals(false, ReloadEngine.isolatedGrailsResource(root.resolve("conf/application.properties")));
        assertEquals(false, ReloadEngine.isolatedGrailsResource(root.resolve("i18n/application.properties")));
        assertEquals(false, ReloadEngine.isolatedGrailsResource(root.resolve("views/OrderController.groovy")));
    }

    @Test
    void explicitControllerOptionKeepsTheOriginalSelection() {
        final Path c = ROOT.resolve("controllers/ExampleController.groovy");
        final Path command = ROOT.resolve("controllers/ExampleCommand.groovy");
        final Path service = ROOT.resolve("services/ExampleService.groovy");
        assertEquals(List.of(command, c), GrailsBaselineSelection.select(
            Map.of(c, new byte[1], command, new byte[1], service, new byte[1]), Map.of(), ignored -> Set.of(), true));
    }
}
