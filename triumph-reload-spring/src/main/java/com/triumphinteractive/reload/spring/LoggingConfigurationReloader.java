package com.triumphinteractive.reload.spring;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.DefaultPropertiesPropertySource;
import org.springframework.boot.env.OriginTrackedMapPropertySource;
import org.springframework.boot.env.PropertiesPropertySourceLoader;
import org.springframework.boot.env.PropertySourceLoader;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.logging.LogFile;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggerConfiguration;
import org.springframework.boot.logging.LoggerGroup;
import org.springframework.boot.logging.LoggerGroups;
import org.springframework.boot.logging.LoggingInitializationContext;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.Profiles;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.xml.sax.InputSource;

/**
 * Reconfigures Boot logging in place and refuses to report success when the new config does not load.
 */
final class LoggingConfigurationReloader {
    private static final Pattern APPLICATION_CONFIG = Pattern.compile(
        "application(?:-[^.]+)?\\.(?:properties|yml|yaml)", Pattern.CASE_INSENSITIVE);
    // Boot tries the standard locations before the -spring variants.
    private static final List<String> LOGBACK_ORDER = List.of(
        "logback-test.xml", "logback.xml", "logback-test-spring.xml", "logback-spring.xml");
    private static final List<String> LOG4J2_ORDER = List.of(
        "log4j2-test.xml", "log4j2.xml", "log4j2-test-spring.xml", "log4j2-spring.xml");
    private static final Pattern CONFIG_RESOURCE = Pattern.compile("^Config resource '(class path resource|file) \\[(.+?)\\]'");
    private static final String SOURCE_PREFIX = "triumph-reload-logging:";

    private LoggingConfigurationReloader() {
    }

    /**
     * Logback files and level-only application config edits that can be applied without a rebuild.
     *
     * <p>Log4j2 files and an explicit {@code logging.config} keep the rebuild: their failures cannot be
     * probed before applying.</p>
     */
    static List<Path> relaxable(
        final List<Path> resources,
        final SpringResourceOutputPublisher publisher,
        final ConfigurableEnvironment environment,
        final ClassLoader classLoader,
        final SpringResourceOutputPublisher.InputSnapshot inputs
    ) {
        final ClassLoader loader = classLoader == null ? ClassLoader.getSystemClassLoader() : classLoader;
        final SystemKind kind = kind(loader);
        final boolean logback = kind == SystemKind.LOGBACK && environment.getProperty("logging.config") == null;
        try {
            requireSupportedLayout(resources, publisher, environment, inputs);
            if (kind != SystemKind.OTHER && environment.getProperty("logging.config") == null) {
                selectActive(resources, publisher, kind, loader);
            }
        } catch (final IOException | RuntimeException unsupported) {
            return List.of();
        }
        final List<Path> relaxed = new ArrayList<>();
        for (final Path resource : resources) {
            final String filename = filename(resource);
            if (filename == null) {
                continue;
            }
            try {
                if (isDedicatedLoggingFile(filename)
                    ? logback && filename.toLowerCase(Locale.ROOT).startsWith("logback")
                    : isLoggingLevelChange(resource, filename, publisher, inputs)) {
                    relaxed.add(resource);
                }
            } catch (final IOException | RuntimeException ignored) {
                continue;
            }
        }
        return List.copyOf(relaxed);
    }

    static Session prepare(
        final List<Path> resources,
        final SpringResourceOutputPublisher publisher,
        final ConfigurableEnvironment environment,
        final ClassLoader classLoader,
        final SpringResourceOutputPublisher.InputSnapshot inputs,
        final LoggerGroups loggerGroups
    ) throws IOException {
        final ClassLoader loader = classLoader == null ? ClassLoader.getSystemClassLoader() : classLoader;
        final SystemKind kind = kind(loader);
        final List<Path> dedicated = resources.stream().filter(path -> isDedicatedLoggingFile(filename(path))).toList();
        final List<Path> configs = resources.stream().filter(LoggingConfigurationReloader::isApplicationConfigResource).toList();
        if (dedicated.isEmpty() && configs.isEmpty()) {
            return Session.none();
        }
        if (!dedicated.isEmpty() && !supports(kind, dedicated)) {
            throw new ReloadRejected(
                "Logging configuration was not applied: the changed file is not used by the active logging system.");
        }
        requireSupportedLayout(resources, publisher, environment, inputs);
        Path configuration = null;
        if (!dedicated.isEmpty()) {
            for (final Path file : dedicated) {
                if (inputs.existed(file) && kind == SystemKind.LOGBACK) {
                    probeLogback(file, inputs.read(file), environment);
                }
            }
            configuration = selectActive(resources, publisher, kind, loader);
            if (configuration == null) {
                throw new ReloadRejected("Logging configuration was not applied: no logging configuration file was found.");
            }
        }
        final Map<Path, Path> replacements = new LinkedHashMap<>();
        for (final Path config : configs) {
            replacements.put(outputOf(config, publisher), config);
        }
        final LevelPlan before = plan(environment, publisher, Map.of(), inputs);
        final LevelPlan after = plan(environment, publisher, replacements, inputs);
        final String explicit = environment.getProperty("logging.config");
        final boolean explicitConfig = configuration == null && explicit != null && !explicit.isBlank();
        if (configuration == null && !explicitConfig && kind != SystemKind.OTHER) {
            configuration = selectActive(List.of(), publisher, kind, loader);
        }
        return new Session(environment, loader, outputOf(configuration, publisher),
            explicitConfig ? explicit.trim() : null, !dedicated.isEmpty(), before, after,
            List.copyOf(dedicated), List.copyOf(configs), loggerGroups);
    }

