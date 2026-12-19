package com.triumphinteractive.reload.grails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import groovy.lang.GroovyClassLoader;
import groovy.lang.Closure;
import groovy.lang.DelegatingMetaClass;
import groovy.lang.ExpandoMetaClass;
import groovy.lang.GroovyObject;
import groovy.lang.GroovySystem;
import groovy.lang.MetaClass;
import java.lang.instrument.ClassDefinition;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.codehaus.groovy.control.CompilationUnit;
import org.codehaus.groovy.control.CompilerConfiguration;
import org.codehaus.groovy.control.Phases;
import org.codehaus.groovy.reflection.CachedMethod;
import org.codehaus.groovy.reflection.ReflectionCache;
import org.grails.datastore.mapping.simple.SimpleMapDatastore;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.support.GenericApplicationContext;
import com.triumphinteractive.reload.agent.InstrumentationHolder;
import com.triumphinteractive.reload.core.ClassShapeReader;
import com.triumphinteractive.reload.core.ReloadTier;
import com.triumphinteractive.reload.core.ShapeComparator;
import com.triumphinteractive.reload.engine.EnhancedRedefinitionRequest;
import com.triumphinteractive.reload.engine.PostRedefinitionOutcome;

class GrailsGormDataServiceJbrTest {
    private static final Path SOURCE = Path.of("grails-app/services/DispatchService.groovy").toAbsolutePath();
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void fullFamilyCompileWithUnchangedDomainAndClosureRefreshesWarmedFinderAfterRedefinition(
        final boolean indy
    ) throws Exception {
        exerciseService(indy, "none");
    }

    @ParameterizedTest
    @CsvSource({"true,class", "false,class", "true,instance", "false,instance",
        "true,custom-class", "false,custom-instance"})
    void customizedMetaclassesRequireRebuildBeforeMutation(final boolean indy, final String customization) throws Exception {
        exerciseService(indy, customization);
    }

