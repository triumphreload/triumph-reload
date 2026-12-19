# Grails development reload comparison, 18 December 2026

Triumph returned the edited response on 21 of 21 edits. It was quicker than the faster DevTools configuration on 19, quicker than HotSwap on 3 of their 10 shared successes and quickest overall on 11 of 21. **The results do not establish a universal speed advantage.** One measured attempt per cell cannot resolve small differences reliably. The GSP layout lead over Grails native was only 1.8 ms.

[105 first edits](2026-12-18-grails-scale-speed-attempts.csv) · [30 session steps](2026-12-18-grails-scale-speed-sessions.csv) · [6 normal-tiering controls](2026-12-18-grails-scale-speed-control.csv) · [27 startup intervals](2026-12-18-grails-scale-speed-startup.csv)

## Time to the correct HTTP response

Seconds from immediately before the first source write through receipt of the complete expected body. Bold marks the shortest observed time in the row. Timeout means the edited response was absent within 90 seconds in this configuration. No timeout is a numerical observation. All five columns used the same application JVM settings.

| Edit | Triumph | HotSwap | DevTools external | DevTools Grails | Grails native |
| --- | ---: | ---: | ---: | ---: | ---: |
| GORM finder | 3.414 | **1.124** | 7.921 | 11.559 | Timeout |
| Domain add property | **6.012** | Timeout | 7.151 | 8.103 | Timeout |
| Domain association | **5.938** | Timeout | 7.176 | 10.757 | Timeout |
| Controller body | 1.050 | **0.731** | 7.395 | 7.916 | Timeout |
| Controller add action | **5.801** | Timeout | 7.247 | 8.746 | Timeout |
| Controller signature | 7.327 | Timeout | **7.119** | 8.321 | Timeout |
| Controller add field | **4.780** | Timeout | 8.716 | 8.067 | Timeout |
| GORM service body | 0.742 | **0.444** | 8.719 | 7.564 | Timeout |
| GSP body | 0.119 | 0.180 | 0.233 | 0.163 | **0.103** |
| Tag library body | 0.945 | **0.447** | 6.123 | 6.812 | Timeout |
| Tag library add field | **4.267** | Timeout | 7.208 | 9.264 | Timeout |
| Interceptor body | 0.640 | **0.450** | 6.623 | 9.029 | Timeout |
| Interceptor structural | **4.449** | Timeout | 6.532 | 11.481 | Timeout |
| URL mappings | **4.040** | Timeout | 6.489 | 8.040 | Timeout |
| Message bundle | 0.060 | **0.006** | 0.008 | 0.063 | 0.066 |
| GSP layout | **0.307** | 1.054 | 0.577 | 0.650 | 0.309 |
| GSP template | 0.133 | 0.412 | 0.210 | 0.205 | **0.115** |
| Domain constraint | **4.231** | Timeout | 9.404 | 7.904 | Timeout |
| Command constraint | 0.460 | **0.413** | 6.646 | 8.910 | Timeout |
| Configuration | **3.857** | Timeout | 6.714 | Timeout | Timeout |
| BootStrap init | **4.525** | Timeout | 7.044 | 9.169 | Timeout |
| **Correct responses** | **21/21** | **10/21** | **21/21** | **20/21** | **4/21** |

Triumph ran five edits in place, one via enhanced redefinition, four via cache refresh and eleven via context rebuild. No source edit compiled the whole application. The largest compile involved five of 159 sources. No sampled response failed after the first match in any of the 21 Triumph cases. A rebuild can still interrupt requests **before** that match. The CSV retains the longest observed interruption. The database-backed probe passed after every counted success.

## Repeated saves

Each row used one fresh process for three saves. Save 1 applied the edit, save 2 reversed it and save 3 reapplied it. The original process, compiler and debugger connection, where applicable, stayed active across saves. Each step checked the prior response, timed the opposite bytes and ran its own follow-up observation. Triumph also required one in-place batch, the same controller and PID, and zero failed checks after the first match.

| Edit | Triumph 1 | HotSwap 1 | Triumph 2 | HotSwap 2 | Triumph 3 | HotSwap 3 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Controller body | 1.140 | 0.734 | 1.025 | 0.558 | 0.907 | 0.465 |
| GORM service body | 0.504 | 0.460 | 0.511 | 0.357 | 0.582 | 0.387 |
| Tag library body | 0.690 | 0.448 | 0.615 | 0.376 | 0.755 | 0.358 |
| Interceptor body | 0.572 | 0.422 | 0.561 | 0.353 | 0.566 | 0.340 |
| Command constraint | 0.450 | 0.471 | 0.437 | 0.293 | 0.433 | 0.366 |

Both tools passed all 15 steps with no failures after the first correct response. HotSwap was faster on 14, including all ten reversals and reapplications. The one Triumph lead, on the first command edit, was 21 ms. Median times across the five third saves were 0.582 s for Triumph and 0.366 s for HotSwap.

## Where the time went

