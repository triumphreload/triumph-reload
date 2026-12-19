package com.triumphinteractive.reload.engine;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Conversion-phase Groovy AST reader for GORM structural scope decisions. Executes only Groovy's
 * parser and CST-to-AST conversion; no application or annotation AST transformations run here.
 */
final class GormSourceModel {
    private GormSourceModel() {
    }

    private static final Pattern ANNOTATION_TOKEN = Pattern.compile("(?<![\\w$.])@([\\w.]+)");
    private static final Pattern VALID_IDENTIFIER = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");

    private static final Set<String> PRIMITIVES = Set.of(
        "boolean", "byte", "short", "int", "long", "float", "double", "char", "void"
    );

    static final Set<String> CERTIFIED_SCALAR_TYPES = Set.of(
        "boolean", "byte", "short", "int", "long", "float", "double", "char",
        "java.lang.String",
        "java.lang.Boolean", "java.lang.Byte", "java.lang.Short", "java.lang.Integer",
        "java.lang.Long", "java.lang.Float", "java.lang.Double", "java.lang.Character",
        "java.math.BigDecimal", "java.math.BigInteger",
        "java.util.Date", "java.util.UUID",
        "java.time.LocalDate", "java.time.LocalDateTime", "java.time.LocalTime",
        "java.time.Instant", "java.time.OffsetDateTime", "java.time.ZonedDateTime",
        "java.time.Duration", "java.time.Period",
        "java.sql.Date", "java.sql.Timestamp", "java.sql.Time"
    );

    static final Set<String> CERTIFIED_COLLECTION_ELEMENT_TYPES = Set.of(
        "java.lang.String",
        "java.lang.Boolean", "java.lang.Byte", "java.lang.Short", "java.lang.Integer",
        "java.lang.Long", "java.lang.Float", "java.lang.Double", "java.lang.Character",
        "java.math.BigDecimal", "java.math.BigInteger",
        "java.util.Date", "java.util.UUID",
        "java.time.LocalDate", "java.time.LocalDateTime", "java.time.LocalTime",
        "java.time.Instant", "java.time.OffsetDateTime", "java.time.ZonedDateTime",
        "java.sql.Date", "java.sql.Timestamp", "java.sql.Time"
    );

    private static final Map<String, String> GROOVY_DEFAULT_IMPORTS = Map.ofEntries(
        Map.entry("String", "java.lang.String"),
        Map.entry("Boolean", "java.lang.Boolean"),
        Map.entry("Byte", "java.lang.Byte"),
        Map.entry("Short", "java.lang.Short"),
        Map.entry("Integer", "java.lang.Integer"),
        Map.entry("Long", "java.lang.Long"),
        Map.entry("Float", "java.lang.Float"),
        Map.entry("Double", "java.lang.Double"),
        Map.entry("Character", "java.lang.Character"),
        Map.entry("Number", "java.lang.Number"),
        Map.entry("Object", "java.lang.Object"),
        Map.entry("CharSequence", "java.lang.CharSequence"),
        Map.entry("Comparable", "java.lang.Comparable"),
        Map.entry("Iterable", "java.lang.Iterable"),
        Map.entry("Override", "java.lang.Override"),
        Map.entry("Deprecated", "java.lang.Deprecated"),
        Map.entry("SuppressWarnings", "java.lang.SuppressWarnings"),
        Map.entry("FunctionalInterface", "java.lang.FunctionalInterface"),
        Map.entry("BigDecimal", "java.math.BigDecimal"),
        Map.entry("BigInteger", "java.math.BigInteger"),
        Map.entry("Date", "java.util.Date"),
        Map.entry("UUID", "java.util.UUID"),
        Map.entry("List", "java.util.List"),
        Map.entry("Set", "java.util.Set"),
        Map.entry("Collection", "java.util.Collection"),
        Map.entry("Map", "java.util.Map"),
        Map.entry("Optional", "java.util.Optional"),
        Map.entry("Serializable", "java.io.Serializable"),
        Map.entry("Closure", "groovy.lang.Closure")
    );

    private static final Set<String> ALLOWED_ANNOTATIONS = Set.of(
        "java.lang.Override",
        "java.lang.Deprecated",
        "java.lang.SuppressWarnings",
        "java.lang.FunctionalInterface",
        "grails.gorm.services.Service",
        "grails.gorm.transactions.Transactional",
        "grails.gorm.transactions.ReadOnly",
        "grails.gorm.transactions.NotTransactional",
        "groovy.transform.CompileStatic",
        "grails.compiler.GrailsCompileStatic"
    );

    private static final Set<String> JAVA_LANG_ALLOWED_ANNOTATIONS = Set.of(
        "Override", "Deprecated", "SuppressWarnings", "FunctionalInterface"
    );

    private static final Set<String> ALLOWED_CONSTRAINT_KEYS = Set.of(
        "nullable", "blank", "email", "url", "creditCard", "unique",
        "display", "editable", "bindable", "password",
        "min", "max", "minSize", "maxSize", "size", "range", "scale",
        "matches", "notEqual", "equal", "inList", "format", "widget"
    );

    private static final Set<String> UNSUPPORTED_DOMAIN_MAPPING_FIELDS = Set.of(
        "mapping", "mappedBy", "embedded"
    );

    private static final Set<String> FRAMEWORK_SCAFFOLDING_FIELDS = Set.of(
        "instanceConvertersApi", "instanceControllersDomainBindingApi"
    );

    record TypeRef(
        String rawName,
        String resolvedName,
        boolean dynamic,
        boolean array,
        List<TypeRef> typeArguments
    ) {
    }

    record AnnotationFact(
        String rawName,
        String resolvedName,
        Map<String, String> members
    ) {
    }

    record FieldFact(
        String name,
        boolean property,
        int fieldModifiers,
        int propertyModifiers,
        TypeRef type,
        boolean hasCustomAccessor,
        String initializerSignature,
        boolean literalInitializer,
        List<AnnotationFact> annotations
    ) {
    }