    private void exerciseService(final boolean indy, final String customization) throws Exception {
        final Map<String, byte[]> before = compile(false, indy);
        final Map<String, byte[]> after = compile(true, indy);
        final ClassLoader previousLoader = Thread.currentThread().getContextClassLoader();
        try (var loader = new GroovyClassLoader()) {
            final Path services = Files.createDirectories(directory.resolve("META-INF/services"));
            Files.writeString(services.resolve("org.grails.datastore.mapping.services.Service"),
                "dispatch.$DispatchServiceImplementation\n");
            loader.addClasspath(directory.toString());
            Thread.currentThread().setContextClassLoader(loader);
            final Class<?> entity = loader.defineClass("dispatch.DispatchRecord", before.get("dispatch.DispatchRecord"));
            final Class<?> service = loader.defineClass("dispatch.DispatchService", before.get("dispatch.DispatchService"));
            final Class<?> implementation = loader.defineClass("dispatch.$DispatchServiceImplementation",
                before.get("dispatch.$DispatchServiceImplementation"));
            for (final var entry : before.entrySet()) {
                if (entry.getKey().startsWith("dispatch.$DispatchServiceImplementation$_")) {
                    loader.defineClass(entry.getKey(), entry.getValue());
                }
            }
            try (var datastore = new SimpleMapDatastore(entity); var context = new GenericApplicationContext()) {
                final Object bean = datastore.getService(service);
                context.getBeanFactory().registerSingleton("dispatchService", bean);
                context.refresh();
                final var configuration = new CompilerConfiguration();
                configuration.getOptimizationOptions().put("indy", indy);
                try (var callerLoader = new GroovyClassLoader(loader, configuration)) {
                    final Class<?> caller = callerLoader.parseClass("class DispatchCaller { "
                        + "static Object count(Object service) { service.count() }; "
                        + "static Object find(Object service, String name) { service.findByName(name) } }");
                    final var count = caller.getMethod("count", Object.class);
                    final var find = caller.getMethod("find", Object.class, String.class);
                    for (int i = 0; i < 100; i++) {
                        assertEquals(0L, ((Number) count.invoke(null, bean)).longValue());
                    }
                    final var missing = assertThrows(InvocationTargetException.class,
                        () -> find.invoke(null, bean, "present"));
                    assertTrue(missing.getCause() instanceof groovy.lang.MissingMethodException);
                    for (final Class<?> type : List.of(service, implementation)) {
                        ReflectionCache.getCachedClass(type).getMethods();
                        ReflectionCache.getCachedClass(type).getFields();
                        ReflectionCache.getCachedClass(type).getConstructors();
                    }
                    final var changes = new ArrayList<EnhancedRedefinitionRequest.ClassChange>();
                    final var generated = new ArrayList<EnhancedRedefinitionRequest.GeneratedOutputChange>();
                    final var definitions = new ArrayList<ClassDefinition>();
                    final Map<Class<?>, CachedMethod[]> unchangedClosureMethods = new LinkedHashMap<>();
                    for (final var entry : after.entrySet()) {
                        if (entry.getKey().equals("dispatch.DispatchRecord")) { continue; }
                        final var current = ClassShapeReader.read(entry.getValue());
                        if (before.containsKey(entry.getKey())) {
                            final Class<?> loaded = loader.loadClass(entry.getKey());
                            final var previous = ClassShapeReader.read(before.get(entry.getKey()));
                            changes.add(new EnhancedRedefinitionRequest.ClassChange(entry.getKey(), SOURCE,
                                loaded == service, Optional.of(loaded), previous, current,
                                ShapeComparator.compare(previous, current)));
                            if (entry.getKey().startsWith("dispatch.$DispatchServiceImplementation$_")
                                && Arrays.equals(before.get(entry.getKey()), entry.getValue())) {
                                // Like the engine plan, omit byte-identical generated closures from JVM mutation.
                                unchangedClosureMethods.put(loaded, ReflectionCache.getCachedClass(loaded).getMethods());
                            } else {
                                definitions.add(new ClassDefinition(loaded, entry.getValue()));
                            }
                        } else {
                            generated.add(new EnhancedRedefinitionRequest.GeneratedOutputChange(entry.getKey(), SOURCE,
                                Optional.empty(), Optional.of(current)));
                        }
                    }
                    final var policy = new GrailsGormDataServiceEnhancedRedefinitionPolicy(() -> context);
                    final var request = new EnhancedRedefinitionRequest(ReloadTier.CONTEXT_REBUILD,
                        List.of(SOURCE, Path.of("grails-app/domain/DispatchRecord.groovy")), changes, generated);
                    if (!customization.equals("none")) {
                        final var expando = new ExpandoMetaClass(implementation, false, true);
                        expando.registerInstanceMethod("pluginMethod", new Closure<Object>(bean) {
                            public Object doCall() { return "plugin"; }
                        });
                        expando.initialize();
                        final MetaClass customized = customization.startsWith("custom")
                            ? new DelegatingMetaClass(expando) : expando;
                        if (customization.endsWith("instance")) {
                            ((GroovyObject) bean).setMetaClass(customized);
                        } else {
                            GroovySystem.getMetaClassRegistry().setMetaClass(implementation, customized);
                            ((GroovyObject) bean).setMetaClass(null);
                        }
                        assertEquals("plugin", org.codehaus.groovy.runtime.InvokerHelper.invokeMethod(bean, "pluginMethod", null));
                        assertFalse(policy.allows(request), "customized service metaclasses must rebuild before JVM mutation");
                        assertEquals("plugin", org.codehaus.groovy.runtime.InvokerHelper.invokeMethod(bean, "pluginMethod", null));
                        assertThrows(NoSuchMethodException.class, () -> implementation.getMethod("findByName", String.class));
                        return;
                    }
                    assertTrue(policy.allows(request), () -> "real GORM generated family must satisfy policy: "
                        + changes.stream().map(change -> change.binaryName() + "="
                            + GroovySystem.getMetaClassRegistry().getMetaClass(change.loadedClass().orElseThrow()).getClass().getName()).toList()
                        + "; bean=" + ((GroovyObject) bean).getMetaClass().getClass().getName());
                    assertFalse(unchangedClosureMethods.isEmpty(), "the regression needs an unchanged loaded closure");
                    assertTrue(definitions.stream().noneMatch(definition ->
                        unchangedClosureMethods.containsKey(definition.getDefinitionClass())));
                    for (final var output : generated) {
                        loader.defineClass(output.binaryName(), after.get(output.binaryName()));
                    }
                    InstrumentationHolder.get().orElseThrow().redefineClasses(definitions.toArray(ClassDefinition[]::new));
                    // The full compile includes the unchanged domain, but engine notifications do not.
                    new GormDataServiceRefreshingHandler(policy,
                        sources -> PostRedefinitionOutcome.success(Duration.ZERO, "refreshed"))
                        .afterRedefinition(List.of(SOURCE), Optional.of(request),
                            definitions.stream().map(ClassDefinition::getDefinitionClass).toList());
                    final Object record = entity.getConstructor().newInstance();
                    entity.getMethod("setName", String.class).invoke(record, "present");
                    implementation.getMethod("save", entity).invoke(bean, record);
                    for (int i = 0; i < 100; i++) {
                        final Object found = find.invoke(null, bean, "present");
                        assertEquals("present", entity.getMethod("getName").invoke(found));
                        assertEquals(entity.getMethod("getId").invoke(record), entity.getMethod("getId").invoke(found));
                        assertNull(find.invoke(null, bean, "missing"));
                    }
                    assertSame(bean, context.getBean("dispatchService"));
                    assertSame(bean, datastore.getService(service));
                    unchangedClosureMethods.forEach((type, methods) ->
                        assertNotSame(methods, ReflectionCache.getCachedClass(type).getMethods(),
                            "unchanged loaded closures still need dispatch cache invalidation"));
                }
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previousLoader);
        }
    }

    private static Map<String, byte[]> compile(final boolean finder, final boolean indy) {
        final var configuration = new CompilerConfiguration();
        configuration.getOptimizationOptions().put("indy", indy);
        final var unit = new CompilationUnit(configuration);
        unit.addSource("DispatchRecord.groovy", "package dispatch; @grails.gorm.annotation.Entity class DispatchRecord { String name }");
        unit.addSource("DispatchService.groovy", "package dispatch; @grails.gorm.services.Service(DispatchRecord) "
            + "abstract class DispatchService { abstract Number count(); abstract DispatchRecord save(DispatchRecord record); "
            + (finder ? "abstract DispatchRecord findByName(String name); " : "") + "}");
        unit.compile(Phases.CLASS_GENERATION);
        final Map<String, byte[]> result = new LinkedHashMap<>();
        unit.getClasses().forEach(type -> result.put(type.getName(), type.getBytes()));
        return result;
    }
}
