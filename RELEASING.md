# Releasing Triumph Reload

This is the internal maintainer release procedure for `1.0.0-RC1`. Nothing is published by `build`
or the local verification commands below. All seven artifacts and the Gradle plugin must use the
same version. The default development and release branch is `1.0.x`, using `1.0.0-SNAPSHOT`;
changes are merged forward to `master`. Set `1.0.0-RC1` when cutting the first release on `1.0.x`.
Triumph Reload is a development-time tool, not a runtime for production workloads.

## Maintainer Release Checklist

1. Review the `1.0.x` release snapshot and prepare the fresh public repository with one initial commit and `1.0.x` as its default branch. Do not publish the private development history or cite its commit IDs as public links. Verify all shipped file links and obtain green hosted CI for the public revision.
2. Complete the account, credential, and public signing-key setup below. Remote publication and published-coordinate installation are separate from local publication tests and remain release steps.
3. Cut the release on `1.0.x`: set the shared version to `1.0.0-RC1`, finalize the changelog, run local release checks, and inspect artifacts and signatures.
4. Run the manual `release.yml` workflow on the release revision, review Central validation, and explicitly release it in the Portal. Run the separate manual `publish-plugin.yml` workflow on that same revision only after the implementation coordinates resolve from Maven Central.
5. Verify a fresh development application using only published coordinates, without Maven Local or included builds. Confirm all seven modules resolve at the same version and exercise a reload-enabled launch on enhanced JBR.

## Recorded Preparation and Limits

The Grails 8.0.0 GA verification on 2026-10-21 passed 28/28 public proofs, 8/8 scale proofs,
8/8 sample application unit tests, and the Grails, engine, Spring, Gradle plugin, and verification-runner test
tasks. These are local results, not hosted CI or a new root-wide build result. Earlier failures
remain in [COMPATIBILITY.md](COMPATIBILITY.md).

The [four-way comparison](docs-site/modules/ROOT/pages/comparison.adoc) records the published
results and method. Keep the current numbers and Gradle-compiled HotSwap/DevTools caveats until
the incremental-compilation remeasurement replaces them.

A `BootStrap` edit now replaces the Grails context so init and destroy match a restart. The published comparison still records the earlier init-not-rerun cell. DevTools applied every measured edit, won i18n (13 versus
322 ms), and was roughly equal on domain constraints (35056 versus 36794 ms). Native Grails only
made GSP edits visible in this application; the static controller probe, abstract GORM service, and
custom indefinite message cache limit generalization. HotSwap's accepted redefinitions can leave
framework behavior stale; its applied signature/finder edits were roughly equal to Triumph.

Active launches require enhanced JBR 21 by default or enhanced JBR 25 by explicit override;
sources compile for Java 21. Stock JDK application launches are negative controls, not supported
launches. Triumph disables Grails' native development watcher by default. The
`-Dtriumph.reload.grails.native-reload=keep` opt-out permits competing reloaders and isn't a correctness
guarantee. Plugin watched-resource notifications run after Triumph publication; files outside
Triumph coverage are still lost when the native watcher is disabled. Multiple top-level Groovy classes in one file prevent published-baseline reuse and
cause two whole-application startup compilations; use one top-level class per file.

Triumph works in a trusted development workspace. Context rebuilds retain the PID, not bean state
or uninterrupted availability. GORM closes before replacement registration, causing brief
unavailability. Neither a bound loopback port nor the H2 create-drop application establishes
zero-downtime, in-flight preservation, in-place GORM identity, or schema migration. The loopback
holder's lack of connection admission limits remains a local resource-exhaustion concern.
Snapshot cache hits are observational, not a component-scan bypass.

Publication configuration covers seven artifacts plus the plugin marker, sources/Javadoc, POM
metadata, in-memory signing, Nmcp Central aggregation, and Gradle Plugin Publish. The Maven group
and plugin ID are `com.triumphinteractive.reload`; SCM/URL point to
`triumphreload/triumph-reload`. There is no alias for the former namespace.

## Accounts and Secrets

