# Changelog

> For Grails 9 / Spring Boot 4.2 / Groovy 6, see the `2.0.x` branch.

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
