package com.triumphinteractive.reload.engine;

import java.beans.Introspector;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Bounded GORM structural compile-scope selector and post-compile validator. A certificate
 * limits compilation only. A finder still needs independent JVM and framework approval
 * for in-place redefinition, and domain changes always rebuild.
 * Uses semantic conversion-phase AST rules (no fixture-specific text matching) and enforces
 * strict field/family/provider invariants without waiving missing fields. Any absence of proof
 * fails closed so the engine retains the ordinary full-application compilation guard.
 */
final class GormCompileScope {
    private GormCompileScope() {
    }

    private static final Pattern DESCRIPTOR_CLASS = Pattern.compile("L([\\w/$]+)(?=[;<])");
    private static final Pattern GENERATED_FINDER_NAME = Pattern.compile(
        "^(findBy|findAllBy|countBy|existsBy|getBy)[A-Z][A-Za-z0-9_]*$");
    private static final Pattern VALID_PROPERTY_NAME = Pattern.compile("^[a-z][A-Za-z0-9_]*$");
    private static final Pattern CLOSURE_CONST_FIELD = Pattern.compile("^\\$const\\$\\d+$");
    private static final Pattern GROOVY_CLASS_INFO_FIELD = Pattern.compile("^\\$staticClassInfo\\$*$");

    private static final Set<String> RESERVED_DOMAIN_PROPERTIES = Set.of(
        "id", "version", "errors", "constraints", "mapping", "mappedBy",
        "hasMany", "hasOne", "belongsTo", "transients", "embedded",
        "namedQueries", "fetchMode", "class", "metaClass", "properties",
        "dirty", "dirtyPropertyNames", "attached", "gormPersistentEntity",
        "gormDynamicFinders", "instanceConvertersApi", "instanceControllersDomainBindingApi",
        "log"
    );

    private static final Set<String> DOMAIN_SPECIAL_FIELDS = Set.of(
        "constraints", "hasMany", "hasOne", "belongsTo"
    );

    private static final Set<String> UNSUPPORTED_CHANGED_DOMAIN_FIELDS = Set.of(
        "mapping", "mappedBy", "embedded", "transients", "namedQueries", "fetchMode"
    );

    private static final Set<String> COLLECTION_RETURN_TYPES = Set.of(
        "java.util.List", "java.util.Set", "java.util.Collection"
    );

    private static final Set<String> COUNT_RETURN_TYPES = Set.of(
        "java.lang.Number", "java.lang.Long", "long", "java.lang.Integer", "int"
    );

    private static final Set<String> EXISTS_RETURN_TYPES = Set.of(
        "java.lang.Boolean", "boolean"
    );

    private static final Set<String> SERVICE_EXTRA_IMPORT_TYPES = Set.of(
        "java.util.List", "java.util.Set", "java.util.Collection", "java.util.Map"
    );

    private static final int PRIVATE_STATIC_SYNTHETIC =
        Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC;

    enum EditKind {
        DOMAIN_SCALAR_PROPERTY_ADD("domain-scalar-property-add"),
        DOMAIN_BASIC_COLLECTION_ADD("domain-basic-collection-add"),
        DOMAIN_CONSTRAINT_EDIT("domain-constraint-edit"),
        GORM_SERVICE_FINDER_ADD("gorm-service-finder-add");

        private final String code;

        EditKind(final String code) {
            this.code = code;
        }

        String code() {
            return code;
        }
    }

    record Inputs(
        List<Path> universe,
        List<Path> requested,
        Map<Path, byte[]> committed,
        Map<Path, Set<String>> oldOwnership,
        Map<Path, Set<String>> newOwnership,
        Map<String, byte[]> compilerPrevious,
        Map<String, byte[]> publishedPrevious,
        PublishedReferenceIndex index,
        ClassLoader loader,
        Function<Set<String>, Set<Path>> staticImportLookup,
        List<Path> sourceRoots
    ) {
        Inputs {
            sourceRoots = sourceRoots == null ? List.of() : List.copyOf(sourceRoots);
        }

        Inputs(
            final List<Path> universe,
            final List<Path> requested,
            final Map<Path, byte[]> committed,
            final Map<Path, Set<String>> oldOwnership,
            final Map<Path, Set<String>> newOwnership,
            final Map<String, byte[]> compilerPrevious,
            final Map<String, byte[]> publishedPrevious,
            final PublishedReferenceIndex index,
            final ClassLoader loader,
            final Function<Set<String>, Set<Path>> staticImportLookup
        ) {
            this(universe, requested, committed, oldOwnership, newOwnership,
                compilerPrevious, publishedPrevious, index, loader, staticImportLookup, List.of());
        }
    }

    record Selection(
        Path changed,
        EditKind editKind,
        List<Path> sources,
        Map<Path, byte[]> snapshot,
        Set<String> family,
        Set<String> compilerFingerprint,
        String block,
        boolean statelessService
    ) {
        Selection(final Path changed, final EditKind editKind, final List<Path> sources, final Map<Path, byte[]> snapshot,
            final Set<String> family, final Set<String> compilerFingerprint, final String block) {
            this(changed, editKind, sources, snapshot, family, compilerFingerprint, block, false);
        }

        boolean certified() {
            return block == null;
        }
    }

    static boolean isGormCandidatePath(final Path path) {
        return isDomainPath(path) || isServicePath(path);
    }

    static boolean isDomainPath(final Path path) {
        final String normalized = path.toString().replace('\\', '/');
        return normalized.contains("/grails-app/domain/") && normalized.endsWith(".groovy");
    }

    static boolean isServicePath(final Path path) {
        final String normalized = path.toString().replace('\\', '/');
        return normalized.contains("/grails-app/services/") && normalized.endsWith(".groovy");
    }

    // Per engine, at most one immutable model per source in the current application. Parsing
    // happens outside map locks so a background warmup can never block a reload on another file.
    static final class SourceCache {
        private record Entry(WeakReference<Class<?>> parser, byte[] bytes, String references,
                             GormSourceModel.Lookups lookups, GormSourceModel.Facts facts) { }

        private final Map<Path, Entry> entries = new ConcurrentHashMap<>();

