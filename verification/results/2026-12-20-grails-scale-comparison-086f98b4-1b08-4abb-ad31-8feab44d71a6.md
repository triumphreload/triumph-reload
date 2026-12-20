# 50-domain Grails comparison

Date (UTC): 2026-12-20; git HEAD: `6cf71c5f14381eabc22f9a23758029a988755917`; OS: Windows 11 10.0 amd64; measured iterations: 1; excluded warmups per cell: 0; HotSwap/DevTools compile mode: `incremental`.

CPU sampling requires five consecutive seconds at or below 15% total load before each edit. CPU peaks are the highest consecutive sample averages (about 200 ms on Windows and 1 s elsewhere) through the stable response and observed publication, or the observation window on timeout. Startup and baseline compilation are outside the gate. Total CPU at or above 85% or estimated background CPU above 15% rejects the timing.

Grails native dev reload: not verified for every attempt; mode: TRIUMPH.

triumph.comparisonOptimizedLaunch=true applies -XX:TieredStopAtLevel=1 to every application JVM.

Triumph uses a separate Groovy compiler JVM with default tiering and a 768 MiB heap limit.

Fresh server per attempt (including warmups), not a warm application distribution. HotSwap/DevTools (external compiler) use the selected compile mode: incremental compiles changed sources and shape-affected dependents with the resolved fixture compiler settings; gradle uses full tasks through an owned warm daemon. Classpath/settings resolution and baseline compiler warmup before server launch are excluded. CSV compileScope and baselineCompileScope give distinct sources compiled over total sources where known. Baseline wall time is recorded separately; daemon PID is populated only for gradle.

GRAILS_NATIVE edits source only: no harness baseline/measured compilation, agent, JDWP, or DevTools. Grails owns source compilation and plugin notification. Its recompilation-start lines are retained in detail; they do not bound compile or apply duration, so those phases stay blank.

DEVTOOLS_BOOTRUN edits source only with Grails' native watcher enabled and DevTools on the classpath, without an agent, JDWP, or harness compiler. The app-directory launch matches bootRun's native compiler output. Detail records devtoolsRestarts from restart-trigger log lines within the observation window.

All durations are milliseconds. Cells show min/p50/max (nearest-rank), excluding warmups. Visibility and total measure source-write-start to the first complete correct HTTP response that stays correct, polled concurrently with compilation. Total is the end-to-end visibility latency, not a sum of overlapping phases. Non-applied edits have blank visibility/total latency; observation is the actual attempt window. First visible also records transient successes. Stable visible is the start of the final all-matching HTTP suffix, confirmed through 60 seconds after first visibility and at least 5 seconds after both the final suffix start and each observed engine/restart completion. Every non-match or HTTP error resets the candidate and increments post-first-match failures. The first match must arrive within 90 seconds of the source write. Triumph runs stop early on a full application compile, a stale request after an applied report, or a body or resource edit without a match within 30 seconds. The stability requirements must fit within 150 seconds. A final confirming response may finish up to 6 seconds later to allow for scheduling, connection and read time. Only the edited user URL returning its new value can establish visibility; compile, engine, JDWP and restart signals cannot. No first match within 90 seconds or no confirmed suffix by the end of extended observation reads Not supported (CSV not-supported), with blank stable latency. Harness/startup errors read Run failed (CSV run-failed), with no timing values. Not run (CSV not-run) is reserved for modes skipped after a Triumph stop rule; no skipped-mode state currently exists. Unavailable intervals are sampled bounds, not exact downtime. CSV records matchingPolls and the configured stabilityHorizonMillis=60000, stabilityHoldMillis=5000, visibilityDeadlineMillis=90000. Rejection is JDWP call latency only. Compile is selected compiler wall time including dependency expansion and publication. Triumph compile is reported only when logged; engineMillis preserves the logged duration. CONTEXT_REBUILD apply is the handler duration, already excluding compilation; in-place apply subtracts compile only when available from the enclosing engine duration. DevTools apply is the restart's Spring startup log duration, excluding detection/quiet period; absent timings stay blank. These phase bases are not interchangeable.

| Change | Mode | Outcome | Compile | Apply | First visible | Total | Observation | Rejection | Engine | Stable visible | Post-first-match failures | Stable confirmed | Observed through | Stability outcome | Longest unavailable |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| gorm-service-body | TRIUMPH | {applied=1} | 118.000/118.000/118.000 (n=1) | 302.000/302.000/302.000 (n=1) | 525.545/525.545/525.545 (n=1) | 525.545/525.545/525.545 (n=1) | 60533.368/60533.368/60533.368 (n=1) |  | 420.000/420.000/420.000 (n=1) | 525.545/525.545/525.545 (n=1) | 0.000/0.000/0.000 (n=1) | 60533.368/60533.368/60533.368 (n=1) | 60533.368/60533.368/60533.368 (n=1) | {stable=1} | 0.000/0.000/0.000 (n=1) |
| gorm-service-add-finder | TRIUMPH | {Run failed=1} |  |  |  |  |  |  |  |  |  |  |  | {} |  |
| taglib-body | TRIUMPH | {} |  |  |  |  |  |  |  |  |  |  |  | {} |  |
| interceptor-body | TRIUMPH | {} |  |  |  |  |  |  |  |  |  |  |  | {} |  |
| command-constraint | TRIUMPH | {} |  |  |  |  |  |  |  |  |  |  |  | {} |  |

## Target VM And JDWP Controls

- TRIUMPH: comparison.vm=OpenJDK 64-Bit Server VM;21.0.11+1-b1163.116;java=21.0.11+1-b1163.116;vendor=JetBrains s.r.o.;comparison.flags=[<proof-id>, -Dtriumph.comparison.application=com.triumphinteractive.reload.samples.grailsscale.Application, -Dtriumph.proof.disable-native-reload=true, -XX:+AllowEnhancedClassRedefinition, -XX:TieredStopAtLevel=1, -Dgrails.env=development, -Dbase.dir=<path>, -Dgrails.gsp.reload.interval=0, -javaagent:<path>, -Dtriumph.reload.baselineWarmup=sync, -Dtriumph.reload.experimentalGroovyWorker=enabled];comparison.enhanced=true;comparison.tieredStopAtLevel=1;comparison.control.loaded=1;comparison.grailsNativeReload=disabled;
- TRIUMPH: ;

## Non-applied Attempts

- TRIUMPH gorm-service-add-finder #1: run-failed:IllegalStateException:CPU contention during edit (window 6, total 52.68%, estimated background 15.63%)
