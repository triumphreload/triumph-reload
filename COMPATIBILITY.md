# Compatibility Matrix

Triumph Reload supports **Grails 8.0.0+** and **Spring Boot 4.1+** on **JetBrains Runtime (JBR) 21** (default) or **25**. Sources compile for Java 21; stock JDK launches are negative controls, not supported reload runtimes. Earlier Grails versions are not supported on the `1.0.x` line.

## Current Build Defaults (`1.0.x`)

Root `gradle.properties` controls build and test dependency versions (not consumer application versions):

| Dependency | Default |
| --- | --- |
| Spring Boot | `4.1.3` |
| Grails | `8.0.2` (CI also verifies `8.1.1`) |
| Groovy | `5.1.4` |
| ASM | `9.11.1` |
| JNA (verification) | `5.19.1` |
| JUnit and JUnit Platform | `6.0.3` |
| Gradle wrapper | `9.9.4` |

Use `-Ptriumph.reload.jbr-version=25` to select JBR 25 for `bootRun`. Application reload options are documented on the [configuration page](docs-site/modules/ROOT/pages/configuration.adoc).

## Verified Hosted CI Matrix (`verification.yml`)

`.github/workflows/verification.yml` runs Gradle on Temurin 21 and uses the Foojay toolchain resolver to provision enhanced JBR 21 and JBR 25 across Linux (`ubuntu-24.04` x64/arm64, `ubuntu-22.04` x64/arm64), Windows (`windows-2022` x64, `windows-2025` x64, `windows-11-arm` arm64), and macOS (`macos-15` arm64/Intel, `macos-26` arm64/Intel). Stock Java is retained only for the negative control.

## Grails Development Reload Ownership

Active Triumph Grails launches disable Grails' native development compiler/plugin watcher before it starts so the two reloaders do not compete. Opt out with `-Dtriumph.reload.grails.native-reload=keep` (concurrent reloaders can leave HTTP behavior stale). Because Grails 8.0.0 has no public pre-start disable API, Triumph's agent suppresses `GrailsApp.enableDevelopmentModeWatch` and fails startup if that hook cannot be matched.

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
