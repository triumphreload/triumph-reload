# Changelog

> For Grails 9 / Spring Boot 4.2 / Groovy 6, see the `2.0.x` branch.

## Unreleased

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
