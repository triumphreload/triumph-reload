# Changelog

> For Grails 9 / Spring Boot 4.2 / Groovy 6, see the `2.0.x` branch.

## 1.0.0 (2026-12-24)

- First general-availability release of the `1.0.x` line for Grails `8.0.2` / `8.1.1` (Groovy `5.1.4` / `5.1.5`) and Spring Boot `4.1.3` / `4.1.4` on enhanced JetBrains Runtime (JBR) 21 or 25.
- Promoted `1.0.0-RC5` to `1.0.0` GA after confirming Grails `8.0.2` / `8.1.1`, Spring Boot `4.1.3` / `4.1.4`, Groovy `5.1.4` / `5.1.5`, ASM `9.11.1`, and JNA `5.19.1` remain the latest published patches on Maven Central.
- Fixed a JBR 25 `ClassCircularityError` on `jdk/internal/vm/ContinuationSupport` when `ClassBytesCache` or `DefinedClassBytes` drained its first enqueued `ReferenceQueue` entry, by pre-warming the non-empty `ReferenceQueue.poll()` path before registering the agent transformer and guarding nested `ReferenceQueue.poll()` calls during class transformation.
- Stabilized `SourceWatcherTest` follow-up edits on returned and late source roots, drained pending class-bytes caches in `DefinitionLoadingProbe`, and switched `DefinitionLoadingProbe` scaling checks to per-thread CPU time to ignore OS preemption on shared CI runners.

## 1.0.0-RC5 (2026-12-23)

- Published CPU-gated 2026-12-23 scale benchmarks across all 21 Grails 8 edits and the 3-save controller session (`0.06 to 1.33 s` resources/in-place/enhanced, `4.02 to 5.97 s` same-PID context rebuilds; 20 of 21 faster than Spring Boot DevTools including all 11 structural/config edits) plus the 11-edit Grails 9 snapshot.
- Updated GitHub Actions workflow pins across all workflows (`actions/checkout` `v7.0.1`, `actions/setup-java` `v6.3.0`, `actions/setup-node` `v7.2.0`, `actions/upload-artifact` `v7.0.2`, `gradle/actions/setup-gradle` and `wrapper-validation` `v6.5.0`).

