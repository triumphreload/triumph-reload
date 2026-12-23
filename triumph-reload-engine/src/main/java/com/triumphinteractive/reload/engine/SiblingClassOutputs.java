package com.triumphinteractive.reload.engine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Attributes classes in Gradle's other language outputs to the source that produced them.
 *
 * <p>The engine publishes to one class directory, such as {@code classes/groovy/main}. Gradle writes
 * plain Java classes of the same source set to {@code classes/java/main}. When such a source is
 * deleted, its classes must go too, and a file name does not prove who owns them:
 * {@code Gone$Helper.class} can come from {@code Gone.java} or from {@code Gone$Helper.java}, and
 * {@code Gone.java} can declare further top-level classes. The compiler records the source file name
 * in the class, which settles both cases.</p>
 */
public final class SiblingClassOutputs {
    private static final List<String> LANGUAGES = List.of("java", "groovy", "kotlin");

    private SiblingClassOutputs() {
    }

    /** Digests of the class files of one deleted source by class name, or the reason their owner is not certain. */
    record Attribution(Map<String, Set<String>> classes, String ambiguity) {
        private static Attribution ambiguous(final String reason) {
            return new Attribution(Map.of(), reason);
        }
    }

    /**
     * Finds the classes that a deleted source left in the sibling outputs.
     *
     * <p>The recorded owner and the source file name in the class must agree. When they do not, another
     * build may have given the class a new owner, so the result is ambiguous instead of empty.</p>
     *
     * @param output class directory the engine publishes to
     * @param source deleted source file
     * @param contents last known content of every source, including the deleted one
     * @param ownership class names that a compiler attributed to each source
     */
    static Attribution attribute(
        final Path output,
        final Path source,
        final Map<Path, byte[]> contents,
        final Map<Path, Set<String>> ownership
    ) throws IOException {
        final List<Path> siblings = siblings(output);
        final Map<String, Set<String>> classes = new LinkedHashMap<>();
        final byte[] content = contents.get(source);
        final String ambiguity = siblings.isEmpty() || content == null ? null
            : attribute(siblings, source, content, contents, ownership, classes);
        if (ambiguity != null) {
            return Attribution.ambiguous(ambiguity);
        }
        for (final String name : ownership.getOrDefault(source, Set.of())) {
            for (final Path sibling : siblings) {
                final Path classFile = sibling.resolve(name.replace('.', '/') + ".class");
                if (!classes.containsKey(name) && Files.exists(classFile, LinkOption.NOFOLLOW_LINKS)) {
                    return Attribution.ambiguous(classFile + " could not be verified as a class of " + source);
                }
            }
        }
        return new Attribution(classes, null);
    }

    /** Fills the class digests and returns null, or returns the reason why the owner is not certain. */
    private static String attribute(
        final List<Path> siblings,
        final Path source,
        final byte[] content,
        final Map<Path, byte[]> contents,
        final Map<Path, Set<String>> ownership,
        final Map<String, Set<String>> classes
    ) throws IOException {
        final String fileName = source.getFileName().toString();
        final String packageName = packageName(content);
        for (final Map.Entry<Path, byte[]> other : contents.entrySet()) {
            if (!other.getKey().equals(source) && other.getKey().getFileName().toString().equals(fileName)
                && packageName(other.getValue()).equals(packageName)) {
                return "both " + source + " and " + other.getKey() + " declare package '" + packageName + "'";
            }
        }
        for (final Path sibling : siblings) {
            final Path directory = sibling.resolve(packageName.replace('.', '/'));
            if (!Files.isDirectory(directory)) {
                continue;
            }
            final List<Path> classFiles;
            try (Stream<Path> files = Files.list(directory)) {
                classFiles = files.filter(file -> file.getFileName().toString().endsWith(".class")).toList();
            }
            for (final Path classFile : classFiles) {
                final String simpleName = classFile.getFileName().toString().replaceFirst("\\.class$", "");
                final String name = packageName.isEmpty() ? simpleName : packageName + "." + simpleName;
                final Path owner = ownership.entrySet().stream()
                    .filter(entry -> entry.getValue().contains(name)).map(Map.Entry::getKey).findFirst().orElse(null);
                requireContained(sibling, classFile);
                final byte[] bytes = Files.readAllBytes(classFile);
                final String recorded = sourceFile(bytes);
                if (recorded == null && owner == null) {
                    return classFile + " does not name its source file";
                }
                if (source.equals(owner) && recorded != null && !recorded.equals(fileName)) {
                    return classFile + " names " + recorded + " but belonged to " + source;
                }
                if (recorded == null ? owner.equals(source) : recorded.equals(fileName)) {
                    if (owner != null && !owner.equals(source)) {
                        return classFile + " names " + fileName + " but belongs to " + owner;
                    }
                    classes.computeIfAbsent(name, ignored -> new LinkedHashSet<>()).add(RetiredClasses.digest(bytes));
                }
            }
        }
        return null;
    }

    /**
     * Rejects a class file that is not a regular file inside the real output directory.
     *
     * <p>A linked output or package directory would let a reload delete or replace files of another
     * build. A link above the output directory is allowed, because it only relocates the whole project.</p>
     *
     * @param output class output directory
     * @param classFile path below that directory; the file itself may be absent
     * @throws IOException when a link, a junction, or another file type is on the way
     */
    public static void requireContained(final Path output, final Path classFile) throws IOException {
        final Path root = output.toAbsolutePath().normalize();
        final Path file = classFile.toAbsolutePath().normalize();
        if (!file.startsWith(root) || file.equals(root)) {
            throw new IOException("Class file is outside its output directory: " + file);
        }
        // The real path also exposes Windows junctions, which are not reported as symbolic links.
        final Path realRoot = root.toRealPath();
        final Path parent = root.getParent();
        if (Files.isSymbolicLink(root)
            || parent != null && !realRoot.equals(parent.toRealPath().resolve(root.getFileName()))) {
            throw new IOException("Class output directory is a link: " + root);
        }
        final List<Path> directories = new ArrayList<>();
        for (Path current = file.getParent(); !current.equals(root); current = current.getParent()) {
            directories.add(current);
        }
        for (final Path directory : directories.reversed()) {
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !directory.toRealPath().equals(realRoot.resolve(root.relativize(directory)))) {
                throw new IOException("Class package directory is missing or is a link: " + directory);
            }
        }
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Class file is a link or not a regular file: " + file);
        }
    }

    private static List<Path> siblings(final Path output) {
        final Path sourceSet = output.toAbsolutePath().normalize();
        final Path language = sourceSet.getParent();
        if (language == null || language.getParent() == null || language.getParent().getFileName() == null
            || !language.getParent().getFileName().toString().equals("classes")) {
            return List.of();
        }
        return LANGUAGES.stream()
            .map(name -> language.resolveSibling(name).resolve(sourceSet.getFileName()))
            .filter(path -> !path.equals(sourceSet) && Files.isDirectory(path))
            .toList();
    }

    private static String packageName(final byte[] content) {
        return IncrementalCompiler.packageName(new String(content, StandardCharsets.UTF_8));
    }

    /** Returns the source file name that the compiler recorded in a class, or null when it recorded none. */
    static String sourceFile(final byte[] classBytes) throws IOException {
        final String[] recorded = new String[1];
        try {
            new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visitSource(final String source, final String debug) {
                    recorded[0] = source;
                }
            }, ClassReader.SKIP_CODE);
        } catch (final RuntimeException malformed) {
            throw new IOException("Unreadable class file", malformed);
        }
        return recorded[0];
    }
}
