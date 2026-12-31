# Agent rules

## Writing style

Never use em dashes or en dashes (including Unicode em/en dashes and HTML `mdash` / `ndash` entities, named or numeric) anywhere in this repository: docs, README, comments, templates, UI strings, or commit messages. Use regular hyphens (`-`), colons, commas, or parentheses instead.

## Product positioning

- Triumph Reload is strictly a development-time reloading tool (`bootRun` only). Never describe it as a production runtime or hot-patching service.
- Never claim "sub-second" reloading across all edits. In-place and resource edits are fast (55 ms to 1.33 s), while structural and config edits run same-PID context rebuilds (4.02 to 5.97 s). Link to [JRebel](https://www.jrebel.com/) upfront for teams that need sub-second reloading on every structural change.
- Clearly define JetBrains Runtime (JBR) as JetBrains' free, open-source (GPLv2+CE) OpenJDK 21/25 build bundling DCEVM (`-XX:+AllowEnhancedClassRedefinition`), and separate what JBR provides from what Triumph Reload provides.

## Branches

`1.0.x` (Grails 8 / Spring Boot 4.1 / Groovy 5, default branch) and `2.0.x` (Grails 9 / Spring Boot 4.2 / Groovy 6) are intentionally diverged release branches. Never `git merge` between `1.0.x` and `2.0.x`: the branches maintain separate `gradle.properties` baselines, `certified-distributions.txt` manifests, CI lanes, framework-specific code, and docs. Carry shared fixes across lines via cherry-pick or targeted port commits.

## Snapshots

Keep both maintained branches on their next `-SNAPSHOT` version in `gradle.properties` between releases (`1.0.1-SNAPSHOT` on `1.0.x`, `2.0.0-SNAPSHOT` on `2.0.x`) while `README.md`, `docs-site/`, and `skills/` continue to reference the latest published non-snapshot release.

Regularly publish on-demand Maven Central snapshots via the manual `.github/workflows/publish-snapshot.yml` workflow (`workflow_dispatch`, `maven-central-snapshots` environment -> `https://central.sonatype.com/repository/maven-snapshots/`) after meaningful fixes or feature batches between releases so users can test unreleased changes without waiting for a release cut. Keep snapshot publishing manual (do not auto-publish on every push). The Gradle Plugin Portal rejects `-SNAPSHOT` versions, so snapshot consumers resolve both the plugin marker and libraries from the Central snapshots repository as documented in `RELEASING.md`.

## Supported minor patch policy

Whenever rebuilding, rechecking, or preparing a release on a maintained line (`1.0.x` or `2.0.x`), bump every supported Grails minor (`8.0.x`, `8.1.x`, `9.0.x`, and future supported minors) to its latest published patch release on Maven Central (along with aligned Spring Boot, Groovy, and Jackson patch versions), certify any updated AST transform provider JARs in `certified-distributions.txt`, verify Jackson codec inventories, and retest on that latest patch. Staying on the latest patch of each supported minor is mandatory so Triumph Reload stays verified against security updates users adopt immediately.

`gradle.properties` tracks the Spring Boot and Groovy versions that the latest supported `grails-bom` pins, because the Grails modules always resolve to those. Do not move it ahead of `grails-bom`: `verifyCompatibility` rejects the skew. When newer Spring Boot or Groovy patches exist, verify them in the `latest-framework-patches` lane of `.github/workflows/verification.yml` (every module except the Grails ones), and keep that lane's `-PspringBootVersion` and `-PgroovyVersion` on the latest published patches.

## Comparison runs

Do not start a full `proveScaleComparison`. The default is five modes, 21 edits, five measured iterations, and one warmup. That is hours. It is forbidden until a Triumph-only slice is clean.

Run Triumph alone first, one iteration, no warmup, and only the edits you are deciding (on Windows PowerShell or Command Prompt, use `.\gradlew.bat` in place of `./gradlew`):

```bash
./gradlew :verification-runner:proveScaleComparison "-Ptriumph.comparisonModes=TRIUMPH" "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" "-Ptriumph.comparisonChanges=controller-body,controller-signature"
```

Read the log after each change. Stop the process if any of these happen:

- The log says `compiled 159 of 159`, or any other full-application compile, for an edit that should compile the changed source and its proven callers.
- A body or resource edit takes more than 30 seconds from source write to the matching HTTP response.
- The engine reports applied while HTTP still shows the old value.
- A structural edit is still on a full compile. Fix that scope before measuring anything else.

Do not start `GRAILS_NATIVE`, `HOTSWAP`, `DEVTOOLS`, or `DEVTOOLS_BOOTRUN` while Triumph is failing one of those checks. Fix Triumph, then remeasure only the failing edits. Expand to the other modes, still one iteration, only after that slice is clean. Do not expand to all 21 edits or to five iterations until the slice is clean.

Do not retest a comparison slice against uncommitted engine changes. Have another reviewer inspect the fix and commit it first, then run the slice on that commit. A comparison number from a dirty tree is not evidence.

Do not quote the 2026-10-21 or 2026-10-22 tables as current results. Those runs used full Gradle compilation. The current harness default is `-Ptriumph.comparisonCompile=incremental`. A number from the old table is not evidence.

The same stop rule is in `verification/README.md`.
