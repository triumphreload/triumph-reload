# Triumph and enhanced HotSwap on the ten shared Grails edits

**CPU load was unmonitored in these runs.** The two tools ran sequentially. The logs establish which HTTP responses the client received, but cannot show whether unrelated work affected the timings.

Triumph returned the correct response sooner on six first edits, HotSwap on four. Two gaps were smaller than the 40 ms polling interval. Treat those as inconclusive. All 20 attempts passed, with 23,581 matching polls and zero misses after the first correct response.

[All 28 measured saves](2026-12-19-grails-hotswap-overhead-attempts.csv) include the 20 first edits, six controller session saves and two earlier checks. Times start immediately before the source write and end when the entire matching HTTP 200 response has arrived. Smaller is faster. Bold marks the lower sample for differences of at least 40 ms. One observation per cell cannot establish a consistent ranking.

## First edit after startup

| Edit | Triumph | HotSwap |
| --- | ---: | ---: |
| Controller body | **679 ms** | 830 ms |
| GORM service body | 494 ms | 484 ms |
| GORM finder | 2,455 ms | **1,082 ms** |
| Tag library body | 612 ms | **381 ms** |
| Interceptor body | 411 ms | 450 ms |
| Command validation | **358 ms** | 407 ms |
| GSP body | **139 ms** | 180 ms |
| GSP layout | **324 ms** | 503 ms |
| GSP template | **117 ms** | 177 ms |
| Messages (i18n) | 58 ms | **8 ms** |

The first six rows required real class changes. Both tools compiled one source per edit except for the finder, which compiled three of 159. The other four rows measured resource handling. The HotSwap driver already knows the changed file and copies it directly. Triumph waits for its filesystem watcher.

## Controller saves in one running application per tool

| Edit | Triumph | HotSwap |
| --- | ---: | ---: |
| Edit | **517 ms** | 740 ms |
| Undo | **480 ms** | 555 ms |
| Reapply | **477 ms** | 549 ms |

The separate session changed the dispatched controller action, reverted it and reapplied it. Every step required an exact response from `/customer/evidenceAction` and at least another minute of successful requests. Session results are kept separate from the fresh processes above.

## Costs and limits

- The optional Triumph compiler worker used a dedicated JVM with a 768 MiB maximum heap. Median preparation of seven individual baselines and one three-source finder control took 5.144 s. The interval from the last single-source compile log to the prepared finder log was 0.887 s at the median, included in that total. This includes output and provider checks. Neither interval represents full app startup. The HotSwap driver compiled an initial baseline before each edit scenario, recorded separately in the CSV.
- On the controller, framework scope preparation took 13 ms and publication 12 ms. The first diagnostic run on `40f80f2` took 1,322 ms overall, including 803 ms for compilation. The final run took 679 ms including 237 ms for compilation. The additional startup group includes this controller, so warmup and run variability may both contribute.
- The finder used the prepared control, ran a transactional database query and kept the original service. It spent 710 ms selecting the group across two passes, 604 ms compiling the edited group, 166 ms checking the prepared control and 163 ms in JVM redefinition. The 2,013 ms before redefinition alone exceeded the entire HotSwap response time. Phases overlap.
- Tag library reload completed internally in 310 ms. The full rendered response took 612 ms. This includes detection, polling and rendering, which the engine timer cannot isolate.
- The comparison sent HTTP requests to real controller actions. The harness compared complete UTF-8 bodies, allowing numeric runtime identifiers in JSON to vary. It disabled caching and redirects, followed the first match for at least 60 seconds and checked a database-backed endpoint. This measures server responses. Browser repaint and automatic navigation were outside the test.

## Run details

Windows, Grails 8 scale fixture, 50 domains, 159 sources, JetBrains Runtime 21.0.11+1-b1163.116. Both application JVMs used enhanced redefinition and C1. The driver used incremental compilation for HotSwap. Every post-measurement HotSwap method-addition control passed. Triumph used its own compiler with the experimental worker enabled. One measured iteration and no warmup iterations. The runs were sequential, with Triumph first. The application startup and baseline preparations were outside each edit clock.

The harness recorded December 19, 2026 (UTC). The local date was December 18. Stage `initial` used `40f80f2` for the Triumph controller and interceptor slice. Stages `comparison` and `session` used `cff7e118b16349934ea710f2fdcd2483e03e0913`. The ten edits were selected from the previous full comparison because HotSwap succeeded on them. The eleven previously unsupported scenarios were outside this run.

Use a clean checkout of the measured commit. Follow the comparison stop rules between invocations. The first command reproduces the final finder check. The same controller and interceptor check used at the earlier commit can also be run first on the final commit.

```powershell
function Invoke-SharedEdits($modes, $changes, $worker, $session) {
    .\gradlew.bat :verification-runner:proveScaleComparison --console=plain --max-workers=4 `
        "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" `
        "-Ptriumph.comparisonCompile=incremental" "-Ptriumph.comparisonOptimizedLaunch=true" `
        "-Ptriumph.comparisonModes=$modes" "-Ptriumph.comparisonChanges=$changes" `
        "-Ptriumph.comparisonGroovyWorker=$worker" "-Ptriumph.comparisonSession=$session"
    if ($LASTEXITCODE) { throw "Comparison failed" }
}
$shared = 'controller-body,gorm-service-body,gorm-service-add-finder,gsp-body,taglib-body,interceptor-body,i18n,gsp-layout,gsp-template,command-constraint'
Invoke-SharedEdits TRIUMPH gorm-service-add-finder true false
Invoke-SharedEdits TRIUMPH ($shared.Replace('gorm-service-add-finder,','')) true false
Invoke-SharedEdits HOTSWAP $shared false false
Invoke-SharedEdits 'TRIUMPH,HOTSWAP' controller-body true true
```
