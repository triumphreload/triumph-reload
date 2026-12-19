# Grails scale fixture

A 50-domain Grails 8.0.0 application used for Triumph Reload testing. It is a scale fixture, not a user tutorial or a replacement for `samples/grails-sample`, which supplies the surgical framework proofs.

## Run

From the repository root, on enhanced JBR 21 (or supported JBR 25):

```powershell
./gradlew.bat :samples:grails-scale:bootRun
```

Alternatively:

```powershell
./gradlew.bat :samples:grails-scale:runGrailsScale
```

The app listens on [http://localhost:8099/](http://localhost:8099/). `GET /` lists all 50 resources with counts. `GET /probe` is the machine-parseable status line.

## Layers to edit

- GORM domains in `grails-app/domain` and GORM Data Services in `grails-app/services`
- Groovy controllers in `grails-app/controllers`
- GSP views, layouts, and templates in `grails-app/views`
- `ScaleTagLib` and `ScaleInterceptor`
- `grails-app/i18n/messages.properties` and `UrlMappings`
- Domain and command constraints, `application.yml`, and `BootStrap.init`

Regenerate committed domain/service/controller/view sources with `py -3 samples/grails-scale/generate-artefacts.py` or `./gradlew.bat :samples:grails-scale:generateScaleArtefacts`. The app works without running the generator. Triumph is attached through project dependencies on the engine and Grails adapter, not through same-build plugin application.

## How to read the comparison

The comparison exercises five modes, not the IntelliJ UI or HotswapAgent:

- `TRIUMPH`: in-process compilation with body redefinition, resource-cache eviction, or a same-PID Grails context rebuild.
- `GRAILS_NATIVE`: source saves feed Grails' native compiler/plugin watcher, without agents, JDWP, DevTools, or harness compilation.
- `HOTSWAP` (HotSwap (IntelliJ debugger)): IntelliJ-style incremental compilation by default, then enhanced-JBR JDWP redefinition without Grails metadata refresh.
- `DEVTOOLS` (DevTools (IntelliJ build)): IntelliJ-style incremental compilation by default, then DevTools context restart; GSP and messages are excluded from restart.
- `DEVTOOLS_BOOTRUN` (DevTools (bootRun, Grails compiles)): source saves only, Grails native compilation and automatic DevTools restart, without agents, JDWP, or harness compilation.

All four modes ran on JBR 21 with `-XX:+AllowEnhancedClassRedefinition`. HotSwap's plain control successfully added a method even though the JDWP capability booleans reported `false`. A stale HTTP result is not a JVM rejection. The controller-signature probe changes an unused helper's signature plus evidence text; it does not establish that every changed action signature works.

Triumph disables Grails' native development compiler/plugin watcher by default, but development mode and GSP recompile-on-refresh remain enabled. Plugin watched-resource notifications run after Triumph publication; files outside Triumph's watched roots are still lost when that watcher is disabled. The comparison runtime-verifies the watcher as disabled for `TRIUMPH`, `HOTSWAP`, and `DEVTOOLS`, and enabled for `GRAILS_NATIVE` and `DEVTOOLS_BOOTRUN`.

```powershell
.\gradlew.bat proveScaleReloads
.\gradlew.bat proveScaleComparison
```

The task default is `TRIUMPH,GRAILS_NATIVE,HOTSWAP,DEVTOOLS,DEVTOOLS_BOOTRUN` with five measured iterations and one warmup per cell. Do not start that default. Run Triumph alone first, one iteration, no warmup, and only the edits under decision. Stop if the log shows a full-application compile such as `compiled 159 of 159`, a body or resource edit over 30 seconds, or applied HTTP that is still stale. Fix Triumph before the other modes. Proof runs share an exclusive checkout lock. The stop rule is in [verification/README.md](../../verification/README.md).

The published results below were produced with one invocation per mode, overriding the defaults to three iterations and zero warmups. Quote the `-P` arguments in PowerShell:

```powershell
.\gradlew.bat :verification-runner:proveScaleComparison "-Ptriumph.comparisonModes=TRIUMPH" "-Ptriumph.comparisonIterations=3" "-Ptriumph.comparisonWarmups=0"
```

The same command ran with `GRAILS_NATIVE`, `HOTSWAP`, and `DEVTOOLS`. Each run writes `<date>-grails-scale-comparison.csv` and `.md`; those files were renamed with a mode suffix after each run so the next mode did not overwrite them.

## Measured on this fixture

Method: on 2026-10-21/22 at revision `976ce49`, each edit ran three times with zero warmups and a fresh server on one Windows 11 amd64 machine with Grails 8.0.0 and JBR `21.0.11+1-b1163.116`, measuring source-write-start to matching HTTP response and reporting nearest-rank p50 without confidence intervals.

All numeric cells below are visible p50 milliseconds, rounded to the nearest millisecond. `A` means applied and verified over HTTP, `S` means stale throughout the observation window, and `I` means `BootStrap.init` was not rerun. Each outcome was consistent across all three iterations. Stale and init-not-rerun cells have no visibility latency; timeouts are not reload times.

The `gorm-service-add-finder` probe verifies that the injected service exposes a method named `findByName`. It does not execute the finder or check its query result.

| Change | TRIUMPH | GRAILS_NATIVE | HOTSWAP | DEVTOOLS |
| --- | ---: | ---: | ---: | ---: |
| controller-body | A 3068 | S | A 25843 | A 49278 |
| controller-add-action | A 25440 | S | S | A 52993 |
| controller-signature | A 26180 | S | A 25654 | A 51835 |
| controller-add-field | A 25493 | S | S | A 53497 |
| gorm-service-body | A 2363 | S | A 22017 | A 47245 |
| gorm-service-add-finder | A 24704 | S | A 23906 | A 48372 |
| domain-add-property | A 26534 | S | S | A 43468 |
| gsp-body | A 117 | A 137 | A 506 | A 428 |
| taglib-body | A 1633 | S | A 35233 | A 42995 |
| taglib-add-field | A 26724 | S | S | A 42970 |
| interceptor-body | A 2021 | S | A 34918 | A 42808 |
| interceptor-structural | A 25423 | S | S | A 45408 |
| url-mappings | A 4489 | S | S | A 43017 |
| i18n | A 322 | S | S | A 13 |
| gsp-layout | A 1049 | A 518 | A 1095 | A 1191 |
| gsp-template | A 225 | A 147 | A 323 | A 396 |
| domain-constraint | A 36794 | S | S | A 35056 |
| domain-association | A 30163 | S | S | A 35696 |
| command-constraint | A 1938 | S | A 33484 | A 51016 |
| config-yml | A 4065 | S | S | A 14535 |
| bootstrap-init | I | I | I | A 54686 |

Source reports include min/p50/max, observation windows, runtime controls, and non-applied details:

- [Triumph report](../../verification/results/2026-10-21-grails-scale-comparison-triumph.md) and [CSV](../../verification/results/2026-10-21-grails-scale-comparison-triumph.csv)
- [Grails native report](../../verification/results/2026-10-21-grails-scale-comparison-grails-native.md) and [CSV](../../verification/results/2026-10-21-grails-scale-comparison-grails-native.csv)
- [HotSwap report](../../verification/results/2026-10-21-grails-scale-comparison-hotswap.md) and [CSV](../../verification/results/2026-10-21-grails-scale-comparison-hotswap.csv)
- [DevTools report](../../verification/results/2026-10-22-grails-scale-comparison-devtools.md) and [CSV](../../verification/results/2026-10-22-grails-scale-comparison-devtools.csv)

### Timing boundaries and tradeoffs

Visibility starts at source-write-start and ends at the first matching HTTP response, polled concurrently with compilation. Baseline compilation before server launch is excluded and recorded separately. Compile, apply, and engine timings have different boundaries and must not be added as if they were disjoint phases.

The harness now defaults to `-Ptriumph.comparisonCompile=incremental` for HotSwap and DevTools. It models IntelliJ's internal build, not a build delegated to Gradle: changed Groovy sources use an in-process Groovy compilation unit (joint Java compilation for mixed batches), and Java-only batches use javac. Gradle resolves the fixture's compile/compiler classpaths and compiler settings outside measurement, including target bytecode, parameter names, indy, debug/encoding options, the Grails-generated configuration script and compiler system properties. Existing application classes remain on the compile classpath, with each batch's old classes hidden. Published class shapes and bytecode references select affected source owners; shape changes in recompiled dependents trigger further rounds until stable. Resources copy only changed files into their configured classpath locations. Only byte-different class files are published and, for HotSwap, already-loaded matching classes are sent to JDI `VirtualMachine.redefineClasses` over JDWP. DevTools observes the classpath publication and performs its normal restart.

This is an IntelliJ-style model, not JPS itself or automation of the IDEA UI. It has no persistent JPS dependency database, module scheduling, member-level usage tracking, annotation-processor dependency tracking, or IDE plugin builders. Dependencies come conservatively from published class constant pools (including descriptors and qualified Groovy string references); reflection-only and erased/inlined source references can be missed. Generated companions are attributed by package and `SourceFile`; ambiguous ownership is not a general-purpose project model. Compilation is staged before changed outputs are copied, rather than publishing each JPS builder chunk. GSP edits still use Grails' runtime page recompilation. No IntelliJ installation is needed to run it. Baseline compilation/compiler warmup before server launch is excluded and recorded separately; measured `compileMillis` includes dependency analysis, compilation and publication, `applyMillis` retains the JDWP or Spring-startup boundary, and `visibleMillis` remains source-write-start to matching HTTP response.

`-Ptriumph.comparisonCompile=gradle` retains the former warm, privately owned Gradle daemon and full `compileGroovy`/`processResources` path. The report header and CSV `compileMode` identify the selection; do not mix compile modes in a comparison. The published table above and its linked reports used this older Gradle path and have not been remeasured with the incremental model.

In those historical runs, Triumph compiled bodies in-process from the changed file. Its measured structural class edits compiled the whole fixture, roughly 16000 ms, then rebuilt the context, typically about 4600 ms. The CSV logs actually report `159 of 159` sources after the command-class extraction; the older 158-source description is approximate. Domain constraints and associations took longer, as the table shows.

For controller and GORM service bodies, Triumph's visible p50 was about 2000-3000 ms versus 22000-49000 ms for the harness HotSwap/DevTools paths. TagLib and interceptor bodies were 1633 and 2021 ms. Much of that gap is compilation, not JVM redefinition speed: the JDWP redefine call itself was roughly 200 ms. DevTools class visibility includes compilation, detection/quiet period, and context restart. Its separate apply-duration cells are blank where no bounded startup timing was captured.

Most measured structural class edits applied through Triumph in about 25000 ms. HotSwap left most of those edits stale; its applied controller-signature and generated-finder edits were roughly equal to Triumph (and numerically faster here). DevTools applied every edit, with those structural class rows around 43000-53000 ms, except domain constraints and associations at 35056 and 35696 ms. Domain-constraint timing was roughly equal to Triumph's 36794 ms, not a Triumph speed win.

Triumph's context rebuilds keep the PID, not bean identity or uninterrupted service. The CSV logs record previous GORM closing before replacement registration and a brief unavailability window; URL mapping discovery also requires an exclusive handoff. A bound public port is not zero-downtime or in-flight request preservation. The H2 create-drop fixture does not prove schema migration or data preservation.

GSP body, layout, and template changes use Grails page recompilation in all four modes, not class HotSwap or a DevTools restart. Native Grails was faster than Triumph for layout and template edits here. DevTools won i18n (13 versus 322 ms): this fixture sets its message-source `cacheMillis=0` in DevTools mode, allowing a file reread without restart. Resource visibility can precede the harness Gradle task's completion, so it needn't include that task's full wall time.

In that published run, `BootStrap.init` was not rerun by Triumph, native Grails, or HotSwap. DevTools reran it through context restart, visible at 54686 ms. Current Triumph closes the previous context before replacement startup so destroy and init match a restart, and create-drop does not duplicate seeds.

### Native comparison limitations

Native Grails only made the three GSP edits visible in this fixture. That is not a general claim about all Grails applications. Recompilation-start log lines were observed for class edits, but they don't bound compile/apply durations; those phases remain unmeasured.

- [AbstractGrailsPluginManager](https://github.com/apache/grails-core/blob/v8.0.0/grails-core/src/main/groovy/org/grails/plugins/AbstractGrailsPluginManager.java) loads changed event classes through the existing application classloader. Loaded controller code can remain old. The fixture's `/probe` holds a static `CustomerController.evidence()` reference, rather than dispatching an ordinary controller action through a replacement bean.
- [ServicesGrailsPlugin.onChange](https://github.com/apache/grails-core/blob/v8.0.0/grails-services/src/main/groovy/org/grails/plugins/services/ServicesGrailsPlugin.groovy) skips abstract classes, including this fixture's GORM Data Service. This is not a concrete Grails service control.
- [I18nGrailsPlugin.onChange](https://github.com/apache/grails-core/blob/v8.0.0/grails-i18n/src/main/groovy/org/grails/plugins/i18n/I18nGrailsPlugin.groovy) clears Java ResourceBundle caches, not the fixture's custom indefinitely cached Spring message source. Don't generalize native i18n staleness to applications using another message-source configuration.
- [BuildSettings](https://github.com/apache/grails-core/blob/v8.0.0/grails-gradle/model/src/main/groovy/grails/util/BuildSettings.groovy) chooses its class output path from the working directory before `base.dir`. The root-launched native comparison writes `build/classes/main`, while app-directory `bootRun` selects `build/classes/groovy/main`. An independent Grails 8.0.0 app-directory `bootRun` control on 2026-10-21, without the Triumph agent or enhanced flag, still left the loaded controller body, added action, and primed i18n cache stale for about 90000 ms. Correcting that output-path difference did not make those tested edits live.

These controls don't establish native behavior for every ordinary action, concrete service, or standard message source.
