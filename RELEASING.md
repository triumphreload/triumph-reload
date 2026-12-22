# Releasing Triumph Reload

This is the internal maintainer release procedure for Triumph Reload across its maintained release
branches. Nothing is published by `build` or the local verification commands below. All eight
published modules, including the Gradle plugin, must use the same version.

- **`2.0.x`:** targets Grails 9.0.0-M1+, Spring Boot 4.2+, and Groovy 6.0.1+.
- **`1.0.x` (default branch):** targets Grails 8.0/8.1, Spring Boot 4.1, and Groovy 5.

The current release of each line is in the [version table](docs-site/modules/ROOT/pages/compatibility.adoc).
In the examples below, replace `<version>` with the version you are releasing.

Triumph Reload is a development-time tool (`bootRun` only), not a runtime for production workloads.

## Maintainer Release Checklist

1. Check Maven Central for the latest patch release of every supported Grails minor on the target branch (`8.0.x` and `8.1.x` on `1.0.x`; `9.0.x` on `2.0.x`) plus aligned Spring Boot, Groovy, and Jackson patches. Bump to the latest patch of each supported minor, certify any updated AST transform provider JARs in `certified-distributions.txt`, verify Jackson codec inventories, and retest cleanly before cutting.
2. Review the target release branch (`2.0.x` or `1.0.x`), verify all shipped file links, and obtain green hosted CI on the release commit. A newer push to the same branch cancels a run in progress, so let CI finish before you push again.
3. Complete the account, credential, and public signing-key setup below. Remote publication and published-coordinate installation are separate from local publication tests and remain release steps.
4. Cut the release on the target branch: set the shared version in `gradle.properties` to `<version>`, finalize `CHANGELOG.md` and `docs-site/`, run local release checks, and inspect artifacts and signatures.
5. Run the manual `release.yml` workflow on the release revision, review Central validation, and explicitly release it in the Portal. Run the separate manual `publish-plugin.yml` workflow on that same revision only after the implementation coordinates resolve from Maven Central.
6. Verify that all eight modules are on Maven Central at `<version>`, then verify fresh Spring Boot and Grails applications that use only published coordinates, without Maven Local or included builds. Each application resolves only its own adapter, so check both. See [Verify Published Installation](#verify-published-installation).

## Historical Recorded Preparation and Limits (Grails 8.0.0 GA Baseline)

The Grails 8.0.0 GA verification on 2026-10-21 (historical `1.0.x` baseline) passed 28/28 public
proofs, 8/8 scale proofs, 8/8 sample application unit tests, and the Grails, engine, Spring, Gradle
plugin, and verification-runner test tasks. These are historical local results on the `1.0.x`
Grails 8 line, not hosted CI or `2.0.x` Grails 9 results. Current verification status and caveats
are maintained in [COMPATIBILITY.md](COMPATIBILITY.md).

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

Publication configuration covers eight modules plus the plugin marker, sources/Javadoc, POM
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

`release.yml` and `publish-plugin.yml` run only from `1.0.x`, `2.0.x`, or a `v*` tag, and `publish-snapshot.yml` only from `1.0.x` or `2.0.x`. Each starts with a `verify` job that has no access to publishing secrets in its steps. The publishing job runs only after that job passes:

- `release.yml` validates the wrapper and version, runs the dash check and the Central gate test, verifies the dependency graph, and runs the full build with JBR tests and the privacy check.
- `publish-snapshot.yml` runs the same checks as `release.yml`, but requires a `-SNAPSHOT` version.
- `publish-plugin.yml` validates the wrapper and version, requires the Central artifacts described below, and runs the Gradle plugin tests.

Runs of one workflow for the same branch or tag never overlap or cancel each other. They wait in order.

Each workflow reads Gradle's effective version through `:printVersion`, which also rejects any
published module or Maven publication whose version differs from the root. The Plugin Portal
workflow generates the plugin POM and requires HTTP 200 from `https://repo1.maven.org/maven2/`
for the POMs of all eight published modules at that version plus every dependency in the plugin POM.
A missing artifact or failed request stops publication. `test-check-central.ps1` fails when the checked
modules differ from `publishedProjectPaths` in `build.gradle`.

| Workflow | Version guard | Environment | Environment secrets | Result |
| --- | --- | --- | --- | --- |
| `.github/workflows/publish-snapshot.yml` | Requires `-SNAPSHOT` | `maven-central-snapshots` | `CENTRAL_PORTAL_USERNAME`, `CENTRAL_PORTAL_PASSWORD` | Publishes all eight modules and the plugin marker to Central snapshots without signing |
| `.github/workflows/release.yml` | Refuses `-SNAPSHOT` | `maven-central` | `CENTRAL_PORTAL_USERNAME`, `CENTRAL_PORTAL_PASSWORD`, `SIGNING_IN_MEMORY_KEY`, `SIGNING_IN_MEMORY_KEY_PASSWORD` | Uploads a signed `USER_MANAGED` Central deployment; a maintainer must release it in the Portal |
| `.github/workflows/publish-plugin.yml` | Refuses `-SNAPSHOT` | `gradle-plugin-portal` | `GRADLE_PUBLISH_KEY`, `GRADLE_PUBLISH_SECRET`, `SIGNING_IN_MEMORY_KEY`, `SIGNING_IN_MEMORY_KEY_PASSWORD` | Publishes the Gradle plugin separately, after Central artifacts are available |

Central credentials are passed as `ORG_GRADLE_PROJECT_centralPortalUsername` and
`ORG_GRADLE_PROJECT_centralPortalPassword`; signing secrets use
`ORG_GRADLE_PROJECT_signingInMemoryKey` and `ORG_GRADLE_PROJECT_signingInMemoryKeyPassword`.

### Protected Environments

Every publishing job uses its own GitHub environment. GitHub creates a missing environment without any protection, so configure all three once under **Settings > Environments** before the next publication:

| Environment | Deployment branches and tags | Required reviewers |
| --- | --- | --- |
| `maven-central-snapshots` | `1.0.x`, `2.0.x` | Optional |
| `maven-central` | `1.0.x`, `2.0.x`, `v*` | Yes |
| `gradle-plugin-portal` | `1.0.x`, `2.0.x`, `v*` | Yes |

1. Create the environments with these rules.
2. Add the secrets from the table above to each environment. The Central credentials belong in both Maven Central environments.
3. Delete the same secrets from the repository and the organization. The branch rules protect nothing while a copy exists there, because any workflow on any branch can read it.

Never store publishing credentials as repository or organization secrets. A workflow runs in the version of the selected branch, so a branch can publish only after its workflows name these environments. Apply the workflow changes to both `1.0.x` and `2.0.x` before you delete the old secrets.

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
// build.gradle (use 2.0.0-SNAPSHOT on 2.0.x or 1.0.0-SNAPSHOT on 1.0.x)
plugins {
    id 'com.triumphinteractive.reload' version '2.0.0-SNAPSHOT'
}

repositories {
    maven { url = 'https://central.sonatype.com/repository/maven-snapshots/' }
    mavenCentral()
}
```

Keep every Triumph dependency on the same snapshot version (for example `2.0.0-SNAPSHOT` on `2.0.x`,
or `1.0.0-SNAPSHOT` on `1.0.x`). Release consumers use the release verification snippets below.

## Prepare and Verify Locally

1. On the target release branch (`2.0.x` or `1.0.x`), set the shared release version in the root `gradle.properties` (`version=<version>`); otherwise keep the branch `-SNAPSHOT` version. Do not override only a subproject version: consumer tests also read that file.
2. Finalize the `CHANGELOG.md` entry and verify the documented compatibility limits.
3. Run the following commands from the repository root. They only build or write local files.

```powershell
.\gradlew.bat publishAllPublicationsToTestLocalRepository # root-wide: publication config
.\gradlew.bat build # root-wide: release verification
.\gradlew.bat nmcpZipAggregation
```

Inspect `build/tmp/test-maven-repo`, each published module's `build/libs` directory, and
`build/nmcp/zip/aggregation.zip`. Expect eight modules, their sources and Javadoc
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

In fresh Grails 9.0.0-M1+ and Spring Boot 4.2+ applications for `2.0.x` (or Grails 8.0.0+ and
Spring Boot 4.1+ applications for `1.0.x`), follow the minimal
[getting-started setup](docs-site/modules/ROOT/pages/getting-started.adoc) using only the Plugin
Portal and Maven Central. Do not use `mavenLocal()` or an included build. Earlier Grails versions
are not supported. The plugin selects the framework adapter; do not add it manually.

First check from the release revision that Maven Central serves all eight modules and every dependency of the plugin. No
single application covers that, because each one resolves only its own adapter:

```powershell
.\gradlew.bat :triumph-reload-gradle:generatePomFileForPluginMavenPublication
.\.github\scripts\check-central.ps1 -Version <version> -PluginPom triumph-reload-gradle\build\publications\pluginMaven\pom-default.xml
```

Then run these commands in both applications:

```bash
./gradlew triumphReloadInfo --refresh-dependencies
./gradlew buildEnvironment
./gradlew dependencies --configuration triumphReloadRuntimeClasspath
./gradlew dependencies --configuration triumphReloadAgentClasspath
./gradlew bootRun
```

Confirm that these modules resolve at `<version>`:

| Command output | Spring Boot application | Grails application |
| --- | --- | --- |
| `buildEnvironment` (plugin) | `triumph-reload-gradle` | `triumph-reload-gradle` |
| `triumphReloadRuntimeClasspath` (adapter) | `triumph-reload-spring`, not `triumph-reload-grails` | `triumph-reload-grails`, not `triumph-reload-spring` |
| `triumphReloadRuntimeClasspath` (runtime) | `triumph-reload-engine`, `-core`, `-watch`, `-agent`, `-browser` | `triumph-reload-engine`, `-core`, `-watch`, `-agent`, `-browser` |
| `triumphReloadAgentClasspath` (agent) | Only `triumph-reload-agent` | Only `triumph-reload-agent` |

In both applications, inspect the single plugin-owned agent, and exercise a reload over HTTP on enhanced JBR 21 and 25. The plugin ID and all Maven coordinates use `com.triumphinteractive.reload`.
After the cut, bump the branch back to its next `-SNAPSHOT` version for development.

## Publishing References

- [Nmcp Central Portal publishing and local ZIP inspection](https://gradleup.github.io/nmcp/)
- [Gradle Plugin Portal publishing and credentials](https://plugins.gradle.org/docs/publish-plugin)
- [Maven Central publishing requirements](https://central.sonatype.org/publish/requirements/)
