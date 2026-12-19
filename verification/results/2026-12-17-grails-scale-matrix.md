# Grails reload comparison, 17 December 2026

Triumph and incremental DevTools both served the expected HTTP response on all 21 edits. Triumph was faster on 16 of those edits and had the lowest time across all configurations on 12. Its median across the 21 scenarios was 5.37 seconds. Incremental DevTools had a median of 8.12 seconds for the same scenarios. Each cell is a single observation. Small margins, especially the 0.045 ms gap on the translated message, are inconclusive.

[Full-precision table in seconds](2026-12-17-grails-scale-matrix.csv) · [All 107 attempt records](2026-12-17-grails-scale-matrix-attempts.csv)

## Stable response time in seconds

The clock starts immediately before the first source write. It stops at receipt of the first complete matching HTTP 200 response in the final uninterrupted series. We polled for at least 60 seconds after the first match, with an additional hold requirement after late completions. All 74 confirmed cases stayed correct from their first match. A timeout means no match arrived within 90 seconds. It is excluded from speed rankings. Bold indicates the lowest observed time.

| Scenario | Triumph | HotSwap | DevTools incremental | DevTools bootRun | Grails native |
| --- | ---: | ---: | ---: | ---: | ---: |
| Controller body | **2.055** | 4.457 | 19.400 | 7.730 | Timeout |
| Add controller action | 7.803 | Timeout | **7.096** | 7.116 | Timeout |
| Change helper signature and caller | **5.365** | Timeout | 7.646 | 6.833 | Timeout |
| Add controller field | **6.827** | Timeout | 9.300 | 7.104 | Timeout |
| GORM service body | **1.947** | 3.236 | 13.739 | 7.139 | Timeout |
| Add GORM finder | 18.846 | 24.144 | 27.218 | **7.207** | Timeout |
| Add persistent property | 24.265 | Timeout | 12.574 | **6.970** | Timeout |
| GSP page body | **0.143** | 0.500 | 0.203 | 0.165 | 0.216 |
| TagLib body | **1.652** | 2.027 | 7.659 | 5.968 | Timeout |
| Add TagLib field | 7.495 | Timeout | 10.687 | **6.790** | Timeout |
| Interceptor body | **1.619** | 2.117 | 9.392 | 7.370 | Timeout |
| Add interceptor field | **5.532** | Timeout | 8.931 | 7.252 | Timeout |
| Change URL mapping | **4.904** | Timeout | 6.667 | 7.566 | Timeout |
| Change translated message | 0.283 | Timeout | 0.007296 | **0.007251** | Timeout |
| GSP layout | 0.686 | 1.473 | 1.312 | 0.622 | **0.364** |
| GSP template | 0.216 | 0.235 | 0.695 | 0.186 | **0.132** |
| Change domain constraint | 9.297 | Timeout | 9.177 | **7.304** | Timeout |
| Add basic collection (hasMany) | 21.539 | Timeout | **8.116** | 8.267 | Timeout |
| Command size constraint | **1.654** | 2.175 | 7.735 | 10.108 | Timeout |
| Change application.yml | **5.741** | Timeout | 5.898 | Timeout | Timeout |
| Change BootStrap.init | **6.400** | Timeout | 8.549 | 8.417 | Timeout |

## Coverage and head-to-head results

| Configuration | Confirmed | Timed out | Fastest | Triumph faster on shared successes |
| --- | ---: | ---: | ---: | ---: |
| Triumph | 21/21 | 0 | 12 | — |
| HotSwap | 9/21 | 12 | 0 | 9 of 9 |
| DevTools incremental | 21/21 | 0 | 2 | 16 of 21 |
| DevTools bootRun | 20/21 | 1 | 5 | 11 of 20 |
| Grails native | 3/21 | 18 | 2 | 1 of 3 |

## What changed in the application

Triumph kept the same process for all 21 edits. Five edits redefined code in place, four refreshed resources, and twelve rebuilt the application context. The 22,379 matching responses included no misses after the first match. A rebuild can still interrupt requests before the first match. These tests measure HTTP receipt and do not time browser refresh or paint.

The largest delays for Triumph were adding a persistent property (24.265 s), a basic collection (21.54 s), and a GORM finder (18.85 s). These compiled 8, 8, and 6 sources respectively. The incremental compiler used by HotSwap and incremental DevTools expanded the finder edit to all 159 sources. The reported times include that work. DevTools bootRun was fastest on the finder and property. Incremental DevTools led on the collection.

## Method and retries

All five configurations ran serially at commit `30a2823fd40aca157a163527400d8c581a480192` on the 50-domain Grails scale fixture with 159 sources, Grails 8.0.0, Spring Boot 4.1.1, Windows 11 x64 and JetBrains Runtime 21.0.11+1-b1163.116. Each edit started a fresh server with a verified baseline. Startup and baseline compiler preparation were outside the clock. The harness validated the full response, including the edited content, and rechecked database health after each successful observation. Timeouts are specific to this fixture and setup.

HotSwap used enhanced JBR and JDWP. HotSwap and incremental DevTools used the harness’s IntelliJ-style incremental compiler model. The bootRun configuration runs the application with the sample working directory, DevTools and native Grails recompilation enabled. Grails native runs with no reload agent, debugger or DevTools. See the [fixture methodology](../../samples/grails-scale/README.md#timing-boundaries-and-tradeoffs).

The attempts file keeps all 41 original measurement fields plus the batch, selection flag, measured source count when logged, and notes. Filter to `selected=true` for the 105 table cells. The comparison used one measured iteration per cell with zero warmup iterations and incremental compilation.

1. Batch 1 ran Triumph alone for all 21 edits.
2. Batch 2 completed HotSwap and the first five incremental DevTools edits. The DevTools finder had no matching response and no completed compilation in the log. The next baseline, for the domain property, failed with a Java heap error in the comparison worker.
3. Batch 3 resumed incremental DevTools in a fresh worker with the same settings, starting with the finder. The two earlier attempts remain in the data. Only the two replacement rows contribute to the table. The other completed timings were retained.
4. Batch 4 ran DevTools bootRun and Grails native for all edits.
