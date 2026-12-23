# Triumph Reload

Fast development-time code reloading for **Grails 8 & 9** and **Spring Boot 4.1 & 4.2** applications on JetBrains Runtime (JBR) 21 or 25.

| Triumph Reload line | Target frameworks | Current version |
| --- | --- | --- |
| `1.0.x` | Grails `8.0.2` / `8.1.1` (Groovy 5.1) or Spring Boot `4.1` | `1.0.0-RC4` |
| `2.0.x` | Grails `9.0.0-M1` (Groovy 6.0) or Spring Boot `4.2` | `2.0.0-M2` |

JetBrains Runtime is JetBrains' free, open-source (GPLv2+CE) OpenJDK build bundling DCEVM (`-XX:+AllowEnhancedClassRedefinition`), usable standalone with no IntelliJ IDEA required. Triumph Reload builds on JBR's class redefinition with an automatic isolated Groovy compiler worker, fail-closed Spring and Grails safety policies, same-PID framework context rebuilds for structural changes, and loopback browser live reload. It is strictly a local development `bootRun` tool and is never intended for production workloads.

> **Looking for sub-second reloading on every structural change?** Check out [JRebel](https://www.jrebel.com/): its commercial class-versioning engine is built for that. Triumph Reload is free, Apache 2.0 open source: fast in-place reloads (`0.05 to 0.98 s`) for views, resources, body edits, and proven enhanced changes, and clean same-PID context rebuilds (`3.86 to 7.33 s`) when framework structure changes.

[Website](https://www.triumphreload.com) · [Documentation](https://www.triumphreload.com/docs/) · [Benchmarks](https://www.triumphreload.com/benchmarks/) · [Commercial Support](https://www.triumphreload.com/support/)

## Get started

### Coding agent prompt

Paste this into Claude Code, Codex, Cursor, Copilot, or any coding agent (also available as an Agent Skill at [skills/triumph-reload-setup/SKILL.md](skills/triumph-reload-setup/SKILL.md)):

```text
Configure Triumph Reload (development-only code reloading for Grails 8/9 or Spring Boot 4.1/4.2 on JetBrains Runtime 21/25) in this project:

1. Apply plugin `id 'com.triumphinteractive.reload' version '1.0.0-RC4'` for Grails 8 / Spring Boot 4.1 (or `version '2.0.0-M2'` for Grails 9 / Spring Boot 4.2) to the runnable application module's build.gradle (or build.gradle.kts).
   - Keep existing Grails plugins; do not add a separate `org.springframework.boot` plugin on Grails apps.
   - Do not add manual `com.triumphinteractive.reload:*` dependencies (the plugin supplies aligned agent, engine, and framework adapters automatically).
   - Ensure `repositories { mavenCentral() }` is present in the app build, and include both `mavenCentral()` and `gradlePluginPortal()` in `pluginManagement { repositories { ... } }` in `settings.gradle` (or `settings.gradle.kts`).
2. Add `id 'org.gradle.toolchains.foojay-resolver-convention' version '1.0.0'` to `settings.gradle` (if not already present) so Gradle can auto-download JetBrains Runtime 21 (default) or 25 (`-Ptriumph.reload.jbr-version=25`).
3. Remove competing reloaders and conflicting `bootRun` settings:
   - Remove `org.springframework.boot:spring-boot-devtools` and any `spring.devtools.*` properties (Triumph already disables template and static resource caching during `bootRun`).
   - Remove `-XX:HotswapAgent*` options and competing reload agents (`jrebel`, `springloaded`, `hotswap-agent`, `gragent`, or any manual `triumph-reload-agent` `-javaagent:` flag) from `bootRun`.
   - Remove redundant manual `-XX:+AllowEnhancedClassRedefinition` flags and non-JBR `bootRun.javaLauncher` overrides so the plugin manages the JBR launcher and flags cleanly (leave compile toolchains untouched).
   - On Grails, do not set `-Dtriumph.reload.grails.native-reload=keep`; Triumph disables Grails' native watcher automatically.
   - Keep Triumph strictly development-only (`bootRun` only): never wire it into `bootJar`, `bootWar`, or production Dockerfiles.
4. Verify with `./gradlew triumphReloadInfo` (confirming JBR 21/25, framework detection, source roots, and agent resolution), then start `./gradlew bootRun` and confirm the app boots cleanly with Triumph attached.
```

### Grails 8 (`1.0.x`) or Grails 9 (`2.0.x`)

Add the plugin to your `build.gradle` (keeping your existing Grails plugins and `repositories { mavenCentral() }`):

```groovy
plugins {
    id 'com.triumphinteractive.reload' version '1.0.0-RC4' // use '2.0.0-M2' for Grails 9
}
```

### Spring Boot 4.1 (`1.0.x`) or 4.2 (`2.0.x`)

```groovy
plugins {
    id 'org.springframework.boot' version '4.1.3' // or '4.2.0' with Triumph '2.0.0-M2'
    id 'com.triumphinteractive.reload' version '1.0.0-RC4'
}
```

### Run

```bash
./gradlew bootRun
```

**Requirements:** Grails 8.0.2 / 8.1.1 or Spring Boot 4.1 (`1.0.x`), or Grails 9.0.0-M1 or Spring Boot 4.2 (`2.0.x`); Java 21-compatible classes; and JetBrains Runtime 21 (default) or 25 discoverable by Gradle.

If Gradle cannot find JBR locally (or if your `settings.gradle` does not include `mavenCentral()` in `pluginManagement`), configure `settings.gradle`:

```groovy
pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id 'org.gradle.toolchains.foojay-resolver-convention' version '1.0.0'
}
```

The plugin selects JBR for `bootRun` (leaving your compilation JDK unchanged), attaches `-XX:+AllowEnhancedClassRedefinition` and the Triumph `-javaagent`, adds the matching Grails or Spring adapter, and configures source roots and watch defaults. Select JBR 25 with `-Ptriumph.reload.jbr-version=25`, or inspect the active setup with `./gradlew triumphReloadInfo`.

Triumph watches Java and Groovy sources, views, configuration, and common web assets. Starting with the release after `1.0.0-RC4`, you can add other file types, such as `json` or `sql`, with `triumphReload.additionalWatchedExtensions = ['json', 'sql']`. In `1.0.0-RC4` itself, that property doesn't exist and fails the build. The [configuration guide](docs-site/modules/ROOT/pages/configuration.adoc) lists the default extensions.

### Multi-project builds

Apply the plugin to the runnable application module only. Triumph watches that project's own source roots, not the projects it depends on. After a change in a sibling project, restart `bootRun`: Gradle rebuilds the sibling and the application picks it up.

Don't add a sibling's directories to `triumphReload.sourceRoots`. Triumph has one class output, so it would compile the sibling's classes into the application's output, where they shadow the real ones. See [multi-project builds](docs-site/modules/ROOT/pages/configuration.adoc#multi-project-builds) for a sample setup.

## How edits reload

| Change type | Reload path | Typical time (50-domain Grails 8 app) |
| --- | --- | --- |
| GSP views, templates, layouts, i18n, CSS, HTML | Loose resource publication + framework cache eviction | `0.05 to 0.30 s` |
| Method body edits (controllers, services, taglibs, interceptors, commands) | Incremental compile + in-place JBR redefinition (same PID, same bean identity) | `0.33 to 0.51 s` |
| Proven enhanced edits (additive GORM finder, plain unproxied Java service/controller members) | Incremental compile + enhanced JBR redefinition after fail-closed policy check | `0.98 s` (GORM finder) |
| Structural and config changes (GORM domain properties/associations, UrlMappings, BootStrap, `application.yml`, signatures) | Narrow structural compile + same-PID framework context rebuild | `3.86 to 7.33 s` |

## Benchmarks

In the CPU-gated Grails 8 scale comparison (50 GORM domains, 159 sources, Windows 11, JBR 21, incremental compilation; [report](verification/results/2026-12-19-grails-hotswap-parity-3f25f77.md) · [attempts CSV](verification/results/2026-12-19-grails-hotswap-parity-3f25f77-attempts.csv)):

- **In-place & view edits (10 scenarios HotSwap can apply):** Triumph finished in **54 to 981 ms**, ahead of JBR enhanced JDWP HotSwap on **9 of 10 first edits** and **3 of 3 consecutive controller session saves** (519 / 459 / 429 ms vs 656 / 583 / 457 ms). On `messages.properties`, Triumph engine eviction took 9 ms and end-to-end HTTP visibility took 54 ms vs 9 ms for HotSwap (due to the 15 ms filesystem quiet window plus one 40 ms poll step).
- **Structural & config edits (11 scenarios):** JDWP HotSwap times out on all 11; Triumph applies all 11 in the same PID in **3.86 to 7.33 s** ([21-edit incremental speed report](verification/results/2026-12-18-grails-scale-speed.md)).
- **Grails 9.0.0-M1 (`2.0.0-M1`, Groovy 6.0.1, Spring Boot 4.2.0):** In the CPU-gated 11-edit scale snapshot ([report](verification/results/2026-12-20-grails9-scale-6cf71c5.md)), resource edits matched Grails 8.1 (`57 to 316 ms`), in-place Groovy edits completed in `431 to 583 ms` (`1,154 ms` on enhanced GORM finder), and `controller-signature` context rebuild dropped from `7.33 s` to `5.32 s` (-27%).

Explore all 21 scenarios interactively at [www.triumphreload.com/benchmarks](https://www.triumphreload.com/benchmarks/).

## Browser live reload and error overlay

Loopback-only browser feedback is enabled by default under `/__triumph` when Triumph is active in Grails 8 or Spring Boot 4.1:

- Injects `/__triumph/client.js` into HTML responses and streams reload events over `/__triumph/events` (SSE).
- Refreshes open tabs after successful reloads, hot-swaps `.css` stylesheets without a full page reload, and shows an in-browser compile-error overlay when a save fails to compile.
- Non-loopback requests to `/__triumph/*` receive HTTP `403`. Disable with `-Dtriumph.reload.browser.enabled=false` or change the prefix with `-Dtriumph.reload.browser.path=/custom-prefix`.

## Groovy compiler worker

By default (`-Dtriumph.reload.groovyWorker=auto`), Triumph keeps a warm C2 Groovy compiler worker JVM (`-Xmx768m`) alive across edits and compatible same-PID context rebuilds whenever the Groovy compiler is present, the classpath audit finds no competing/shadowing classes, and active AST transforms match the certified allowlist. Pure Java projects, custom classloaders, and uncertified AST transforms fail closed to the in-process compiler automatically.

- Override modes: `auto` (default), `enabled` (opt-in without transform certification), `verify` (compiles remotely and in-process and asserts identical output), or `off` (always compile in-process).
- If the worker can't start, times out, or answers incorrectly, `auto` logs the cause once and compiles in-process for the rest of the session; `enabled` and `verify` fail the save with the cause. Adjust the limits with `-Dtriumph.reload.groovyWorker.timeoutSeconds` (default `45`) and `-Dtriumph.reload.groovyWorker.maxHeap` (default `768m`).
- In larger Grails apps (20+ sources), startup baseline preparation runs asynchronously in the background (`-Dtriumph.reload.baselineWarmup=async`, default) so `bootRun` serves requests immediately.

## Documentation and verification

- **User docs:** [www.triumphreload.com/docs](https://www.triumphreload.com/docs/) (local preview: `./gradlew :docs-site:antora`)
- **Architecture & deny-by-default policy:** [ARCHITECTURE.md](ARCHITECTURE.md)
- **Supported matrix & limitations:** [COMPATIBILITY.md](COMPATIBILITY.md) · [known limitations](docs-site/modules/ROOT/pages/known-limitations.adoc)
- **Contributing & security:** [CONTRIBUTING.md](CONTRIBUTING.md) · [SECURITY.md](SECURITY.md)

Core verification tasks from the repository root:

```bash
./gradlew build
./gradlew proveReloads         # 28-row surgical JBR reload proof suite (opt-in, requires JBR)
./gradlew proveScaleReloads    # 50-domain Grails 8 scale reload proofs (opt-in, requires JBR)
./gradlew :verification-runner:run --args="privacy"
```

See [verification/README.md](verification/README.md) for comparison runner controls and methodology.

## License

Copyright 2026 Triumph Interactive, Inc.

Licensed under the Apache License, Version 2.0. See [LICENSE](LICENSE).

Commercial support, SLAs, and version-line backports are available from [Triumph Interactive](https://www.triumphreload.com/support/).
