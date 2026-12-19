# Does a persistent Groovy compiler help Triumph?

**Keep it optional.** All 54 timed attempts returned the expected edited HTTP response and stayed correct through follow-up. The worker beat both in-process controls on all six repeat saves. The first edit, startup and the GORM finder tell a different story.

[Raw HTTP attempts](2026-12-18-grails-compiler-worker-attempts.csv) · [Startup preparation](2026-12-18-grails-compiler-worker-startup.csv)

## Saves in a running application

Each application handled an edit (1), reversal (2) and reapplication (3). Numbers are seconds to the complete edited HTTP response. Bold marks the lowest observed time. The controller, GORM service and interceptor each had their own session. We repeated the in-process control after the worker and HotSwap runs to check for changes in machine load.

| Edit and save | Triumph local before | Triumph worker | Triumph local after | HotSwap |
| --- | ---: | ---: | ---: | ---: |
| Controller 1 | 0.984 | 1.188 | 1.366 | **0.643** |
| Controller 2 | 1.066 | 0.965 | 1.417 | **0.552** |
| Controller 3 | 1.345 | 0.831 | 1.513 | **0.474** |
| GORM service 1 | 0.685 | **0.556** | 0.809 | 0.630 |
| GORM service 2 | 0.792 | **0.502** | 0.736 | 0.538 |
| GORM service 3 | 0.743 | **0.513** | 0.838 | 0.574 |
| Interceptor 1 | 0.691 | **0.517** | 0.752 | 0.600 |
| Interceptor 2 | 0.742 | 0.519 | 0.798 | **0.455** |
| Interceptor 3 | 0.825 | 0.498 | 0.999 | **0.495** |
| **Median, saves 2 and 3 only** | **0.808** | **0.516** | **0.918** | **0.516** |

Across the six reversals and reapplications, the worker reduced median latency by 36% and 44% against the two in-process controls. The worker beat HotSwap on the two GORM service repeats. HotSwap won both controller and both interceptor repeats. Median times effectively tied, but those different outcomes matter for users editing one type of file. A 4 ms difference on the third interceptor save is within the 40 ms polling interval.

For those six repeat saves the median Groovy preview compile took 103 ms in the worker and 311 and 308 ms in process. Median JVM redefinition took 153 ms with the worker and 179 and 194 ms in process. Most of the observed reduction came from compilation. These are overlapping diagnostics inside the HTTP interval. They do not replace the request measurements.

## First edit in a freshly started application

| Edit | Triumph local | Triumph worker | HotSwap |
| --- | ---: | ---: | ---: |
| Controller | 2.143 | 1.082 | **0.834** |
| GORM service | 0.828 | 0.743 | **0.631** |
| GORM finder | 3.877 | 4.918 | **1.596** |
| Tag library | 0.771 | 1.135 | **0.569** |
| Interceptor | 0.944 | 0.990 | **0.517** |
| Command constraint | 0.620 | 0.734 | **0.410** |

The worker was quicker than local compilation on two of six first edits. HotSwap was quickest on all six. The first controller result varied substantially between runs. Treat individual timings as samples.

The worker finder took 4.918 s against 3.877 s locally. Selection and revalidation of the three-source compilation group took 2.463 s with the worker and 1.343 s locally. JVM redefinition was only 203 and 184 ms respectively. This run cannot establish why selection took longer. The worker cannot remove the application's ownership, scope, publication or rollback checks.

## Startup and limits

The six fresh application processes per Triumph configuration spent a median 7.744 s with the worker and 4.066 s locally between the published-provenance log and completion of baseline preparation. This interval includes launching the worker and preparing seven Groovy baselines. It excludes the rest of startup. The session runs independently measured 6.123 s with the worker and 3.275 and 3.692 s for the two in-process controls. HotSwap's baseline compile time is in the attempts CSV. No total application startup time or memory use was measured.

The worker requires an extra JVM with a 768 MiB maximum heap, normal compiler tiering and a fixed dependency classpath. It handles staged pure Groovy compilations under the standard application loader. Java, mixed compilation and replacement loaders retain the local compiler. A context rebuild ends the experiment for that application. The worker clears Groovy's file-backed decompiler cache between requests because an unchanged class-file location can retain stale method metadata. The internal cache layout was checked for Groovy 4 and 5. Custom transforms depending on application state or other JVM properties need their own equivalence checks.

## What counted

- Windows 11 amd64, JBR 21.0.11+1-b1163.116, Grails 8 scale application, 50 domains and 159 sources, commit `91aa261e990520d8853efa6ccdbc52d80acce888`. The application JVM used C1 and enhanced redefinition for all attempts. The external HotSwap compiler ran in the comparison driver. The worker ran in its own JVM. The comparison batches ran sequentially.
- The clock starts immediately before source writing. Requests begin after the write. Only the complete correct HTTP 200 response counts. A minimum of 60 seconds of follow-up polls and a database-backed check followed each success. The first and stable matches coincided in all 54 attempts. Every application PID stayed the same and every Triumph attempt used one in-place batch. The finder compiled three sources and the other edits compiled one each.
- The worker PID had to match the PID that prepared the baseline. No local fallback could count as a worker timing. Nine worker processes handled 15 timed saves across six individual edits and three multi-save sessions. The method-addition control passed after each HotSwap process finished its measured steps.
- Separate untimed verification compiled eligible sources both ways, comparing generated names, ownership and bytes. The 11 scale proofs included a follow-up service edit after the finder, command reversal, domain and URL rebuilds, and the first page request after a browser reload event. The worker test also exercised syntax recovery, removal and replacement of a referenced Java method, and forced worker termination followed by recovery. The full engine and verification suites passed. After the final retirement cleanup, the worker, domain rebuild and finder tests passed again.
- This is a targeted experiment with one measured sample per cell and no warmup iterations. Session saves are related observations. The results establish feasibility on this fixture. They cannot establish equivalent behavior on every application, a statistically reliable speed ranking or browser paint latency. The [earlier five-configuration comparison](2026-12-18-grails-scale-speed.md) covers other scenarios.

## Reproduction

Run in a clean checkout with the repository's comparison stop rules. First run `./gradlew :verification-runner:proveScaleReloads -Ptriumph.verifyGroovyWorker=true` for byte parity. Require a clean first Triumph slice before proceeding through the remaining commands.

```powershell
$edits = 'controller-body,gorm-service-body,gorm-service-add-finder,taglib-body,interceptor-body,command-constraint'
$saves = 'controller-body,gorm-service-body,interceptor-body'
function Invoke-CompilerMeasurement($modes, $changes, $worker, $session) {
    .\gradlew.bat :verification-runner:proveScaleComparison --console=plain --max-workers=4 `
        "-Ptriumph.comparisonModes=$modes" "-Ptriumph.comparisonChanges=$changes" `
        "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" `
        "-Ptriumph.comparisonCompile=incremental" "-Ptriumph.comparisonOptimizedLaunch=true" `
        "-Ptriumph.comparisonGroovyWorker=$worker" "-Ptriumph.comparisonSession=$session"
    if ($LASTEXITCODE) { throw "Comparison failed" }
}
Invoke-CompilerMeasurement TRIUMPH $edits true false
Invoke-CompilerMeasurement 'TRIUMPH,HOTSWAP' $edits false false
Invoke-CompilerMeasurement TRIUMPH $saves false true
Invoke-CompilerMeasurement 'TRIUMPH,HOTSWAP' $saves true true
Invoke-CompilerMeasurement TRIUMPH $saves false true
```
