package com.triumphinteractive.reload.engine;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.RecordComponentVisitor;

/**
 * Compilation flags observable in already published classes and processor-bearing classpath entries.
 *
 * <p>javac and groovyc flags are detected separately, keyed by each class's {@code SourceFile}
 * attribute, because a Grails output directory mixes both compilers and they are configured
 * independently (Grails enables Groovy parameter names without enabling javac {@code -parameters}).
 * Only ordinary named {@code MethodParameters} entries count as evidence of {@code -parameters}:
 * javac emits record constructor names and synthetic or mandated parameters without the flag.</p>
 *
 * <p>Java-attributed headers determine the Java release. Only without Java-attributed evidence does
 * the maximum unattributed header release serve as a fallback, independent of scan order. These
 * unattributed classes do not supply compiler-specific flags.</p>
 *
 * <p>Class evidence and processor evidence are gathered separately so the expensive published-class
 * scan depends only on the published directory. Classes are read without method bodies; a body is
 * parsed only while that compiler still lacks {@code LocalVariableTable} evidence, and methods are
 * not visited at all once a compiler's evidence can no longer change.</p>
 */
record PublishedCompilationProfile(
    boolean parameters,
    boolean debug,
    int release,
    boolean processors,
    boolean groovyParameters,
    boolean groovyDebug,
    Boolean groovyIndy
) {
    private static final String PROCESSOR_SERVICE = "META-INF/services/javax.annotation.processing.Processor";

    static PublishedCompilationProfile detect(final Path published, final String classpath, final String separator)
        throws IOException {
        return of(ClassEvidence.scan(published), hasProcessors(classpath, separator, new HashMap<>()));
    }

    static PublishedCompilationProfile of(final ClassEvidence evidence, final boolean processors) {
        // With no published classes from one compiler, assume the build configures it like the other.
        final Observed java = evidence.java.seen || !evidence.groovy.seen ? evidence.java : evidence.groovy;
        final Observed groovy = evidence.groovy.seen || !evidence.java.seen ? evidence.groovy : evidence.java;
        final int release = evidence.javaReleaseFound || evidence.unattributedRelease == 0
            ? evidence.javaRelease : evidence.unattributedRelease;
        return new PublishedCompilationProfile(
            java.parameters, java.debug, release, processors, groovy.parameters, groovy.debug,
            evidence.groovyClassicCallSites && evidence.groovyIndyCallSites ? null : !evidence.groovyClassicCallSites);
    }

    java.util.List<String> diagnostics() {
        return groovyIndy == null
            ? java.util.List.of("Mixed classic and indy Groovy call sites in published output; leaving indy mode at compiler default.")
            : java.util.List.of();
    }

    /**
     * Returns whether any classpath entry declares an annotation processor service. Archive results
     * are memoized in {@code archiveCache} by path, size, and modification time.
     */
    static boolean hasProcessors(
        final String classpath,
        final String separator,
        final Map<ArchiveKey, Boolean> archiveCache
    ) throws IOException {
        for (final String entry : classpath.split(Pattern.quote(separator))) {
            if (entry.isEmpty()) {
                continue;
            }
            final Path path = Path.of(entry);
            if (Files.isDirectory(path)) {
                if (Files.isRegularFile(path.resolve(PROCESSOR_SERVICE))) {
                    return true;
                }
            } else if (Files.isRegularFile(path) && (entry.endsWith(".jar") || entry.endsWith(".zip"))) {
                final BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
                final ArchiveKey key = new ArchiveKey(
                    path.toAbsolutePath().normalize(), attributes.size(), attributes.lastModifiedTime().toMillis());
                Boolean declares = archiveCache.get(key);
                if (declares == null) {
                    try (ZipFile archive = new ZipFile(path.toFile())) {
                        declares = archive.getEntry(PROCESSOR_SERVICE) != null;
                    }
                    archiveCache.put(key, declares);
                }
                if (declares) {
                    return true;
                }
            }
        }
        return false;
    }

    record ArchiveKey(Path path, long size, long lastModifiedMillis) {
    }

    /** Compiler evidence gathered from one published class directory. */
    static final class ClassEvidence {
        private final Observed java = new Observed();
        private final Observed groovy = new Observed();
        private int javaRelease = 21;
        private boolean javaReleaseFound;
        private int unattributedRelease;
        private boolean groovyClassicCallSites;
        private boolean groovyIndyCallSites;
        private int classesObserved;
        private final Map<String, FileStamp> stamps = new HashMap<>();

        /** True when no published class was read, so the result says nothing about the build's flags. */
        boolean isEmpty() {
            return classesObserved == 0;
        }

        /**
         * Returns whether the published class files still have the names, sizes and modification times
         * this scan read. Only file attributes are read, so the check is far cheaper than a rescan.
         */
        boolean matches(final Path published) throws IOException {
            final Map<String, FileStamp> current = new HashMap<>();
            walkClasses(published, (path, attributes) ->
                current.put(published.relativize(path).toString(), FileStamp.of(attributes)));
            return current.equals(stamps);
        }

        static ClassEvidence scan(final Path published) throws IOException {
            final ClassEvidence evidence = new ClassEvidence();
            walkClasses(published, (path, attributes) -> {
                evidence.stamps.put(published.relativize(path).toString(), FileStamp.of(attributes));
                evidence.observe(Files.readAllBytes(path));
            });
            return evidence;
        }

        private record FileStamp(long size, java.nio.file.attribute.FileTime modified) {
            static FileStamp of(final BasicFileAttributes attributes) {
                return new FileStamp(attributes.size(), attributes.lastModifiedTime());
            }
        }

        private interface ClassFileAction {
            void accept(Path path, BasicFileAttributes attributes) throws IOException;
        }

        private static void walkClasses(final Path published, final ClassFileAction action) throws IOException {
            if (!Files.isDirectory(published)) {
                return;
            }
            try (var files = Files.walk(published)) {
                files.filter(path -> path.toString().endsWith(".class")).forEach(path -> {
                    try {
                        final BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
                        if (attributes.isRegularFile()) {
                            action.accept(path, attributes);
                        }
                    } catch (final IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                });
            } catch (final UncheckedIOException failure) {
                throw failure.getCause();
            }
        }

        private void observe(final byte[] bytes) {
            classesObserved++;
            final ClassReader reader = new ClassReader(bytes);
            final EvidenceVisitor withoutBodies = new EvidenceVisitor(false);
            reader.accept(withoutBodies, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
            final Observed target = withoutBodies.target;
            if (target == java && !javaReleaseFound) {
                javaRelease = reader.readUnsignedShort(6) - 44;
                javaReleaseFound = true;
            } else if (target == null) {
                unattributedRelease = Math.max(unattributedRelease, reader.readUnsignedShort(6) - 44);
            }
            if (target != null && (!target.debug || target == groovy && !groovyIndyCallSites)
                && withoutBodies.hasMethods) {
                // LocalVariableTable lives inside Code; parse bodies only until this compiler shows -g.
                reader.accept(new EvidenceVisitor(true), ClassReader.SKIP_FRAMES);
            }
        }

        private final class EvidenceVisitor extends ClassVisitor {
            private final boolean bodies;
            private Observed target;
            private boolean recordClass;
            private boolean hasMethods;

            private EvidenceVisitor(final boolean bodies) {
                super(Opcodes.ASM9);
                this.bodies = bodies;
            }

            @Override
            public void visitSource(final String source, final String debug) {
                if (source == null) {
                    return;
                }
                if (source.endsWith(".java")) {
                    target = java;
                    if (!bodies) {
                        java.seen = true;
                    }
                } else if (source.endsWith(".groovy")) {
                    target = groovy;
                    if (!bodies) {
                        groovy.seen = true;
                    }
                }
            }

            @Override
            public FieldVisitor visitField(
                final int access, final String name, final String descriptor,
                final String signature, final Object value
            ) {
                if (target == groovy && name.equals("$callSiteArray")
                    && descriptor.equals("Ljava/lang/ref/SoftReference;")
                    && (access & Opcodes.ACC_SYNTHETIC) != 0) {
                    groovyClassicCallSites = true;
                }
                return null;
            }

            @Override
            public RecordComponentVisitor visitRecordComponent(
                final String name, final String descriptor, final String signature
            ) {
                recordClass = true;
                return null;
            }

            @Override
            public MethodVisitor visitMethod(
                final int access, final String name, final String descriptor,
                final String signature, final String[] exceptions
            ) {
                hasMethods = true;
                final Observed observed = target;
                if (observed == null || (bodies ? observed.debug && (observed != groovy || groovyIndyCallSites)
                    : observed.parameters)) {
                    return null;
                }
                final boolean recordConstructor = recordClass && name.equals("<init>");
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitInvokeDynamicInsn(final String name, final String descriptor,
                        final Handle bootstrap, final Object... arguments) {
                        if (observed == groovy
                            && bootstrap.getOwner().equals("org/codehaus/groovy/vmplugin/v8/IndyInterface")) {
                            groovyIndyCallSites = true;
                        }
                    }

                    @Override
                    public void visitParameter(final String parameterName, final int parameterAccess) {
                        if (parameterName != null && !recordConstructor
                            && (parameterAccess & (Opcodes.ACC_MANDATED | Opcodes.ACC_SYNTHETIC)) == 0) {
                            observed.parameters = true;
                        }
                    }

                    @Override
                    public void visitLocalVariable(
                        final String variableName, final String variableDescriptor, final String variableSignature,
                        final Label start, final Label end, final int index
                    ) {
                        observed.debug = true;
                    }
                };
            }
        }
    }

    private static final class Observed {
        boolean seen;
        boolean parameters;
        boolean debug;
    }
}