    record ParameterFact(
        String name,
        TypeRef type,
        boolean hasDefaultValue,
        List<AnnotationFact> annotations
    ) {
    }

    record MethodFact(
        String name,
        int modifiers,
        boolean abstractMethod,
        TypeRef returnType,
        List<ParameterFact> parameters,
        List<String> exceptions,
        boolean hasGenerics,
        List<AnnotationFact> annotations,
        String bodySignature
    ) {
    }

    record ConstraintsFact(
        boolean present,
        boolean valid,
        String sourceSignature,
        Set<String> constrainedProperties
    ) {
        static final ConstraintsFact ABSENT = new ConstraintsFact(false, true, null, Set.of());
    }

    record Facts(
        String name,
        String packageName,
        int modifiers,
        boolean interfaceType,
        boolean flat,
        Map<String, String> imports,
        List<String> starImports,
        int staticImportCount,
        int staticStarImportCount,
        List<AnnotationFact> classAnnotations,
        String serviceTarget,
        Map<String, FieldFact> fields,
        Map<String, String> hasMany,
        Map<String, String> hasOne,
        Map<String, String> belongsTo,
        Set<String> associations,
        ConstraintsFact constraints,
        List<MethodFact> constructors,
        int objectInitializerCount,
        List<MethodFact> methods
    ) {
        static Facts unchangedJava(final String binaryName) {
            final int dot = binaryName.lastIndexOf('.');
            final String pkg = dot >= 0 ? binaryName.substring(0, dot) : "";
            return new Facts(
                binaryName, pkg, Modifier.PUBLIC, false, false,
                Map.of(), List.of(), 0, 0,
                List.of(), null,
                Map.of(), Map.of(), Map.of(), Map.of(), Set.of(),
                ConstraintsFact.ABSENT, List.of(), 0, List.of()
            );
        }
    }

    // Shared only within a single analysis. Class resources can change even on the same loader.
    static final class Environment {
        private final ClassLoader loader;
        private Class<?> sourceUnit;
        private final Set<String> names;
        private final Map<String, Boolean> locals = new HashMap<>();

        Environment(final ClassLoader loader, final Set<String> names) {
            this.loader = loader;
            this.names = names;
        }

        Class<?> sourceUnit() throws ClassNotFoundException {
            if (sourceUnit == null) {
                sourceUnit = Class.forName("org.codehaus.groovy.control.SourceUnit", false, loader);
            }
            return sourceUnit;
        }

        boolean local(final String name) {
            return locals.computeIfAbsent(name, key -> names.contains(key)
                || loader != null && loader.getResource(key.replace('.', '/') + ".class") != null);
        }

        boolean annotation(final String name) throws ClassNotFoundException {
            return !names.contains(name) && Class.forName(name, false, loader).isAnnotation();
        }
    }

    // A model depends on both positive and negative lookups. Retain only values, never an AST,
    // a loader, or the application name set. Unrelated generated class names need no new parse.
    record Lookups(Map<String, Boolean> locals, Set<String> annotations) {
        boolean match(final Environment environment) throws ClassNotFoundException {
            for (final var local : locals.entrySet()) {
                if (environment.local(local.getKey()) != local.getValue()) {
                    return false;
                }
            }
            for (final String annotation : annotations) {
                if (!environment.annotation(annotation)) {
                    return false;
                }
            }
            return true;
        }
    }

    static final class Resolution {
        private final Environment environment;
        private final Map<String, Boolean> locals = new HashMap<>();
        private final Set<String> annotations = new HashSet<>();

        Resolution(final Environment environment) {
            this.environment = environment;
        }

        private boolean local(final String name) {
            return locals.computeIfAbsent(name, environment::local);
        }

        private boolean annotation(final String name) throws ClassNotFoundException {
            annotations.add(name);
            return environment.annotation(name);
        }

        Lookups lookups() {
            return new Lookups(Map.copyOf(locals), Set.copyOf(annotations));
        }
    }

    static Facts read(
        final String text,
        final ClassLoader loader,
        final boolean domain,
        final Set<String> applicationNames
    ) throws ReflectiveOperationException {
        return read(text, domain, new Resolution(new Environment(loader, applicationNames)));
    }

