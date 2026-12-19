# Grails reload results for 17 December 2026

Triumph served a confirmed edited response for **21 of 21 edits**. 17 edits stayed correct from the first match. All 21 kept their process ID. Times are single observations.

[All recorded fields per attempt](2026-12-17-grails-scale-http.csv)

## Same-commit comparison

Timing starts just before the first source write and ends when the client receives the complete correct HTTP 200 response. First records the earliest match. Stable records the first response in the final uninterrupted series of matches. Each edit had one measured attempt on a fresh server with no warmup iteration. Startup and baseline compilation were outside the clock.

| Tool | Body (s) | Signature (s) | Body matches | Signature matches | Body misses | Signature misses |
| --- | --- | --- | --- | --- | --- | --- |
| Triumph | 1.559 | 5.602 | 1270 | 1283 | 0 | 0 |
| HotSwap | 1.675 | No match in 90 s | 1279 | 0 | 0 | — |
| DevTools incremental | 5.640 | 5.689 | 1282 | 1282 | 0 | 0 |
| DevTools bootRun | 6.938 | 6.994 | 1280 | 1282 | 0 | 0 |
| Grails native | No match in 90 s | No match in 90 s | 0 | 0 | — | — |

HotSwap used enhanced class redefinition. Incremental DevTools used the fixture compiler to simulate an IDE build. The bootRun configuration used Grails compilation with DevTools. Grails native ran without DevTools, a Java agent or JDWP.

## Triumph by edit

Each endpoint had 90 seconds for the first match. The harness then observed it for at least 60 seconds, including a five-second hold after the last recovery and observed completion. Misses count errors and nonmatches after the first success. These counts do not show downtime before the first match. Timeouts are reported without a latency.

Three context rebuilds had interruptions after the first correct response. The GORM service recorded 106 misses, the Groovy tag library recorded 171 and command validation recorded 147. The message bundle recorded one miss, with no cause established. The median stable time across these 21 different edits was 5.602 seconds. The harness received 23,129 matching responses and recorded 425 misses after first matches.

Windows 11 x64, JetBrains Runtime 21.0.11+1-b1163.116, Grails 8.0.0, Spring Boot 4.1.1. The fixture has 50 domains, 50 services and 50 matching controllers. Source counts are out of 159. Blank or dashed fields mean no value was recorded.

| Edit | First (s) | Stable (s) | Compiled | Engine route | Matches | Misses | Same PID | Commit |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Controller body | 1.559 | 1.559 | 1 | In place | 1270 | 0 | Yes | 79eb755 |
| Add controller action | 4.784 | 4.784 | 2 | Rebuild | 1281 | 0 | Yes | 0f745c8 |
| Change method signature | 5.602 | 5.602 | 2 | Rebuild | 1283 | 0 | Yes | 79eb755 |
| Add controller field | 4.016 | 4.016 | 2 | Rebuild | 1251 | 0 | Yes | 0f745c8 |
| GORM service body | 1.242 | 6.519 | 1 | Rebuild | 1032 | 106 | Yes | 0f745c8 |
| Add GORM finder | 11.925 | 11.925 | 6 | Rebuild | 946 | 0 | Yes | 0f745c8 |
| Add persistent property | 16.598 | 16.598 | 8 | Rebuild | 936 | 0 | Yes | 0f745c8 |
| GSP body | 0.114 | 0.114 | — | Resource | 1229 | 0 | Yes | 0f745c8 |
| Tag library body | 2.288 | 12.540 | 1 | Rebuild | 867 | 171 | Yes | 0f745c8 |
| Add tag library field | 6.426 | 6.426 | 2 | Rebuild | 1134 | 0 | Yes | 0f745c8 |
| Interceptor body | 1.609 | 1.609 | 1 | In place | 972 | 0 | Yes | 0f745c8 |
| Add interceptor field | 6.913 | 6.913 | 2 | Rebuild | 1039 | 0 | Yes | 0f745c8 |
| URL mapping | 3.635 | 3.635 | 1 | Rebuild | 1057 | 0 | Yes | 0f745c8 |
| Message bundle | 0.299 | 28.719 | — | Resource | 1138 | 1 | Yes | 0f745c8 |
| GSP layout | 0.356 | 0.356 | — | Resource | 1111 | 0 | Yes | 0f745c8 |
| GSP template | 0.105 | 0.105 | — | Resource | 1199 | 0 | Yes | 0f745c8 |
| Domain constraint | 3.852 | 3.852 | 1 | Rebuild | 1018 | 0 | Yes | 0f745c8 |
| Basic collection | 9.729 | 9.729 | 8 | Rebuild | 1111 | 0 | Yes | 0f745c8 |
| Command validation | 1.334 | 9.837 | 1 | Rebuild | 1036 | 147 | Yes | b0b92b9 |
| YAML configuration | 5.619 | 5.619 | — | Rebuild | 1200 | 0 | Yes | b0b92b9 |
| BootStrap initialization | 4.999 | 4.999 | 1 | Rebuild | 1019 | 0 | Yes | 0f745c8 |