- A literal edit in a Grails service or tag library that runs only during requests reloads in place again when the application is compiled with classic Groovy call sites, the Grails default. Since `1.0.0-RC3` it rebuilt the context.
- Spring Boot context rebuilds now run the application's own `main` method and `SpringApplication` again instead of refreshing a bare context. `@Scheduled` methods, eager beans, `ApplicationArguments`, runners, initializers, and extra sources keep working after a rebuild, and WebFlux applications rebuild with a reactive context.
- Beans are no longer forced lazy during a Spring rebuild. Set `-Dtriumph.reload.spring.lazyInitialization=true` to opt in; `@Lazy(false)` and `LazyInitializationExcludeFilter` are honored.
- Grails rebuilds load classes from dependency jars and included projects that share a package prefix with the application. Deleted application classes still fail to load, also when a parent class loader doesn't tell where a class comes from.
- The Groovy compiler worker reports why it failed. In `auto` mode it falls back to in-process compilation instead of failing every later save. Its timeout and heap are configurable.
- `enabled` and `verify` fail a Groovy-only save when the worker can't be used, instead of silently compiling it in-process. The timeout includes starting the worker JVM.
- A Spring rebuild that doesn't become ready is cancelled after `triumph.reload.spring.startupTimeoutSeconds` (default `300`). `System.exit` during a rebuild ends the JVM instead of blocking it. An application that `main` starts on another thread is stopped before it has a context.
- A cancelled Spring rebuild closes its context even while a runner that ignores interrupts still blocks, so the previous application gets its port back. Further applications that a replacement starts on other threads are closed together with it. A context that is still being refreshed is stopped at once and closed as soon as its refresh returns.
- Beans of the first Spring context are destroyed with that application's class loader as the thread context class loader.
- Losing one source root no longer stops watching the others. Roots that are missing at startup, deleted, recreated, or quickly replaced are picked up when they appear.
- Deleting a directory or a watcher overflow reloads only files whose content changed, so an unchanged `application.yml` no longer causes a context rebuild. Directories created during an overflow are watched, and changes in the remaining roots apply while another root is missing.
- Symbolic links and Windows directory junctions in source roots are never followed when files are watched, compared, compiled, or published. A source that becomes one while it is compiled fails that reload instead of being read.
- A resource that changes or disappears while it is published is compared with the content that was really published, so no stale copy stays in the runtime output.
- Groovy sources are recognized in any case, for example `Example.GROOVY`, also by the strict modes of the compiler worker.
- Class and Grails resource publication wait for short Windows file locks. A backup file that can't be deleted after a successful reload is a warning, not a fatal state.
- The Grails port holder keeps accepting connections after a transient `accept` failure.
- The documentation explains multi-project builds: Triumph watches only the project that applies the plugin, so a change in a sibling project needs a `bootRun` restart.
- Browser live reload no longer occupies a request thread for every open tab, so open tabs can't block a server with few threads anymore. It writes through the nonblocking servlet API: a tab that stops reading holds no thread, delays no other tab, and is disconnected after 32 unsent events. If a filter or the container supports asynchronous requests but not nonblocking writes, a stalled tab holds a background thread of its own. Only without support for asynchronous requests does a tab still occupy a request thread.
- Closing the browser streams at shutdown takes at most about two seconds, even when a write or a completion callback is stuck.
- `triumphReload.additionalWatchedExtensions` (system property `triumph.reload.additionalWatchedExtensions`) watches further file types, such as `json`, `sql`, or `txt`. The default extensions are unchanged and now documented: `java`, `groovy`, `gsp`, `gson`, `properties`, `yml`, `yaml`, `xml`, `html`, `htm`, `ftlh`, `ftl`, `mustache`, `peb`, `css`, `js`, `png`, `jpg`, `jpeg`, `gif`, `svg`, `ico`, `woff`, `woff2`, `ttf`, and `map`. `triumphReloadInfo` prints the resulting list, including one that is set as a system property on `bootRun`.
- A later `-XX:-AllowEnhancedClassRedefinition` is no longer mistaken for enabled enhanced class redefinition, because the effective JVM option is checked.
- The agent's record of live class bytes evicts the least recently used class when it is full, instead of an arbitrary one that could be the newest.
- Removed the measurement-only `ComponentSetHasher`, `ClasspathHasher`, `BeanDefinitionCache`, and `BeanDefinitionSnapshot` from `triumph-reload-spring`, together with the `triumph.reload.measure-snapshot-cache` property and the two `ContextRebuilder` constructors that took a cache. `new ContextRebuilder()`, `RebuildRequest`, and `RebuildResult` are unchanged.
- CI also verifies Spring Boot `4.1.4` and Groovy `5.1.5` for all modules except Grails, and runs all module tests on Grails `8.1.1`.
- The 14 transform and extension JARs of Groovy `5.1.5` are certified, so Grails applications that select it keep the compiler worker in `auto` mode (203 distinct distributions).
- `verifyCompatibility` rejects a Groovy version other than the configured one.
- The Maven Central check before a plugin release covers all eight published modules, including `triumph-reload-browser`.
- `bootRun` and `triumphReloadRun` put the Triumph agent before every other `-javaagent`, including the agents of the build script and of the IDE debugger. Before, those started first, the agent then distrusted the startup, and every class edit rebuilt the context. The task fails if another `-javaagent` still precedes the Triumph agent. The order is judged as the JVM is launched (`jvmArgs` first, then the arguments of `jvmArgumentProviders`), and it also holds when a `doFirst` action of the build script or of the IDE prepends an agent or replaces the `jvmArgs`. If a `doFirst` action that was registered before the plugin was applied changes the agents after that check, the task fails instead of starting the application. That also holds when such an action removes the JVM argument providers of the task (`jvmArgumentProviders.clear()`, `setAllJvmArgs(...)`): the agents are checked once more directly before the JVM starts.
- An agent in a JVM argument file (`@file` in `jvmArgs` or in a JVM argument provider) is ordered and checked like an agent of the task. The plugin reads the file as the `java` launcher does. `bootRun` fails if the file can't be read, names another argument file, or can be read in more than one way (a quote that isn't closed, a `#` directly behind an argument). A file without an agent, for example one with `-Xmx512m`, changes nothing.
- The startup messages of the agent and of the plugin name an agent by its jar and a JVM option by its name. They no longer repeat agent options, system property values, or the command line of the application, which can hold credentials. The same texts reach reload results and browser events.
- The compiled classes are certified only when every compile task of the build (`compileJava`, `compileGroovy`) ran or was up to date, from the build cache, or without sources, and at least one had sources. If a compile task is skipped (`enabled = false`, a false `onlyIf`) or excluded (`-x`), the classes can be older than the sources, so the record is removed and the engine compiles its own startup baseline. The record of an earlier build is removed too when no compile task of the build runs at all, as with `classes -x compileJava` in a Java project.
- The compiled classes are not certified when a compile task has `failOnError = false` (`options.failOnError`, or `groovyOptions.failOnError` for Groovy), because Gradle then reports a failed compilation as a success. That also holds when a build script sets the option in an action of the task (`doFirst { options.failOnError = false }`), also with the configuration cache, where the configuration of the task is not read again. Each compile task records in `build/tmp/triumphReload/<task>.strictness`, a declared output of the task, whether its compiler failed on errors. Classes that are up to date or restored from the build cache are therefore certified only when such a compiler produced them. An incremental compilation keeps the classes of the sources that did not change, so after a compilation with `failOnError = false` the classes are certified again only once the task compiled every source with a compiler that fails on errors: after `clean`, or after a change of the task or of its compiler arguments, when Gradle removes its outputs first. If the record of a strict compiler no longer holds and its file can be neither replaced nor removed, for example because another process holds it, the compile task fails instead of leaving that record for a later build. The compile tasks run once more after the upgrade, because they have new actions and a new output.
- The compilation record follows a build directory that the build script changes after it applied the plugin (`layout.buildDirectory = ...`), for the tasks that write it, for `bootRun`, and for `clean`.
- An empty entry in the plain `triumph.reload.source-roots` property (`/app/src;;/app/resources`) is skipped. Before, it stood for the working directory in some components and was dropped in others. A value without any root, such as `;;;` or only spaces, counts as not set, so the Grails run listener no longer takes over the reloading for it.
- When the agent distrusts the startup, for example because `JAVA_TOOL_OPTIONS` adds an agent, its message names the cause, `bootRun` warns before the application starts, and the result of every reload that had to rebuild the context for it repeats the reason.
- The record that certifies the compiled classes for the engine moved from the class output (`.triumph-reload-provenance`) to `build/tmp/triumphReload/compilation.provenance`, so no `jar`, `bootJar`, or `war` contains it, and the class output has no file that the compiler did not write. Archives also never take a record that an earlier version left in the class output.
- A task that rewrites a source between the capture and the compilation, such as a formatter, no longer fails `classes`. The classes are then not certified, and the engine compiles its own startup baseline.
- `triumphReload.enabled = false` removes a compilation record of an earlier build.
- A configuration file (`yml`, `yaml`, `properties`, `xml`, `json`, `toml`) in a `static`, `public`, `templates`, `views`, or `assets` directory rebuilds the context instead of being only published. Message bundles are unaffected. So are `java` and `groovy` sources: the engine compiles them wherever they are, before it classifies the remaining files as resources.
- A file that changes continuously can no longer postpone a reload forever: a batch of changes waits at most ten quiet periods (750 ms by default).
- An `InternalError` of the JVM during class redefinition is reported as a failed reload that restores the class output, instead of ending the reload as a fatal error.
- The agent prints one warning when its history of defined class names is full (50,000 names of one class loader). Classes that the loader defines later rebuild the context on their first edit.
- A source root whose path contains a semicolon is passed to the application intact (`triumph.reload.source-roots.encoded`). The plain `triumph.reload.source-roots` property is still read.
- CI runs the Grails JBR test with every `-Ptriumph.jbrTests=true` build, and the agent, engine, and Grails JBR tests also on JBR 25 (`-Ptriumph.jbrTestVersion=25`).