    /**
     * Rejects layouts whose level plan cannot mirror Boot's precedence: a changed application config file
     * outside the output root, published root config sources interleaved with config data from other
     * locations, or a document whose activation depends on more than profiles.
     */
    private static void requireSupportedLayout(
        final List<Path> resources,
        final SpringResourceOutputPublisher publisher,
        final ConfigurableEnvironment environment,
        final SpringResourceOutputPublisher.InputSnapshot inputs
    ) throws IOException {
        final List<Path> configs = resources.stream().filter(LoggingConfigurationReloader::isApplicationConfigResource).toList();
        if (configs.isEmpty() && resources.stream().noneMatch(path -> isDedicatedLoggingFile(filename(path)))) {
            return;
        }
        final Path root = publisher.outputDirectory().toAbsolutePath().normalize();
        for (final Path dedicated : resources) {
            if (isDedicatedLoggingFile(filename(dedicated))
                && !root.equals(outputOf(dedicated, publisher).toAbsolutePath().normalize().getParent())) {
                throw new ReloadRejected("Logging configuration was not applied: " + dedicated
                    + " is not a root logging configuration file.");
            }
        }
        final Map<Path, Path> replacements = new LinkedHashMap<>();
        for (final Path config : configs) {
            final Path target = outputOf(config, publisher).toAbsolutePath().normalize();
            if (!root.equals(target.getParent())) {
                throw new ReloadRejected("Logging configuration was not applied: " + target
                    + " is not a root application config file.");
            }
            replacements.put(target, config);
        }
        int first = -1;
        int last = -1;
        int published = 0;
        int index = 0;
        for (final PropertySource<?> source : environment.getPropertySources()) {
            if (ConfigurationPropertySources.isAttachedConfigurationPropertySource(source)) {
                continue;
            }
            if (isPublishedConfig(source, publisher)) {
                first = first < 0 ? index : first;
                last = index;
                published++;
            }
            index++;
        }
        if (published > 0 && last - first + 1 != published) {
            throw new ReloadRejected("Logging configuration was not applied: other config data sources are"
                + " interleaved with the root application config files.");
        }
        fileSources(environment, publisher, replacements, inputs);
    }

    /** True only when at least one value changed and every change, document by document, is a level or group. */
    private static boolean isLoggingLevelChange(
        final Path resource,
        final String filename,
        final SpringResourceOutputPublisher publisher,
        final SpringResourceOutputPublisher.InputSnapshot inputs
    ) throws IOException {
        if (!isApplicationConfigResource(resource)) {
            return false;
        }
        final List<PropertySource<?>> beforeDocuments = load(filename, inputs.read(outputOf(resource, publisher)));
        final List<PropertySource<?>> afterDocuments = load(filename, inputs.read(resource));
        if (beforeDocuments.size() != afterDocuments.size()) {
            return false;
        }
        boolean changed = false;
        for (int index = 0; index < afterDocuments.size(); index++) {
            final Map<String, Object> before = flatten(List.of(beforeDocuments.get(index)));
            final Map<String, Object> after = flatten(List.of(afterDocuments.get(index)));
            final Set<String> keys = new LinkedHashSet<>(before.keySet());
            keys.addAll(after.keySet());
            for (final String key : keys) {
                if (!Objects.equals(before.get(key), after.get(key))) {
                    if (!isLoggingKey(key)) {
                        return false;
                    }
                    changed = true;
                }
            }
        }
        return changed;
    }

