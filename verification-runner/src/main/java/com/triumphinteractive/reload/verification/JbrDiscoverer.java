package com.triumphinteractive.reload.verification;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

public final class JbrDiscoverer {
    private final Predicate<Path> compatible;

    public JbrDiscoverer(Predicate<Path> compatible) {
        this.compatible = compatible;
    }

    public Optional<Path> discover(Optional<Path> explicit, List<Path> environmentPaths, Path currentJava, List<Path> installedCandidates) {
        if (explicit.isPresent()) {
            Path candidate = explicit.get();
            if (!compatible.test(candidate)) {
                throw new IllegalArgumentException("Explicit JBR is not JBR 21 or 25 with enhanced class redefinition: " + candidate);
            }
            return explicit;
        }
        return candidates(environmentPaths, currentJava, installedCandidates).stream().filter(compatible).findFirst();
    }

    public static List<Path> defaultInstalledCandidates() {
        String executable = isWindows() ? "java.exe" : "java";
        ArrayList<Path> candidates = new ArrayList<>();
        scanToolbox(candidates, Path.of(System.getenv().getOrDefault("LOCALAPPDATA", "."), "JetBrains", "Toolbox", "apps"), executable);
        scanToolbox(candidates, Path.of(System.getProperty("user.home"), ".local", "share", "JetBrains", "Toolbox"), executable);
        for (Path root : List.of(
            Path.of(System.getenv().getOrDefault("LOCALAPPDATA", ".")),
            Path.of(System.getenv().getOrDefault("LOCALAPPDATA", "."), "Programs"),
            Path.of(System.getenv().getOrDefault("PROGRAMFILES", ".")),
            Path.of(System.getProperty("user.home"), "Applications"),
            Path.of("/Applications")
        )) {
            addIntelliJCandidates(candidates, root, executable);
        }
        return candidates.stream().filter(Files::isRegularFile).distinct().toList();
    }

    private static void scanToolbox(List<Path> candidates, Path root, String executable) {
        if (!Files.isDirectory(root)) {
            return;
        }
        try (var paths = Files.walk(root, 6)) {
            paths.filter(path -> path.getFileName().toString().equals(executable))
                .filter(path -> path.toString().replace('\\', '/').contains("/jbr/"))
                .forEach(candidates::add);
        } catch (IOException | UncheckedIOException ignored) {
            // An inaccessible optional JetBrains installation is not a discovery failure.
        }
    }

    private static void addIntelliJCandidates(List<Path> candidates, Path root, String executable) {
        if (!Files.isDirectory(root)) {
            return;
        }
        try (var installs = Files.list(root)) {
            installs.filter(Files::isDirectory)
                .filter(path -> path.getFileName().toString().startsWith("IntelliJ IDEA"))
                .forEach(install -> {
                    candidates.add(install.resolve("jbr/bin").resolve(executable));
                    candidates.add(install.resolve("jbr/Contents/Home/bin").resolve(executable));
                });
        } catch (IOException | UncheckedIOException ignored) {
            // An inaccessible optional install root is not a discovery failure.
        }
    }

    private static List<Path> candidates(List<Path> environmentPaths, Path currentJava, List<Path> installedCandidates) {
        ArrayList<Path> candidates = new ArrayList<>(environmentPaths);
        candidates.add(currentJava);
        candidates.addAll(installedCandidates);
        return candidates;
    }

    static boolean isWindows() {
        return System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win");
    }
}