## 1.0.0-RC4 (2026-12-21)

- Bumped the `1.0.x` baseline to **Grails 8.0.2** and updated the `8.1.x` CI lane to **Grails 8.1.1** (aligned on Spring Boot `4.1.3`, Groovy `5.1.4`, ASM `9.11.1`, Jackson `3.2.4` / `2.22.4`), certifying 52 core Grails `8.0.2` and `8.1.1` AST transform provider JAR digests in `certified-distributions.txt` (189 total distinct distributions, 5 `grails-core` hashes).
- Hardened plain-Java Grails enhanced reload (`IN_PLACE_ENHANCED`):
  - Uses `presentedSources` on `IN_PLACE_ENHANCED` notifications so unchanged joint-compile sibling classes are not reported as changed artefacts.
  - Adds fail-closed post-redefinition verification for plain-Java Grails `@Service` and `@RestController` singletons (closing constructor, setter, static-state, SpEL/placeholder, factory, `FactoryBean`, nested-definition, and consumer capture paths).
- Stabilized `DefinitionLoadingTest` (`10k` vs `20k` definitions) and fixed Tomcat 11 deprecation warnings in `BrowserFeedbackTest` on Spring Boot `4.1.3`.

## 1.0.0-RC3 (2026-12-20)

- Bumped the `1.0.x` baseline to **Grails 8.0.1**, **Spring Boot 4.1.3**, and **Groovy 5.1.4** (retaining Grails `8.1.0` CI coverage and certifying 26 Grails `8.0.1` AST transform provider JAR digests in `certified-distributions.txt` alongside `8.0.0` and `8.1.0`).
- Updated `TriumphReloadPlugin` to recognize both `org.apache.grails.gradle.grails-app` and `org.apache.grails.gradle.grails-web`, ensuring Grails web applications automatically configure `framework: grails`, `triumph-reload-grails`, and `build/classes/groovy/main`.
- Backported fail-closed safety hardening from `2.0.x`:
  - `JacksonEnhancedRedefinitionPolicy`: hardened retained-state inspection across `BeanProperty$Std`, `JsonValueSerializer$JsonValueProperty`, `MapProperty`, `ConcreteBeanPropertyBase._metadata`, `BeanPropertyWriter._internalSettings` / `_contextAnnotations`, `AnnotatedMember._typeContext`, `AnnotationMap` / `AnnotationCollector` proxies, `JavaType` value/type/content handlers, `MapperConfig` (`CacheProvider`, `BaseSettings._nodeFactory`, `GeneratorInitializer`), and `BufferRecycler` slot-pool support.
  - `StagedGroovyWorker` / `ReloadEngine` / `IsolatedBaselines` / `FinderBaseline`: forwarded and snapshotted Grails and Groovy compiler properties across worker reuse, speculative compiles, and baselines, with a permanent divergence fallback for static-initialized Groovy properties anchored against JVM launch `-D` arguments.
  - `GrailsCommandConstraints` / `GrailsRequestExecution`: strict operand and descriptor validation, `ConstantDynamic` rejection, bidirectional `mayRetainValue` checks, per-instruction classic call tracking, and Groovy `invokedynamic` / classic `ICONST_0..5` support.