    /**
     * Levels and groups a restart would apply: every environment source in precedence order, except that
     * the startup snapshots of the application config files are replaced by their current contents (or by
     * {@code replacements}, keyed by output path), as Boot's logging listener binds them.
     */
    private static LevelPlan plan(
        final ConfigurableEnvironment environment,
        final SpringResourceOutputPublisher publisher,
        final Map<Path, Path> replacements,
        final SpringResourceOutputPublisher.InputSnapshot inputs
    ) throws IOException {
        final MutablePropertySources sources = composedSources(environment, publisher, replacements, inputs);
        final Binder binder = new Binder(ConfigurationPropertySources.from(sources),
            new PropertySourcesPlaceholdersResolver(sources));
        final Map<String, List<String>> groups = new LinkedHashMap<>(defaultGroups());
        final Map<String, LogLevel> levels = new LinkedHashMap<>();
        try {
            binder.bind("logging.group", Bindable.mapOf(String.class, String[].class))
                .ifBound(bound -> bound.forEach((name, members) -> groups.put(name, List.of(members))));
            binder.bind("logging.level", Bindable.mapOf(String.class, LogLevel.class))
                .ifBound(levels::putAll);
        } catch (final BindException | IllegalArgumentException failure) {
            throw new ReloadRejected("Logging configuration was not applied: " + message(failure));
        }
        return new LevelPlan(sources, springBootLogging(sources), levels, groups);
    }

    /**
     * Levels Boot's logging listener sets for {@code debug} / {@code trace} before {@code logging.level.*};
     * a re-initialization discards them, so they are part of the plan.
     */
    private static Map<String, LogLevel> springBootLogging(final MutablePropertySources sources) {
        final PropertySourcesPropertyResolver resolver = new PropertySourcesPropertyResolver(sources);
        LogLevel level = null;
        for (final String flag : List.of("debug", "trace")) {
            final String value = resolver.getProperty(flag);
            if (value != null && !"false".equals(value)) {
                level = LogLevel.valueOf(flag.toUpperCase(Locale.ROOT));
            }
        }
        if (level == null) {
            return Map.of();
        }
        final Map<String, LogLevel> levels = new LinkedHashMap<>();
        for (final String logger : springBootLoggers(level)) {
            levels.put(logger, level);
        }
        return levels;
    }

    private static List<String> springBootLoggers(final LogLevel level) {
        try {
            final java.lang.reflect.Field field = Class.forName(
                "org.springframework.boot.context.logging.LoggingApplicationListener")
                .getDeclaredField("SPRING_BOOT_LOGGING_LOGGERS");
            field.setAccessible(true);
            final Object loggers = ((Map<?, ?>) field.get(null)).get(level);
            final List<String> names = new ArrayList<>();
            if (loggers instanceof List<?> list) {
                list.forEach(name -> names.add(name.toString()));
            }
            return names;
        } catch (final ReflectiveOperationException | RuntimeException unavailable) {
            throw new ReloadRejected("Logging configuration was not applied: cannot resolve Boot's '"
                + level.name().toLowerCase(Locale.ROOT) + "' loggers.");
        }
    }

    private static MutablePropertySources composedSources(
        final ConfigurableEnvironment environment,
        final SpringResourceOutputPublisher publisher,
        final Map<Path, Path> replacements,
        final SpringResourceOutputPublisher.InputSnapshot inputs
    ) throws IOException {
        final List<PropertySource<?>> files = fileSources(environment, publisher, replacements, inputs);
        final MutablePropertySources composed = new MutablePropertySources();
        boolean placed = false;
        for (final PropertySource<?> source : environment.getPropertySources()) {
            if (ConfigurationPropertySources.isAttachedConfigurationPropertySource(source)) {
                continue;
            }
            final boolean published = isPublishedConfig(source, publisher);
            if (!placed && (published || DefaultPropertiesPropertySource.hasMatchingName(source))) {
                files.forEach(composed::addLast);
                placed = true;
            }
            if (!published) {
                composed.addLast(source);
            }
        }
        if (!placed) {
            files.forEach(composed::addLast);
        }
        return composed;
    }

