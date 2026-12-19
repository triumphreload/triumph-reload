# Grails HTTP reload recheck, 17 December 2026

The [18 raw measurements](2026-12-17-grails-scale-recheck.csv) use clean commit 3ede106bf6efa61e2279699a51299f6316c8b95b. The [earlier results](2026-12-17-grails-scale-http.md) cover all 21 Triumph edits. This run selected the two close controller comparisons and four edits where a correct response had been followed by a miss.

Triumph and incremental DevTools each delivered six stable results. HotSwap delivered four. Triumph had the shortest stable time on both controller edits, HotSwap on the service, tag library and command, and incremental DevTools on the message bundle. Other work affected machine load, so these results describe this run only.

## Stable response time in seconds

| Edit | Triumph | HotSwap | DevTools incremental |
| --- | --- | --- | --- |
| Controller body | 1.231 | 3.872 | 17.696 |
| Controller signature | 7.200 | Timeout | 13.493 |
| GORM service body | 8.263 | 2.940 | 11.430 |
| Groovy tag library body | 8.906 | 2.615 | 10.544 |
| Message bundle | 0.281 | Timeout | 0.010 |
| Command validation | 8.876 | 2.529 | 9.572 |

Timing began just before the first source write. Stable time is the first complete correct HTTP 200 response in the last uninterrupted series of matches. The first correct response had to arrive within 90 seconds. Observation continued at least 60 seconds past the first match and at least five seconds past recovery and observed completion. After successful observation the harness required another complete database-backed response. A timeout means no matching response within 90 seconds. HotSwap logged a successful redefinition on the signature edit, but the application logged Groovy exceptions and no request matched. The message bundle was copied but never returned the new value.

## Triumph repeatability

| Edit | Previous stable (s) | New first (s) | New stable (s) | Previous misses | New misses | New matches |
| --- | --- | --- | --- | --- | --- | --- |
| Controller body | 1.559 | 1.231 | 1.231 | 0 | 0 | 1242 |
| Controller signature | 5.602 | 7.200 | 7.200 | 0 | 0 | 1242 |
| GORM service body | 6.519 | 1.770 | 8.263 | 106 | 127 | 894 |
| Groovy tag library body | 12.540 | 1.620 | 8.906 | 171 | 131 | 856 |
| Message bundle | 28.719 | 0.281 | 0.281 | 1 | 0 | 1242 |
| Command validation | 9.837 | 1.197 | 8.876 | 147 | 138 | 1072 |

Misses count request failures and unexpected responses after the first match. The GORM service, Groovy tag library and command validation changes all rebuilt the context and had interruptions on both runs. The earlier message bundle miss did not recur. Zero misses does not establish continuous availability before the first correct response.

## Conditions and limitations

One observation per edit and tool, with a fresh server and no warmup iteration. Windows 11 x64, JetBrains Runtime 21.0.11+1-b1163.116, Grails 8.0.0, Spring Boot 4.1.1. The fixture has 50 domains and 159 sources. Enhanced HotSwap and incremental DevTools use the fixture compiler. Startup and baseline compilation were outside the measured interval. These are HTTP delivery times. Browser rendering was outside the measurement.

Other builds were active for part of the run. A CPU sample during DevTools showed 100% utilization. Test order was sequential, so the tools saw different machine loads. The observed rankings are descriptive and do not establish a general speed advantage. Native Grails and DevTools bootRun were only included in the earlier controller comparison.

## Reproduction

Use separate clean checkouts of the listed revision. Run Triumph first, inspect the response and compile logs for each edit, and proceed to the other modes only after this slice passes.

~~~powershell
.\gradlew.bat :verification-runner:proveScaleComparison "-Ptriumph.comparisonModes=TRIUMPH" "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" "-Ptriumph.comparisonChanges=controller-body,controller-signature,gorm-service-body,taglib-body,i18n,command-constraint" "-Ptriumph.comparisonCompile=incremental" --console=plain --max-workers=4
~~~

~~~powershell
.\gradlew.bat :verification-runner:proveScaleComparison "-Ptriumph.comparisonModes=HOTSWAP,DEVTOOLS" "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" "-Ptriumph.comparisonChanges=controller-body,controller-signature,gorm-service-body,taglib-body,i18n,command-constraint" "-Ptriumph.comparisonCompile=incremental" --console=plain --max-workers=4
~~~