        void warm(final Map<Path, byte[]> committed, final Map<Path, Set<String>> ownership,
                  final ClassLoader loader) {
            if (loader == null || Boolean.getBoolean("triumph.reload.fullStructuralCompile")
                || committed.keySet().stream().noneMatch(GormCompileScope::isGormCandidatePath)) {
                return;
            }
            final Set<String> names = new HashSet<>();
            ownership.values().forEach(names::addAll);
            final var environment = new GormSourceModel.Environment(loader, names);
            for (final var item : committed.entrySet()) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                final Path path = normalizePath(item.getKey());
                if (path.toString().endsWith(".groovy")) {
                    try {
                        read(path, item.getValue(), environment);
                    } catch (final ReflectiveOperationException | RuntimeException | LinkageError unsupported) {
                        // Prediction only. A real selection will retry and enforce the normal rejection.
                        return;
                    }
                }
            }
        }

        GormSourceModel.Facts read(final Path path, final byte[] bytes,
                                   final GormSourceModel.Environment environment) throws ReflectiveOperationException {
            final Entry entry = entries.get(path);
            // Rebuilt contexts share the Groovy parser, but may resolve application names differently.
            final Class<?> parser = environment.sourceUnit();
            if (entry != null && entry.parser().refersTo(parser)
                && Arrays.equals(entry.bytes(), bytes) && entry.lookups().match(environment)) {
                return entry.facts();
            }
            final byte[] snapshot = bytes.clone();
            final String refs = sourceReferences(path, snapshot);
            final var resolution = new GormSourceModel.Resolution(environment);
            final var facts = GormSourceModel.read(text(snapshot), isDomainPath(path), resolution);
            entries.put(path, new Entry(new WeakReference<>(parser), snapshot, refs, resolution.lookups(), facts));
            return facts;
        }

        String references(final Path path, final byte[] bytes) {
            final Entry entry = entries.get(path);
            if (entry != null && Arrays.equals(entry.bytes(), bytes)) {
                return entry.references();
            }
            return sourceReferences(path, bytes);
        }