    /**
     * Active documents of the root application config files Boot loaded at startup, highest precedence
     * first. A changed file Boot did not load is rejected: whether a restart would load it depends on
     * config locations and names this plan cannot see.
     */
    private static List<PropertySource<?>> fileSources(
        final ConfigurableEnvironment environment,
        final SpringResourceOutputPublisher publisher,
        final Map<Path, Path> replacements,
        final SpringResourceOutputPublisher.InputSnapshot inputs
    ) throws IOException {
        final Map<String, Path> loaded = loadedConfigFiles(environment, publisher);
        for (final Path replacement : replacements.keySet()) {
            final Path target = replacement.toAbsolutePath().normalize();
            if (loaded.containsValue(target)) {
                continue;
            }
            throw new ReloadRejected("Logging configuration was not applied: " + target.getFileName()
                + " was not loaded as Boot config data at startup.");
        }
        final List<PropertySource<?>> documents = new ArrayList<>();
        // Keep each loaded document in its actual environment position. Explicit config locations can
        // put YAML above properties, and documents from different files need not stay together.
        for (final Map.Entry<String, Path> entry : loaded.entrySet()) {
            final Path target = entry.getValue();
            final Path content = replacements.getOrDefault(target, target);
            final String filename = filename(target);
            final String name = entry.getKey();
            final String baseName = name.replaceFirst(" \\(document #\\d+\\)$", "");
            boolean matched = false;
            for (final PropertySource<?> source : load(baseName, filename, inputs.read(content))) {
                final boolean active = documentActive(source, environment);
                if (name.equals(source.getName())) {
                    matched = true;
                    if (active) {
                        documents.add(new MapPropertySource(SOURCE_PREFIX + name, flatten(List.of(source))));
                    }
                }
            }
            if (!matched) {
                throw new ReloadRejected("Logging configuration was not applied: cannot reproduce loaded document '"
                    + name + "'.");
            }
        }
        return documents;
    }

    /** Loaded document names and output paths in the environment's highest-precedence-first order. */
    private static Map<String, Path> loadedConfigFiles(
        final ConfigurableEnvironment environment,
        final SpringResourceOutputPublisher publisher
    ) {
        final Path root = publisher.outputDirectory().toAbsolutePath().normalize();
        final Map<String, Path> loaded = new LinkedHashMap<>();
        for (final PropertySource<?> source : environment.getPropertySources()) {
            if (ConfigurationPropertySources.isAttachedConfigurationPropertySource(source)
                || !isPublishedConfig(source, publisher)) {
                continue;
            }
            final Matcher matcher = CONFIG_RESOURCE.matcher(source.getName());
            if (matcher.find()) {
                loaded.put(source.getName(), "class path resource".equals(matcher.group(1))
                    ? root.resolve(matcher.group(2)).normalize()
                    : Path.of(matcher.group(2)).toAbsolutePath().normalize());
            }
        }
        return loaded;
    }

