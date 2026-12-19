package com.triumphinteractive.reload.engine;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import com.triumphinteractive.reload.core.ClassShape;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeDelta;

/** Complete immutable description of a candidate enhanced-redefinition batch. */
public record EnhancedRedefinitionRequest(
    ReloadTier classifiedTier,
    List<Path> changedSourcePaths,
    List<ClassChange> classChanges,
    List<GeneratedOutputChange> generatedOutputChanges,
    boolean statelessGormFinder
) {
    /** General structural changes have no certificate for generated service initialization. */
    public EnhancedRedefinitionRequest(
        final ReloadTier classifiedTier, final List<Path> changedSourcePaths,
        final List<ClassChange> classChanges, final List<GeneratedOutputChange> generatedOutputChanges
    ) {
        this(classifiedTier, changedSourcePaths, classChanges, generatedOutputChanges, false);
    }

    /** Creates a request without generated output additions or removals. */
    public EnhancedRedefinitionRequest(
        final ReloadTier classifiedTier,
        final List<Path> changedSourcePaths,
        final List<ClassChange> classChanges
    ) {
        this(classifiedTier, changedSourcePaths, classChanges, List.of());
    }

    /** Creates an immutable request. */
    public EnhancedRedefinitionRequest {
        classifiedTier = Objects.requireNonNull(classifiedTier, "classifiedTier");
        changedSourcePaths = List.copyOf(Objects.requireNonNull(changedSourcePaths, "changedSourcePaths").stream()
            .map(path -> Objects.requireNonNull(path, "changedSourcePaths element").toAbsolutePath().normalize())
            .toList());
        classChanges = List.copyOf(Objects.requireNonNull(classChanges, "classChanges"));
        generatedOutputChanges = List.copyOf(Objects.requireNonNull(generatedOutputChanges, "generatedOutputChanges"));
        if (changedSourcePaths.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("changedSourcePaths must not contain null");
        }
        if (classChanges.isEmpty()) {
            throw new IllegalArgumentException("classChanges must not be empty");
        }
        if (classChanges.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("classChanges must not contain null");
        }
    }

    /** A generated class that is published or retired, never an invented prior class shape. */
    public record GeneratedOutputChange(
        String binaryName,
        Path owningSource,
        Optional<ClassShape> previousShape,
        Optional<ClassShape> currentShape
    ) {
        /** Creates a validated addition or removal. */
        public GeneratedOutputChange {
            binaryName = Objects.requireNonNull(binaryName, "binaryName");
            owningSource = Objects.requireNonNull(owningSource, "owningSource").toAbsolutePath().normalize();
            previousShape = Objects.requireNonNull(previousShape, "previousShape");
            currentShape = Objects.requireNonNull(currentShape, "currentShape");
            if (previousShape.isPresent() == currentShape.isPresent()) {
                throw new IllegalArgumentException("A generated output must be added or removed");
            }
        }
    }

    /** One affected compiled output in the batch, whether structural or body-only. */
    public record ClassChange(
        String binaryName,
        Path owningSource,
        boolean topLevel,
        Optional<Class<?>> loadedClass,
        ClassShape previousShape,
        ClassShape currentShape,
        ShapeDelta delta
    ) {
        /** Creates an immutable class-change description. */
        public ClassChange {
            binaryName = Objects.requireNonNull(binaryName, "binaryName");
            owningSource = Objects.requireNonNull(owningSource, "owningSource").toAbsolutePath().normalize();
            loadedClass = Objects.requireNonNull(loadedClass, "loadedClass");
            previousShape = Objects.requireNonNull(previousShape, "previousShape");
            currentShape = Objects.requireNonNull(currentShape, "currentShape");
            delta = Objects.requireNonNull(delta, "delta");
        }
    }
}
