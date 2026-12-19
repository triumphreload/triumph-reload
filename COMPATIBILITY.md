# Compatibility Matrix

Grails 8.0.0 or later; earlier Grails versions are not supported. Spring Boot applications require Spring Boot 4.1. Active reload requires enhanced JBR 21 (default) or 25; sources target Java 21. Stock JDK application launches are negative controls, not supported reload runtimes.

## Current Build Defaults

The default branch is `1.0.x`, using `1.0.0-SNAPSHOT`; releases are cut there and merged forward to `master`. The first release is `1.0.0-RC1`. Root `gradle.properties` controls build dependency versions, not application reload settings.

| Dependency | Default |
| --- | --- |
| Spring Boot | `4.1.1` |
| Grails | `8.0.0` |
| ASM | `9.9` |
| JUnit and JUnit Platform | `6.0.3` |
| Gradle wrapper | `9.8.0` |

Use `-Ptriumph.reload.jbr-version=25` to select the supported JBR override; application reload options are documented on the [configuration page](docs-site/modules/ROOT/pages/configuration.adoc).

## Recorded Local Execution

| Date | Wrapper | Environment | Frameworks | Evidence |
| --- | --- | --- | --- | --- |
| 2026-10-21 | `9.8.0` | Windows 11 amd64; Corretto `21.0.11` Gradle host; JBR `21.0.11+1-b1163.116` applications | Boot `4.1.1`, Grails `8.0.0` | Scoped Grails, engine, Spring, Gradle plugin, and verification-runner tests passed; public proofs passed 28/28, scale proofs 8/8, sample application unit tests 8/8 |

This records the listed local configuration, not a new root-wide build or a platform-wide guarantee.

Earlier development runs included Grails prereleases; those executions do not extend current support below Grails 8.0.0. On 2026-09-24, the public suite passed 21/28: six Grails Java service/controller enhanced cases rebuilt the context and the DevTools measurement timed out. All seven failures also reproduced in a separate unchanged checkout; scale proofs passed 8/8. The later successes do not erase those earlier failures.

## Grails Development Reload Ownership

Active Triumph Grails launches disable the native compiler/plugin watcher before it starts. Opt out with `-Dtriumph.reload.grails.native-reload=keep`; concurrent reloaders can leave HTTP behavior stale. Grails 8.0.0 has no public pre-start disable API, so the required agent suppresses `GrailsApp.enableDevelopmentModeWatch`; an unsupported hook fails startup rather than silently leaving both watchers running.

Development mode and GSP recompile-on-refresh remain enabled. Triumph handles its configured GSP/i18n/configuration paths, then notifies plugin watched resources after publication without a second compiler. Files outside Triumph coverage still do not reload automatically.

The [four-way comparison](docs-site/modules/ROOT/pages/comparison.adoc) retains the current results and HotSwap/DevTools compilation caveats pending incremental-compilation remeasurement. Proof and comparison suites share an exclusive checkout lock.

## Known Compilation Limitation

Multiple top-level classes in one Groovy source prevent reuse of the published baseline and cause two whole-application startup compilations. Keep one top-level class per file. Extracting the sample application's `NameCommand` restored baseline reuse there, not a general ownership fix. Measured structural class edits still compiled the whole application before rebuilding its context.

## Plugin Consumers and CI

The plugin ID and Maven group are `com.triumphinteractive.reload`. The plugin automatically adds the matching engine, agent, and framework adapter. Current-namespace Maven Local and composite TestKit consumers passed all 10 tests on 2026-09-05, covering coordinate alignment, agent attachment, Spring auto-attach, and configuration inspection. The test repository was inside the checkout, not `~/.m2`. Published Plugin Portal consumption still requires release verification.

`.github/workflows/verification.yml` runs Gradle on Temurin 21 and uses Foojay-provisioned JBR 21 or 25 for enabled plugin functional lanes. Explicit architecture/image exclusions do not silently substitute stock Java. A configured workflow is not an executed compatibility cell; additional operating systems, architectures, or versions require retained execution evidence.

## Reproducible Checks

Run resolution verification from the repository root:

```bash
./gradlew compatibilityReport verifyCompatibility --no-configuration-cache
```

For final release verification, run the full build:

```bash
./gradlew build # root-wide: release verification
```

The resolution gate rejects unsupported direct requests, unresolved edges, and selected framework/test-family skew. Framework-owned transitive ASM versions are reported rather than forced to Triumph's direct ASM version. The gate does not cover independently versioned plugin consumers; run their TestKit suite separately.
