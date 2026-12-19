# Triumph Reload

Fast development-time code reloading for Grails 8 and Spring Boot 4.1 applications on JetBrains Runtime (JBR) 21 or 25. JBR is JetBrains' free, open-source (GPLv2+CE) OpenJDK build bundling DCEVM (`-XX:+AllowEnhancedClassRedefinition`), usable standalone with no IntelliJ IDEA required and strictly for local development `bootRun` (never for production workloads). Triumph Reload builds on JBR's class redefinition with an automatic isolated Groovy compiler worker, fail-closed Spring/Grails safety proofs, same-PID framework context rebuilds for structural changes, and built-in loopback browser live reload. JBR 21 is the authoritative default; Java 25 is supported but Triumph does not currently depend on Java 25-only features.

> **Looking for sub-second reloading on every structural change?** Check out [JRebel](https://www.jrebel.com/): its commercial class-versioning engine is built for that. Triumph Reload is free, Apache 2.0 open source: fast in-place reloads (`0.05 to 0.98 s`) for views, resources, body edits, and proven enhanced changes, and clean same-PID context rebuilds (`3.86 to 7.33 s`) when framework structure changes.

[Website](https://www.triumphreload.com) · [Documentation](https://www.triumphreload.com/docs/) · [Commercial Support](https://www.triumphreload.com/support)

For a local preview, run `./gradlew :docs-site:antora` and open `build/site/index.html`.

Use Triumph Reload during development, not for running production workloads.

## Get started

For an existing Grails 8 application, add this line to your `build.gradle` plugins block and you're ready to run:

```groovy
plugins {
    id 'com.triumphinteractive.reload' version '1.0.0-RC1'
}
```

Keep your existing Grails plugins and `repositories { mavenCentral() }`. Grails already applies the Spring Boot plugin it needs. Triumph adds the `triumph-reload-grails` dependency automatically.

For an existing Spring Boot application, keep its usual setup and Maven Central repository, and add Triumph:

```groovy
plugins {
    id 'org.springframework.boot' version '4.1.1'
    id 'com.triumphinteractive.reload' version '1.0.0-RC1'
}
```

Then run either application:

```bash
./gradlew bootRun
```

Requirements: Grails 8.0.0 or later (earlier Grails versions are not supported), or Spring Boot 4.1; Java 21-compatible classes; enhanced JBR 21 (default) or 25 discoverable by Gradle.

The plugin selects the JBR launcher, adds `-XX:+AllowEnhancedClassRedefinition` and one Triumph `-javaagent`, supplies the engine and framework adapter, and configures source roots, output paths, watch defaults, and `bootRun` auto-attach. No explicit Triumph dependency or launch wiring is needed. It doesn't change your compilation toolchain.

If Gradle can't find JBR, add the Foojay resolver to your existing `settings.gradle` plugins block for automatic provisioning:

```groovy
plugins {
    id 'org.gradle.toolchains.foojay-resolver-convention' version '1.0.0'
}
```

Keep the Gradle Plugin Portal available for plugin resolution. Select JBR 25 with `./gradlew bootRun -Ptriumph.reload.jbr-version=25`; inspect the setup with `./gradlew triumphReloadInfo`. See the [getting-started guide](https://www.triumphreload.com/docs/getting-started.html) for details.

## How it compares

In the [CPU-gated Grails 8 scale comparison](verification/results/2026-12-19-grails-hotswap-parity-3f25f77.md) (50 GORM domains, 159 sources, Windows 11, JBR 21, incremental compilation, 1 measured iteration per cell, [all 27 recorded attempts](verification/results/2026-12-19-grails-hotswap-parity-3f25f77-attempts.csv)), Triumph returned the edited HTTP 200 response in **54 to 981 ms** across all 10 edits that JBR enhanced JDWP HotSwap can apply, finishing ahead of HotSwap on **9 of 10 shared first edits** and **3 of 3 controller session saves** (12 of 13 matched comparisons):

- **In-place Groovy class edits**: controller body **509 ms** vs 723 ms (session saves **519 / 459 / 429 ms** vs 656 / 583 / 457 ms), GORM Data Service body **377 ms** vs 459 ms, additive GORM Data Service finder **981 ms** vs 1,080 ms, TagLib body **351 ms** vs 383 ms, interceptor body **337 ms** vs 387 ms, command constraint **330 ms** vs 384 ms.
- **Views & resources**: GSP body **109 ms** vs 179 ms, GSP layout **302 ms** vs 469 ms, GSP template **114 ms** vs 183 ms; i18n messages 54 ms vs **9 ms** (Triumph engine eviction took 9 ms; the remaining time is the 15 ms filesystem quiet window plus one 40 ms HTTP poll step, whereas the HotSwap driver copies the known file path directly).
- **Structural edits**: the remaining 11 scenarios (domain mapping/behavior, controller/service/taglib/interceptor signatures, UrlMappings, BootStrap, configuration, new artefacts) time out under JDWP HotSwap; Triumph applies all 21 scenarios in the same PID via incremental structural compilation and framework context rebuilds.

Older October 2026 comparison reports in `verification/results/` and `docs-site/modules/ROOT/pages/comparison.adoc` measured full Gradle compilation before incremental compilation and the Groovy compiler worker; they are retained as historical baselines rather than current results.

## Browser live reload and error overlay

When Triumph is active in Grails 8 or Spring Boot 4.1, loopback-only browser feedback is enabled by default under `/__triumph`:

- Injects `/__triumph/client.js` into HTML responses and streams reload events over `/__triumph/events` (SSE).
- Automatically refreshes open browser tabs after successful server reloads, hot-swaps `.css` stylesheets in place without a full page reload, and displays an in-browser error overlay when a save fails to compile.
- Non-loopback requests to `/__triumph/*` receive HTTP `403`. Configure with `-Dtriumph.reload.browser.enabled=false` to disable or `-Dtriumph.reload.browser.path=/custom-prefix` to change the prefix.

## Runtime and policy

Sources compile for Java 21, but every active Triumph launch requires JBR 21 or 25 with `-XX:+AllowEnhancedClassRedefinition`; JBR 21 is the default. The Gradle process itself may run on another compatible JDK because the plugin selects JBR for `bootRun` and `triumphReloadRun`. Direct launcher and framework auto-attach entry points fail with an actionable diagnostic on the wrong runtime. Merely packaging the libraries or agent is inert when reload is not enabled. Stock-JDK runs are negative controls, not supported application runtimes.

For faster startup and short edit cycles, `triumphReloadRun` and the scale sample's `runGrailsScale` default to C1 compilation (`-XX:TieredStopAtLevel=1`). Use `-Ptriumph.optimizedLaunch=false` to restore normal JVM tiering when measuring sustained application throughput. Spring Boot manages its own `bootRun` setting.

In Grails projects with at least 20 baseline sources, Triumph prepares up to two files per category (controllers, services, tag libraries, interceptors and commands) asynchronously in the background after startup so `bootRun` serves requests immediately without waiting on warmup (`-Dtriumph.reload.baselineWarmup=async`, the default; pass `sync` for deterministic benchmark startup). To skip this baseline work, set `-Dtriumph.reload.controllerBaselines=false`; setting it to `true` prepares every Groovy controller instead.

### Groovy compiler worker

By default (`-Dtriumph.reload.groovyWorker=auto`, legacy alias `-Dtriumph.reload.experimentalGroovyWorker`), Triumph automatically starts a persistent, full-tiering (C2) Groovy compiler worker JVM (`-Xmx768m`, same Java installation) on staged Groovy compiles whenever the Groovy compiler is present, the classpath has no competing/shadowing classes or manifest `Class-Path` conflicts, and the active AST transforms pass `GormTransformCertificate` verification. Pure Java projects, joint Java+Groovy batches, custom classloaders, and uncertified AST transforms fail closed to the in-process compiler with zero worker startup overhead.

- **Explicit modes**: `auto` (default, certified transforms + automatic single fresh-worker respawn if an existing worker exits mid-session, failing closed if recovery fails), `enabled` (explicit opt-in bypassing the transform certificate gate), `verify` (compiles both remotely and in-process, rejecting any difference in status, class names, source ownership, or class bytes), or `off` (always compile in-process).
- **Context rebuild survival**: unlike earlier releases, the hot C2 worker stays alive across same-PID `CONTEXT_REBUILD` when the replacement classloader is a verified Triumph loader (`GrailsReloadClassLoader` / `RestartClassLoader` / `ReloadClassLoader`) whose hidden package prefixes, URLs, and transitive manifest `Class-Path` entries have no competing definitions on the launch classpath.
- **Scope & constraints**: the worker receives the launch classpath (excluding `published`, audited for competing classes, symlinks, and manifest `Class-Path` reintroduction) and selected Grails, encoding, and locale properties. Transforms that depend on custom application JVM state should use `-Dtriumph.reload.groovyWorker=off`.
- **Verification flags**: `-Ptriumph.verifyGroovyWorker=true` enables the two-compiler check on `:verification-runner:proveScaleReloads`; `-Ptriumph.comparisonGroovyWorker=true|false` controls worker usage on `:verification-runner:proveScaleComparison` (which defaults to `sync` warmup for deterministic timing).

Enhanced redefinition is deny-by-default before mutation. Four framework policies cover an already-instantiated, plain, unproxied Java Spring or Grails service, and a uniquely resolved, already-instantiated, direct, plain, unproxied Java `@RestController` singleton. The Spring plain-singleton policy also accepts a class annotated exactly `@Component` under the same gates as exactly `@Service`: one already-instantiated singleton, no AOP proxy, and no factory bean; `@Repository` and mixed annotations remain denied. Within those gates, arbitrary counts and mixtures of unannotated field, method, and constructor member changes are eligible, including instance and static members, arbitrary field types, method parameters, non-void returns, and void returns. Changed annotated members are denied. Class name, superclass, interfaces, class flags and annotations, nest metadata, permitted subclasses, records, and declaration metadata must remain unchanged. These are Triumph framework restrictions, not a claim that every change accepted by JBR is safe for a framework.

JetBrains Runtime's DCEVM implementation supplies structural class evolution and preserves existing object identity and compatible field state. Newly added fields on existing instances begin with JVM default values; incompatible field changes can lose values. Constructors and class initializers are not rerun for existing instances, active frames can continue old method bodies, and superclass changes are only partially supported by JBR and are routed by Triumph to framework rebuild because the policy requires an unchanged superclass. Triumph supplies the watcher, incremental compiler, deny policy, framework cache refresh, and context-rebuild decisions. It does not copy or bundle HotswapAgent or Grails `gragent`, and the plugin still attaches Triumph's own `-javaagent`.

Every structurally changed class in a batch must independently satisfy one of the four supported framework policies; body-only companion classes may remain in the same atomic redefine batch without separate framework approval. A structural class that matches no supported policy makes the enhanced request fail closed. Denied and unproven cases include proxies or AOP, controller factories, uninstantiated lazy or ambiguous controller registrations, named or additionally annotated controllers, controllers outside the explicit plain Java `@RestController` policy, configuration, Groovy structural changes, GORM association and identity changes, structural Java TagLib changes, commands, structural interceptor changes, and structural shapes outside the documented member-only policies. Groovy interceptor body-only reload is separately proven on the 50-domain fixture through standard `IN_PLACE` redefinition; it is not an enhanced-allow policy. Java TagLib body-only reload is separately proven through standard `IN_PLACE` redefinition with the same PID, lookup identity, and TagLib identity; it is not an enhanced-allow policy. TagLib-driven rendered GSP is proven on the same in-place path: `/taglib` reports `gsp=taglib-v1` then `gsp=taglib-v2-body` from `<triumph:evidence/>`. GORM domain behavior changes and adding a persistent `String reloadMarker` property apply through same-PID `CONTEXT_REBUILD` via `GrailsApp.run`; after the mapping edit, `/domain` reports `properties=name,reloadMarker,version` over HTTP. The mapping path uses a fresh GORM AST domain in a nested `RestartClassLoader`, copied into Hibernate `CLASSLOADERS`, with application packages hidden from the warm parent and the replacement loader pinned as TCCL and Spring's context classloader. Each domain batch closes the previous Hibernate/GORM before replacement registration because `GormEnhancer` is a JVM-static registry keyed by entity class name. This brief exclusive handoff is not overlapping failover, in-place GORM identity, connector transfer, in-flight preservation, zero-downtime, Plugin Portal, or JVM restart. The H2 create-drop sample does not establish schema migration.

Spring context replacement reloads Boot ConfigData (`application.yml` or `.properties` and active profiles) into a fresh environment while keeping command-line, system-property, and environment-variable precedence. If replacement fails, recovery uses the previous configuration rather than the failed candidate's values.

Spring watches `.html`, `.htm`, `.css`, `.js`, and common static asset extensions by default and publishes changed resources as loose files. For changed `.html` files, it reflectively calls `clearTemplateCache()` on singleton beans that expose it.

With `triumph.reload.attach=auto` enabled before Spring Boot startup, Triumph installs generation-fenced caches in standard Spring MVC resource chains before publishing their handler-mapping beans. Content-versioned URLs and transformed resources are invalidated on publication or rollback, including in-flight cache misses. Resource identity provenance prevents an old resolved resource from repopulating a refreshed transformer cache. Static, inspectable AOP handler targets are decorated at startup; opaque or dynamic handler proxies fail closed before publication. Caching chains not decorated during initialization (including unsupported custom caches or caching component subclasses/proxies) fail resource eviction closed before output changes; Triumph never rewrites live handlers' final cache fields. Manual context factories must arrange equivalent pre-publication initialization or leave resource-chain caching disabled.

A structural reload recompiles the changed source, its transitive subclasses, and sources whose published classes reference any of those classes when that set can be proved. Field additions with an unchanged hierarchy use the same closure only for non-static instance fields that cannot shadow an inherited field, property, accessor, method, or member type. Static field/property additions, inherited-name collisions, unknown ancestor evidence, and superclass/interface changes require whole-application compilation because inherited calls and inlined member-type constants can omit their source qualifier from bytecode. Named static imports from related application classes also select their importing sources; unrelated library imports, such as `HttpStatus`, do not expand the set. It still compiles the whole application when the reference index is unavailable, the batch is not Groovy-only and the handler will not force a rebuild, a compile-time constant changes or inherited constants may be rebound, a domain shape changes, a member is removed or its signature/access changes, a class disappears, ownership or a static import owner is unknown, a related static wildcard import can bind new members, source literals cannot be scanned safely, the subset compile fails, or dependent expansion exceeds three rounds. Failed dependency compilation vetoes publication and context rebuild. `-Dtriumph.reload.fullStructuralCompile=true` forces the whole-application compile. The reported source count and compile milliseconds describe the authoritative compilation, excluding its discarded shape-preview compile; end-to-end reload time still includes preview work.

Known compilation limit: multiple top-level classes in one Groovy source prevent reuse of the published baseline and cause two whole-application startup compilations. Keep one top-level class per file as a workaround. The retained October 21/22 Grails comparisons predate owner-aware static-import selection and compiled the whole application for structural edits; they do not measure the narrower selection described above.

Triumph tracks the bytes it defined or successfully redefined each class from, independently of IDE or external-build output. Debugger HotSwap or another agent's redefinition makes that class rebuild once on its next edit. Class-file transformers must be deterministic.

Reload compilation detects the published classes' compiler settings once, separately for javac and groovyc using the `SourceFile` attribute: named `MethodParameters` for `-parameters`, `LocalVariableTable` for `-g`, and the class-file version for `--release` (default 21). It uses `-proc:none` only when the reload classpath has no annotation-processor service; processors supplied only through Gradle's `annotationProcessor` configuration, such as Lombok, do not run during reload compilation.

The watcher uses a monotonic quiet-period deadline and polls for the shorter of its poll interval and remaining quiet period, delivering a batch about 75 ms after the last event by default. A lone Grails view or message bundle can settle after 15 ms if the file is nonempty and its stamp stays unchanged. Set the JVM property `-Dtriumph.reload.fastResources=false` to retain the full wait. For generators that pause between writes, increase the Gradle extension’s `quietPeriod` to keep those writes in one batch. Directory matching for classification and watch exclusions is relative to the project or source tree, so checkout ancestors named `gradle`, `static`, `public`, or `build` do not affect reload decisions.

Watcher overflow and root-marker batches rescan sources against committed content, include deleted sources and existing watched resources, and use the normal compile, publish, and recovery transaction. Missing source roots or compilation failure leave the batch unapplied; resources deleted during an overflow window are not detected.

Grails body-only in-place reloads no longer call `GrailsApplication.refresh()`; only structural or newly created artefacts that remain in place do. If the Grails context bootstrap is interrupted, it waits for the candidate to finish before recovery and preserves the interrupt flag; `grails-app/utils` is now a watched Grails source root.

When Triumph Grails reloading is active, it disables Grails' native development compiler/plugin watcher before creation, avoiding competing class loaders and bean replacement. Set `-Dtriumph.reload.grails.native-reload=keep` to opt out (competing reloaders can leave HTTP behavior stale). Grails 8.0.0 has no public pre-start disable API: Triumph's early Spring run listener uses its agent to replace only `GrailsApp.enableDevelopmentModeWatch` with a no-op, and fails startup if that hook cannot be matched. Merely adding the adapter remains inert. The development environment and GSP recompile-on-refresh stay enabled; Triumph handles its configured GSP/i18n resource eviction and configuration context rebuilds, then dispatches plugin `watchedResources` `onChange` and `application.groovy` `onConfigChange` after publication. Plugins do not compile, artefacts Triumph already refreshes are not notified again, and a plugin refresh failure fails the reload. Files outside Triumph's watched roots are still lost. Keeping the native watcher is not an isolation guarantee.

## Measured evidence

The [retained results manifest](verification/results/README.md) links the four October Grails comparison reports and CSVs. The [comparison page](docs-site/modules/ROOT/pages/comparison.adoc) describes the timing boundaries and measured limitations. Superseded Spring and engine reports are not part of this public evidence set.

Tier 1.5 is not claimed to be universally faster than Tier 2. Its demonstrated value is applying a narrow structural change while preserving the proven process and bean identity. A context rebuild replaces application singletons and does not preserve service identity. Tier 1 is not a like-for-like DevTools comparison because it redefines in place.

## Verification

The public finite runner requires enhanced JBR 21 or 25 and reports 28 validated rows: twelve identity-preserving enhanced-allow HTTP proofs, two TagLib proofs (body-only identity and TagLib-driven rendered GSP), five build/engine/benchmark rows, and nine context-rebuild characterizations. Twenty-four rows exercise the required JBR runtime:

```bash
./gradlew proveReloads
```

The task is opt-in and is not part of `test`, `check`, or `build`. Missing JetBrains Runtime is a failure of these proof tasks, not a skip.

The recorded 2026-10-21 Grails 8.0.0/JBR 21 Windows run passed 28/28 public proofs and 8/8 scale proofs. These are local execution results, not green hosted CI or a guarantee for every run; `COMPATIBILITY.md` also retains the earlier 2026-09-24 failures.

The Grails application has a separate opt-in suite:

```bash
./gradlew proveScaleReloads
```

That run starts [`samples/grails-scale`](samples/grails-scale/README.md) and edits controller, GORM Data Service, domain, GSP, TagLib, interceptor, i18n, and UrlMappings layers. Verified outcomes: in-place for Groovy controller/service/taglib/interceptor bodies plus GSP and i18n; same-PID Grails context rebuild for GORM mapping, UrlMappings, and BootStrap. BootStrap is not part of the 28-row surgical suite.

```bash
./gradlew proveScaleComparison
```

The comparison measures 21 edits across Triumph, Grails native reload, JBR enhanced JDWP HotSwap, and Spring Boot DevTools. The [application README](samples/grails-scale/README.md#measured-on-this-fixture) links all four 2026-10-21/22 reports and CSVs, with methodology and native-comparison caveats. The September comparisons are superseded historical observations.

The portable Java verification surfaces are available through the isolated runner module. They do not launch or alter application bootstrap paths. `stock` is a negative control for structural rejection on non-JBR Java 21. The required public `run` discovers enhanced JBR, verifies broad member evolution through the real engine, and checks tracked publication files. Missing JBR is a failure; the legacy `--allow-missing-jbr` switch remains only for an explicitly partial diagnostic run.

```bash
./gradlew :verification-runner:test
./gradlew :verification-runner:run --args="discovery --allow-missing-jbr"
./gradlew :verification-runner:run --args="stock"
./gradlew :verification-runner:run --args="run"
./gradlew :verification-runner:run --args="privacy"
```

See `verification/README.md` for its exact scope, `COMPATIBILITY.md` for executed configurations, and `ARCHITECTURE.md` for the deny policy.

The GitHub Actions workflow uses Temurin only to run Gradle, then uses the Foojay configuration to provision required JBR 21 and JBR 25 for plugin launch tests on listed supported hosted images. Stock Java is retained only for the negative control. Platforms where hosted JBR provisioning has not been verified are explicitly marked and exclude the Gradle plugin functional suite rather than silently substituting stock Java. Hosted jobs remain candidate lanes until retained execution evidence exists.

`samples/tcp-failover-proxy` is a JDK-only external reverse proxy characterization. `TcpFailoverProofTest` verifies that the public loopback port stays bound while new HTTP connections move to the replacement backend. It is not Grails zero-downtime, same-process connector transfer, or in-flight preservation.

The public runner executes Grails denial characterizations on required JBR 21 by default or supported JBR 25 by explicit override. Structural Java `@TagLib`, interceptor, command, Groovy service, URL mappings, mapped configuration, GORM domain behavior and persistent-property mapping, and same-port changes require `CONTEXT_REBUILD applied=true` with `VERDICT=CONTEXT_REBUILD_REQUIRED`. The public `proveReloads` GORM domain row validates both behavior and mapping variants: after adding `String reloadMarker`, `/domain` reports `properties=name,reloadMarker,version` over HTTP in the same PID. Separately, Java TagLib body-only reload is proven through standard `IN_PLACE` redefinition with the same PID, lookup identity, and TagLib identity, not an enhanced-allow policy. TagLib-driven rendered GSP is proven on that same in-place path (`gsp=taglib-v1` then `gsp=taglib-v2-body`). Batches containing domains, services, controllers, TagLibs, interceptors, or commands close the previous Hibernate/GORM before replacement registration because `GormEnhancer` is JVM-static and keyed by entity class name. URL mapping batches also require exclusive handoff because mapping discovery is not isolated across overlapping contexts. These are brief exclusive handoffs, not overlapping failover, in-place GORM identity, connector transfer, in-flight preservation, zero-downtime, Plugin Portal, or JVM restart. The H2 create-drop sample does not establish schema migration. The same-port proof disables the holder and remains a brief close-then-start handoff, not zero-downtime, connector transfer, or a proxy. Only batches requiring neither exclusive GORM nor exclusive URL mapping handoff can use same-process overlapping loopback failover when a positive `--server.port` is supplied and the holder is enabled: Grails binds internally on loopback, a `GrailsLoopbackPortHolder` keeps the original public loopback port, and replacement starts before the previous context is closed. The sample `Application.main` path is unit-proven and HTTP-proven on JBR 25.0.3 (the public `proveReloads` loopback-failover row, same PID, `PUBLIC_PORT_BOUND=true`). Auto-attach overlapping is unit-tested; it is not a separate HTTP row. The holder is used only when `server.address` is unset or `127.0.0.1`; any other bind address keeps close-then-start. It is not connector transfer, in-flight preservation, or zero-downtime.

## License

Copyright 2026 Triumph Interactive, Inc.


Licensed under the Apache License, Version 2.0. See [LICENSE](LICENSE).

Commercial support is available from [Triumph Interactive](https://www.triumphreload.com/support).