        void clear() {
            entries.clear();
        }
    }

    static Selection select(final Inputs inputs) {
        return select(inputs, GormTransformCertificate::capture);
    }

    static Selection select(final Inputs inputs, final GormTransformCertificate.Verifier verifier) {
        return select(inputs, verifier, new SourceCache());
    }

    static Selection select(final Inputs inputs, final GormTransformCertificate.Verifier verifier,
                            final SourceCache cache) {
        return select(inputs, verifier, cache, inputs.staticImportLookup() == null ? null : ignored -> inputs.staticImportLookup());
    }

    static Selection select(final Inputs inputs, final GormTransformCertificate.Verifier verifier,
                            final SourceCache cache,
                            final Function<Map<Path, byte[]>, Function<Set<String>, Set<Path>>> importsForSnapshot) {
        try {
            if (inputs.index() == null || inputs.requested().size() != 1
                || importsForSnapshot == null
                || Boolean.getBoolean("triumph.reload.fullStructuralCompile")) {
                return blocked("gorm-profile-inputs");
            }
            final GormTransformCertificate.Certificate certificate = verifier.capture(inputs.loader());
            if (!certificate.certified()) {
                return blocked(certificate.block());
            }

            final List<Path> universe = inputs.universe().stream().map(GormCompileScope::normalizePath).toList();
            final Path changed = normalizePath(inputs.requested().get(0));
            if (!universe.contains(changed) || !isGormCandidatePath(changed)) {
                return blocked("gorm-profile-inputs");
            }
            final Map<Path, byte[]> committed = normalizeByteMap(inputs.committed());
            final Map<Path, Set<String>> oldOwnership = normalizeOwnership(inputs.oldOwnership());
            final Map<Path, Set<String>> newOwnership = normalizeOwnership(inputs.newOwnership());
            final Map<String, byte[]> compilerPrevious = inputs.compilerPrevious() == null
                ? Map.of() : inputs.compilerPrevious();
            final Map<String, byte[]> publishedPrevious = inputs.publishedPrevious() == null
                ? Map.of() : inputs.publishedPrevious();

            final Set<String> applicationNames = new LinkedHashSet<>();
            oldOwnership.values().forEach(applicationNames::addAll);
            newOwnership.values().forEach(applicationNames::addAll);

            final var environment = new GormSourceModel.Environment(inputs.loader(), applicationNames);
            final Map<Path, byte[]> snapshot = new LinkedHashMap<>();
            final Map<Path, String> references = new HashMap<>();
            final Map<Path, GormSourceModel.Facts> oldFacts = new LinkedHashMap<>();
            final Map<Path, GormSourceModel.Facts> newFacts = new LinkedHashMap<>();
            for (final Path path : universe) {
                final byte[] oldBytes = committed.get(path);
                final byte[] nextBytes = ReloadEngine.readGuardedSource(path, inputs.sourceRoots());
                if (oldBytes == null || (!changed.equals(path) && !Arrays.equals(oldBytes, nextBytes))) {
                    return blocked("gorm-profile-unfrozen-source");
                }
                snapshot.put(path, nextBytes);
                // Only the edited source can differ. It is selected from the outset, so only
                // the other sources are searched for incoming references, once per source text.
                if (!path.equals(changed)) {
                    references.put(path, cache.references(path, nextBytes));
                }
                if (path.toString().endsWith(".java") && Arrays.equals(oldBytes, nextBytes)) {
                    final String simple = path.getFileName().toString().replaceFirst("\\.java$", "");
                    final List<String> primary = oldOwnership.getOrDefault(path, Set.of()).stream()
                        .filter(name -> name.equals(simple) || name.endsWith("." + simple))
                        .toList();
                    if (primary.size() != 1) {
                        return blocked("gorm-profile-java-owner-unresolved");
                    }
                    final GormSourceModel.Facts facts = GormSourceModel.Facts.unchangedJava(primary.get(0));
                    oldFacts.put(path, facts);
                    newFacts.put(path, facts);
                    continue;
                }
                if (!path.toString().endsWith(".groovy")) {
                    return blocked("gorm-profile-non-groovy-edit");
                }
                final GormSourceModel.Facts beforeModel = cache.read(path, oldBytes, environment);
                oldFacts.put(path, beforeModel);
                newFacts.put(path, Arrays.equals(oldBytes, nextBytes)
                    ? beforeModel
                    : GormSourceModel.read(text(nextBytes), isDomainPath(path),
                        new GormSourceModel.Resolution(environment)));
            }
            cache.entries.keySet().retainAll(snapshot.keySet());

            final Set<String> knownDomains = new LinkedHashSet<>();
            for (final Path path : universe) {
                if (isDomainPath(path)) {
                    final GormSourceModel.Facts f = newFacts.get(path);
                    if (f != null) {
                        knownDomains.add(f.name());
                    }
                    final GormSourceModel.Facts o = oldFacts.get(path);
                    if (o != null) {
                        knownDomains.add(o.name());
                    }
                }
            }
            final Set<String> allowedEndpoints = new LinkedHashSet<>(GormSourceModel.CERTIFIED_COLLECTION_ELEMENT_TYPES);
            allowedEndpoints.addAll(knownDomains);
            for (final GormSourceModel.Facts facts : oldFacts.values()) {
                if (!allowedEndpoints.containsAll(facts.associations())) {
                    return blocked("gorm-profile-unresolved-association-expression");
                }
            }
            for (final GormSourceModel.Facts facts : newFacts.values()) {
                if (!allowedEndpoints.containsAll(facts.associations())) {
                    return blocked("gorm-profile-unresolved-association-expression");
                }
            }

            final GormSourceModel.Facts before = oldFacts.get(changed);
            final GormSourceModel.Facts after = newFacts.get(changed);
            if (before == null || after == null || !before.name().equals(after.name())
                || !before.flat() || !after.flat()) {
                return blocked("gorm-profile-unsupported-edit");
            }

            final byte[] primaryCompilerPrevious = compilerPrevious.get(before.name());
            if (primaryCompilerPrevious == null) {
                return blocked("gorm-profile-missing-compiler-baseline");
            }
            final Set<String> existingBytecodeMembers = collectExistingBytecodeMembers(
                before.name(), oldOwnership.getOrDefault(changed, Set.of()), compilerPrevious, publishedPrevious);

            final EditKind editKind = classifyEdit(
                before, after, text(committed.get(changed)), text(snapshot.get(changed)),
                isDomainPath(changed), knownDomains, applicationNames, existingBytecodeMembers);
            if (editKind == null) {
                return blocked("gorm-profile-unsupported-edit");
            }

            final Map<String, Set<Path>> owners = new HashMap<>();
            oldOwnership.forEach((path, names) -> names.forEach(name ->
                owners.computeIfAbsent(name, ignored -> new LinkedHashSet<>()).add(path)));
            newOwnership.forEach((path, names) -> names.forEach(name ->
                owners.computeIfAbsent(name, ignored -> new LinkedHashSet<>()).add(path)));

            final Set<Path> primaryOwners = owners.getOrDefault(before.name(), Set.of());
            if (primaryOwners.size() != 1 || !changed.equals(primaryOwners.iterator().next())) {
                return blocked("gorm-profile-ambiguous:" + before.name());
            }

            for (final String subclass : inputs.index().subclassesOf(before.name())) {
                final Set<Path> subOwners = owners.getOrDefault(subclass, Set.of());
                if (subOwners.size() != 1 || !changed.equals(subOwners.iterator().next())) {
                    return blocked("gorm-profile-external-subclass:" + subclass);
                }
            }

            final Function<Set<String>, Set<Path>> staticImports = importsForSnapshot.apply(Map.copyOf(snapshot));
            if (staticImports == null) {
                return blocked("gorm-profile-static-import");
            }
            final Set<Path> selected = new LinkedHashSet<>();
            final Set<String> family = new LinkedHashSet<>();
            final ArrayDeque<Path> pending = new ArrayDeque<>();
            pending.add(changed);
            while (!pending.isEmpty()) {
                final Path owner = pending.removeFirst();
                if (!selected.add(owner)) {
                    continue;
                }
                if (!snapshot.containsKey(owner) || !oldOwnership.containsKey(owner)) {
                    return blocked("gorm-profile-owner-unresolved:" + owner);
                }
                final Set<String> names = new LinkedHashSet<>(oldOwnership.get(owner));
                names.addAll(newOwnership.getOrDefault(owner, Set.of()));
                family.addAll(names);
                final Set<String> related = new LinkedHashSet<>();
                for (final String name : names) {
                    if (owners.getOrDefault(name, Set.of()).size() != 1) {
                        return blocked("gorm-profile-ambiguous:" + name);
                    }
                    related.addAll(inputs.index().compileDependentsOf(name, owners));
                    related.addAll(inputs.index().subclassesOf(name));
                }
                for (final String name : related) {
                    final Set<Path> found = owners.getOrDefault(name, Set.of());
                    if (found.size() != 1) {
                        return blocked("gorm-profile-referencer-unresolved:" + name);
                    }
                    pending.add(found.iterator().next());
                }
                final Set<Path> importedDependents = staticImports.apply(Set.copyOf(names));
                if (importedDependents == null) {
                    return blocked("gorm-profile-static-import");
                }
                for (final Path importedDependent : importedDependents) {
                    pending.add(normalizePath(importedDependent));
                }
                // Source references cover erased AST inputs, bidirectional mapping endpoints, and @Service targets.
                final GormSourceModel.Facts ownerOld = oldFacts.get(owner);
                final GormSourceModel.Facts ownerNew = newFacts.get(owner);
                final String ownerFqn = ownerNew.name();
                final String simple = simpleName(ownerFqn);
                for (final Path source : universe) {
                    if (selected.contains(source)) {
                        continue;
                    }
                    final GormSourceModel.Facts sourceOld = oldFacts.get(source);
                    final GormSourceModel.Facts sourceNew = newFacts.get(source);
                    if (containsIdentifier(references.get(source), simple)
                        || endpointMatches(ownerOld, sourceNew)
                        || endpointMatches(ownerNew, sourceOld)
                        || endpointMatches(sourceOld, ownerNew)
                        || endpointMatches(sourceNew, ownerOld)
                        || ownerFqn.equals(sourceOld.serviceTarget())
                        || ownerFqn.equals(sourceNew.serviceTarget())) {
                        pending.add(source);
                    }
                }
            }
            return new Selection(
                changed,
                editKind,
                List.copyOf(selected),
                Map.copyOf(snapshot),
                Set.copyOf(family),
                certificate.fingerprint(),
                null,
                editKind == EditKind.GORM_SERVICE_FINDER_ADD && statelessService(before) && statelessService(after)
            );
        } catch (final IOException | ReflectiveOperationException | RuntimeException failure) {
            return blocked("gorm-profile-unproven:" + failure.getMessage());
        }
    }

    static boolean statelessService(final GormSourceModel.Facts facts) {
        return facts.flat() && !facts.interfaceType() && facts.serviceTarget() != null
            && facts.classAnnotations().size() == 1 && facts.fields().isEmpty()
            && facts.constructors().isEmpty() && facts.objectInitializerCount() == 0
            && facts.methods().stream().noneMatch(method -> method.name().startsWith("<")
                || method.name().equals("afterPropertiesSet") || method.name().equals("destroy")
                || !method.abstractMethod() && !method.annotations().isEmpty());
    }

    static EditKind classifyEdit(
        final GormSourceModel.Facts before,
        final GormSourceModel.Facts after,
        final String oldText,
        final String newText,
        final boolean domain,
        final Set<String> knownDomains,
        final Set<String> applicationNames,
        final Set<String> existingBytecodeMembers
    ) {
        if (before == null || after == null || Objects.equals(oldText, newText)
            || !before.name().equals(after.name())
            || !before.flat() || !after.flat()
            || before.modifiers() != after.modifiers()
            || before.interfaceType() != after.interfaceType()
            || !before.classAnnotations().equals(after.classAnnotations())
            || !before.constructors().equals(after.constructors())
            || before.objectInitializerCount() != 0 || after.objectInitializerCount() != 0) {
            return null;
        }
        return domain
            ? classifyDomainEdit(before, after, oldText, applicationNames, existingBytecodeMembers)
            : classifyServiceEdit(before, after, oldText, knownDomains, applicationNames, existingBytecodeMembers);
    }

    private static EditKind classifyDomainEdit(
        final GormSourceModel.Facts before,
        final GormSourceModel.Facts after,
        final String oldText,
        final Set<String> applicationNames,
        final Set<String> existingBytecodeMembers
    ) {
        if (before.interfaceType()
            || !before.methods().equals(after.methods())
            || before.staticImportCount() != 0 || after.staticImportCount() != 0
            || before.staticStarImportCount() != 0 || after.staticStarImportCount() != 0
            || !validImportDiff(before, after, oldText, applicationNames, false)
            || !before.hasOne().equals(after.hasOne())
            || !before.belongsTo().equals(after.belongsTo())) {
            return null;
        }
        for (final String unsupported : UNSUPPORTED_CHANGED_DOMAIN_FIELDS) {
            if (before.fields().containsKey(unsupported) || after.fields().containsKey(unsupported)) {
                return null;
            }
        }
        // Constraints checks: cannot remove existing constraints; any present constraints must be pure declarative.
        if (before.constraints().present() && !after.constraints().present()) {
            return null;
        }
        if (before.constraints().present() && !before.constraints().valid()) {
            return null;
        }
        if (after.constraints().present() && !after.constraints().valid()) {
            return null;
        }
        final boolean constraintsChanged = before.constraints().present() != after.constraints().present()
            || !Objects.equals(before.constraints().sourceSignature(), after.constraints().sourceSignature());

        // hasMany checks: cannot remove existing hasMany or remove/retarget any entry; additions must be basic types.
        if (before.fields().containsKey("hasMany") && !after.fields().containsKey("hasMany")) {
            return null;
        }
        final Map<String, String> addedCollections = new LinkedHashMap<>();
        if (after.fields().containsKey("hasMany")) {
            final GormSourceModel.FieldFact hasManyField = after.fields().get("hasMany");
            if (!isValidHasManyField(hasManyField)) {
                return null;
            }
            for (final Map.Entry<String, String> prevEntry : before.hasMany().entrySet()) {
                if (!Objects.equals(prevEntry.getValue(), after.hasMany().get(prevEntry.getKey()))) {
                    return null;
                }
            }
            for (final Map.Entry<String, String> nextEntry : after.hasMany().entrySet()) {
                if (!before.hasMany().containsKey(nextEntry.getKey())) {
                    final String key = nextEntry.getKey();
                    final String elementType = nextEntry.getValue();
                    if (!GormSourceModel.CERTIFIED_COLLECTION_ELEMENT_TYPES.contains(elementType)
                        || !isSafeMemberName(key)
                        || before.fields().containsKey(key)
                        || !noBytecodeCollision(key, true, existingBytecodeMembers)) {
                        return null;
                    }
                    addedCollections.put(key, elementType);
                }
            }
            if (addedCollections.isEmpty()
                && !Objects.equals(before.fields().get("hasMany"), after.fields().get("hasMany"))) {
                return null;
            }
        }

        // Non-special fields: all prior fields must be unchanged; additions must be safe scalar properties.
        for (final Map.Entry<String, GormSourceModel.FieldFact> prevField : before.fields().entrySet()) {
            if (DOMAIN_SPECIAL_FIELDS.contains(prevField.getKey())) {
                continue;
            }
            if (!prevField.getValue().equals(after.fields().get(prevField.getKey()))) {
                return null;
            }
        }
        final Set<String> addedScalarNames = new LinkedHashSet<>();
        for (final Map.Entry<String, GormSourceModel.FieldFact> nextField : after.fields().entrySet()) {
            final String name = nextField.getKey();
            if (DOMAIN_SPECIAL_FIELDS.contains(name) || before.fields().containsKey(name)) {
                continue;
            }
            final GormSourceModel.FieldFact field = nextField.getValue();
            if (!isSafeAddedScalarProperty(field, addedCollections.keySet(), existingBytecodeMembers)) {
                return null;
            }
            addedScalarNames.add(name);
        }

        // Every constrained property in after must be a declared instance property of this domain.
        for (final String constrainedProp : after.constraints().constrainedProperties()) {
            final GormSourceModel.FieldFact prop = after.fields().get(constrainedProp);
            final boolean declaredScalar = prop != null
                && !DOMAIN_SPECIAL_FIELDS.contains(constrainedProp)
                && prop.property()
                && !Modifier.isStatic(prop.fieldModifiers());
            final boolean declaredAssociation = after.hasMany().containsKey(constrainedProp)
                || after.hasOne().containsKey(constrainedProp)
                || after.belongsTo().containsKey(constrainedProp);
            if (!declaredScalar && !declaredAssociation) {
                return null;
            }
        }

        final boolean basicCollectionAdded = !addedCollections.isEmpty();
        final boolean scalarAdded = !addedScalarNames.isEmpty();
        if (basicCollectionAdded) {
            return EditKind.DOMAIN_BASIC_COLLECTION_ADD;
        }
        if (scalarAdded) {
            return EditKind.DOMAIN_SCALAR_PROPERTY_ADD;
        }
        if (constraintsChanged) {
            return EditKind.DOMAIN_CONSTRAINT_EDIT;
        }
        return null;
    }

    private static EditKind classifyServiceEdit(
        final GormSourceModel.Facts before,
        final GormSourceModel.Facts after,
        final String oldText,
        final Set<String> knownDomains,
        final Set<String> applicationNames,
        final Set<String> existingBytecodeMembers
    ) {
        final String targetDomain = before.serviceTarget();
        if (targetDomain == null
            || !targetDomain.equals(after.serviceTarget())
            || !knownDomains.contains(targetDomain)
            || !(before.interfaceType() || Modifier.isAbstract(before.modifiers()))
            || !before.fields().equals(after.fields())
            || before.staticImportCount() != after.staticImportCount()
            || before.staticStarImportCount() != after.staticStarImportCount()
            || !validImportDiff(before, after, oldText, applicationNames, true)) {
            return null;
        }

        // Every previous method must remain intact with identical signature, annotations, and body.
        final List<GormSourceModel.MethodFact> remainingAfter = new ArrayList<>(after.methods());
        final Set<String> existingMethodNames = new HashSet<>(existingBytecodeMembers);
        for (final GormSourceModel.MethodFact prevMethod : before.methods()) {
            existingMethodNames.add(prevMethod.name());
            if (!remainingAfter.remove(prevMethod)) {
                return null;
            }
        }
        if (remainingAfter.isEmpty()) {
            return null;
        }

        final Set<String> addedMethodNames = new HashSet<>();
        for (final GormSourceModel.MethodFact added : remainingAfter) {
            if (!isSafeGeneratedFinder(added, targetDomain, existingMethodNames, addedMethodNames)) {
                return null;
            }
        }
        return EditKind.GORM_SERVICE_FINDER_ADD;
    }

    private static boolean isSafeAddedScalarProperty(
        final GormSourceModel.FieldFact field,
        final Set<String> addedCollections,
        final Set<String> existingBytecodeMembers
    ) {
        if (!field.property()
            || Modifier.isStatic(field.fieldModifiers())
            || Modifier.isFinal(field.fieldModifiers())
            || Modifier.isTransient(field.fieldModifiers())
            || Modifier.isVolatile(field.fieldModifiers())
            || !Modifier.isPublic(field.propertyModifiers())
            || Modifier.isStatic(field.propertyModifiers())
            || Modifier.isFinal(field.propertyModifiers())
            || field.hasCustomAccessor()
            || !field.annotations().isEmpty()
            || !field.literalInitializer()) {
            return false;
        }
        final GormSourceModel.TypeRef type = field.type();
        if (type.dynamic() || type.array() || !type.typeArguments().isEmpty()
            || type.resolvedName() == null
            || !GormSourceModel.CERTIFIED_SCALAR_TYPES.contains(type.resolvedName())) {
            return false;
        }
        return isSafeMemberName(field.name())
            && !addedCollections.contains(field.name())
            && noBytecodeCollision(field.name(), false, existingBytecodeMembers);
    }

    private static boolean isValidHasManyField(final GormSourceModel.FieldFact field) {
        if (field == null
            || !field.property()
            || !Modifier.isStatic(field.fieldModifiers())
            || Modifier.isFinal(field.fieldModifiers())
            || !Modifier.isStatic(field.propertyModifiers())
            || field.hasCustomAccessor()
            || !field.annotations().isEmpty()) {
            return false;
        }
        return field.type().dynamic() || "java.util.Map".equals(field.type().resolvedName());
    }

    private static boolean isSafeGeneratedFinder(
        final GormSourceModel.MethodFact method,
        final String targetDomain,
        final Set<String> existingMethodNames,
        final Set<String> addedMethodNames
    ) {
        if (!method.abstractMethod()
            || Modifier.isStatic(method.modifiers())
            || Modifier.isPrivate(method.modifiers())
            || method.hasGenerics()
            || !method.exceptions().isEmpty()
            || !isAllowedFinderAnnotations(method.annotations())
            || !GENERATED_FINDER_NAME.matcher(method.name()).matches()
            || existingMethodNames.contains(method.name())
            || !addedMethodNames.add(method.name())
            || !validFinderReturnType(method.name(), method.returnType(), targetDomain)
            || method.parameters().isEmpty()) {
            return false;
        }
        final int paramCount = method.parameters().size();
        for (int i = 0; i < paramCount; i++) {
            final GormSourceModel.ParameterFact param = method.parameters().get(i);
            if (param.hasDefaultValue()
                || !param.annotations().isEmpty()
                || !validFinderParameterType(param.type(), targetDomain, i == paramCount - 1)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAllowedFinderAnnotations(final List<GormSourceModel.AnnotationFact> annotations) {
        if (annotations.isEmpty()) {
            return true;
        }
        return annotations.size() == 1
            && "grails.gorm.transactions.ReadOnly".equals(annotations.get(0).resolvedName())
            && annotations.get(0).members().isEmpty();
    }

    private static boolean validFinderReturnType(
        final String methodName,
        final GormSourceModel.TypeRef returnType,
        final String targetDomain
    ) {
        if (returnType.dynamic() || returnType.array() || returnType.resolvedName() == null) {
            return false;
        }
        if (methodName.startsWith("findBy") || methodName.startsWith("getBy")) {
            return returnType.typeArguments().isEmpty() && targetDomain.equals(returnType.resolvedName());
        }
        if (methodName.startsWith("findAllBy")) {
            return COLLECTION_RETURN_TYPES.contains(returnType.resolvedName())
                && returnType.typeArguments().size() == 1
                && targetDomain.equals(returnType.typeArguments().get(0).resolvedName())
                && returnType.typeArguments().get(0).typeArguments().isEmpty();
        }
        if (methodName.startsWith("countBy")) {
            return returnType.typeArguments().isEmpty() && COUNT_RETURN_TYPES.contains(returnType.resolvedName());
        }
        if (methodName.startsWith("existsBy")) {
            return returnType.typeArguments().isEmpty() && EXISTS_RETURN_TYPES.contains(returnType.resolvedName());
        }
        return false;
    }

    private static boolean validFinderParameterType(
        final GormSourceModel.TypeRef paramType,
        final String targetDomain,
        final boolean isLastParameter
    ) {
        if (paramType.dynamic() || paramType.array() || paramType.resolvedName() == null) {
            return false;
        }
        final String resolved = paramType.resolvedName();
        if (paramType.typeArguments().isEmpty()) {
            if (GormSourceModel.CERTIFIED_SCALAR_TYPES.contains(resolved) || targetDomain.equals(resolved)) {
                return true;
            }
            return isLastParameter && "java.util.Map".equals(resolved);
        }
        if (COLLECTION_RETURN_TYPES.contains(resolved) && paramType.typeArguments().size() == 1) {
            final GormSourceModel.TypeRef arg = paramType.typeArguments().get(0);
            return !arg.dynamic() && !arg.array() && arg.typeArguments().isEmpty()
                && arg.resolvedName() != null
                && GormSourceModel.CERTIFIED_COLLECTION_ELEMENT_TYPES.contains(arg.resolvedName());
        }
        return false;
    }

    private static boolean validImportDiff(
        final GormSourceModel.Facts before,
        final GormSourceModel.Facts after,
        final String oldText,
        final Set<String> applicationNames,
        final boolean allowCollectionTypes
    ) {
        if (!before.starImports().equals(after.starImports())) {
            return false;
        }
        for (final Map.Entry<String, String> prevImport : before.imports().entrySet()) {
            if (!Objects.equals(prevImport.getValue(), after.imports().get(prevImport.getKey()))) {
                return false;
            }
        }
        for (final Map.Entry<String, String> nextImport : after.imports().entrySet()) {
            if (before.imports().containsKey(nextImport.getKey())) {
                continue;
            }
            final String alias = nextImport.getKey();
            final String target = nextImport.getValue();
            final boolean allowedTarget = GormSourceModel.CERTIFIED_SCALAR_TYPES.contains(target)
                || (allowCollectionTypes && SERVICE_EXTRA_IMPORT_TYPES.contains(target));
            if (!allowedTarget || applicationNames.contains(target)) {
                return false;
            }
            // An added import must not shadow any identifier already present in the prior source text.
            final Pattern aliasPattern = Pattern.compile("(?<![\\w$])" + Pattern.quote(alias) + "(?![\\w$])");
            if (aliasPattern.matcher(oldText).find()) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSafeMemberName(final String name) {
        return name != null
            && VALID_PROPERTY_NAME.matcher(name).matches()
            && !RESERVED_DOMAIN_PROPERTIES.contains(name);
    }

    private static boolean noBytecodeCollision(
        final String propertyName,
        final boolean collectionHelpers,
        final Set<String> existingBytecodeMembers
    ) {
        final String cap = Character.toUpperCase(propertyName.charAt(0)) + propertyName.substring(1);
        if (existingBytecodeMembers.contains(propertyName)
            || existingBytecodeMembers.contains("get" + cap)
            || existingBytecodeMembers.contains("set" + cap)
            || existingBytecodeMembers.contains("is" + cap)
            || existingBytecodeMembers.contains("get" + propertyName)
            || existingBytecodeMembers.contains("set" + propertyName)
            || existingBytecodeMembers.contains("is" + propertyName)) {
            return false;
        }
        if (collectionHelpers
            && (existingBytecodeMembers.contains("addTo" + cap)
                || existingBytecodeMembers.contains("removeFrom" + cap)
                || existingBytecodeMembers.contains("addTo" + propertyName)
                || existingBytecodeMembers.contains("removeFrom" + propertyName))) {
            return false;
        }
        return true;
    }

    private static boolean endpointMatches(
        final GormSourceModel.Facts owner,
        final GormSourceModel.Facts other
    ) {
        return owner.associations().contains(other.name())
            || owner.associations().contains(simpleName(other.name()));
    }

    static void validate(
        final Selection selection,
        final Map<Path, Set<String>> emittedOwnership,
        final Map<String, byte[]> emitted,
        final Map<Path, Set<String>> oldOwnership,
        final Map<String, byte[]> compilerPrevious,
        final Map<String, byte[]> publishedPrevious,
        final ClassLoader loader
    ) throws IOException {
        if (selection == null || !selection.certified()) {
            throw new IOException("Uncertified GORM compile scope cannot be validated.");
        }
        final Map<Path, Set<String>> normalizedEmittedOwnership = normalizeOwnership(emittedOwnership);
        final Map<Path, Set<String>> normalizedOldOwnership = normalizeOwnership(oldOwnership);
        final Map<String, byte[]> safeCompilerPrevious = compilerPrevious == null ? Map.of() : compilerPrevious;
        final Map<String, byte[]> safePublishedPrevious = publishedPrevious == null ? Map.of() : publishedPrevious;

        final Set<String> removed = new LinkedHashSet<>();
        final Set<String> owned = new LinkedHashSet<>();
        final Set<String> removedClosureConsts = new LinkedHashSet<>();
        boolean verifiedChangedBaseline = false;

        for (final Path source : selection.sources()) {
            final Path normalizedSource = normalizePath(source);
            final Set<String> next = normalizedEmittedOwnership.get(normalizedSource);
            if (next == null || next.isEmpty()) {
                throw new IOException("Missing complete GORM output family: " + normalizedSource);
            }
            owned.addAll(next);
            removed.addAll(normalizedOldOwnership.getOrDefault(normalizedSource, Set.of()));
            final boolean isChangedSource = normalizedSource.equals(normalizePath(selection.changed()));

            for (final String name : next) {
                final byte[] current = emitted.get(name);
                if (current == null) {
                    throw new IOException("Missing emitted GORM class bytes: " + name);
                }
                final boolean generatedClosure = isGeneratedClosure(current);
                final Map<String, Integer> currentFields = fieldAccess(current);

                final byte[] previousCompiler = safeCompilerPrevious.get(name);
                if (previousCompiler != null) {
                    if (isChangedSource && !generatedClosure) {
                        verifiedChangedBaseline = true;
                        if (!sameHierarchy(previousCompiler, current)) {
                            throw new IOException("GORM family hierarchy changed: " + name);
                        }
                    }
                    verifyPreservedFields(name, previousCompiler, currentFields, generatedClosure,
                        false, removedClosureConsts);
                }

                final byte[] previousPublished = safePublishedPrevious.get(name);
                if (previousPublished != null) {
                    verifyPreservedFields(name, previousPublished, currentFields, generatedClosure,
                        true, removedClosureConsts);
                }
            }
        }
        if (!verifiedChangedBaseline) {
            throw new IOException("Missing same-compiler baseline for GORM edit: " + selection.changed());
        }
        if (!owned.equals(emitted.keySet())) {
            throw new IOException("Unowned GORM compiler output.");
        }
        removed.removeAll(owned);

        for (final Map.Entry<String, byte[]> entry : emitted.entrySet()) {
            if (!removed.isEmpty()
                && classReferences(entry.getValue(), removed).stream().anyMatch(removed::contains)) {
                throw new IOException("GORM candidate retains a removed-family reference: " + entry.getKey());
            }
            if (!removedClosureConsts.isEmpty()
                && referencesAnyField(entry.getValue(), removedClosureConsts)) {
                throw new IOException("GORM candidate retains a removed closure constant reference: " + entry.getKey());
            }
        }
        for (final String name : removed) {
            final Set<String> locations = new LinkedHashSet<>();
            final Enumeration<URL> resources = loader.getResources(name.replace('.', '/') + ".class");
            while (resources.hasMoreElements()) {
                locations.add(resources.nextElement().toExternalForm());
            }
            if (locations.size() > 1) {
                throw new IOException("Duplicate obsolete GORM output: " + name);
            }
        }
    }

    private static void verifyPreservedFields(
        final String className,
        final byte[] previousBytes,
        final Map<String, Integer> currentFields,
        final boolean generatedClosure,
        final boolean allowCompilerModeFields,
        final Set<String> removedClosureConsts
    ) throws IOException {
        for (final Map.Entry<String, Integer> field : fieldAccess(previousBytes).entrySet()) {
            final String fieldKey = field.getKey();
            final Integer prevAccess = field.getValue();
            final Integer nextAccess = currentFields.get(fieldKey);
            if (prevAccess.equals(nextAccess)) {
                continue;
            }
            // No waiver for domain API fields (e.g., instanceConvertersApi or instanceControllersDomainBindingApi).
            if (allowCompilerModeFields && nextAccess == null
                && isGroovyCompilerModeField(fieldKey, prevAccess)) {
                continue;
            }
            if (generatedClosure && nextAccess == null
                && isGroovyClosureConstField(fieldKey, prevAccess)) {
                removedClosureConsts.add(className.replace('.', '/') + ":" + fieldKey);
                continue;
            }
            throw new IOException("GORM family field removed or access changed: " + className + ":" + fieldKey
                + " (" + prevAccess + " -> " + nextAccess + ")");
        }
    }

    private static boolean isGroovyCompilerModeField(final String fieldKey, final int access) {
        if (access != PRIVATE_STATIC_SYNTHETIC) {
            return false;
        }
        final int colon = fieldKey.indexOf(':');
        if (colon <= 0) {
            return false;
        }
        final String fieldName = fieldKey.substring(0, colon);
        final String descriptor = fieldKey.substring(colon + 1);
        return ("Lorg/codehaus/groovy/reflection/ClassInfo;".equals(descriptor)
                && GROOVY_CLASS_INFO_FIELD.matcher(fieldName).matches())
            || ("Ljava/lang/ref/SoftReference;".equals(descriptor) && "$callSiteArray".equals(fieldName));
    }

    private static boolean isGroovyClosureConstField(final String fieldKey, final int access) {
        if (access != PRIVATE_STATIC_SYNTHETIC) {
            return false;
        }
        final int colon = fieldKey.indexOf(':');
        if (colon <= 0) {
            return false;
        }
        final String fieldName = fieldKey.substring(0, colon);
        return CLOSURE_CONST_FIELD.matcher(fieldName).matches();
    }

    private static boolean isGeneratedClosure(final byte[] bytes) {
        final ClassReader reader = new ClassReader(bytes);
        for (final String iface : reader.getInterfaces()) {
            if ("org/codehaus/groovy/runtime/GeneratedClosure".equals(iface)) {
                return true;
            }
        }
        return false;
    }

    private static boolean sameHierarchy(final byte[] previous, final byte[] current) {
        final ClassReader prev = new ClassReader(previous);
        final ClassReader next = new ClassReader(current);
        return Objects.equals(prev.getSuperName(), next.getSuperName())
            && Set.copyOf(Arrays.asList(prev.getInterfaces()))
                .equals(Set.copyOf(Arrays.asList(next.getInterfaces())));
    }

    private static Set<String> collectExistingBytecodeMembers(
        final String primaryName,
        final Set<String> ownedNames,
        final Map<String, byte[]> compilerPrevious,
        final Map<String, byte[]> publishedPrevious
    ) {
        final Set<String> members = new HashSet<>();
        final Set<String> inspect = new LinkedHashSet<>();
        inspect.add(primaryName);
        inspect.addAll(ownedNames);
        for (final String name : inspect) {
            final byte[] compilerBytes = compilerPrevious.get(name);
            if (compilerBytes != null && !isGeneratedClosure(compilerBytes)) {
                addBytecodeMembers(compilerBytes, members);
            }
            final byte[] publishedBytes = publishedPrevious.get(name);
            if (publishedBytes != null && !isGeneratedClosure(publishedBytes)) {
                addBytecodeMembers(publishedBytes, members);
            }
        }
        return members;
    }

    private static void addBytecodeMembers(final byte[] bytes, final Set<String> members) {
        final ClassReader reader = new ClassReader(bytes);
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public FieldVisitor visitField(
                final int access, final String name, final String descriptor,
                final String signature, final Object value
            ) {
                members.add(name);
                return null;
            }

            @Override
            public MethodVisitor visitMethod(
                final int access, final String name, final String descriptor,
                final String signature, final String[] exceptions
            ) {
                members.add(name);
                final String prefix = name.startsWith("is") ? "is"
                    : name.startsWith("get") ? "get"
                    : name.startsWith("set") ? "set" : null;
                if (prefix != null && name.length() > prefix.length()) {
                    members.add(Introspector.decapitalize(name.substring(prefix.length())));
                }
                return null;
            }

            @Override
            public void visitInnerClass(
                final String name, final String outerName, final String innerName, final int access
            ) {
                if (reader.getClassName().equals(outerName) && innerName != null) {
                    members.add(innerName);
                }
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }

    private static Map<String, Integer> fieldAccess(final byte[] bytes) {
        final Map<String, Integer> fields = new HashMap<>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public FieldVisitor visitField(
                final int access, final String name, final String descriptor,
                final String signature, final Object value
            ) {
                fields.put(name + ':' + descriptor, access);
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return fields;
    }

    private static boolean referencesAnyField(final byte[] bytes, final Set<String> removedFields) {
        final boolean[] found = {false};
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                final int access, final String name, final String descriptor,
                final String signature, final String[] exceptions
            ) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitFieldInsn(
                        final int opcode, final String owner, final String fieldName, final String fieldDescriptor
                    ) {
                        found[0] |= removedFields.contains(owner + ":" + fieldName + ":" + fieldDescriptor);
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return found[0];
    }

    private static Set<String> classReferences(final byte[] bytes, final Set<String> knownNames) {
        final ClassReader reader = new ClassReader(bytes);
        final Set<String> names = new HashSet<>();
        final char[] buffer = new char[reader.getMaxStringLength()];
        for (int item = 1; item < reader.getItemCount(); item++) {
            final int offset = reader.getItem(item);
            if (offset == 0) {
                continue;
            }
            final int tag = bytes[offset - 1] & 0xff;
            if (tag == 7) {
                addType(names, ((Type) reader.readConst(item, buffer)).getInternalName());
            } else if (tag == 1) {
                final String utf;
                try {
                    utf = new DataInputStream(new ByteArrayInputStream(
                        bytes, offset, bytes.length - offset)).readUTF();
                } catch (final IOException invalidUtf) {
                    throw new IllegalArgumentException("Invalid class constant pool", invalidUtf);
                }
                if (utf != null) {
                    final Matcher matches = DESCRIPTOR_CLASS.matcher(utf);
                    while (matches.find()) {
                        addType(names, matches.group(1));
                    }
                    addNamedReferences(names, utf, knownNames);
                }
            }
        }
        return names;
    }

    private static void addNamedReferences(
        final Set<String> names, final String text, final Set<String> knownNames
    ) {
        addKnownName(names, text, knownNames);
        int start = -1;
        for (int index = 0; index <= text.length(); index++) {
            final boolean nameChar = index < text.length() && isQualifiedNameCharacter(text.charAt(index));
            if (nameChar) {
                if (start < 0) {
                    start = index;
                }
            } else if (start >= 0) {
                final String token = text.substring(start, index);
                if (token.indexOf('.') >= 0 || token.indexOf('/') >= 0) {
                    addKnownName(names, token, knownNames);
                }
                start = -1;
            }
        }
    }

    private static void addKnownName(final Set<String> names, final String token, final Set<String> knownNames) {
        final String binary = token.replace('/', '.');
        if (knownNames.contains(binary) || knownNames.contains(token)) {
            names.add(binary);
        }
    }

    private static boolean isQualifiedNameCharacter(final char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '.' || c == '/';
    }

    private static void addType(final Set<String> names, final String internal) {
        if (internal == null) {
            return;
        }
        if (internal.startsWith("[")) {
            final Matcher matches = DESCRIPTOR_CLASS.matcher(internal);
            while (matches.find()) {
                addType(names, matches.group(1));
            }
        } else {
            names.add(internal.replace('/', '.'));
        }
    }

    static String sourceReferences(final Path source, final byte[] bytes) {
        final String content = text(bytes);
        if (!source.toString().endsWith(".java")) {
            return content;
        }
        final StringBuilder references = new StringBuilder(content.length());
        char quote = 0;
        boolean line = false;
        boolean block = false;
        for (int i = 0; i < content.length(); i++) {
            final char c = content.charAt(i);
            final char next = i + 1 < content.length() ? content.charAt(i + 1) : 0;
            if (quote != 0) {
                if (c == '\\') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (line) {
                if (c == '\n') {
                    line = false;
                }
            } else if (block) {
                if (c == '*' && next == '/') {
                    block = false;
                    i++;
                }
            } else if (c == '/' && next == '/') {
                line = true;
                i++;
            } else if (c == '/' && next == '*') {
                block = true;
                i++;
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else {
                references.append(c);
                continue;
            }
            references.append(' ');
        }
        return references.toString();
    }

    private static Path normalizePath(final Path path) {
        return path.toAbsolutePath().normalize();
    }

    private static Map<Path, byte[]> normalizeByteMap(final Map<Path, byte[]> input) {
        final Map<Path, byte[]> normalized = new LinkedHashMap<>();
        if (input != null) {
            input.forEach((path, bytes) -> normalized.put(normalizePath(path), bytes));
        }
        return normalized;
    }

    private static Map<Path, Set<String>> normalizeOwnership(final Map<Path, Set<String>> input) {
        final Map<Path, Set<String>> normalized = new LinkedHashMap<>();
        if (input != null) {
            input.forEach((path, names) -> normalized.put(normalizePath(path), Set.copyOf(names)));
        }
        return normalized;
    }

    /** Exact equivalent of {@code (?<![\\w$])<identifier>(?![\\w$])} without regex lookbehind overhead. */
    static boolean containsIdentifier(final String text, final String identifier) {
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(identifier, "identifier");
        if (identifier.isEmpty()) {
            return false;
        }
        final int len = identifier.length();
        final int textLen = text.length();
        int from = 0;
        while (true) {
            final int index = text.indexOf(identifier, from);
            if (index < 0) {
                return false;
            }
            final boolean leftOk = index == 0 || !isWordOrDollar(text.charAt(index - 1));
            final int end = index + len;
            final boolean rightOk = end == textLen || !isWordOrDollar(text.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            from = index + 1;
        }
    }

    private static boolean isWordOrDollar(final char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
            || (c >= '0' && c <= '9') || c == '_' || c == '$';
    }

    private static String simpleName(final String binaryName) {
        final int dot = binaryName.lastIndexOf('.');
        return dot >= 0 ? binaryName.substring(dot + 1) : binaryName;
    }

    private static String text(final byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private static Selection blocked(final String reason) {
        return new Selection(null, null, List.of(), Map.of(), Set.of(), Set.of(), reason);
    }
}
