# CPU-gated Triumph and enhanced HotSwap comparison (`3f25f77`)

Every accepted timing below passed the revised Windows CPU monitor (`ComparisonCpu`: 5 consecutive 1-second pre-edit idle samples ≤ 15% total CPU, and ~205 ms `GetSystemTimes` windows throughout each edit with < 85% total CPU and ≤ 15% estimated background CPU). All 26 accepted attempts and 1 CPU-rejected attempt were recorded on clean detached checkouts of commit `3f25f77a3413f8ef340b113c34ce1638919b6e1c`.

**Triumph returned the edited HTTP 200 response sooner than enhanced HotSwap on 9 of 10 shared first edits and 3 of 3 controller session saves** (12 of 13 total matched comparisons), including all 6 class-redefinition edits and all 3 GSP resource edits. All 26 accepted saves completed with **34,160 matching HTTP 200 polls**, **zero post-first-match failures**, and a passing database-backed check after 60 seconds of observation.

[All 27 recorded attempts](2026-12-19-grails-hotswap-parity-3f25f77-attempts.csv) include all 20 shared first edits, all 6 accepted controller session saves, and the 1 HotSwap session attempt rejected by `ComparisonCpu` (`window 3, total 42.41%, estimated background 16.07%`). Times start immediately before the source write and end when the complete matching HTTP 200 response arrives. Smaller is faster. Bold marks the lower sample when the difference is at least 40 ms (the harness polling interval). One measured iteration per cell establishes a clean CPU-qualified snapshot, not a multi-sample distribution.

## First edit after startup (10 shared edits)

| Edit | Triumph | HotSwap | Delta (T − H) | Triumph CPU (idle / total / bg) | HotSwap CPU (idle / total / bg) |
| --- | ---: | ---: | ---: | --- | --- |
| Controller body | **509 ms** | 723 ms | -214 ms | 4.7% / 42.4% / 8.5% | 3.9% / 53.6% / 8.7% |
| GORM service body | **377 ms** | 459 ms | -82 ms | 1.8% / 26.0% / 6.3% | 3.2% / 24.1% / 8.7% |
| GORM finder | **981 ms** | 1,080 ms | -99 ms | 1.7% / 41.5% / 8.0% | 3.3% / 39.9% / 2.4% |
| Tag library body | 351 ms | 383 ms | -32 ms | 3.3% / 27.8% / 6.8% | 2.7% / 32.9% / 7.7% |
| Interceptor body | **337 ms** | 387 ms | -50 ms | 3.5% / 23.6% / 1.0% | 2.8% / 21.4% / 1.4% |
| Command validation | **330 ms** | 384 ms | -54 ms | 4.1% / 28.4% / 7.2% | 2.1% / 36.5% / 2.4% |
| GSP body | **109 ms** | 179 ms | -70 ms | 2.0% / 8.7% / 2.4% | 2.7% / 6.3% / 0.5% |
| GSP layout | **302 ms** | 469 ms | -167 ms | 3.1% / 10.6% / 1.9% | 12.3% / 10.1% / 4.3% |
| GSP template | **114 ms** | 183 ms | -69 ms | 2.3% / 8.6% / 0.5% | 2.6% / 6.7% / 1.0% |
| Messages (i18n) | 54 ms | **9 ms** | +45 ms | 5.5% / 5.8% / 1.9% | 2.9% / 4.8% / 2.4% |

- All 6 Triumph class-redefinition edits hit the speculative Groovy worker (`speculative=hit`) and compiled minimal scope (`1/159` on the 5 single-file edits; `3/159` on `gorm-service-add-finder`).
- On `taglib-body`, the 32 ms gap is smaller than the 40 ms polling step (treat as tied/slight Triumph lead). Preserving compiled GSP template caches on proven isolated TagLib closure literal edits cut Triumph from 612 ms (`2026-12-19-grails-hotswap-overhead.md`) to 351 ms.
- On `gorm-service-add-finder`, eliminating redundant GORM certificate/output/snapshot work and overlapping the predicted worker compile cut Triumph from 2,455 ms visible (2,202 ms engine) to 981 ms visible (756 ms engine).
- On `i18n`, Triumph's engine eviction completed in 9 ms; the 54 ms visible time reflects the 15 ms filesystem watcher quiet window plus one 40 ms HTTP polling step, whereas the HotSwap driver knows the changed path directly and copies it in ~1.6 ms before the first poll.