    static Facts read(final String text, final boolean domain, final Resolution resolution)
        throws ReflectiveOperationException {
        final String normalizedText = text.replace("\r\n", "\n").replace('\r', '\n');
        final String[] lines = normalizedText.split("\n", -1);
        final Class<?> sourceType = resolution.environment.sourceUnit();
        final Object source = sourceType.getMethod("create", String.class, String.class)
            .invoke(null, "GormScope.groovy", normalizedText);
        call(source, "parse");
        call(source, "completePhase");
        call(source, "nextPhase");
        call(source, "convert");
        final Object module = call(source, "getAST");

        final Map<String, String> imports = new LinkedHashMap<>();
        final List<Object> importNodes = new ArrayList<>();
        for (final Object imported : collection(module, "getImports")) {
            importNodes.add(imported);
            final String alias = (String) call(imported, "getAlias");
            final String importedType = (String) call(call(imported, "getType"), "getName");
            imports.put(alias, importedType);
        }
        final List<String> starImports = new ArrayList<>();
        for (final Object star : collection(module, "getStarImports")) {
            importNodes.add(star);
            final String pkg = (String) call(star, "getPackageName");
            if (pkg != null) {
                starImports.add(pkg);
            }
        }
        final Map<?, ?> staticImports = (Map<?, ?>) call(module, "getStaticImports");
        final Map<?, ?> staticStarImports = (Map<?, ?>) call(module, "getStaticStarImports");
        importNodes.addAll(staticImports.values());
        importNodes.addAll(staticStarImports.values());

        final Collection<?> classes = collection(module, "getClasses");
        if (classes.size() != 1) {
            throw new IllegalArgumentException("multiple-source-owners");
        }
        final Object type = classes.iterator().next();
        if (bool(type, "isScript") || bool(type, "isEnum") || bool(type, "isAnnotationDefinition")) {
            throw new IllegalArgumentException("unsupported-type-kind");
        }
        final String name = (String) call(type, "getName");
        final int lastDot = name.lastIndexOf('.');
        final String packageName = lastDot >= 0 ? name.substring(0, lastDot) : "";
        final String packagePrefix = lastDot >= 0 ? name.substring(0, lastDot + 1) : "";

        if (domain && (!staticImports.isEmpty() || !staticStarImports.isEmpty())) {
            throw new IllegalArgumentException("domain-static-import");
        }

        final Map<String, String> resolvedAnnotations = new HashMap<>();
        final String strippedForAnnotations = stripSafeLiteralsAndComments(normalizedText);
        final Matcher annotationMatcher = ANNOTATION_TOKEN.matcher(strippedForAnnotations);
        while (annotationMatcher.find()) {
            final String annotationName = annotationMatcher.group(1);
            final String resolved = resolveAndVerifyAnnotation(
                annotationName, name, packagePrefix, imports, starImports, staticImports, staticStarImports,
                resolution);
            resolvedAnnotations.put(annotationName, resolved);
            resolvedAnnotations.put(resolved, resolved);
        }

        final Object packageNode = call(module, "getPackage");
        if (packageNode != null) {
            readAnnotations(packageNode, name, packagePrefix, imports, starImports, staticImports,
                staticStarImports, resolution, resolvedAnnotations, lines);
        }
        for (final Object importNode : importNodes) {
            readAnnotations(importNode, name, packagePrefix, imports, starImports, staticImports,
                staticStarImports, resolution, resolvedAnnotations, lines);
        }

        final List<AnnotationFact> classAnnotations = readAnnotations(type, name, packagePrefix, imports,
            starImports, staticImports, staticStarImports, resolution, resolvedAnnotations, lines);

        final int classModifiers = (Integer) call(type, "getModifiers");
        final boolean interfaceType = bool(type, "isInterface");
        final String superclass = (String) call(call(type, "getUnresolvedSuperClass"), "getName");
        final Object[] interfaces = (Object[]) call(type, "getInterfaces");
        final Object[] classGenerics = (Object[]) call(type, "getGenericsTypes");
        final boolean flat = "java.lang.Object".equals(superclass)
            && (interfaces == null || interfaces.length == 0)
            && (classGenerics == null || classGenerics.length == 0);

        final Collection<?> rawFields = collection(type, "getFields");
        final Set<String> fieldNames = new HashSet<>();
        for (final Object field : rawFields) {
            final String fieldName = (String) call(field, "getName");
            if (FRAMEWORK_SCAFFOLDING_FIELDS.contains(fieldName)) {
                throw new IllegalArgumentException("user-declared-framework-scaffolding");
            }
            if (!fieldNames.add(fieldName)) {
                throw new IllegalArgumentException("duplicate-field:" + fieldName);
            }
        }

        final Map<String, Object> propertiesByName = new LinkedHashMap<>();
        for (final Object property : collection(type, "getProperties")) {
            final String propName = (String) call(property, "getName");
            if (propertiesByName.put(propName, property) != null) {
                throw new IllegalArgumentException("duplicate-property:" + propName);
            }
        }

        String serviceTarget = null;
        boolean sawServiceAnnotation = false;
        for (final AnnotationFact annotation : classAnnotations) {
            if ("grails.gorm.services.Service".equals(annotation.resolvedName())) {
                if (sawServiceAnnotation) {
                    throw new IllegalArgumentException("duplicate-service-annotation");
                }
                sawServiceAnnotation = true;
                final Object serviceAnnotationNode = findAnnotationNode(type, resolvedAnnotations,
                    "grails.gorm.services.Service");
                serviceTarget = extractServiceTarget(serviceAnnotationNode, packagePrefix, imports,
                    starImports, fieldNames, resolution);
            }
        }

        final Map<String, FieldFact> fields = new LinkedHashMap<>();
        final Map<String, String> hasMany = new LinkedHashMap<>();
        final Map<String, String> hasOne = new LinkedHashMap<>();
        final Map<String, String> belongsTo = new LinkedHashMap<>();
        final Set<String> associations = new LinkedHashSet<>();
        final Set<String> rawAssociationTargets = new HashSet<>();
        ConstraintsFact constraints = ConstraintsFact.ABSENT;

        for (final Object field : rawFields) {
            final String fieldName = (String) call(field, "getName");
            final Object property = propertiesByName.get(fieldName);
            final List<AnnotationFact> fieldAnnotations = new ArrayList<>(readAnnotations(field, name,
                packagePrefix, imports, starImports, staticImports, staticStarImports,
                resolution, resolvedAnnotations, lines));
            if (property != null) {
                for (final AnnotationFact propAnn : readAnnotations(property, name, packagePrefix, imports,
                    starImports, staticImports, staticStarImports, resolution,
                    resolvedAnnotations, lines)) {
                    if (!fieldAnnotations.contains(propAnn)) {
                        fieldAnnotations.add(propAnn);
                    }
                }
            }
            final int fieldModifiers = (Integer) call(field, "getModifiers");
            final int propertyModifiers = property == null ? 0 : (Integer) call(property, "getModifiers");
            final boolean hasCustomAccessor = property != null
                && (call(property, "getGetterBlock") != null || call(property, "getSetterBlock") != null);
            final boolean dynamicTyped = bool(field, "isDynamicTyped");
            final TypeRef fieldType = readTypeRef(call(field, "getType"), dynamicTyped, packagePrefix,
                imports, starImports, fieldNames, resolution);
            final Object initExpr = call(field, "getInitialExpression");
            final String initSig = extractNodeSignature(lines, initExpr);
            final boolean literalInit = initExpr == null || isPureScalarLiteral(initExpr);

            fields.put(fieldName, new FieldFact(
                fieldName,
                property != null,
                fieldModifiers,
                propertyModifiers,
                fieldType,
                hasCustomAccessor,
                initSig,
                literalInit,
                List.copyOf(fieldAnnotations)
            ));

            if (domain && UNSUPPORTED_DOMAIN_MAPPING_FIELDS.contains(fieldName)) {
                throw new IllegalArgumentException("unsupported-mapping:" + name);
            }
            if (domain && Set.of("hasMany", "hasOne", "belongsTo").contains(fieldName)) {
                final Map<String, String> parsed = parseAssociationDeclaration(
                    fieldName, initExpr, name, packagePrefix, imports, starImports, fieldNames,
                    resolution, rawAssociationTargets);
                if ("hasMany".equals(fieldName)) {
                    hasMany.putAll(parsed);
                } else if ("hasOne".equals(fieldName)) {
                    hasOne.putAll(parsed);
                } else {
                    belongsTo.putAll(parsed);
                }
                associations.addAll(parsed.values());
            }
            if (domain && "constraints".equals(fieldName)) {
                constraints = parseConstraints(property != null, fieldModifiers, propertyModifiers,
                    hasCustomAccessor, fieldAnnotations, fieldType, initExpr, lines);
            }
        }

        if (associations.stream().anyMatch(fieldNames::contains)
            || rawAssociationTargets.stream().anyMatch(fieldNames::contains)
            || (associations.contains("java.lang.String") && fieldNames.contains("String"))) {
            throw new IllegalArgumentException("association-type-shadowed");
        }

        final List<MethodFact> constructors = new ArrayList<>();
        for (final Object ctor : collection(type, "getDeclaredConstructors")) {
            constructors.add(readMethodFact(ctor, false, name, packagePrefix, imports, starImports,
                staticImports, staticStarImports, fieldNames, resolution,
                resolvedAnnotations, lines));
        }

        final int objectInitializerCount = collection(type, "getObjectInitializerStatements").size();

        final List<MethodFact> methods = new ArrayList<>();
        for (final Object method : collection(type, "getMethods")) {
            methods.add(readMethodFact(method, interfaceType, name, packagePrefix, imports, starImports,
                staticImports, staticStarImports, fieldNames, resolution,
                resolvedAnnotations, lines));
        }

        return new Facts(
            name,
            packageName,
            classModifiers,
            interfaceType,
            flat,
            Collections.unmodifiableMap(imports),
            List.copyOf(starImports),
            staticImports.size(),
            staticStarImports.size(),
            List.copyOf(classAnnotations),
            serviceTarget,
            Collections.unmodifiableMap(fields),
            Collections.unmodifiableMap(hasMany),
            Collections.unmodifiableMap(hasOne),
            Collections.unmodifiableMap(belongsTo),
            Set.copyOf(associations),
            constraints,
            List.copyOf(constructors),
            objectInitializerCount,
            List.copyOf(methods)
        );
    }