## Two superseded attempts

At 0f745c8 the command and YAML endpoints returned the expected bytes, but GET /probe failed with the CUSTOMER table missing after the old Hibernate context shut down. The raw CSV retains these attempts in the last two rows. Their false samePid fields reflect unavailable identity responses. Both edits were rerun after correcting shutdown order and requiring a separate, complete database-backed response after observation. The tables use only the corrected attempts. The command rerun had an 8.430-second gap after its first correct response. YAML stayed correct from its first match.

## What the HTTP requests verified

HTTP checks rejected redirects, truncated bodies and invalid UTF-8. A rendered edit had to match the whole original body with one substitution. The JSON checks matched every field, allowing numeric process and bean IDs to vary. No log, compiler event or debugger report counted as a successful edit.

| Scenario | Request | Expected change |
| --- | --- | --- |
| controller-body | /customer/evidenceAction | controller-v1 → controller-v2 |
| controller-add-action | /customer/reloadMarker | 404 → 200 with action-v2 |
| controller-signature | /customer/signatureAction | Dispatched action calls the new method and returns controller-v2 |
| controller-add-field | /customer/fieldAction | Action reads the new instance field and returns field-v2 |
| gorm-service-body | /probe | Full JSON with message scale-v2 |
| gorm-service-add-finder | /probe | Full JSON with Customer 1, a missing lookup and an active query transaction |
| domain-add-property | /probe/domainPersistence | property-verified after binding, persistence, dirty tracking and finder checks |
| gsp-body | /probe/gsp | Complete rendered response with gsp-v2 |
| taglib-body | /probe/taglib | Rendered tag changed to taglib-v2 |
| taglib-add-field | /probe/taglib | Rendered tag uses taglib-field-v2 |
| interceptor-body | /probe | Full JSON with interceptor-v2 |
| interceptor-structural | /probe | Full JSON with interceptor-field-v2 |
| url-mappings | /probe-v2 | 404 → 200 with expected JSON and null interceptor |
| i18n | /probe/i18n | scale-v1 → scale-v2 |
| gsp-layout | /probe/page | Full wrapped page with layout-v2 |
| gsp-template | /probe/template | Full page with fragment-v2 |
| domain-constraint | /probe/domainPersistence | constraint-verified after persisting ARCHIVED and rejecting UNKNOWN |
| domain-association | /probe/domainPersistence | collection-verified after adding, loading and removing a string label |
| command-constraint | /probe/command | outcome=rejected → outcome=accepted |
| config-yml | /probe/config | original → config-v2 |
| bootstrap-init | /probe | Full JSON with bootstrap-v2 |

## Scope and reproduction

Controller body and signature comparisons used clean commit 79eb755 across all five modes. Both endpoints initially returned controller-v1 and had to return exactly controller-v2. The other 19 scenarios ran on Triumph alone at 0f745c8. Only command validation and YAML configuration were rerun on b0b92b9 with the stricter database check. Other Gradle work was active on this machine during part of the run, including the GORM finder and property checks. The CSV identifies each full commit. Historical timings are excluded.

A separate live browser run verified automatic navigation for a GSP page. The table measures HTTP delivery. Browser navigation and rendering times were outside the measurement. The collection edit adds a string collection. Domain persistence checks use the fixture database and roll back their writes.

Run these commands separately from clean checkouts of the listed commits. Keep each report before starting the next invocation.

Commit 79eb755

~~~powershell
.\gradlew.bat :verification-runner:proveScaleComparison "-Ptriumph.comparisonModes=TRIUMPH" "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" "-Ptriumph.comparisonChanges=controller-body,controller-signature" --console=plain --max-workers=4
~~~

Commit 79eb755

~~~powershell
.\gradlew.bat :verification-runner:proveScaleComparison "-Ptriumph.comparisonModes=HOTSWAP,DEVTOOLS,DEVTOOLS_BOOTRUN,GRAILS_NATIVE" "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" "-Ptriumph.comparisonChanges=controller-body,controller-signature" "-Ptriumph.comparisonCompile=incremental" --console=plain --max-workers=4
~~~

Commit 0f745c8

~~~powershell
.\gradlew.bat :verification-runner:proveScaleComparison "-Ptriumph.comparisonModes=TRIUMPH" "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" "-Ptriumph.comparisonChanges=controller-add-action,controller-add-field,gorm-service-body,gorm-service-add-finder,domain-add-property,gsp-body,taglib-body,taglib-add-field,interceptor-body,interceptor-structural,url-mappings,i18n,gsp-layout,gsp-template,domain-constraint,domain-association,command-constraint,config-yml,bootstrap-init" "-Ptriumph.comparisonCompile=incremental" --console=plain --max-workers=4
~~~

Commit b0b92b9

~~~powershell
.\gradlew.bat :verification-runner:proveScaleComparison "-Ptriumph.comparisonModes=TRIUMPH" "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" "-Ptriumph.comparisonChanges=command-constraint,config-yml" "-Ptriumph.comparisonCompile=incremental" --console=plain --max-workers=4
~~~