## Controller saves in one running application per tool

| Edit | Triumph | HotSwap | Delta (T − H) | Triumph CPU (idle / total / bg) | HotSwap CPU (idle / total / bg) |
| --- | ---: | ---: | ---: | --- | --- |
| Edit (1-forward) | **519 ms** | 656 ms | -137 ms | 4.1% / 30.8% / 7.7% | 2.8% / 39.9% / 0.5% |
| Undo (2-reverse) | **459 ms** | 583 ms | -124 ms | 3.0% / 29.0% / 5.4% | 3.7% / 40.9% / 2.2% |
| Reapply (3-forward) | 429 ms | 457 ms | -28 ms | 3.6% / 25.5% / 1.0% | 9.7% / 32.2% / 7.1% |

During the initial combined session run (`session-part1`), all 3 Triumph saves qualified cleanly, and the first HotSwap save returned HTTP 200 in 712 ms before `ComparisonCpu` rejected window 3 (42.41% total, 16.07% estimated background > 15%). That rejected attempt is preserved in the CSV; HotSwap's 3-step session was then rerun cleanly in `session-part2` with all 3 saves passing CPU qualification.

## What changed since `2026-12-19-grails-hotswap-overhead.md`

1. `2031890` — Preserved compiled GSP template caches on proven isolated `TagLib` closure literal edits.
2. `5eddb28` — Eliminated redundant GORM finder verification, I/O, and snapshot overhead (byte-certified Grails/Groovy JAR cache, single-pass `Files.walkFileTree` + parallel `PublishedClassBytes` preload, Pass 1→2 reuse with fresh pre-publication verification, linear identifier scan, unchanged caller retention, finder-specific framework scope).
3. `61e95f6` — Overlapped speculative Groovy worker compilation with the watcher quiet period and GORM finder selection, plus system launch-root caching (retaining full Groovy `Phases.ALL`).
4. `e4de19d` — Accepted `purpose=speculative` worker logs in comparison worker ownership verification.
5. `3f25f77` — Proved controller `this.render(Map|literal)`, `this.request` attribute calls, and Grails 8 exception-handler `Method.invoke` array stores in `GrailsRequestExecution` while rejecting arbitrary array stores, escaping maps, slot-0 overwrites, and unrelated receivers.

## Run details

Windows 11, Grails 8 scale fixture (50 domains, 159 sources), JetBrains Runtime `21.0.11+1-b1163.116`, enhanced class redefinition (`-XX:+AllowEnhancedClassRedefinition`) and C1 (`-XX:TieredStopAtLevel=1`) on both application JVMs. Triumph ran with `-Dtriumph.reload.experimentalGroovyWorker=enabled`; HotSwap ran with incremental compilation and JDWP. Every HotSwap run passed its post-measurement enhanced method-addition control. One measured iteration and zero warmups per cell. Application startup, baseline preparation, idle waits, and 60-second stability checks are outside the edit timer.

Reproduce on a clean checkout of `3f25f77`:

```powershell
function Invoke-SharedEdits($modes, $changes, $worker, $session) {
    .\gradlew.bat :verification-runner:proveScaleComparison --console=plain --max-workers=4 `
        "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" `
        "-Ptriumph.comparisonCompile=incremental" "-Ptriumph.comparisonOptimizedLaunch=true" `
        "-Ptriumph.comparisonModes=$modes" "-Ptriumph.comparisonChanges=$changes" `
        "-Ptriumph.comparisonGroovyWorker=$worker" "-Ptriumph.comparisonSession=$session"
    if ($LASTEXITCODE) { throw "Comparison failed" }
}
Invoke-SharedEdits TRIUMPH 'controller-body,interceptor-body' true false
Invoke-SharedEdits TRIUMPH 'gorm-service-body,gorm-service-add-finder,gsp-body,taglib-body,i18n,gsp-layout,gsp-template,command-constraint' true false
Invoke-SharedEdits HOTSWAP 'controller-body,gorm-service-body,gorm-service-add-finder,gsp-body,taglib-body,interceptor-body,i18n,gsp-layout,gsp-template,command-constraint' false false
Invoke-SharedEdits 'TRIUMPH,HOTSWAP' 'controller-body' true true
```