    private static MethodFact readMethodFact(
        final Object method,
        final boolean enclosingInterface,
        final String ownerName,
        final String packagePrefix,
        final Map<String, String> imports,
        final List<String> starImports,
        final Map<?, ?> staticImports,
        final Map<?, ?> staticStarImports,
        final Set<String> fieldNames,
        final Resolution resolution,
        final Map<String, String> resolvedAnnotations,
        final String[] lines
    ) throws ReflectiveOperationException {
        final String methodName = (String) call(method, "getName");
        final int modifiers = (Integer) call(method, "getModifiers");
        final Object code = call(method, "getCode");
        final boolean abstractMethod = code == null
            && (enclosingInterface || Modifier.isAbstract(modifiers));
        final boolean dynamicReturn = bool(method, "isDynamicReturnType");
        final TypeRef returnType = readTypeRef(call(method, "getReturnType"), dynamicReturn,
            packagePrefix, imports, starImports, fieldNames, resolution);

        final List<ParameterFact> parameters = new ArrayList<>();
        final Object[] rawParams = (Object[]) call(method, "getParameters");
        if (rawParams != null) {
            for (final Object param : rawParams) {
                final String paramName = (String) call(param, "getName");
                final boolean dynamicParam = bool(param, "isDynamicTyped");
                final TypeRef paramType = readTypeRef(call(param, "getType"), dynamicParam,
                    packagePrefix, imports, starImports, fieldNames, resolution);
                final boolean hasDefault = bool(param, "hasInitialExpression");
                final List<AnnotationFact> paramAnnotations = readAnnotations(param, ownerName,
                    packagePrefix, imports, starImports, staticImports, staticStarImports,
                    resolution, resolvedAnnotations, lines);
                parameters.add(new ParameterFact(paramName, paramType, hasDefault, paramAnnotations));
            }
        }

        final List<String> exceptions = new ArrayList<>();
        final Object[] rawExceptions = (Object[]) call(method, "getExceptions");
        if (rawExceptions != null) {
            for (final Object exceptionType : rawExceptions) {
                exceptions.add((String) call(exceptionType, "getName"));
            }
        }

        final Object[] methodGenerics = (Object[]) call(method, "getGenericsTypes");
        final boolean hasGenerics = methodGenerics != null && methodGenerics.length > 0;
        final List<AnnotationFact> methodAnnotations = readAnnotations(method, ownerName, packagePrefix,
            imports, starImports, staticImports, staticStarImports, resolution,
            resolvedAnnotations, lines);
        final String bodySig = extractNodeSignature(lines, code);

        return new MethodFact(
            methodName,
            modifiers,
            abstractMethod,
            returnType,
            List.copyOf(parameters),
            List.copyOf(exceptions),
            hasGenerics,
            methodAnnotations,
            bodySig
        );
    }

