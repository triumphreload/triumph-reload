# Grails scale fixture

A 50-domain Grails 8.0.0 application used for Triumph Reload testing. It is a scale fixture, not a user tutorial or a replacement for `samples/grails-sample`, which supplies the surgical framework proofs.

## Run

From the repository root, on enhanced JBR 21 (or supported JBR 25; on Windows PowerShell or Command Prompt, replace `./gradlew` with `.\gradlew.bat`):

```bash
./gradlew :samples:grails-scale:bootRun
```

Alternatively:

```bash
./gradlew :samples:grails-scale:runGrailsScale
```

The app listens on [http://localhost:8099/](http://localhost:8099/). `GET /` lists all 50 resources with counts. `GET /probe` is the machine-parseable status line.

## Layers to edit

- GORM domains in `grails-app/domain` and GORM Data Services in `grails-app/services`
- Groovy controllers in `grails-app/controllers`
- GSP views, layouts, and templates in `grails-app/views`
- `ScaleTagLib` and `ScaleInterceptor`
- `grails-app/i18n/messages.properties` and `UrlMappings`
- Domain and command constraints, `application.yml`, and `BootStrap.init`

Regenerate committed domain/service/controller/view sources with `python3 samples/grails-scale/generate-artefacts.py` or `./gradlew :samples:grails-scale:generateScaleArtefacts`. The app works without running the generator. Triumph is attached through project dependencies on the engine and Grails adapter, not through same-build plugin application.

## How to read the comparison

The comparison exercises five modes, not the IntelliJ UI or HotswapAgent:

- `TRIUMPH`: in-process compilation with body redefinition, resource-cache eviction, or a same-PID Grails context rebuild.
- `GRAILS_NATIVE`: source saves feed Grails' native compiler/plugin watcher, without agents, JDWP, DevTools, or harness compilation.
- `HOTSWAP` (HotSwap (IntelliJ debugger)): IntelliJ-style incremental compilation by default, then enhanced-JBR JDWP redefinition without Grails metadata refresh.
- `DEVTOOLS` (DevTools (IntelliJ build)): IntelliJ-style incremental compilation by default, then DevTools context restart; GSP and messages are excluded from restart.
- `DEVTOOLS_BOOTRUN` (DevTools (bootRun, Grails compiles)): source saves only, Grails native compilation and automatic DevTools restart, without agents, JDWP, or harness compilation.

All four modes ran on JBR 21 with `-XX:+AllowEnhancedClassRedefinition`. HotSwap's plain control successfully added a method even though the JDWP capability booleans reported `false`. A stale HTTP result is not a JVM rejection. The controller-signature probe changes an unused helper's signature plus evidence text; it does not establish that every changed action signature works.

Triumph disables Grails' native development compiler/plugin watcher by default, but development mode and GSP recompile-on-refresh remain enabled. Plugin watched-resource notifications run after Triumph publication; files outside Triumph's watched roots are still lost when that watcher is disabled. The comparison runtime-verifies the watcher as disabled for `TRIUMPH`, `HOTSWAP`, and `DEVTOOLS`, and enabled for `GRAILS_NATIVE` and `DEVTOOLS_BOOTRUN`.

```bash
./gradlew proveScaleReloads
./gradlew proveScaleComparison
```

The task default is `TRIUMPH,GRAILS_NATIVE,HOTSWAP,DEVTOOLS,DEVTOOLS_BOOTRUN` with five measured iterations and one warmup per cell. Do not start that default. Run Triumph alone first, one iteration, no warmup, and only the edits under decision. Stop if the log shows a full-application compile such as `compiled 159 of 159`, a body or resource edit over 30 seconds, or applied HTTP that is still stale. Fix Triumph before the other modes. Proof runs share an exclusive checkout lock. The stop rule is in [verification/README.md](../../verification/README.md).

## Measured on this fixture

Current incremental comparison results and raw CSV attempt logs are indexed in [verification/results/README.md](../../verification/results/README.md) and summarized in [docs-site/modules/ROOT/pages/comparison.adoc](../../docs-site/modules/ROOT/pages/comparison.adoc):

- [CPU-gated Triumph vs. HotSwap report (`3f25f77`)](../../verification/results/2026-12-19-grails-hotswap-parity-3f25f77.md) and [attempts CSV](../../verification/results/2026-12-19-grails-hotswap-parity-3f25f77-attempts.csv)
- [21-edit five-configuration incremental speed report](../../verification/results/2026-12-18-grails-scale-speed.md) and [attempts CSV](../../verification/results/2026-12-18-grails-scale-speed-attempts.csv)

The `gorm-service-add-finder` probe verifies that the injected service exposes a method named `findByName`. It does not execute the finder or check its query result.

### Timing boundaries and tradeoffs

Visibility starts at source-write-start and ends at the first matching HTTP response, polled concurrently with compilation. Baseline compilation before server launch is excluded and recorded separately. Compile, apply, and engine timings have different boundaries and must not be added as if they were disjoint phases.

The harness defaults to `-Ptriumph.comparisonCompile=incremental` for HotSwap and DevTools. It models IntelliJ's internal build, not a build delegated to Gradle: changed Groovy sources use an in-process Groovy compilation unit (joint Java compilation for mixed batches), and Java-only batches use javac. Gradle resolves the fixture's compile/compiler classpaths and compiler settings outside measurement, including target bytecode, parameter names, indy, debug/encoding options, the Grails-generated configuration script and compiler system properties. Existing application classes remain on the compile classpath, with each batch's old classes hidden. Published class shapes and bytecode references select affected source owners; shape changes in recompiled dependents trigger further rounds until stable. Resources copy only changed files into their configured classpath locations. Only byte-different class files are published and, for HotSwap, already-loaded matching classes are sent to JDI `VirtualMachine.redefineClasses` over JDWP. DevTools observes the classpath publication and performs its normal restart.

This is an IntelliJ-style model, not JPS itself or automation of the IDEA UI. It has no persistent JPS dependency database, module scheduling, member-level usage tracking, annotation-processor dependency tracking, or IDE plugin builders. Dependencies come conservatively from published class constant pools (including descriptors and qualified Groovy string references); reflection-only and erased/inlined source references can be missed. Generated companions are attributed by package and `SourceFile`; ambiguous ownership is not a general-purpose project model. Compilation is staged before changed outputs are copied, rather than publishing each JPS builder chunk. GSP edits still use Grails' runtime page recompilation. No IntelliJ installation is needed to run it. `-Ptriumph.comparisonCompile=gradle` retains the former warm Gradle daemon path; do not mix compile modes in a comparison.

Triumph's context rebuilds keep the PID, not bean identity or uninterrupted service. Previous GORM closes before replacement registration with a brief unavailability window; URL mapping discovery also requires an exclusive handoff. A bound public port is not zero-downtime or in-flight request preservation. The H2 create-drop fixture does not prove schema migration or data preservation.

### Native comparison limitations

Native Grails only made the three GSP edits visible in this fixture. That is not a general claim about all Grails applications. Recompilation-start log lines were observed for class edits, but they don't bound compile/apply durations; those phases remain unmeasured.

- [AbstractGrailsPluginManager](https://github.com/apache/grails-core/blob/v8.0.0/grails-core/src/main/groovy/org/grails/plugins/AbstractGrailsPluginManager.java) loads changed event classes through the existing application classloader. Loaded controller code can remain old. The fixture's `/probe` holds a static `CustomerController.evidence()` reference, rather than dispatching an ordinary controller action through a replacement bean.
- [ServicesGrailsPlugin.onChange](https://github.com/apache/grails-core/blob/v8.0.0/grails-services/src/main/groovy/org/grails/plugins/services/ServicesGrailsPlugin.groovy) skips abstract classes, including this fixture's GORM Data Service. This is not a concrete Grails service control.
- [I18nGrailsPlugin.onChange](https://github.com/apache/grails-core/blob/v8.0.0/grails-i18n/src/main/groovy/org/grails/plugins/i18n/I18nGrailsPlugin.groovy) clears Java ResourceBundle caches, not the fixture's custom indefinitely cached Spring message source. Don't generalize native i18n staleness to applications using another message-source configuration.
- [BuildSettings](https://github.com/apache/grails-core/blob/v8.0.0/grails-gradle/model/src/main/groovy/grails/util/BuildSettings.groovy) chooses its class output path from the working directory before `base.dir`. The root-launched native comparison writes `build/classes/main`, while app-directory `bootRun` selects `build/classes/groovy/main`. An independent Grails 8.0.0 app-directory `bootRun` control on 2026-10-21, without the Triumph agent or enhanced flag, still left the loaded controller body, added action, and primed i18n cache stale for about 90000 ms. Correcting that output-path difference did not make those tested edits live.

These controls don't establish native behavior for every ordinary action, concrete service, or standard message source.
