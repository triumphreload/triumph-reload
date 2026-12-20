# CPU-gated Grails 9.0.0-M1 Triumph scale snapshot (`6cf71c5`)

Every accepted timing below passed the Windows CPU monitor (`ComparisonCpu`: 5 consecutive 1-second pre-edit idle samples <= 15% total CPU, and ~205 ms `GetSystemTimes` windows throughout each edit with < 85% total CPU and <= 15% estimated background CPU). All 11 accepted measurements were recorded on a clean checkout of commit `6cf71c5` (`2.0.x`, Triumph Reload `2.0.0-M1`) exercising `samples/grails-scale` (50 GORM domains, 159 Groovy sources) on Grails `9.0.0-M1`, Spring Boot `4.2.0`, Groovy `6.0.1`, and JetBrains Runtime `21.0.11` (`-XX:+AllowEnhancedClassRedefinition`, `-XX:TieredStopAtLevel=1`).

Times start immediately before the source write and end when the complete matching HTTP 200 response arrives. Startup, baseline preparation, idle waits, and 60-second post-edit stability checks are outside the edit timer. Smaller is faster. One measured iteration per cell establishes a clean CPU-qualified snapshot, not a multi-sample distribution.

## Measured Triumph Reload edits (Grails 9.0.0-M1 vs. Grails 8.1 and 8.0 baselines)

| Edit | Tier | Grails 9.0.0-M1 (`6cf71c5`) | Grails 8.1 (`3f25f77`) | Grails 8.0 (`13777d5`, pre-worker) | Engine ms (9.0.0-M1) | Compile scope | CPU (idle / peak / bg) |
| --- | --- | ---: | ---: | ---: | ---: | --- | --- |
| Controller body | `IN_PLACE` | 583 ms | 509 ms | 1,050 ms | 478 ms | `1 / 159` (`speculative=hit`) | 4.2% / 31.7% / 3.4% |
| GORM service body | `IN_PLACE` | 526 ms | 377 ms | 742 ms | 420 ms | `1 / 159` (`speculative=hit`) | 10.7% / 34.8% / 11.5% |
| GORM finder (add) | `IN_PLACE_ENHANCED` | 1,154 ms | 981 ms | 3,414 ms | 925 ms | `3 / 159` (`speculative=hit`) | 6.5% / 48.6% / 3.9% |
| Tag library body | `IN_PLACE` | 437 ms | 351 ms | 945 ms | 352 ms | `1 / 159` (`speculative=hit`) | 6.4% / 20.7% / 1.4% |
| Interceptor body | `IN_PLACE` | 518 ms | 337 ms | 640 ms | 408 ms | `1 / 159` (`speculative=hit`) | 11.1% / 34.8% / 11.1% |
| Command constraint | `IN_PLACE` | 431 ms | 330 ms | 460 ms | 344 ms | `1 / 159` (`speculative=hit`) | 2.6% / 28.9% / 6.7% |
| GSP body | `RESOURCE` | 120 ms | 109 ms | 119 ms | 73 ms | cache eviction | 14.4% / 14.3% / 4.8% |
| GSP layout | `RESOURCE` | 316 ms | 302 ms | 307 ms | 104 ms | cache eviction | 4.8% / 10.1% / 4.8% |
| GSP template | `RESOURCE` | 113 ms | 114 ms | 133 ms | 60 ms | cache eviction | 5.5% / 13.9% / 6.3% |
| Messages (i18n) | `RESOURCE` | 57 ms | 54 ms | 60 ms | 6 ms | cache eviction | 4.3% / 5.3% / 3.4% |
| Controller signature | `CONTEXT_REBUILD` | 5,319 ms | n/a (not in `3f25f77` slice) | 7,327 ms | 4,379 ms | `2 / 159` (`speculative=hit`) | 8.9% / 38.2% / 4.8% |

One initial `gorm-service-add-finder` attempt returned HTTP 200 in 1,265 ms (`IN_PLACE_ENHANCED`, `3 / 159`, `speculative=hit`) before `ComparisonCpu` rejected window 6 (52.68% total, 15.63% estimated background > 15%); the rerun qualified cleanly at 1,154 ms (3.85% background peak).

## Key observations

- **Zero full compiles:** Every code edit hit the speculative Groovy 6 compiler worker (`speculative=hit`) and compiled minimal scope (`1/159` on single-file edits, `2/159` on `controller-signature`, `3/159` on `gorm-service-add-finder`).
- **Resources match Grails 8.1:** All four GSP and i18n edits stayed within -1 ms to +14 ms of the Grails 8.1 baseline (`57 ms` to `316 ms`).
- **In-place Groovy 6 edits:** Substantially faster than the pre-worker Grails 8.0 baseline (`13777d5`), and +74 ms to +181 ms relative to the Grails 8.1 worker baseline (`3f25f77`), reflecting Groovy 6 `invokedynamic` compilation/redefinition and additional compiler-property and bytecode verification. Investigating that small Groovy 6 delta is tracked as a post-`2.0.0-M1` optimization.
- **Structural context rebuild (`controller-signature`):** 2.0 seconds (-27%) faster than the Grails 8.0 baseline (`5,319 ms` vs. `7,327 ms`; `contextStart` fell from `5,592 ms` to `4,307 ms`).
- **Stability:** All 11 accepted edits completed their 60-second post-match observation window with zero HTTP failures.

## Reproduce

Run from a clean checkout of `6cf71c5` (Windows 11 amd64, JBR 21, incremental comparison compiler):

```powershell
function Invoke-TriumphSlice($changes) {
    .\gradlew.bat :verification-runner:proveScaleComparison --console=plain --max-workers=4 `
        "-Ptriumph.comparisonModes=TRIUMPH" "-Ptriumph.comparisonIterations=1" `
        "-Ptriumph.comparisonWarmups=0" "-Ptriumph.comparisonCompile=incremental" `
        "-Ptriumph.comparisonOptimizedLaunch=true" "-Ptriumph.comparisonGroovyWorker=true" `
        "-Ptriumph.comparisonSession=false" "-Ptriumph.comparisonChanges=$changes"
    if ($LASTEXITCODE) { throw "Comparison failed" }
}
Invoke-TriumphSlice 'controller-body,controller-signature'
Invoke-TriumphSlice 'gorm-service-body,gorm-service-add-finder,taglib-body,interceptor-body,command-constraint'
Invoke-TriumphSlice 'gsp-body,gsp-layout,gsp-template,i18n'
```