    private static Map<String, String> parseAssociationDeclaration(
        final String fieldName,
        final Object expression,
        final String ownerName,
        final String packagePrefix,
        final Map<String, String> imports,
        final List<String> starImports,
        final Set<String> fieldNames,
        final Resolution resolution,
        final Set<String> rawTargets
    ) throws ReflectiveOperationException {
        if (expression == null) {
            throw new IllegalArgumentException("dynamic-association:" + ownerName);
        }
        final String kind = expression.getClass().getSimpleName();
        final Map<String, String> entries = new LinkedHashMap<>();
        if ("MapExpression".equals(kind) || "NamedArgumentListExpression".equals(kind)) {
            final Collection<?> mapEntries = collection(expression, "getMapEntryExpressions");
            if (mapEntries.isEmpty()) {
                throw new IllegalArgumentException("dynamic-association:" + ownerName);
            }
            for (final Object entry : mapEntries) {
                final Object keyExpr = call(entry, "getKeyExpression");
                final Object valueExpr = call(entry, "getValueExpression");
                if (!"ConstantExpression".equals(keyExpr.getClass().getSimpleName())) {
                    throw new IllegalArgumentException("dynamic-association:" + ownerName);
                }
                final Object rawKey = call(keyExpr, "getValue");
                if (!(rawKey instanceof String key) || !VALID_IDENTIFIER.matcher(key).matches()) {
                    throw new IllegalArgumentException("dynamic-association:" + ownerName);
                }
                if (entries.containsKey(key)) {
                    throw new IllegalArgumentException("duplicate-association-key:" + key);
                }
                final String target = resolveAssociationEndpoint(
                    valueExpr, ownerName, packagePrefix, imports, starImports, fieldNames,
                    resolution, rawTargets);
                entries.put(key, target);
            }
            return entries;
        }
        if ("belongsTo".equals(fieldName)) {
            if ("ListExpression".equals(kind)) {
                int index = 0;
                for (final Object element : collection(expression, "getExpressions")) {
                    final String target = resolveAssociationEndpoint(
                        element, ownerName, packagePrefix, imports, starImports, fieldNames,
                        resolution, rawTargets);
                    entries.put("$" + (index++), target);
                }
                if (entries.isEmpty()) {
                    throw new IllegalArgumentException("dynamic-association:" + ownerName);
                }
                return entries;
            }
            final String target = resolveAssociationEndpoint(
                expression, ownerName, packagePrefix, imports, starImports, fieldNames,
                resolution, rawTargets);
            entries.put("$0", target);
            return entries;
        }
        throw new IllegalArgumentException("dynamic-association:" + ownerName);
    }

    private static String resolveAssociationEndpoint(
        final Object valueExpr,
        final String ownerName,
        final String packagePrefix,
        final Map<String, String> imports,
        final List<String> starImports,
        final Set<String> fieldNames,
        final Resolution resolution,
        final Set<String> rawTargets
    ) throws ReflectiveOperationException {
        final String rawEndpoint = extractTypeReference(valueExpr);
        if (rawEndpoint == null || !rawEndpoint.matches("[\\w.]+")) {
            throw new IllegalArgumentException("dynamic-association:" + ownerName);
        }
        rawTargets.add(rawEndpoint);
        final String resolved = resolveTypeName(
            rawEndpoint, packagePrefix, imports, starImports, fieldNames, resolution);
        if (("String".equals(rawEndpoint) || "java.lang.String".equals(rawEndpoint))
            && !"java.lang.String".equals(resolved)) {
            throw new IllegalArgumentException("association-type-shadowed:" + rawEndpoint);
        }
        return resolved != null ? resolved : rawEndpoint;
    }

    private static ConstraintsFact parseConstraints(
        final boolean isProperty,
        final int fieldModifiers,
        final int propertyModifiers,
        final boolean hasCustomAccessor,
        final List<AnnotationFact> annotations,
        final TypeRef fieldType,
        final Object initExpr,
        final String[] lines
    ) throws ReflectiveOperationException {
        final String signature = extractNodeSignature(lines, initExpr);
        if (!isProperty || !Modifier.isStatic(fieldModifiers) || Modifier.isFinal(fieldModifiers)
            || !Modifier.isStatic(propertyModifiers) || hasCustomAccessor || !annotations.isEmpty()) {
            return new ConstraintsFact(true, false, signature, Set.of());
        }
        if (!fieldType.dynamic() && !"groovy.lang.Closure".equals(fieldType.resolvedName())) {
            return new ConstraintsFact(true, false, signature, Set.of());
        }
        if (initExpr == null || !"ClosureExpression".equals(initExpr.getClass().getSimpleName())) {
            return new ConstraintsFact(true, false, signature, Set.of());
        }
        final Object[] params = (Object[]) call(initExpr, "getParameters");
        if (params != null && params.length > 0) {
            return new ConstraintsFact(true, false, signature, Set.of());
        }
        final Object code = call(initExpr, "getCode");
        if (code == null || !"BlockStatement".equals(code.getClass().getSimpleName())) {
            return new ConstraintsFact(true, false, signature, Set.of());
        }
        final Set<String> constrainedProps = new LinkedHashSet<>();
        for (final Object stmt : collection(code, "getStatements")) {
            if (!"ExpressionStatement".equals(stmt.getClass().getSimpleName())) {
                return new ConstraintsFact(true, false, signature, Set.of());
            }
            final Object expr = call(stmt, "getExpression");
            if (!"MethodCallExpression".equals(expr.getClass().getSimpleName())) {
                return new ConstraintsFact(true, false, signature, Set.of());
            }
            if (!bool(expr, "isImplicitThis") || bool(expr, "isSafe") || bool(expr, "isSpreadSafe")) {
                return new ConstraintsFact(true, false, signature, Set.of());
            }
            final String propName = (String) call(expr, "getMethodAsString");
            if (propName == null || !VALID_IDENTIFIER.matcher(propName).matches()) {
                return new ConstraintsFact(true, false, signature, Set.of());
            }
            final Object args = call(expr, "getArguments");
            final String argsKind = args == null ? "" : args.getClass().getSimpleName();
            if (!"ArgumentListExpression".equals(argsKind) && !"TupleExpression".equals(argsKind)) {
                return new ConstraintsFact(true, false, signature, Set.of());
            }
            final Collection<?> argExprs = collection(args, "getExpressions");
            if (argExprs.size() != 1) {
                return new ConstraintsFact(true, false, signature, Set.of());
            }
            final Object singleArg = argExprs.iterator().next();
            final String mapKind = singleArg.getClass().getSimpleName();
            if (!"MapExpression".equals(mapKind) && !"NamedArgumentListExpression".equals(mapKind)) {
                return new ConstraintsFact(true, false, signature, Set.of());
            }
            final Collection<?> mapEntries = collection(singleArg, "getMapEntryExpressions");
            if (mapEntries.isEmpty()) {
                return new ConstraintsFact(true, false, signature, Set.of());
            }
            for (final Object entry : mapEntries) {
                final Object keyExpr = call(entry, "getKeyExpression");
                final Object valExpr = call(entry, "getValueExpression");
                if (!"ConstantExpression".equals(keyExpr.getClass().getSimpleName())) {
                    return new ConstraintsFact(true, false, signature, Set.of());
                }
                final Object keyValue = call(keyExpr, "getValue");
                if (!(keyValue instanceof String keyName) || !ALLOWED_CONSTRAINT_KEYS.contains(keyName)) {
                    return new ConstraintsFact(true, false, signature, Set.of());
                }
                if (!isPureConstraintValue(valExpr)) {
                    return new ConstraintsFact(true, false, signature, Set.of());
                }
            }
            constrainedProps.add(propName);
        }
        return new ConstraintsFact(true, true, signature, Set.copyOf(constrainedProps));
    }