- Stabilized `DefinitionLoadingTest.recorderScalesLinearlyForDirectoryBackedDefinitions` on hosted CI runners and codified the latest-patch policy for supported Grails minors.

## 1.0.0-RC2 (2026-12-19)

- Added full Grails 8.1.0, Spring Boot 4.1.3, Groovy 5.1.4, and Jackson 3.2.4 compatibility alongside Grails 8.0.0:
  - Verified Grails 8.1.0 AST-generated `$defaultDatabindingWhiteList` and `$legacyDatabindingWhiteList` fields via zero-`<clinit>` bytecode provenance in `GrailsCommandConstraints`.
  - Updated `JacksonEnhancedRedefinitionPolicy` inventories for Jackson 3.1.8+ (`NioPathDeserializer`) and Jackson 3.2.4 (`ObjectArraySerializer$TypeIdCheck`).
  - Certified 40 core Grails 8.1.0 and Groovy 5.1.4 AST transform provider JARs in `certified-distributions.txt` and added a dedicated Grails 8.1.0 CI lane.
- Relaxed `bootRun` runtime validation in `TriumphReloadPlugin`:
  - Permits duplicate `-XX:+AllowEnhancedClassRedefinition` flags when already configured in `bootRun.jvmArgs`.
  - Automatically permits IntelliJ IDEA debugger and runtime agents (`debugger-agent*.jar`, `idea_rt*.jar`) alongside the plugin-owned Triumph agent, adds explicit opt-in `triumphReload.allowThirdPartyAgents = true` (`-Ptriumph.reload.allow-third-party-agents=true`) for non-competing agents, and continues rejecting competing reload agents (`jrebel`, `springloaded`, `hotswap-agent`, `gragent`, duplicate `triumph-reload-agent`) and `-XX:HotswapAgent*`.
- Added the `skills/triumph-reload-setup/SKILL.md` Agent Skill (SkillsJars-compatible) and copy-paste coding agent setup prompt across the docs and README.
- Centralized dependency and plugin versions in `gradle.properties` and upgraded the Gradle wrapper to 9.9.4.

## 1.0.0-RC1 (2026-12-19)

- Initial development-time reload engine with source watching, incremental compilation, bytecode safety analysis, and a Java instrumentation agent.
- Tiered reload policies and framework adapters for Spring Boot 4.1+ and Grails 8.0.0+ on enhanced JetBrains Runtime (JBR) 21 (default) or 25; earlier Grails versions are not supported.
- Automatic isolated C2 Groovy compiler worker (`auto` default on certified Grails 8 and Groovy 5 AST transforms) with asynchronous startup baseline warmup, context-rebuild survival, and externalized `certified-distributions.txt` manifest.
- Built-in loopback-only browser live reload, CSS hot-swap, and compile-error overlay served under `/__triumph` (HTTP 403 for non-loopback requests).
- Gradle plugin (`com.triumphinteractive.reload`) for consistent artifact resolution, JBR toolchain selection, and reload-enabled `bootRun` launches.
- Exclusive Triumph ownership of Grails development reload by default, with `-Dtriumph.reload.grails.native-reload=keep` as an opt-out.
- Maven Central and Gradle Plugin Portal publication configuration with sources, Javadoc, metadata, and in-memory release signing.
- CPU-gated 50-domain, 159-source Grails 8 scale benchmarks (21 of 21 scenarios applied in the same PID: 0.05 to 0.98 s on in-place and view edits, 3.86 to 7.33 s on structural and config same-PID context rebuilds).
