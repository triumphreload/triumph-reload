# Grails reload timings on 18 December 2026

Triumph returned the expected response on all 14 selected edits. It was faster than HotSwap on three of their ten shared edits, all GSP changes. Triumph beat the faster DevTools configuration on five of six edits, including every code edit in that subset. The earlier [21-edit matrix](2026-12-18-grails-scale-matrix.md) determined the selection. Its timings are separate.

One measured attempt per cell, zero excluded warmup iterations. These are observations from sequential batches on one Windows 11 x64 machine. Differences of a few tens of milliseconds are especially sensitive to polling and load. [All 36 measurements](2026-12-18-grails-scale-parity-attempts.csv) include compile scopes, VM settings, timestamps and stability checks.

## Seconds from source write to correct HTTP response

Lower is faster. A negative difference favors Triumph. The last column compares against the faster DevTools result on that row. A dash means that pairing was outside this rerun.

| Edit | Triumph | HotSwap | DevTools external | DevTools Grails | Δ vs HotSwap | Δ vs best DevTools |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| controller body | 1.048 | 0.804 | — | — | +0.244 | — |
| GORM service body | 1.080 | 0.513 | — | — | +0.567 | — |
| GORM service add finder | 2.574 | 1.157 | 5.866 | 6.940 | +1.417 | -3.292 |
| taglib body | 1.091 | 0.737 | — | — | +0.354 | — |
| interceptor body | 0.998 | 0.501 | — | — | +0.497 | — |
| Message bundle | 0.125 | 0.008 | 0.006 | 0.058 | +0.117 | +0.118 |
| controller add action | 4.177 | — | 6.889 | 6.853 | — | -2.676 |
| controller signature | 3.677 | — | 5.436 | 6.774 | — | -1.760 |
| controller add field | 3.610 | — | 5.359 | 7.089 | — | -1.749 |
| GSP body | 0.097 | 0.192 | — | — | -0.095 | — |
| taglib add field | 3.458 | — | 6.197 | 6.100 | — | -2.642 |
| GSP layout | 0.408 | 0.581 | — | — | -0.173 | — |
| GSP template | 0.112 | 0.155 | — | — | -0.043 | — |
| command constraint | 0.658 | 0.409 | — | — | +0.250 | — |

## What changed the result

**The finder really ran.** The endpoint used the existing injected GORM service to find one customer and reject a missing one. It checked that a database query happened in a transaction. The enhanced Triumph attempt also required the original service, controller and process identities. A separate live test made a second service-body edit and verified the finder still worked. This proves this additive finder on the tested service. A service with user-defined initialization, ambiguous caller evidence or an unsafe proxy can still require a context rebuild.

**The remaining HotSwap gap is measurable.** Across the four body edits, median elapsed time was 1.064 s for Triumph and 0.625 s for HotSwap. Triumph's logged redefine phase had a median of 413 ms and the debugger's redefine call had a median of 175 ms. Those spans have different boundaries. The driver knows which files it just wrote, publishes incremental output and sends only the changed loaded classes to JDWP. Triumph waits for filesystem notifications and 75 ms of quiet, checks ownership and previous bytes, and coordinates framework refresh and rollback. The JDWP capability probe now runs after the measured requests. All ten probes successfully added a method.

For the finder, Triumph spent 1,231 ms in classification, including a 394 ms selected compile plus checks against a second compile of the same three sources with the previous service. That control distinguishes real changes to callers from differences between Gradle and the runtime compiler. Triumph's redefine phase took 379 ms. HotSwap spent 747 ms compiling and 148 ms in JDWP redefinition. Phase timers overlap and should not be summed. Each route redefined the service and its generated implementation.

