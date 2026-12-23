package com.triumphinteractive.reload.agent;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Performs Tier 1 and capability-gated Tier 1.5 redefinition using freshly compiled,
 * unmodified class bytes. Structural change is impossible on stock HotSpot and must escalate
 * to a context rebuild. A runtime with explicitly enabled enhanced redefinition may accept
 * structural changes while preserving live instances.
 */
public final class RedefinitionService {
    private final Supplier<Optional<Instrumentation>> instrumentationSource;

    /**
     * Creates a service backed by the process-wide agent instrumentation.
     */
    public RedefinitionService() {
        this(InstrumentationHolder::get);
    }

    /**
     * Creates a service backed by the supplied instrumentation, for embedding and for tests.
     *
     * @param instrumentationSource returns the instrumentation, or empty while none is attached
     */
    public RedefinitionService(final Supplier<Optional<Instrumentation>> instrumentationSource) {
        this.instrumentationSource = Objects.requireNonNull(instrumentationSource, "instrumentationSource");
    }

    /**
     * Attempts to redefine all supplied classes atomically.
     *
     * <p>A request that the JVM rejects is a failed result, never an exception. That includes the
     * {@link InternalError} with which the instrumentation reports a JVMTI error code it has no other
     * exception for, such as {@code JVMTI_ERROR_INTERNAL} from an enhanced runtime. JVMTI installs no
     * class of a failed request, so the caller only has to undo its own publication. Errors that mean
     * the JVM itself is failing, such as {@link OutOfMemoryError}, still propagate.</p>
     *
     * @param replacements freshly compiled bytes keyed by their loaded class
     * @return a successful result or a descriptive, non-throwing failure
     */
    public RedefinitionResult redefine(final Map<Class<?>, byte[]> replacements) {
        final long startedAt = System.nanoTime();
        final Optional<Instrumentation> instrumentation = instrumentationSource.get();
        if (instrumentation.isEmpty()) {
            return failure("Instrumentation is unavailable; attach the Triumph agent before redefining classes.",
                startedAt);
        }
        if (replacements == null || replacements.isEmpty()) {
            return failure("No replacement class bytes were supplied.", startedAt);
        }

        final List<String> unmodifiableClasses = new ArrayList<>();
        final List<ClassDefinition> definitions = new ArrayList<>();
        for (final Map.Entry<Class<?>, byte[]> replacement : replacements.entrySet()) {
            final Class<?> type = replacement.getKey();
            final byte[] bytes = replacement.getValue();
            if (type == null || bytes == null) {
                return failure("A replacement contains a null class or byte array.", startedAt);
            }
            if (!instrumentation.get().isModifiableClass(type)) {
                unmodifiableClasses.add(type.getName());
            } else {
                definitions.add(new ClassDefinition(type, bytes));
            }
        }
        if (!unmodifiableClasses.isEmpty()) {
            return failure("Classes are not modifiable and were excluded: " + String.join(", ", unmodifiableClasses)
                + ". Escalate to CONTEXT_REBUILD.", startedAt);
        }

        try {
            instrumentation.get().redefineClasses(definitions.toArray(ClassDefinition[]::new));
            return RedefinitionResult.success(definitions.size(), elapsed(startedAt));
        } catch (final UnsupportedOperationException exception) {
            return failure("Redefinition is unsupported for " + classNames(replacements)
                + ": schema change is not supported by stock HotSpot; escalate to CONTEXT_REBUILD.", startedAt);
        } catch (final ClassNotFoundException exception) {
            return failure("Class was not found while redefining " + classNames(replacements)
                + "; its defining loader may have been replaced. Escalate to CONTEXT_REBUILD.", startedAt);
        } catch (final UnmodifiableClassException exception) {
            return failure("Class is unmodifiable while redefining " + classNames(replacements)
                + "; escalate to CONTEXT_REBUILD.", startedAt);
        } catch (final LinkageError error) {
            return failure("Linkage failure while redefining " + classNames(replacements)
                + ": " + error.getClass().getSimpleName()
                + ". The replacement likely changes schema or dependencies; escalate to CONTEXT_REBUILD.", startedAt);
        } catch (final InternalError error) {
            // Not a failing JVM: the instrumentation maps every JVMTI error code without an exception of
            // its own to InternalError. OutOfMemoryError and StackOverflowError are not caught here.
            return failure("The JVM rejected the redefinition of " + classNames(replacements)
                + " with an internal JVMTI error (" + describe(error)
                + "). No class of a failed request is installed; escalate to CONTEXT_REBUILD.", startedAt);
        } catch (final RuntimeException exception) {
            return failure("The JVM rejected the redefinition request for " + classNames(replacements)
                + " (" + describe(exception) + "); escalate to CONTEXT_REBUILD.", startedAt);
        }
    }