    private static boolean isPureConstraintValue(final Object expr) throws ReflectiveOperationException {
        if (expr == null) {
            return false;
        }
        if (isPureScalarLiteral(expr)) {
            return true;
        }
        final String kind = expr.getClass().getSimpleName();
        if ("RangeExpression".equals(kind)) {
            return isPureScalarLiteral(call(expr, "getFrom")) && isPureScalarLiteral(call(expr, "getTo"));
        }
        if ("ListExpression".equals(kind)) {
            for (final Object element : collection(expr, "getExpressions")) {
                if (!isPureScalarLiteral(element)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean isPureScalarLiteral(final Object expr) throws ReflectiveOperationException {
        if (expr == null) {
            return false;
        }
        final String kind = expr.getClass().getSimpleName();
        if ("ConstantExpression".equals(kind)) {
            final Object value = call(expr, "getValue");
            return value == null
                || value instanceof String
                || value instanceof Number
                || value instanceof Boolean
                || value instanceof Character;
        }
        if ("UnaryMinusExpression".equals(kind) || "UnaryPlusExpression".equals(kind)) {
            final Object inner = call(expr, "getExpression");
            return inner != null
                && "ConstantExpression".equals(inner.getClass().getSimpleName())
                && call(inner, "getValue") instanceof Number;
        }
        return false;
    }

    private static TypeRef readTypeRef(
        final Object classNode,
        final boolean dynamic,
        final String packagePrefix,
        final Map<String, String> imports,
        final List<String> starImports,
        final Set<String> fieldNames,
        final Resolution resolution
    ) throws ReflectiveOperationException {
        if (classNode == null) {
            return new TypeRef("", null, true, false, List.of());
        }
        final boolean array = bool(classNode, "isArray");
        final String rawName = (String) call(classNode, "getName");
        if (dynamic) {
            return new TypeRef(rawName, null, true, array, List.of());
        }
        final List<TypeRef> typeArgs = new ArrayList<>();
        final Object[] generics = (Object[]) call(classNode, "getGenericsTypes");
        if (generics != null) {
            for (final Object generic : generics) {
                if (bool(generic, "isWildcard")) {
                    typeArgs.add(new TypeRef("?", null, false, false, List.of()));
                } else {
                    typeArgs.add(readTypeRef(call(generic, "getType"), false, packagePrefix, imports,
                        starImports, fieldNames, resolution));
                }
            }
        }
        final String resolved = array ? null : resolveTypeName(
            rawName, packagePrefix, imports, starImports, fieldNames, resolution);
        return new TypeRef(rawName, resolved, false, array, List.copyOf(typeArgs));
    }

    private static String resolveTypeName(
        final String rawName,
        final String packagePrefix,
        final Map<String, String> imports,
        final List<String> starImports,
        final Set<String> fieldNames,
        final Resolution resolution
    ) {
        if (rawName == null || rawName.isEmpty()) {
            return null;
        }
        if (PRIMITIVES.contains(rawName)) {
            return rawName;
        }
        final int firstDot = rawName.indexOf('.');
        if (firstDot >= 0) {
            final String firstSegment = rawName.substring(0, firstDot);
            final String localFirst = packagePrefix + firstSegment;
            if (imports.containsKey(firstSegment)
                || fieldNames.contains(firstSegment)
                || resolution.local(localFirst)) {
                return null;
            }
            return rawName;
        }
        if (fieldNames.contains(rawName)) {
            return null;
        }
        if (imports.containsKey(rawName)) {
            return imports.get(rawName);
        }
        final String local = packagePrefix + rawName;
        if (resolution.local(local)) {
            return local;
        }
        if (!starImports.isEmpty()) {
            return null;
        }
        return GROOVY_DEFAULT_IMPORTS.get(rawName);
    }

    private static String resolveAndVerifyAnnotation(
        final String annotationName,
        final String ownerName,
        final String packagePrefix,
        final Map<String, String> imports,
        final List<String> starImports,
        final Map<?, ?> staticImports,
        final Map<?, ?> staticStarImports,
        final Resolution resolution
    ) throws ReflectiveOperationException {
        String resolved = annotationName;
        final int firstDot = annotationName.indexOf('.');
        if (firstDot >= 0) {
            final String firstName = annotationName.substring(0, firstDot);
            final String localFirst = packagePrefix + firstName;
            if (imports.containsKey(firstName)
                || resolution.local(localFirst)) {
                throw new IllegalArgumentException("uncertified-source-annotation:" + annotationName);
            }
        } else {
            if (!staticStarImports.isEmpty() || staticImports.containsKey(annotationName)) {
                throw new IllegalArgumentException("uncertified-source-annotation:" + annotationName);
            }
            if (imports.containsKey(annotationName)) {
                resolved = imports.get(annotationName);
            } else {
                final String local = packagePrefix + annotationName;
                if (resolution.local(local)) {
                    resolved = local;
                } else if (starImports.isEmpty() && JAVA_LANG_ALLOWED_ANNOTATIONS.contains(annotationName)) {
                    resolved = "java.lang." + annotationName;
                }
            }
        }
        if (!ALLOWED_ANNOTATIONS.contains(resolved)
            || resolved.equals(ownerName)
            || !resolution.annotation(resolved)) {
            throw new IllegalArgumentException("uncertified-source-annotation:" + resolved);
        }
        return resolved;
    }

    private static List<AnnotationFact> readAnnotations(
        final Object node,
        final String ownerName,
        final String packagePrefix,
        final Map<String, String> imports,
        final List<String> starImports,
        final Map<?, ?> staticImports,
        final Map<?, ?> staticStarImports,
        final Resolution resolution,
        final Map<String, String> resolvedAnnotations,
        final String[] lines
    ) throws ReflectiveOperationException {
        final List<AnnotationFact> facts = new ArrayList<>();
        for (final Object annotation : collection(node, "getAnnotations")) {
            final String rawName = (String) call(call(annotation, "getClassNode"), "getName");
            String resolved = resolvedAnnotations.get(rawName);
            if (resolved == null) {
                resolved = resolveAndVerifyAnnotation(rawName, ownerName, packagePrefix, imports,
                    starImports, staticImports, staticStarImports, resolution);
                resolvedAnnotations.put(rawName, resolved);
                resolvedAnnotations.put(resolved, resolved);
            }
            final Map<?, ?> members = (Map<?, ?>) call(annotation, "getMembers");
            if ("grails.gorm.services.Service".equals(resolved)) {
                for (final String member : Set.of("implementers", "adapters")) {
                    final Object expression = members.get(member);
                    if (expression != null && (!"ListExpression".equals(expression.getClass().getSimpleName())
                        || !collection(expression, "getExpressions").isEmpty())) {
                        throw new IllegalArgumentException("uncertified-service-provider:" + member);
                    }
                }
                for (final Object key : members.keySet()) {
                    if (!Set.of("value", "implementers", "adapters").contains(key)) {
                        throw new IllegalArgumentException("uncertified-service-attribute:" + key);
                    }
                }
            }
            if ("groovy.transform.CompileStatic".equals(resolved)
                || "grails.compiler.GrailsCompileStatic".equals(resolved)) {
                final Object extensions = members.get("extensions");
                if (extensions != null && (!"ListExpression".equals(extensions.getClass().getSimpleName())
                    || !collection(extensions, "getExpressions").isEmpty())) {
                    throw new IllegalArgumentException("uncertified-compile-static-extensions");
                }
            }
            final Map<String, String> memberSignatures = new LinkedHashMap<>();
            final List<String> keys = new ArrayList<>();
            for (final Object key : members.keySet()) {
                keys.add(String.valueOf(key));
            }
            Collections.sort(keys);
            for (final String key : keys) {
                memberSignatures.put(key, extractNodeSignature(lines, members.get(key)));
            }
            facts.add(new AnnotationFact(rawName, resolved, Collections.unmodifiableMap(memberSignatures)));
        }
        return List.copyOf(facts);
    }

    private static Object findAnnotationNode(
        final Object type,
        final Map<String, String> resolvedAnnotations,
        final String targetFqn
    ) throws ReflectiveOperationException {
        for (final Object annotation : collection(type, "getAnnotations")) {
            final String rawName = (String) call(call(annotation, "getClassNode"), "getName");
            if (targetFqn.equals(resolvedAnnotations.get(rawName))) {
                return annotation;
            }
        }
        return null;
    }

    private static String extractServiceTarget(
        final Object annotationNode,
        final String packagePrefix,
        final Map<String, String> imports,
        final List<String> starImports,
        final Set<String> fieldNames,
        final Resolution resolution
    ) throws ReflectiveOperationException {
        if (annotationNode == null) {
            return null;
        }
        final Map<?, ?> members = (Map<?, ?>) call(annotationNode, "getMembers");
        final Object valueExpr = members.get("value");
        if (valueExpr == null) {
            return null;
        }
        final String rawRef = extractTypeReference(valueExpr);
        if (rawRef == null || !rawRef.matches("[\\w.]+")) {
            return null;
        }
        return resolveTypeName(rawRef, packagePrefix, imports, starImports, fieldNames, resolution);
    }

    private static String extractTypeReference(final Object expr) throws ReflectiveOperationException {
        if (expr == null) {
            return null;
        }
        final String kind = expr.getClass().getSimpleName();
        if ("ClassExpression".equals(kind)) {
            return (String) call(call(expr, "getType"), "getName");
        }
        if ("VariableExpression".equals(kind)) {
            final String varName = (String) call(expr, "getName");
            return varName != null && VALID_IDENTIFIER.matcher(varName).matches() ? varName : null;
        }
        if ("PropertyExpression".equals(kind)) {
            if (bool(expr, "isSafe") || bool(expr, "isSpreadSafe")) {
                return null;
            }
            final Object propExpr = call(expr, "getProperty");
            if (propExpr == null || !"ConstantExpression".equals(propExpr.getClass().getSimpleName())) {
                return null;
            }
            final Object propVal = call(propExpr, "getValue");
            if (!(propVal instanceof String prop) || !VALID_IDENTIFIER.matcher(prop).matches()) {
                return null;
            }
            final String base = extractTypeReference(call(expr, "getObjectExpression"));
            return base == null ? null : base + "." + prop;
        }
        return null;
    }

    private static String extractNodeSignature(final String[] lines, final Object node)
        throws ReflectiveOperationException {
        if (node == null) {
            return null;
        }
        final String astText = (String) call(node, "getText");
        final int startLine = (Integer) call(node, "getLineNumber");
        final int startCol = (Integer) call(node, "getColumnNumber");
        final int endLine = (Integer) call(node, "getLastLineNumber");
        final int endCol = (Integer) call(node, "getLastColumnNumber");
        if (startLine < 1 || endLine < startLine || endLine > lines.length || startCol < 1 || endCol < 1) {
            return "\0" + astText;
        }
        final StringBuilder slice = new StringBuilder();
        for (int lineNum = startLine; lineNum <= endLine; lineNum++) {
            final String line = lines[lineNum - 1];
            final int from = lineNum == startLine ? Math.min(startCol - 1, line.length()) : 0;
            final int to = lineNum == endLine ? Math.min(endCol - 1, line.length()) : line.length();
            if (from <= to) {
                slice.append(line, from, to);
            }
            if (lineNum < endLine) {
                slice.append('\n');
            }
        }
        return slice.append('\0').append(astText).toString();
    }

    /**
     * Strips line comments, block comments, single-quoted strings, triple-single-quoted strings,
     * and non-interpolated double-quoted strings. Interpolated GStrings (containing {@code $})
     * and triple-double-quoted strings are preserved so annotations inside expressions are scanned.
     */
    private static String stripSafeLiteralsAndComments(final String text) {
        final StringBuilder out = new StringBuilder(text.length());
        final int length = text.length();
        int i = 0;
        while (i < length) {
            final char c = text.charAt(i);
            final char next = i + 1 < length ? text.charAt(i + 1) : 0;
            final char third = i + 2 < length ? text.charAt(i + 2) : 0;
            if (c == '/' && next == '/') {
                out.append("  ");
                i += 2;
                while (i < length && text.charAt(i) != '\n') {
                    out.append(' ');
                    i++;
                }
                continue;
            }
            if (c == '/' && next == '*') {
                out.append("  ");
                i += 2;
                while (i < length) {
                    if (text.charAt(i) == '*' && i + 1 < length && text.charAt(i + 1) == '/') {
                        out.append("  ");
                        i += 2;
                        break;
                    }
                    out.append(text.charAt(i) == '\n' ? '\n' : ' ');
                    i++;
                }
                continue;
            }
            if (c == '\'' && next == '\'' && third == '\'') {
                out.append("   ");
                i += 3;
                while (i < length) {
                    if (text.charAt(i) == '\\' && i + 1 < length) {
                        out.append("  ");
                        i += 2;
                        continue;
                    }
                    if (text.charAt(i) == '\'' && i + 2 < length
                        && text.charAt(i + 1) == '\'' && text.charAt(i + 2) == '\'') {
                        out.append("   ");
                        i += 3;
                        break;
                    }
                    out.append(text.charAt(i) == '\n' ? '\n' : ' ');
                    i++;
                }
                continue;
            }
            if (c == '\'') {
                out.append(' ');
                i++;
                while (i < length && text.charAt(i) != '\n') {
                    if (text.charAt(i) == '\\' && i + 1 < length) {
                        out.append("  ");
                        i += 2;
                        continue;
                    }
                    if (text.charAt(i) == '\'') {
                        out.append(' ');
                        i++;
                        break;
                    }
                    out.append(' ');
                    i++;
                }
                continue;
            }
            if (c == '"' && next == '"' && third == '"') {
                // Preserve triple-double-quoted GStrings verbatim so interpolated annotations are still scanned.
                out.append("\"\"\"");
                i += 3;
                while (i < length) {
                    if (text.charAt(i) == '\\' && i + 1 < length) {
                        out.append(text, i, i + 2);
                        i += 2;
                        continue;
                    }
                    if (text.charAt(i) == '"' && i + 2 < length
                        && text.charAt(i + 1) == '"' && text.charAt(i + 2) == '"') {
                        out.append("\"\"\"");
                        i += 3;
                        break;
                    }
                    out.append(text.charAt(i));
                    i++;
                }
                continue;
            }
            if (c == '$' && next == '/') {
                // Preserve dollar-slashy GStrings verbatim so interpolated annotations are still scanned.
                out.append("$/");
                i += 2;
                while (i < length) {
                    if (text.charAt(i) == '$' && i + 1 < length) {
                        out.append(text, i, i + 2);
                        i += 2;
                        continue;
                    }
                    if (text.charAt(i) == '/' && i + 1 < length && text.charAt(i + 1) == '$') {
                        out.append("/$");
                        i += 2;
                        break;
                    }
                    out.append(text.charAt(i));
                    i++;
                }
                continue;
            }
            if (c == '"') {
                int j = i + 1;
                boolean interpolated = false;
                boolean closed = false;
                while (j < length && text.charAt(j) != '\n') {
                    if (text.charAt(j) == '\\' && j + 1 < length) {
                        j += 2;
                        continue;
                    }
                    if (text.charAt(j) == '$') {
                        interpolated = true;
                    }
                    if (text.charAt(j) == '"') {
                        closed = true;
                        j++;
                        break;
                    }
                    j++;
                }
                if (closed) {
                    if (interpolated) {
                        out.append(text, i, j);
                    } else {
                        for (int k = i; k < j; k++) {
                            out.append(' ');
                        }
                    }
                    i = j;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static Object call(final Object target, final String name) throws ReflectiveOperationException {
        return target.getClass().getMethod(name).invoke(target);
    }

    private static boolean bool(final Object target, final String name) throws ReflectiveOperationException {
        return Boolean.TRUE.equals(call(target, name));
    }

    private static Collection<?> collection(final Object target, final String name)
        throws ReflectiveOperationException {
        final Object value = call(target, name);
        return value == null ? List.of() : (Collection<?>) value;
    }
}
