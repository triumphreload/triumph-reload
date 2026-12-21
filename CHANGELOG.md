# Changelog

## 2.0.0-M2 (2026-12-21)

- Hardened plain-Java Grails enhanced reload (`IN_PLACE_ENHANCED`):
  - Uses `presentedSources` on `IN_PLACE_ENHANCED` notifications so unchanged joint-compile sibling classes are not reported as changed artefacts.
  - Adds fail-closed post-redefinition verification for plain-Java Grails `@Service` and `@RestController` singletons (closing constructor, setter, static-state, SpEL/placeholder, factory, `FactoryBean`, nested-definition, and consumer capture paths).
- Stabilized `DefinitionLoadingTest.recorderScalesLinearlyForDirectoryBackedDefinitions` (`10k` vs `20k` definitions) on hosted CI runners.

## 2.0.0-M1 (2026-12-20)

- First milestone on the `2.0.x` line supporting **Grails 9.0.0-M1**, **Spring Boot 4.2.0** (Spring Framework 7.1), **Groovy 6.0.1**, and **Jackson 3.3.1** on JetBrains Runtime (JBR) 21 or 25 (for Grails 8 / Spring Boot 4.1 / Groovy 5 applications, continue using the `1.0.x` line):
  - Updated `JacksonEnhancedRedefinitionPolicy` for Jackson 3.3.1 (`BufferRecycler` `_slots[_poolSlot]` pool layout, `PatternDeserializer`, `ThrowableDeserializer$StdPropNames` `ViewMatcher` inspection, `JsonValueSerializer$JsonValueProperty` inherited `BeanProperty$Std` and `_enclosing` inspection, fail-closed handling for retained `MapSerializer$ChainedMapProperty`, and removal of `MethodProperty$SetterHolder` and `BeanPropertyWriter$GetterHolder`), added an explicit `:triumph-reload-engine:jackson331Test` lane wired into `check`, and updated tests for Spring Framework 7.1 `MultipartHttpMessageConverter`.
  - Extended `GrailsCommandConstraints` and `GrailsRequestExecution` to verify Grails 9 / Groovy 6 `invokedynamic` (`IndyInterface.bootstrap`) bytecode for command constraints, controller `render` / exception-handler wrappers, and interceptor `request` attribute calls alongside classic call-site bytecode.
  - Audited and certified 41 Grails 9.0.0-M1 and Groovy 6.0.1 AST transform, extension module, and factory provider JARs in `certified-distributions.txt` (including `grails-xml`, `grails-data-hibernate7-core`, and `groovy-macro`).
  - Forwarded audited Grails 9 compiler system properties (`protectSqlInjectionAttacks`, `grails.compile.artefacts.closures.convert`, `grails.compile.artefacts.*.static`, `grails.taglib.warnDeprecatedClosures`, `grails.gorm.defaultIdType`, `grails.autoconfigure.exclude.liquibase`, `grails.isolated.build`, `grails.version`, `grails.beans.dsl.dumpdir`) into the isolated C2 Groovy compiler worker (`StagedGroovyWorker`) and automatically retire/respawn the worker whenever that property snapshot changes.
  - Updated `TriumphReloadPlugin` to recognize both `org.apache.grails.gradle.grails-app` and `org.apache.grails.gradle.grails-web` so Grails web applications automatically configure `framework: grails`, `triumph-reload-grails`, and `build/classes/groovy/main`.
  - Updated build dependencies to ASM `9.11.1` and JUnit `6.1.3`.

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