- Verify the `com.triumphinteractive` namespace in the [Sonatype Central Portal](https://central.sonatype.com/). The publications use group `com.triumphinteractive.reload`. Turn on **Enable SNAPSHOTs** for the namespace before publishing snapshots.
- Create a Central Portal user token. Supply `centralPortalUsername` and `centralPortalPassword` as Gradle properties, or environment variables `ORG_GRADLE_PROJECT_centralPortalUsername` and `ORG_GRADLE_PROJECT_centralPortalPassword`.
- Supply an ASCII-armored GPG private key as `signingInMemoryKey` and its passphrase as `signingInMemoryKeyPassword`, or use `ORG_GRADLE_PROJECT_signingInMemoryKey` and `ORG_GRADLE_PROJECT_signingInMemoryKeyPassword`. Publish the corresponding public key to a Central-supported key server before releasing.
- Create a [Gradle Plugin Portal](https://plugins.gradle.org/) publishing account and API key. Supply `GRADLE_PUBLISH_KEY` and `GRADLE_PUBLISH_SECRET`, or user-level Gradle properties `gradle.publish.key` and `gradle.publish.secret`. Initial publication requires approval and may require domain ownership proof.
- Keep secrets in the environment or the user-level `~/.gradle/gradle.properties`, never in this repository. Signing is required for remote non-SNAPSHOT publications; local builds and local publications do not require keys.

## Manual Publishing Workflows

All publishing workflows use only `workflow_dispatch` and `contents: read`; none runs on push or a schedule. Select the intended revision in GitHub Actions. Actions are pinned to commit SHAs.

Each workflow reads Gradle's effective version through `:printVersion`, which also rejects any
published module or Maven publication whose version differs from the root. The Plugin Portal
workflow generates the plugin POM and requires HTTP 200 from `https://repo1.maven.org/maven2/`
for the core, watch, agent, and engine POMs at that version plus every dependency in the plugin POM.
A missing artifact or failed request stops publication.

| Workflow | Version guard | Organization secrets | Result |
| --- | --- | --- | --- |
| `.github/workflows/publish-snapshot.yml` | Requires `-SNAPSHOT` | `CENTRAL_PORTAL_USERNAME`, `CENTRAL_PORTAL_PASSWORD` | Publishes all seven artifacts and the plugin marker to Central snapshots without signing |
| `.github/workflows/release.yml` | Refuses `-SNAPSHOT` | Central credentials plus `SIGNING_IN_MEMORY_KEY`, `SIGNING_IN_MEMORY_KEY_PASSWORD` | Uploads a signed `USER_MANAGED` Central deployment; a maintainer must release it in the Portal |
| `.github/workflows/publish-plugin.yml` | Refuses `-SNAPSHOT` | `GRADLE_PUBLISH_KEY`, `GRADLE_PUBLISH_SECRET`, plus signing secrets | Publishes the Gradle plugin separately, after Central artifacts are available |

Central credentials are passed as `ORG_GRADLE_PROJECT_centralPortalUsername` and
`ORG_GRADLE_PROJECT_centralPortalPassword`; signing secrets use
`ORG_GRADLE_PROJECT_signingInMemoryKey` and `ORG_GRADLE_PROJECT_signingInMemoryKeyPassword`.

## Snapshot Publishing and Consumption

The existing `com.gradleup.nmcp.settings` plugin is version `1.6.2`. Its settings configuration
applies Nmcp to projects and aggregates their existing Maven publications, including the Gradle
plugin marker. The documented snapshot task reuses the same `centralPortal` credentials:

```powershell
.\gradlew.bat publishAggregationToCentralSnapshots
```

This uploads artifacts; run it only when authorized, or use the manual snapshot workflow.
Snapshots do not require signing and are not published to the Gradle Plugin Portal.
For snapshot consumers, add the Central snapshots repository to both plugin resolution and
dependency resolution:

```groovy
// settings.gradle
pluginManagement {
    repositories {
        maven { url = 'https://central.sonatype.com/repository/maven-snapshots/' }
        gradlePluginPortal()
    }
}
```

```groovy
// build.gradle
plugins {
    id 'com.triumphinteractive.reload' version '1.0.0-SNAPSHOT'
}

repositories {
    maven { url = 'https://central.sonatype.com/repository/maven-snapshots/' }
    mavenCentral()
}
```

Keep every Triumph dependency on `1.0.0-SNAPSHOT`. Release consumers use the RC1 snippets below.

## Prepare and Verify Locally

1. On `1.0.x`, set `version=1.0.0-RC1` in the root `gradle.properties` for the first release; otherwise keep `version=1.0.0-SNAPSHOT`. Do not override only a subproject version: consumer tests also read that file.
2. Finalize the `CHANGELOG.md` entry and verify the documented compatibility limits.
3. Run the following commands from the repository root. They only build or write local files.

```powershell
.\gradlew.bat publishAllPublicationsToTestLocalRepository # root-wide: publication config
.\gradlew.bat build # root-wide: release verification
.\gradlew.bat nmcpZipAggregation
```

Inspect `build/tmp/test-maven-repo`, each published module's `build/libs` directory, and
`build/nmcp/zip/aggregation.zip`. Expect seven implementation artifacts, their sources and Javadoc
jars, and the plugin marker POM. For a release, verify signatures are present when keys are supplied.
Check developers, descriptions, SCM, and Apache-2.0 license metadata in the POMs.

## Publish When Authorized

These commands upload artifacts. Do not run them during release-readiness verification.

```powershell
.\gradlew.bat publishAggregationToCentralPortal
```

Nmcp stages the existing Maven publications through the Central Portal publisher API. The deployment
uses `USER_MANAGED`: wait for validation, review it in the Central Portal, then explicitly release it
there. Wait until all implementation coordinates resolve from Maven Central before publishing the
plugin, because the plugin depends on those libraries.

```powershell
.\gradlew.bat :triumph-reload-gradle:publishPlugins
```

The Plugin Publish plugin reuses `pluginMaven` and `triumphReloadPluginMarkerMaven`; there is no
second implementation publication. The Plugin Portal rejects SNAPSHOT versions. Published release
versions are immutable; use a new version for corrections.

## Verify Published Installation

In fresh Grails 8.0.0+ and Spring Boot 4.1 applications, follow the minimal
[getting-started setup](docs-site/modules/ROOT/pages/getting-started.adoc) using only the Plugin
Portal and Maven Central. Do not use `mavenLocal()` or an included build. Earlier Grails versions
are not supported. The plugin selects the framework adapter; do not add it manually.

```bash
./gradlew triumphReloadInfo dependencies --configuration triumphReloadRuntimeClasspath --refresh-dependencies
./gradlew bootRun
```

Confirm version `1.0.0-RC1` for all resolved Triumph modules, inspect the single plugin-owned
agent, and exercise a reload over HTTP on enhanced JBR 21 and 25. The plugin ID and all Maven
coordinates use `com.triumphinteractive.reload`. After the cut, restore `1.0.0-SNAPSHOT` on
`1.0.x` for development and merge forward to `master`.

## Publishing References

- [Nmcp Central Portal publishing and local ZIP inspection](https://gradleup.github.io/nmcp/)
- [Gradle Plugin Portal publishing and credentials](https://plugins.gradle.org/docs/publish-plugin)
- [Maven Central publishing requirements](https://central.sonatype.org/publish/requirements/)
