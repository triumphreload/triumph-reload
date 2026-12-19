# Verification Results Manifest

## CPU-gated HotSwap parity and idle-CPU checks on 2026-12-19

The [CPU-gated HotSwap parity report](2026-12-19-grails-hotswap-parity-3f25f77.md) compares Triumph and enhanced JDWP HotSwap across all 10 shared edits plus 3 controller session saves on [27 recorded attempts](2026-12-19-grails-hotswap-parity-3f25f77-attempts.csv). Supporting diagnostics cover [HotSwap overhead](2026-12-19-grails-hotswap-overhead.md) ([attempts](2026-12-19-grails-hotswap-overhead-attempts.csv)) and [idle-CPU gating](2026-12-19-grails-idle-cpu.md) ([attempts](2026-12-19-grails-idle-cpu-attempts.csv)).

## Persistent Groovy compiler experiment on 2026-12-18

The [targeted worker report](2026-12-18-grails-compiler-worker.md) compares in-process compilation, a separate warm compiler and HotSwap on [54 measured HTTP edits](2026-12-18-grails-compiler-worker-attempts.csv), with [startup preparation](2026-12-18-grails-compiler-worker-startup.csv) shown separately.

## Five configurations and repeated edits on 2026-12-18

The [21-edit comparison](2026-12-18-grails-scale-speed.md) reports all [105 first edits](2026-12-18-grails-scale-speed-attempts.csv) with the same C1 launch setting, [30 consecutive edits](2026-12-18-grails-scale-speed-sessions.csv), [six normal-tiering controls](2026-12-18-grails-scale-speed-control.csv) and [startup intervals](2026-12-18-grails-scale-speed-startup.csv). It supersedes earlier runs for this launch profile.

## HotSwap and DevTools follow-up on 2026-12-18

The [targeted rerun](2026-12-18-grails-scale-parity.md) covers all ten previous HotSwap successes and six comparisons against both DevTools configurations. [All 36 measurements](2026-12-18-grails-scale-parity-attempts.csv) · [Triumph startup intervals](2026-12-18-grails-scale-parity-startup.csv).

## All 21 edits across five configurations on 2026-12-18

The [full rerun](2026-12-18-grails-scale-matrix.md) covers all 105 cases on the same commit with the revised harness. [Table in seconds](2026-12-18-grails-scale-matrix.csv) · [All measurements](2026-12-18-grails-scale-matrix-attempts.csv). This replaces the earlier comparisons below.

## GORM comparison on 2026-12-18

The [three-edit rerun](2026-12-18-grails-scale-gorm.md) replaces the earlier GORM finder, property and basic collection timings for Triumph and both DevTools configurations. [All nine HTTP attempts](2026-12-18-grails-scale-gorm.csv) include measured compilation scope where available.

## All 21 edits across five configurations on 2026-12-17

The [same-commit comparison](2026-12-17-grails-scale-matrix.md) covers all 105 cases. [Table in seconds](2026-12-17-grails-scale-matrix.csv) · [All measurements and retry notes](2026-12-17-grails-scale-matrix-attempts.csv).

## In-place Grails reloads on 2026-12-17

The [targeted rerun](2026-12-17-grails-scale-in-place.md) covers the three edits that previously interrupted requests. The [HTTP observations](2026-12-17-grails-scale-in-place.csv) show no missed responses after the first match across all three runs.

## Six-edit recheck on 2026-12-17

The [same-commit recheck](2026-12-17-grails-scale-recheck.md) compares Triumph, enhanced HotSwap and incremental DevTools on six edits. The [18 observations](2026-12-17-grails-scale-recheck.csv) include timeouts and post-match misses. Three Triumph context rebuilds again interrupted requests after the first correct response.

## All 21 Triumph edits and five controller configurations on 2026-12-17

The [full HTTP report](2026-12-17-grails-scale-http.md) covers the 21 scenarios from the historical tables. The [attempt data](2026-12-17-grails-scale-http.csv) includes first and stable response times, matching requests, post-match misses, engine details and the commit for each run. Only the controller body and signature edits have same-commit comparisons across all five configurations.

## Initial Triumph controller reloads on 2026-12-17

[Per-edit results](2026-12-17-grails-scale-comparison-triumph-controllers.csv) from clean commit `79eb7556324c3fd91cde580badc940f20653b371`. The 50-domain application ran on Windows 11 x64, JetBrains Runtime 21.0.11+1-b1163.116, Grails 8.0.0 and Spring Boot 4.1.1. Grails native reloading was disabled. Each edit ran once on a fresh server with no warmup. These are individual observations. This initial run measured Triumph alone. The five-mode controller results are in the full report above.

