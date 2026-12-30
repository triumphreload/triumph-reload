# Verification

Run commands from the repository root. On POSIX systems, replace `.\gradlew.bat` with `./gradlew`. Unit tests and build checks are separate from the opt-in reload proof suites.

## Prerequisites

Use a Java 21-compatible development setup and the checked-in Gradle wrapper. Active reload proofs require enhanced JetBrains Runtime (JBR) 21 or 25. The Foojay resolver provisions the selected JetBrains toolchain when available; network access is needed for uncached Gradle, dependency, and toolchain downloads. Default JBR is 21; select 25 with `-Ptriumph.reload.jbr-version=25`. Missing JBR is a proof failure, not a skip.

The proof harness starts local HTTP servers, compiles fixture applications, edits and restores fixture sources, and owns temporary child processes. Use a clean, dedicated checkout with free loopback ports and enough disk space for build output. Don't edit fixtures during a run. Proof suites share an exclusive checkout lock and must not run concurrently.

## Tests and Proof Suites

| Command | Scope |
| --- | --- |
| `.\gradlew.bat :verification-runner:test` | Runner, privacy, ownership, cleanup, and measurement regression tests |
| `.\gradlew.bat :verification-runner:realGradleTest "-Ptriumph.realGradleTests=true"` | Opt-in comparison-harness integration: real Gradle daemon reuse and owned cleanup |
| `.\gradlew.bat :verification-runner:proveReloads` | Surgical Spring/Grails HTTP reload proofs, enhanced policies and denials, JVMTI controls, engine checks, benchmark, and proxy characterization |
| `.\gradlew.bat :verification-runner:proveScaleReloads` | Grails 9.0.0-M1+ 50-domain fixture: controller, service, domain, GSP, TagLib, interceptor, i18n, and URL mappings |
| `.\gradlew.bat :verification-runner:proveScaleComparison` | Triumph, native Grails, enhanced JDWP HotSwap, and DevTools against the same fixture edits |

Root aliases `proveReloads`, `proveScaleReloads`, and `proveScaleComparison` invoke these same tasks. None is part of ordinary `test`, `check`, or `build`. The comparison also needs the JDK's `jdk.jdi` module. Its defaults are five modes, 21 edits, five measured iterations, and one warmup per cell. Do not start that default. It takes hours and is forbidden until a Triumph-only slice is clean. Select modes and edits with `-Ptriumph.comparisonModes` and `-Ptriumph.comparisonChanges`. Use the [fixture guide](../samples/grails-scale/README.md) for selectors.

## Comparison stop rule

Run Triumph alone first, one iteration, no warmup, and only the edits under decision:

```powershell
.\gradlew.bat :verification-runner:proveScaleComparison "-Ptriumph.comparisonModes=TRIUMPH" "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" "-Ptriumph.comparisonChanges=controller-body,controller-signature"
```

Read the log after each change and stop if any of these happen:

- `compiled 159 of 159`, or any other full-application compile, for an edit that should compile the changed source and its proven callers.
- A body or resource edit takes more than 30 seconds from source write to the matching HTTP response.
- The engine reports applied while HTTP still shows the old value.

Fix Triumph before starting `GRAILS_NATIVE`, `HOTSWAP`, `DEVTOOLS`, or `DEVTOOLS_BOOTRUN`. Have another engineer review the fix and commit it before remeasuring. A comparison number from a dirty tree is not evidence. Remeasure only the failing edits on the committed tree. Do not expand to all 21 edits or to five iterations until that slice is clean. Do not quote the 2026-10-21 or 2026-10-22 tables as current results. Those runs used full Gradle compilation. New runs default to `-Ptriumph.comparisonCompile=incremental`.

`realGradleTest` is disabled unless `-Ptriumph.realGradleTests=true` is set; that property also adds it to `check`, mirroring the opt-in JBR test wiring. Only the real-daemon integration method is tagged `real-gradle` and excluded from default runner tests; the remaining ownership and safety unit tests still run. This test covers comparison infrastructure, not product reload behavior. CI runs it only on Ubuntu 24.04 x64 in the JBR lane with `continue-on-error: true`. Daemon-discovery failures include sanitized diagnostics in the exception so CI logs retain them without relying on captured stderr.

Framework proofs require changed HTTP behavior and the expected engine route. In-place proofs also check affected bean identity and PID. Structural denials establish context-rebuild requirements, not enhanced support. GORM, URL mapping, and BootStrap rebuilds can have a brief unavailable window; a stable PID or bound port isn't zero-downtime. A BootStrap edit closes the previous context before replacement startup so destroy and init match a restart.

## Portable Engine Runner

```powershell
.\gradlew.bat :verification-runner:run --args="discovery"
.\gradlew.bat :verification-runner:run --args="stock"
.\gradlew.bat :verification-runner:run --args="run"
.\gradlew.bat :verification-runner:run --args="privacy"
```

`discovery` inspects available JBR installations. `stock` is a negative structural-redefinition control, not a supported application runtime. `run` exercises the real engine, enhanced JBR evolution, and publication privacy without replacing the framework HTTP suites. The runner can select a JBR executable with `--jbr`, `TRIUMPH_JBR_JAVA`, or `JBR_JAVA`. A manually installed runtime must be JBR 21 or 25 and accept `-XX:+AllowEnhancedClassRedefinition`.

`--allow-missing-jbr` permits only explicitly partial diagnostics. Don't describe such a run as a passing required proof. `--skip-gradle` assumes the probe artifacts already exist. See the [JVMTI control](jvmti-limits/README.md) and [enhanced engine probe](tier15-engine/README.md) for their narrower contracts.

## Results and Publication

The [results manifest](results/README.md) inventories the retained 2026-10-21/22 four-way reports and CSVs. Timing begins at source-write-start and ends at matching HTTP behavior in that comparison. Other probes can use different boundaries; don't combine engine, compile, and visibility timings as disjoint phases. Failed or stale observations aren't successful reload latencies.

The retained HotSwap and DevTools reports include full Gradle compilation through warm owned daemons, not IntelliJ-style incremental compilation. New comparison runs default to the incremental model documented in the [fixture methodology](../samples/grails-scale/README.md#timing-boundaries-and-tradeoffs); `-Ptriumph.comparisonCompile=gradle` selects the historical path. Keep the historical caveat with the published numbers until replacement evidence is published.

The `privacy` mode scans tracked Markdown, PowerShell, and verification result text/CSV for forbidden local paths, identity fields, and secrets. It also checks that local links in the result manifest resolve to tracked files. Stage new evidence and deletions before running it. It isn't a complete secret audit or a repository-wide Markdown link checker.