    /** A Boot config-data source loaded from one of the root application config files Triumph publishes. */
    private static boolean isPublishedConfig(final PropertySource<?> source, final SpringResourceOutputPublisher publisher) {
        if (!(source instanceof OriginTrackedMapPropertySource) && !source.getName().startsWith("Config resource")) {
            return false;
        }
        final Matcher matcher = CONFIG_RESOURCE.matcher(source.getName());
        if (!matcher.find()) {
            return false;
        }
        final String location = matcher.group(2).replace('\\', '/');
        if ("class path resource".equals(matcher.group(1))) {
            return isApplicationConfig(location);
        }
        try {
            final Path file = Path.of(matcher.group(2)).toAbsolutePath().normalize();
            return file.getParent() != null
                && file.getParent().equals(publisher.outputDirectory().toAbsolutePath().normalize())
                && isApplicationConfig(filename(file));
        } catch (final RuntimeException invalid) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<String>> defaultGroups() {
        try {
            final java.lang.reflect.Field field = Class.forName(
                "org.springframework.boot.context.logging.LoggingApplicationListener")
                .getDeclaredField("DEFAULT_GROUP_LOGGERS");
            field.setAccessible(true);
            return Map.copyOf((Map<String, List<String>>) field.get(null));
        } catch (final ReflectiveOperationException | RuntimeException unavailable) {
            return Map.of();
        }
    }

    /**
     * Parses the file into a Logback model without processing it. Processing would start appenders against
     * live resources (a FileAppender with append=false truncates the real log); errors that only processing
     * finds surface when the logging system is initialized, which restores the previous configuration.
     */
    private static boolean probeLogback(final Path file, final byte[] bytes, final ConfigurableEnvironment environment) {
        Object probe = null;
        Method stop = null;
        try {
            final Class<?> contextType = Class.forName("ch.qos.logback.classic.LoggerContext");
            probe = contextType.getDeclaredConstructor().newInstance();
            stop = contextType.getMethod("stop");
            contextType.getMethod("setName", String.class).invoke(probe, "triumph-logback-probe");
            final Class<?> type = Class.forName("org.springframework.boot.logging.logback.SpringBootJoranConfigurator");
            final Constructor<?> constructor = type.getDeclaredConstructor(LoggingInitializationContext.class);
            constructor.setAccessible(true);
            final Object configurator = constructor.newInstance(new LoggingInitializationContext(environment));
            final Class<?> contextClass = Class.forName("ch.qos.logback.core.Context");
            type.getMethod("setContext", contextClass).invoke(configurator, probe);
            final Object model;
            try (InputStream input = new ByteArrayInputStream(bytes)) {
                final InputSource source = new InputSource(input);
                source.setSystemId(file.toUri().toString());
                final Object recorder = type.getMethod("populateSaxEventRecorder", InputSource.class)
                    .invoke(configurator, source);
                final List<?> events = (List<?>) recorder.getClass().getMethod("getSaxEventList").invoke(recorder);
                model = events.isEmpty()
                    ? null
                    : type.getMethod("buildModelFromSaxEventList", List.class).invoke(configurator, events);
            }
            if (model == null) {
                throw new ReloadRejected("Logging configuration was not applied: " + file.getFileName()
                    + " contains no Logback configuration.");
            }
            final Object statusManager = contextType.getMethod("getStatusManager").invoke(probe);
            final List<?> statuses = (List<?>) statusManager.getClass().getMethod("getCopyOfStatusList").invoke(statusManager);
            for (final Object status : statuses) {
                final int level = (Integer) status.getClass().getMethod("getLevel").invoke(status);
                if (level == 2) {
                    throw new ReloadRejected("Logging configuration was not applied: "
                        + status.getClass().getMethod("getMessage").invoke(status));
                }
            }
            return true;
        } catch (final ReloadRejected rejected) {
            throw rejected;
        } catch (final InvocationTargetException failure) {
            final Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            throw new ReloadRejected("Logging configuration was not applied: " + message(cause));
        } catch (final IOException failure) {
            throw new ReloadRejected("Logging configuration was not applied: " + message(failure));
        } catch (final ReflectiveOperationException | RuntimeException failure) {
            if ("java.lang.InaccessibleObjectException".equals(failure.getClass().getName())) {
                return false;
            }
            if (failure instanceof ClassNotFoundException) {
                throw new ReloadRejected("Logging configuration was not applied: Logback is not on the classpath.");
            }
            throw new ReloadRejected("Logging configuration was not applied: " + message(failure));
        } finally {
            if (stop != null && probe != null) {
                try {
                    stop.invoke(probe);
                } catch (final ReflectiveOperationException ignored) {
                    probe = null;
                }
            }
        }
    }

    private static void reload(
        final ConfigurableEnvironment environment,
        final MutablePropertySources sources,
        final ClassLoader loader,
        final Path file,
        final String explicitLocation
    ) {
        // springProperty and springProfile must see the same captured config view as the level plan,
        // without mutating the application's startup environment (including during rollback).
        final StandardEnvironment loggingEnvironment = new StandardEnvironment();
        for (final PropertySource<?> source : loggingEnvironment.getPropertySources()) {
            loggingEnvironment.getPropertySources().remove(source.getName());
        }
        sources.forEach(loggingEnvironment.getPropertySources()::addLast);
        loggingEnvironment.setActiveProfiles(environment.getActiveProfiles());
        loggingEnvironment.setDefaultProfiles(environment.getDefaultProfiles());
        loggingEnvironment.setConversionService(environment.getConversionService());
        final LoggingSystem system = LoggingSystem.get(loader);
        system.cleanUp();
        system.beforeInitialize();
        final String location = explicitLocation != null
            ? explicitLocation
            : file == null || !Files.isRegularFile(file) ? null : file.toUri().toString();
        system.initialize(new LoggingInitializationContext(loggingEnvironment), location, LogFile.get(loggingEnvironment));
    }

    private static Path selectActive(
        final List<Path> resources,
        final SpringResourceOutputPublisher publisher,
        final SystemKind kind,
        final ClassLoader loader
    ) {
        final List<String> order = kind == SystemKind.LOG4J2 ? LOG4J2_ORDER : LOGBACK_ORDER;
        final Path output = publisher.outputDirectory();
        // Classloader precedence includes other directories and JARs, not just our published output.
        // Do not explicitly initialize a local file when Boot would select a different resource.
        for (final String candidate : order) {
            final java.net.URL active = loader.getResource(candidate);
            if (active != null) {
                try {
                    if (!"file".equals(active.getProtocol()) || !output.resolve(candidate).toAbsolutePath().normalize()
                        .equals(Path.of(active.toURI()).toAbsolutePath().normalize())) {
                        throw new ReloadRejected("Logging configuration needs a context rebuild: the active classpath"
                            + " configuration is outside the resource output directory: " + active);
                    }
                } catch (final java.net.URISyntaxException invalid) {
                    throw new ReloadRejected("Logging configuration needs a context rebuild: cannot resolve " + active);
                }
                break;
            }
        }
        for (final String candidate : order) {
            final Path published = output.resolve(candidate);
            final Path incoming = findAt(resources, published, publisher);
            if (incoming != null) {
                return incoming;
            }
            if (Files.isRegularFile(published)) {
                return published;
            }
        }
        return null;
    }

    private static boolean supports(final SystemKind kind, final List<Path> dedicated) {
        for (final Path file : dedicated) {
            final String filename = filename(file);
            if (filename == null) {
                return false;
            }
            final boolean logback = filename.toLowerCase(Locale.ROOT).startsWith("logback");
            if (logback && kind != SystemKind.LOGBACK) {
                return false;
            }
            if (!logback && kind != SystemKind.LOG4J2) {
                return false;
            }
        }
        return kind == SystemKind.LOGBACK || kind == SystemKind.LOG4J2;
    }

    private static SystemKind kind(final ClassLoader loader) {
        final String name = LoggingSystem.get(loader).getClass().getName();
        if (name.contains("Logback")) {
            return SystemKind.LOGBACK;
        }
        if (name.contains("Log4J2")) {
            return SystemKind.LOG4J2;
        }
        return SystemKind.OTHER;
    }

    private static boolean documentActive(final PropertySource<?> source, final ConfigurableEnvironment environment) {
        for (final String name : flatten(List.of(source)).keySet()) {
            if (name.startsWith("spring.config.activate.") && !"spring.config.activate.on-profile".equals(name)) {
                throw new ReloadRejected("Logging configuration was not applied: '" + name
                    + "' activation needs a context rebuild.");
            }
        }
        // Resolve placeholders before Boot's scalar comma-list or indexed-sequence binding.
        // An unresolved activation must rebuild, not silently exclude a potentially active document.
        final Binder binder = new Binder(ConfigurationPropertySources.from(source),
            value -> value instanceof String text ? environment.resolveRequiredPlaceholders(text) : value);
        try {
            final String[] profiles = binder.bind("spring.config.activate.on-profile", String[].class)
                .orElseGet(() -> binder.bind("spring.profiles", String[].class).orElse(new String[0]));
            return profiles.length == 0 || environment.acceptsProfiles(Profiles.of(profiles));
        } catch (final BindException | IllegalArgumentException failure) {
            throw new ReloadRejected("Logging configuration was not applied: profile activation needs a context rebuild: "
                + message(failure));
        }
    }

    private static Map<String, Object> flatten(final List<PropertySource<?>> sources) {
        final Map<String, Object> values = new LinkedHashMap<>();
        for (final PropertySource<?> source : sources) {
            if (!(source instanceof EnumerablePropertySource<?> enumerable)) {
                throw new ReloadRejected("Logging configuration was not applied: unreadable configuration document.");
            }
            for (final String name : enumerable.getPropertyNames()) {
                values.put(name, enumerable.getProperty(name));
            }
        }
        return values;
    }

    private static List<PropertySource<?>> load(final String filename, final byte[] bytes) throws IOException {
        return load(filename, filename, bytes);
    }

    private static List<PropertySource<?>> load(final String name, final String filename, final byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0) {
            return List.of();
        }
        final Resource resource = new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return filename;
            }
        };
        final PropertySourceLoader loader = "properties".equals(extension(filename))
            ? new PropertiesPropertySourceLoader()
            : new YamlPropertySourceLoader();
        final List<PropertySource<?>> loaded = loader.load(name, resource);
        return loaded == null ? List.of() : loaded;
    }

    private static Path outputOf(final Path source, final SpringResourceOutputPublisher publisher) {
        if (source == null) {
            return null;
        }
        return publisher.targetFor(source).orElse(source.toAbsolutePath().normalize());
    }

    /** The changed resource that publishes to {@code published}, matched by location rather than basename. */
    private static Path findAt(
        final List<Path> resources,
        final Path published,
        final SpringResourceOutputPublisher publisher
    ) {
        final Path location = published.toAbsolutePath().normalize();
        for (final Path resource : resources) {
            if (isDedicatedLoggingFile(filename(resource))
                && location.equals(outputOf(resource, publisher).toAbsolutePath().normalize())) {
                return resource;
            }
        }
        return null;
    }

    private static boolean isLoggingKey(final String key) {
        return key.startsWith("logging.level.") || key.startsWith("logging.group.")
            || key.equals("logging.level") || key.equals("logging.group");
    }

    static boolean isDedicatedLoggingFile(final String filename) {
        if (filename == null) {
            return false;
        }
        final String lower = filename.toLowerCase(Locale.ROOT);
        return LOGBACK_ORDER.contains(lower) || LOG4J2_ORDER.contains(lower);
    }

    private static boolean isApplicationConfig(final String filename) {
        return filename != null && APPLICATION_CONFIG.matcher(filename).matches();
    }

    private static boolean isApplicationConfigResource(final Path resource) {
        return isApplicationConfig(filename(resource)) && !SpringResourceEvictionHandler.isLocalizationResource(resource);
    }

    private static String extension(final String filename) {
        final int dot = filename.lastIndexOf('.');
        return dot < 0 ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String filename(final Path path) {
        return path == null || path.getFileName() == null ? null : path.getFileName().toString();
    }

    private static String message(final Throwable failure) {
        final String text = failure.getMessage();
        return text == null || text.isBlank() ? failure.getClass().getSimpleName() : text;
    }

    private static String loggerName(final String name) {
        return "root".equalsIgnoreCase(name) ? null : name;
    }

    private enum SystemKind {
        LOGBACK, LOG4J2, OTHER
    }

    private record LevelPlan(
        MutablePropertySources sources,
        Map<String, LogLevel> springBoot,
        Map<String, LogLevel> levels,
        Map<String, List<String>> groups
    ) {
        /** Logger to level after group expansion, in the order Boot's logging listener assigns them. */
        Map<String, LogLevel> effective() {
            final Map<String, LogLevel> effective = new LinkedHashMap<>();
            expand(springBoot, effective);
            expand(levels, effective);
            return effective;
        }

        private void expand(final Map<String, LogLevel> assigned, final Map<String, LogLevel> effective) {
            for (final Map.Entry<String, LogLevel> entry : assigned.entrySet()) {
                final List<String> members = groups.get(entry.getKey());
                if (members != null && !members.isEmpty()) {
                    members.forEach(member -> effective.put(member, entry.getValue()));
                } else {
                    effective.put(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    static final class ReloadRejected extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ReloadRejected(final String message) {
            super(message);
        }
    }

    static final class Session {
        private final ConfigurableEnvironment environment;
        private final ClassLoader loader;
        private final Path configurationFile;
        private final String explicitLocation;
        private final boolean configurationChanged;
        private final LevelPlan before;
        private final LevelPlan after;
        private final List<Path> handled;
        private final Map<String, LogLevel> snapshot = new LinkedHashMap<>();
        private final LoggerGroups loggerGroups;
        private final Map<String, List<String>> groupMembersSnapshot = new LinkedHashMap<>();
        private final Map<String, LogLevel> groupLevelsSnapshot = new LinkedHashMap<>();
        private boolean touched;
        private boolean reinitialized;

        private Session(
            final ConfigurableEnvironment environment,
            final ClassLoader loader,
            final Path configurationFile,
            final String explicitLocation,
            final boolean configurationChanged,
            final LevelPlan before,
            final LevelPlan after,
            final List<Path> dedicated,
            final List<Path> configs,
            final LoggerGroups loggerGroups
        ) {
            this.environment = environment;
            this.loader = loader;
            this.configurationFile = configurationFile;
            this.explicitLocation = explicitLocation;
            this.configurationChanged = configurationChanged;
            this.before = before;
            this.after = after;
            this.loggerGroups = loggerGroups;
            final List<Path> all = new ArrayList<>(dedicated);
            all.addAll(configs);
            this.handled = List.copyOf(all);
        }

        private static Session none() {
            final LevelPlan empty = new LevelPlan(new MutablePropertySources(), Map.of(), Map.of(), Map.of());
            return new Session(null, null, null, null, false, empty, empty, List.of(), List.of(), null);
        }

        boolean active() {
            return configurationChanged || !before.effective().equals(after.effective())
                || !before.groups().equals(after.groups()) || !before.levels().equals(after.levels());
        }

        /**
         * A logger that loses its configured level must fall back to what the logging config file (or the
         * system default) sets, which only a fresh initialization knows; assigning null cannot express it.
         */
        private boolean requiresReinitialization() {
            return configurationChanged || !after.effective().keySet().containsAll(before.effective().keySet());
        }

        /** Whether this session owns the resource, even when no level changed for the active profiles. */
        boolean handles(final Path resource) {
            return handled.contains(resource);
        }

        void apply() {
            if (!active()) {
                return;
            }
            snapshot();
            touched = true;
            if (requiresReinitialization()) {
                reinitialized = true;
                reload(environment, after.sources(), loader, configurationFile, explicitLocation);
            }
            // Boot re-applies logging.level.* after loading the config file; a reload must do the same.
            applyLevels(after);
            updateGroups();
        }

        void restore() {
            if (!touched) {
                return;
            }
            if (reinitialized) {
                reload(environment, before.sources(), loader, configurationFile, explicitLocation);
                applyLevels(before);
            }
            final LoggingSystem system = LoggingSystem.get(loader);
            for (final Map.Entry<String, LogLevel> entry : snapshot.entrySet()) {
                if (entry.getValue() != null || loggerName(entry.getKey()) != null) {
                    system.setLogLevel(loggerName(entry.getKey()), entry.getValue());
                }
            }
            if (reinitialized) {
                for (final LoggerConfiguration configuration : system.getLoggerConfigurations()) {
                    if (configuration.getConfiguredLevel() != null && !snapshot.containsKey(configuration.getName())
                        && loggerName(configuration.getName()) != null) {
                        system.setLogLevel(configuration.getName(), null);
                    }
                }
            }
            if (loggerGroups != null) {
                removeGroupsExcept(groupMembersSnapshot.keySet());
                loggerGroups.putAll(groupMembersSnapshot);
                groupLevelsSnapshot.forEach((name, level) -> loggerGroups.get(name).configureLogLevel(level,
                    (member, configured) -> { }));
            }
        }

        /**
         * Every logger's configured level, including levels adjusted at runtime (for example through
         * Actuator) that no config file declares: a re-initialization discards them.
         */
        private void snapshot() {
            if (loggerGroups != null) {
                for (final LoggerGroup group : loggerGroups) {
                    groupMembersSnapshot.put(group.getName(), group.getMembers());
                    groupLevelsSnapshot.put(group.getName(), group.getConfiguredLevel());
                }
            }
            final LoggingSystem system = LoggingSystem.get(loader);
            for (final LoggerConfiguration configuration : system.getLoggerConfigurations()) {
                snapshot.put(configuration.getName(), configuration.getConfiguredLevel());
            }
            final Set<String> names = new LinkedHashSet<>(before.effective().keySet());
            names.addAll(after.effective().keySet());
            for (final String name : names) {
                if (!snapshot.containsKey(name)) {
                    final LoggerConfiguration configuration = system.getLoggerConfiguration(loggerName(name));
                    snapshot.put(name, configuration == null ? null : configuration.getConfiguredLevel());
                }
            }
        }

        /** Keep the existing registry instance: Actuator holds a reference to it. */
        private void updateGroups() {
            if (loggerGroups == null) {
                return;
            }
            final Set<String> retained = new LinkedHashSet<>(groupMembersSnapshot.keySet());
            retained.removeAll(before.groups().keySet());
            retained.addAll(after.groups().keySet());
            removeGroupsExcept(retained);
            for (final Map.Entry<String, List<String>> entry : after.groups().entrySet()) {
                final String name = entry.getKey();
                final LogLevel level = after.levels().containsKey(name)
                    ? after.levels().get(name) : after.springBoot().get(name);
                final LogLevel previous = before.levels().containsKey(name)
                    ? before.levels().get(name) : before.springBoot().get(name);
                if (reinitialized || after.levels().containsKey(name) || after.springBoot().containsKey(name)
                    || !Objects.equals(before.groups().get(name), entry.getValue()) || !Objects.equals(previous, level)) {
                    loggerGroups.putAll(Map.of(name, entry.getValue()));
                    // Backend levels were already applied, including explicit member overrides.
                    loggerGroups.get(name).configureLogLevel(level, (member, configured) -> { });
                }
            }
        }

        private void removeGroupsExcept(final Set<String> retained) {
            final java.util.Iterator<LoggerGroup> iterator = loggerGroups.iterator();
            while (iterator.hasNext()) {
                if (!retained.contains(iterator.next().getName())) {
                    iterator.remove();
                }
            }
        }

        private void applyLevels(final LevelPlan plan) {
            final LoggingSystem system = LoggingSystem.get(loader);
            for (final Map.Entry<String, LogLevel> entry : plan.effective().entrySet()) {
                system.setLogLevel(loggerName(entry.getKey()), entry.getValue());
            }
        }
    }
}