| Edit | HTTP endpoint | Sources compiled | Save to correct response | Matching requests | Failures after first match |
| --- | --- | --- | --- | --- | --- |
| Controller body | `/customer/evidenceAction` | 1 of 159 | 1,558.823 ms | 1,270 | 0 |
| Private method signature and caller | `/customer/signatureAction` | 2 of 159 | 5,602.052 ms | 1,283 | 0 |

Both endpoints originally returned `controller-v1`. Timing started just before the first source write and ended when the client received the full HTTP 200 body `controller-v2`. The client polled for another minute to detect transient results. Every subsequent poll matched. Both processes kept their PID. The body edit kept the same probe controller instance. The signature edit replaced the context, which can briefly interrupt service before the first correct response.

To reproduce this slice from a clean checkout, run

```powershell
.\gradlew.bat :verification-runner:proveScaleComparison "-Ptriumph.comparisonModes=TRIUMPH" "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" "-Ptriumph.comparisonChanges=controller-body,controller-signature" --console=plain --max-workers=4
```

## Separate live browser check

During development I opened `/probe/page` in the scale application with automatic Triumph attachment. I changed one `page-v1` marker to `page-v2` in the GSP and saved the file. The browser reported a reload navigation, returned HTTP 200 and displayed `page-v2` without a manual refresh.

I also fetched the complete page in the browser with caching disabled and redirects rejected. Both bodies were 2,923 bytes. Before the save I computed the expected SHA-256 by changing just that marker in the original response.

| Page body | SHA-256 |
| --- | --- |
| Before the edit | `1546009b53e65f611e403083c860a62131f6d7e46104ed53b4fafee40c8a22c1` |
| Expected after the edit | `b6e5647f1a06eee2b0f93233a6ac81e11faa19e1b8f02f78aee6dcfc92fe012d` |
| Received on a fresh request after automatic reload | `b6e5647f1a06eee2b0f93233a6ac81e11faa19e1b8f02f78aee6dcfc92fe012d` |

The automated `ScaleReloadProofTest.firstPageRequestAfterBrowserReloadEventReturnsTheEditedHtml` separately checks the first HTTP response after the reload event without retries. The browser check and automated proof are functional checks and have no timing entry in the controller CSV.

## Historical four-way runs

The October 2026 reports used different compilation and HTTP checks. Keep those results separate from the December run.

| Mode | Report | Data |
| --- | --- | --- |
| Triumph | [2026-10-21 report](2026-10-21-grails-scale-comparison-triumph.md) | [CSV](2026-10-21-grails-scale-comparison-triumph.csv) |
| Grails native | [2026-10-21 report](2026-10-21-grails-scale-comparison-grails-native.md) | [CSV](2026-10-21-grails-scale-comparison-grails-native.csv) |
| Enhanced JDWP HotSwap | [2026-10-21 report](2026-10-21-grails-scale-comparison-hotswap.md) | [CSV](2026-10-21-grails-scale-comparison-hotswap.csv) |
| Spring Boot DevTools | [2026-10-22 report](2026-10-22-grails-scale-comparison-devtools.md) | [CSV](2026-10-22-grails-scale-comparison-devtools.csv) |

### Historical method and limits

The [fixture table and methodology](../../samples/grails-scale/README.md#measured-on-this-fixture) describe 21 edits per mode on one Windows/JBR 21 machine running Grails 8.0.0, three attempts per cell, zero warmups, fresh servers, and nearest-rank p50. The CSVs retain outcome, compilation, apply, visibility, observation-window, runtime-control, and detail fields. Stale and init-not-rerun observations aren't successful latency measurements.

HotSwap and DevTools include full Gradle compilation through warm owned daemons, not IntelliJ-style incremental compilation, and will be re-measured with that incremental workflow. Native Grails results have static-controller, abstract-service, and message-cache fixture limitations. Don't present this as a general IDE performance comparison.

## Publish results

```powershell
.\gradlew.bat :verification-runner:run --args="privacy"
```

See [verification prerequisites](../README.md) before running. Retain the exact command, date, runtime and framework versions, fixture, warmups, measured count, percentile method, timing boundaries, and outcomes with new results. Sanitize local paths and machine data, stage the artifacts, update this manifest, and run the privacy gate. Preserve mode-specific filenames so subsequent runs don't overwrite another mode's evidence.