    private static String describe(final Throwable failure) {
        final String message = failure.getMessage();
        return message == null || message.isBlank()
            ? failure.getClass().getSimpleName()
            : failure.getClass().getSimpleName() + ": " + message.strip();
    }

    /**
     * Finds an already-loaded class without causing class loading as a side effect.
     *
     * @param binaryName binary class name
     * @param definingLoader required defining class loader
     * @return the loaded class, or an empty optional when instrumentation is absent or no match exists
     */
    public Optional<Class<?>> findLoadedClass(final String binaryName, final ClassLoader definingLoader) {
        if (binaryName == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(findLoadedClasses(Set.of(binaryName), definingLoader).get(binaryName));
    }

    /**
     * Resolves several already-loaded classes from one snapshot of the JVM's loaded classes without
     * causing class loading as a side effect. Only classes whose defining loader is exactly
     * {@code definingLoader} (identity comparison) and whose binary name is exactly one of the
     * requested names are returned. Names that are not loaded are absent from the result; callers
     * must take a fresh snapshot to observe classes loaded later.
     *
     * @param binaryNames exact binary class names to resolve
     * @param definingLoader required defining class loader
     * @return loaded classes keyed by binary name; empty when instrumentation is absent
     */
    public Map<String, Class<?>> findLoadedClasses(
        final Collection<String> binaryNames,
        final ClassLoader definingLoader
    ) {
        if (binaryNames == null || binaryNames.isEmpty() || definingLoader == null) {
            return Map.of();
        }
        final Optional<Instrumentation> instrumentation = instrumentationSource.get();
        if (instrumentation.isEmpty()) {
            return Map.of();
        }
        final Set<String> wanted = new HashSet<>();
        binaryNames.stream().filter(Objects::nonNull).forEach(wanted::add);
        final Map<String, Class<?>> found = new LinkedHashMap<>();
        // Holding every exact match gives a consistent snapshot at the final lookup. A loader
        // may also have initiated a parent's class. On any mismatch or miss take one complete
        // JVM snapshot so that concurrent definitions cannot produce a mix of stale negatives.
        for (final String name : wanted) {
            final Class<?> type = DefinedClassBytes.lookupLoadedClass(definingLoader, name);
            if (type == null || type.getClassLoader() != definingLoader || !name.equals(type.getName())) {
                return scanLoadedClasses(instrumentation.get(), wanted, definingLoader);
            }
            found.put(name, type);
        }
        return Map.copyOf(found);
    }

    private static Map<String, Class<?>> scanLoadedClasses(
        final Instrumentation instrumentation, final Set<String> wanted, final ClassLoader definingLoader
    ) {
        final Map<String, Class<?>> found = new LinkedHashMap<>();
        for (final Class<?> type : instrumentation.getAllLoadedClasses()) {
            if (type != null && type.getClassLoader() == definingLoader) {
                final String name = type.getName();
                if (wanted.contains(name)) {
                    found.putIfAbsent(name, type);
                }
            }
        }
        return Map.copyOf(found);
    }

    private static RedefinitionResult failure(final String reason, final long startedAt) {
        return new RedefinitionResult(false, 0, elapsed(startedAt), reason);
    }

    private static Duration elapsed(final long startedAt) {
        return Duration.ofNanos(System.nanoTime() - startedAt);
    }

    private static String classNames(final Map<Class<?>, byte[]> replacements) {
        return replacements.keySet().stream().map(Class::getName).sorted().reduce((first, second) -> first + ", " + second)
            .orElse("unknown class");
    }
}
