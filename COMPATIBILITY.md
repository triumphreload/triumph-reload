# Compatibility Matrix

Triumph Reload `2.0.x` supports **Grails 9.0.0-M1+** (Groovy 6.0.1+; framework-managed Jackson `3.2.4`, verified through `3.3.1`) and **Spring Boot 4.2+** (Java applications do not require Groovy; framework-managed Jackson `3.1.8`, verified through `3.3.1`) on **JetBrains Runtime (JBR) 21** (default) or **25**. Sources compile for Java 21; stock JDK launches are negative controls, not supported reload runtimes. For Grails 8.0.x/8.1.x and Spring Boot 4.1.x (Groovy 5.x for Grails), use the `1.0.x` line.

## Current Build Defaults (`2.0.x`)

Root `gradle.properties` controls build and test dependency versions (not consumer application versions):

| Dependency | Default |
| --- | --- |
| Spring Boot | `4.2.0` (CI also verifies `4.2.1` without Grails) |
| Grails | `9.0.0-M1` |
| Groovy | `6.0.1` (CI also verifies `6.0.2` without Grails) |
| ASM | `9.11.1` |
| JNA (verification) | `5.19.1` |
| JUnit and JUnit Platform | `6.1.3` |
| Gradle wrapper | `9.9.4` |

The Spring Boot and Groovy defaults are the versions that `grails-bom` `9.0.0-M1` pins, not the latest patches. A separate CI lane runs every module except the Grails ones with the latest patches, Spring Boot `4.2.1` and Groovy `6.0.2`. Grails modules can't join that lane, because `grails-bom` keeps them on its own versions. `verifyCompatibility` rejects any other Groovy version in the application and test configurations. It ignores build script class paths, because Gradle plugins run on the Groovy version that is embedded in Gradle.

The transform JARs of Groovy `6.0.2` are certified for the compiler worker, like those of `6.0.1`. A Grails application that selects `6.0.2` ahead of `grails-bom` therefore keeps the worker in `auto` mode. Certification always requires the Grails transforms too, so `auto` mode compiles in-process in Groovy applications without Grails, whatever their Groovy version. Spring Boot `4.2.1` manages Jackson `3.1.9` and `2.21.9`, whose serializer and deserializer classes are the same set as in `3.1.8` and `2.21.8`.

Use `-Ptriumph.reload.jbr-version=25` to select JBR 25 for `bootRun`. Application reload options are documented on the [configuration page](docs-site/modules/ROOT/pages/configuration.adoc).

## Verified Hosted CI Matrix (`verification.yml`)

`.github/workflows/verification.yml` runs Gradle on Temurin 21 on every image. Only the lanes with JBR coverage provision enhanced JBR 21 and 25 through the Foojay toolchain resolver and run the JBR tests:

| Runner image | Architecture | JBR 21 and 25 coverage |
| --- | --- | --- |
| `ubuntu-24.04`, `ubuntu-22.04` | x64 | Yes |
| `windows-2025`, `windows-2022` | x64 | Yes |
| `macos-26`, `macos-15` | arm64 | Yes |
| `ubuntu-24.04-arm`, `ubuntu-22.04-arm` | arm64 | No, Temurin 21 only |
| `windows-11-arm` | arm64 | No, Temurin 21 only |
| `macos-26-intel`, `macos-15-intel` | x64 | No, Temurin 21 only |

The lanes without JBR build all modules and run the portable tests, but exclude the Gradle plugin tests and the agent and engine JBR tests, because JBR provisioning isn't verified on those images. They are no evidence that reloading works there. Every image in this table also runs the negative control on a stock JDK.

One more lane, for the latest patches, runs on `ubuntu-24.04` x64 with JBR coverage: all published modules except Grails, with Spring Boot `4.2.1` and Groovy `6.0.2`.

## Grails Development Reload Ownership

Active Triumph Grails launches disable Grails' native development compiler/plugin watcher before it starts so the two reloaders do not compete. Opt out with `-Dtriumph.reload.grails.native-reload=keep` (concurrent reloaders can leave HTTP behavior stale). Because Grails 9 has no public pre-start disable API, Triumph's agent suppresses `GrailsApp.enableDevelopmentModeWatch` and fails startup if that hook cannot be matched.

Development mode and GSP recompile-on-refresh remain enabled. Triumph handles its configured GSP, i18n, and configuration paths, then dispatches plugin watched-resource callbacks after publication without running a second compiler.

## Known Compilation Limitation

Multiple top-level classes in a single Groovy source file prevent reuse of the published baseline and trigger full startup compilation. Keep one top-level class per Groovy source file. See [known limitations](docs-site/modules/ROOT/pages/known-limitations.adoc) for the full list.

## Reproducible Checks

Run dependency compatibility verification from the repository root:

```bash
./gradlew compatibilityReport verifyCompatibility --no-configuration-cache
```

Run the full build:

```bash
./gradlew build
```

See [verification/README.md](verification/README.md) for opt-in JBR proof suites (`proveReloads`, `proveScaleReloads`, `proveScaleComparison`) and [docs-site/modules/ROOT/pages/comparison.adoc](docs-site/modules/ROOT/pages/comparison.adoc) for the current incremental benchmarks.