- **Body edits.** The median across controller, GORM service, tag library and interceptor was 0.843 s for Triumph. The previous [14-edit comparison](2026-12-18-grails-scale-parity.md) recorded 1.064 s. This comparison spans different commits, flags and machine conditions. The same-commit control below isolates the JVM setting more closely.
- **Finder.** Triumph compiled the old and edited versions of the same three-source group. The live test exercised a new transactional query and a subsequent service edit on the existing bean. The timed run spent 2.941 s before redefinition, including 1.160 s selecting and verifying the scope over two passes, 0.572 s compiling the prior group and 0.550 s compiling the edit. JVM redefinition took 0.170 s. HotSwap's external compiler took 0.754 s after its baseline and the debugger call took 0.145 s. The pre-redefinition work alone exceeded HotSwap's entire 1.124 s. Any further optimization needs to preserve source, caller, ownership and rollback checks.
- **Controller signature.** Starting the replacement Grails context took 5.592 of 7.327 s. This was the one code edit where external DevTools was faster. The controller signature and three other structural web edits also took longer than in the previous comparison.
- **Messages.** The external driver can copy a resource immediately after it writes it. Triumph waits for filesystem delivery and a quiet interval. A lone readable, nonempty Grails view or message file can now settle after 15 ms if its file stamp remains stable. The standard 75 ms wait remains in place on code, mixed batches and incomplete files. The observer polls at intervals of up to 40 ms plus request time. Visibility can fall between polls.
- **Startup.** On the 14 edits shared with the earlier run, median elapsed time from the provenance log to prepared baselines fell from 10.563 to 2.545 s. This interval excludes the rest of application startup. Seven files were prepared on this fixture. Selection now favors widely referenced sources across five categories and caps preparation at ten. Across all 21 C1 starts this interval had a median of 2.396 s.

## JVM setting control

Separate Triumph runs on the same commit, one sample per setting. Level 1 limits the application JVM to C1 compilation. Normal tiering permits higher optimization levels. Level 1 helped the four body edits in these runs but the finder took 0.843 s longer. The first table always uses level 1, including for competitors. No row substitutes the faster control.

| Edit | Level 1 | Normal tiering |
| --- | ---: | ---: |
| Controller body | 1.050 | 1.269 |
| GORM service body | 0.742 | 0.924 |
| GORM finder | 3.414 | 2.571 |
| Tag library body | 0.945 | 1.317 |
| Interceptor body | 0.640 | 1.096 |
| Message bundle | 0.060 | 0.058 |

The development tasks `triumphReloadRun` and `runGrailsScale` now use C1 by default. Use `-Ptriumph.optimizedLaunch=false` to restore normal tiering. This setting trades peak optimization for short development cycles. No application throughput benchmark was performed.

## Measurement and reproduction

- Commit `13777d588034bce1d4e53037e77a4ef90fc6a5d3`, clean Windows 11 amd64 checkout, JetBrains Runtime 21.0.11+1-b1163.116, enhanced class redefinition enabled, Grails 8.0.0, Spring Boot 4.1.1, 50-domain sample. The harness verifies effective target JVM settings. Application processes ran sequentially. The comparison driver ran separately.
- An HTTP observer starts alongside each mutation. Requests begin after the write. Only a complete expected HTTP 200 payload counts. The client disables redirection and caching, verifies content length when supplied and rejects invalid UTF-8. Rendered HTML must match the baseline with only the expected substitution. Dynamic JSON fields have full-response checks. Logs cannot supply the visibility time. A separate live GSP test consumed the browser reload event and verified the first subsequent page response. No browser paint time was measured.
- Each match is followed for at least 60 seconds with a five-second hold after the final candidate and any observed completion. A later failure resets the stable result. The table uses the start of the stable sequence. The CSV also contains the initial match and confirmation times.
- HotSwap uses JDWP, and external DevTools watches published outputs. Both use the incremental comparison compiler, with the original source compiled before the edit and its cost reported separately. The driver knows the changed paths immediately. The Grails DevTools configuration relies on Grails to detect and compile changes. Both DevTools modes use a one-second polling interval and 400 ms quiet period. Grails native runs its own reloader. All 21 HotSwap method-addition controls succeeded after measurement.
- Initial Triumph slice, same-commit normal-tiering control, remaining Triumph edits, HotSwap, both DevTools modes, Grails native, Triumph sessions and HotSwap sessions ran in that order. The proof resets each original source once on teardown, after stopping the application, and restores the published classpath before subsequent attempts.

Run the following from a clean checkout. Inspect each slice and stop on any full compilation, stale applied response or body/resource edit exceeding 30 seconds before advancing.

```powershell
$first = 'gorm-service-add-finder,controller-body,gorm-service-body,taglib-body,interceptor-body,i18n'
$rest = 'controller-add-action,controller-signature,controller-add-field,taglib-add-field,gsp-body,gsp-layout,gsp-template,command-constraint,interceptor-structural,url-mappings,domain-constraint,domain-add-property,domain-association,config-yml,bootstrap-init'
$saves = 'controller-body,gorm-service-body,interceptor-body,taglib-body,command-constraint'
function Invoke-ReloadMeasurement($modes, $edits, $session = 'false', $optimized = 'true') {
    .\gradlew.bat :verification-runner:proveScaleComparison --console=plain --max-workers=4 `
        "-Ptriumph.comparisonModes=$modes" "-Ptriumph.comparisonChanges=$edits" `
        "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" `
        "-Ptriumph.comparisonCompile=incremental" "-Ptriumph.comparisonSession=$session" `
        "-Ptriumph.comparisonOptimizedLaunch=$optimized"
    if ($LASTEXITCODE) { throw "Comparison failed" }
}
Invoke-ReloadMeasurement TRIUMPH $first
Invoke-ReloadMeasurement TRIUMPH $first false false
Invoke-ReloadMeasurement TRIUMPH $rest
Invoke-ReloadMeasurement HOTSWAP "$first,$rest"
Invoke-ReloadMeasurement 'DEVTOOLS,DEVTOOLS_BOOTRUN' "$first,$rest"
Invoke-ReloadMeasurement GRAILS_NATIVE "$first,$rest"
Invoke-ReloadMeasurement TRIUMPH $saves true
Invoke-ReloadMeasurement HOTSWAP $saves true
```