The [debugger](https://github.com/openjdk/jdk21u/blob/master/src/jdk.jdwp.agent/share/native/libjdwp/VirtualMachineImpl.c#L443) and [Java instrumentation](https://github.com/openjdk/jdk21u/blob/master/src/java.instrument/share/native/libinstrument/JPLISAgent.c#L1220) both invoke JVMTI RedefineClasses. [JetBrains Runtime's enhanced implementation](https://github.com/JetBrains/JetBrainsRuntime/blob/jbr21/src/hotspot/share/prims/jvmtiEnhancedRedefineClasses.cpp#L2068-L2085) marks compiled methods across the VM for deoptimization. Triumph runs Groovy compilation in the server JVM and the comparison driver runs its compiler outside it. These timings alone cannot isolate the cost of that difference.

**The DevTools winner depends on the work before restart.** Both configurations use [Spring Boot's classpath watcher](https://github.com/spring-projects/spring-boot/blob/v4.1.1/module/spring-boot-devtools/src/main/java/org/springframework/boot/devtools/filewatch/FileSystemWatcher.java), with a one-second polling interval and 400 ms quiet period. The external driver compiles the known files immediately. The bootRun-style launch waits for [Grails to detect and compile the source](https://github.com/apache/grails-core/blob/v8.0.0/grails-core/src/main/groovy/grails/boot/GrailsApp.groovy). Both logged one restart for each code change. On the controller field edit, application startup differed by only 159 ms (3.067 vs 3.226 s), but end-to-end time differed by 1.730 s. Most of that gap was outside application startup. The action and tag library field differences between DevTools modes were under 100 ms each. Both configurations excluded messages.properties from restart. The 6 ms external result measures immediate resource publication and HTTP receipt. HotSwap did no JVM redefinition for the message bundle or the three GSP changes.

## What the clock excludes

The clock starts immediately before the first source write and stops on receipt of the complete expected HTTP 200 response that stays correct. The harness checked the old response, polled during compilation, checked the database after the edit and kept observing for at least 60 seconds after the first match. Late completion can extend observation. Across 43,394 matching responses there were zero failed polls after the first match. This does not guarantee uninterrupted service before that match. Browser refresh delivery, rendering and painting are outside these timings.

Each attempt started a fresh server. Triumph prepared 55 controller baselines before accepting edits. The [14 startup intervals](2026-12-18-grails-scale-parity-startup.csv) from the published-provenance log to the controller-ready log ranged from 10.122 to 12.916 s, median 10.563 s. This interval includes other engine startup work. The engine invalidates those entries after a transaction. The external compiler also compiled the old version of the specific edited source before timing. The attempts file records that cost in `baselineCompileMillis`. The results describe a first edit on a ready server. Subsequent edits may have different costs.

The next useful experiment is to reuse validated compiler output across edits when the source and its dependencies are unchanged. Measure a sequence of edits in one running server and report time to readiness separately. Keep the caller comparison, transaction check and rollback evidence until the replacement has equivalent coverage.

## Reproduction

Use a clean checkout of `ce30cc3a4c2246597eda60335dcfadfa80d65d95` with JetBrains Runtime 21.0.11+1-b1163.116, enhanced class redefinition, Grails 8.0.0, Spring Boot 4.1.1 and the 50-domain fixture. The harness uses a modeled incremental compiler for the external configurations. It does not launch IntelliJ IDEA. The Grails configuration uses bootRun-style startup. Complete both Triumph slices and check the logs before starting other modes.

```powershell
.\gradlew.bat :verification-runner:proveScaleComparison "-Ptriumph.comparisonModes=TRIUMPH" "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" "-Ptriumph.comparisonChanges=gorm-service-add-finder,controller-body,gorm-service-body,taglib-body,interceptor-body,i18n" "-Ptriumph.comparisonCompile=incremental" --console=plain --max-workers=4
.\gradlew.bat :verification-runner:proveScaleComparison "-Ptriumph.comparisonModes=TRIUMPH" "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" "-Ptriumph.comparisonChanges=controller-add-action,controller-signature,controller-add-field,taglib-add-field,gsp-body,gsp-layout,gsp-template,command-constraint" "-Ptriumph.comparisonCompile=incremental" --console=plain --max-workers=4
.\gradlew.bat :verification-runner:proveScaleComparison "-Ptriumph.comparisonModes=HOTSWAP" "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" "-Ptriumph.comparisonChanges=gorm-service-add-finder,controller-body,gorm-service-body,taglib-body,interceptor-body,i18n,gsp-body,gsp-layout,gsp-template,command-constraint" "-Ptriumph.comparisonCompile=incremental" --console=plain --max-workers=4
.\gradlew.bat :verification-runner:proveScaleComparison "-Ptriumph.comparisonModes=DEVTOOLS,DEVTOOLS_BOOTRUN" "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" "-Ptriumph.comparisonChanges=gorm-service-add-finder,controller-add-action,controller-signature,controller-add-field,taglib-add-field,i18n" "-Ptriumph.comparisonCompile=incremental" --console=plain --max-workers=4
```
