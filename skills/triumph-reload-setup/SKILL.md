---
name: triumph-reload-setup
description: Configure Triumph Reload for development-time code reloading in Grails 9+ or Spring Boot 4.2+ (2.0.x) and Grails 8+ or Spring Boot 4.1+ (1.0.x) applications on JetBrains Runtime 21 or 25, remove competing reloaders such as Spring Boot DevTools and HotswapAgent, and verify the bootRun setup.
license: Apache-2.0
---

# Triumph Reload Setup

Use this skill when adding or migrating a Grails 9+ / Spring Boot 4.2+ (Triumph Reload `2.0.x`) or Grails 8+ / Spring Boot 4.1+ (Triumph Reload `1.0.x`) Gradle application to [Triumph Reload](https://www.triumphreload.com/).

## Scope and Requirements

- **Development-only:** Triumph Reload is strictly for local `bootRun` development. Never wire it into production `bootJar`, `bootWar`, or production container images.
- **Supported frameworks** (`2.0.0-M2` and `1.0.0-RC4` are release targets pending Maven Central and Gradle Plugin Portal publication; until published, use `2.0.0-M1` or `1.0.0-RC3`):
  - `2.0.x` (`2.0.0-M2`): Grails 9.0.0-M1+ (Groovy 6.0.1+; Jackson 3.2.4+, verified through 3.3.1) or Spring Boot 4.2+ (Java applications do not require Groovy; Jackson 3.1.8+, verified through 3.3.1).
  - `1.0.x` (`1.0.0-RC4`): Grails 8.0.2 / 8.1.1 (Groovy 5.1.4) or Spring Boot 4.1.x (Java applications do not require Groovy).
  - Earlier Grails versions are not supported.
- **Runtime:** JetBrains Runtime (JBR) 21 (default) or 25. JBR is JetBrains' free, open-source (GPLv2+CE) OpenJDK distribution bundling DCEVM (`-XX:+AllowEnhancedClassRedefinition`). No IntelliJ IDEA license is required, and compilation/production toolchains stay unchanged.

## Step 1: Apply the Gradle Plugin

Apply `com.triumphinteractive.reload` only to the runnable Grails 9 / Spring Boot 4.2 (or Grails 8 / Spring Boot 4.1) application project.

### Groovy DSL (`build.gradle`)

Grails 9 application (keep existing Grails plugins; do not add a separate `org.springframework.boot` plugin; use `1.0.0-RC4` for Grails 8):

```groovy
plugins {
    id 'com.triumphinteractive.reload' version '2.0.0-M2'
}
```

Spring Boot 4.2 application (use `1.0.0-RC4` for Spring Boot 4.1):

```groovy
plugins {
    id 'org.springframework.boot' version '4.2.0'
    id 'com.triumphinteractive.reload' version '2.0.0-M2'
}
```

### Kotlin DSL (`build.gradle.kts`)

```kotlin
plugins {
    id("com.triumphinteractive.reload") version "2.0.0-M2"
}
```

### Repositories and Automatic JBR Provisioning

1. Ensure the application project declares `repositories { mavenCentral() }` so Triumph runtime artifacts resolve from Maven Central.
2. Include both `mavenCentral()` and `gradlePluginPortal()` inside `pluginManagement { repositories { ... } }` in `settings.gradle` (or `settings.gradle.kts`) so the plugin resolves from either Maven Central or the Gradle Plugin Portal.
3. Add the Foojay toolchain resolver to `settings.gradle` (or `settings.gradle.kts`) if not already present so Gradle can download JBR 21/25 automatically:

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

Do not add manual `com.triumphinteractive.reload:*` dependencies. The plugin adds aligned agent, engine, and Grails or Spring adapter coordinates automatically and rejects mismatched versions.

## Step 2: Remove Competing Reloaders and Conflicting `bootRun` Settings

Inspect `build.gradle`, `build.gradle.kts`, `gradle.properties`, `application.yml`, and `application.properties` and clean up every conflict below:

1. **Spring Boot DevTools:** Remove `org.springframework.boot:spring-boot-devtools` from `developmentOnly`, `runtimeOnly`, `implementation`, and any `spring.devtools.*` config. DevTools' `RestartClassLoader` and LiveReload server compete directly with Triumph. Triumph already disables template and static resource caches (`spring.thymeleaf.cache`, `spring.freemarker.cache`, `spring.groovy.template.cache`, `spring.mustache.*.cache`, `spring.web.resources.cache.period`) during `bootRun`.
2. **HotswapAgent:** Remove all `-XX:HotswapAgent*` JVM options from `bootRun`. The plugin rejects them at launch.
3. **Competing reload Java agents:** Remove any `-javaagent:` entries for JRebel (`jrebel`), Spring Loaded (`springloaded`), HotswapAgent (`hotswap-agent`), Grails `gragent`, or manually configured `triumph-reload-agent` JARs from `bootRun.jvmArgs`.
4. **Other third-party `-javaagent:` flags on `bootRun`:** Remove non-essential dev agents (APM, JaCoCo, etc.) from `bootRun`. On `1.0.0-RC2`+, IntelliJ IDEA debugger agents (`debugger-agent.jar`, `idea_rt.jar`) are permitted automatically, and non-competing third-party agents can be explicitly opted in via `triumphReload.allowThirdPartyAgents = true` (`-Ptriumph.reload.allow-third-party-agents=true`).
5. **Redundant JBR flags and launcher overrides:** Remove manual `-XX:+AllowEnhancedClassRedefinition` flags and any non-JBR `bootRun.javaLauncher` overrides so the plugin manages the JBR 21/25 launcher cleanly without touching `compileJava` / `compileGroovy` toolchains.
6. **Grails native reload watcher:** On Grails 8 and 9, Triumph disables `GrailsApp.enableDevelopmentModeWatch` automatically when active. Do not set `-Dtriumph.reload.grails.native-reload=keep`, and remove legacy Grails reload hacks.
7. **External build watchers:** Do not run a competing `./gradlew -t classes` watcher or IDE auto-HotSwap against a live Triumph `bootRun` session.

## Step 3: Optional Controls

- **Select JBR 25:** `./gradlew bootRun -Ptriumph.reload.jbr-version=25` (or `triumphReload { jbrVersion = JavaLanguageVersion.of(25) }`).
- **Browser live reload:** Enabled by default on loopback at `/__triumph` (page refresh, in-place CSS hot-swap, compile-error overlay). Disable with `systemProperty 'triumph.reload.browser.enabled', 'false'` inside `tasks.named('bootRun')`.
- **Groovy compiler worker:** Enabled automatically (`auto`) on certified Grails 9 / Groovy 6 (and Grails 8 / Groovy 5) transforms and skipped on pure Java projects. Set `systemProperty 'triumph.reload.groovyWorker', 'off'` only if a custom AST transform reads application JVM process state.

## Step 4: Verify the Setup

1. Run `./gradlew triumphReloadInfo` and confirm:
   - Framework is detected as `grails` or `spring` (`attach=auto`).
   - JetBrains Runtime 21 (or 25) is resolved.
   - Expected source roots and output directory are listed.
   - Exactly one plugin-owned `triumph-reload-agent` JAR is resolved.
2. Start `./gradlew bootRun` and verify the application starts cleanly with Triumph active.
3. Optional smoke check: make a small reversible change to a view or controller/service method body, confirm the reload applies and updates the HTTP response in the same PID, and revert the test change.
