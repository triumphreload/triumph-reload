# Reload comparison on 18 December 2026 UTC

Triumph and DevTools with an external compiler each passed all 21 scenarios. Triumph was faster on 17 of their 21 comparisons. Across all five configurations, Triumph recorded the lowest time on 10 edits. Each time represents a single fresh-server trial. Small differences can change with machine load and run order.

[Full precision table in seconds](2026-12-18-grails-scale-matrix.csv) · [All 105 measurements in milliseconds](2026-12-18-grails-scale-matrix-attempts.csv)

## Coverage and speed

| Configuration | Stable responses | Timeouts | Fastest observed | Triumph faster on shared successes |
| --- | ---: | ---: | ---: | ---: |
| Triumph | 21/21 | 0 | 10/21 | — |
| DevTools external | 21/21 | 0 | 4/21 | 17/21 |
| DevTools Grails | 20/21 | 1 | 1/21 | 16/20 |
| HotSwap | 10/21 | 11 | 5/21 | 4/10 |
| Grails native | 4/21 | 17 | 1/21 | 2/4 |

Across the same 21 edits the median was 4.124 seconds for Triumph and 7.722 for external DevTools. Across the 20 edits that all three restart-capable configurations passed, their medians were 4.464 for Triumph, 7.726 for external DevTools and 7.588 for Grails-compiled DevTools. A median across different edits describes this workload. It cannot estimate run-to-run variation for an individual edit.

## Seconds to the stable edited HTTP response

Bold marks the lowest observed time among successful cases. A timeout means no matching response arrived within 90 seconds. A timeout contributes no speed sample.

| Edit | Triumph | DevTools external | DevTools Grails | HotSwap | Grails native |
| --- | ---: | ---: | ---: | ---: | ---: |
| Controller body | 1.985 | 5.826 | 7.122 | **1.372** | Timeout |
| Add controller action | 8.108 | **5.709** | 7.146 | Timeout | Timeout |
| Change helper signature and caller | 7.390 | **5.614** | 7.121 | Timeout | Timeout |
| Add controller field | 7.009 | **5.405** | 8.309 | Timeout | Timeout |
| GORM service body | 1.678 | 8.672 | 7.434 | **1.174** | Timeout |
| Add GORM finder | 6.695 | 7.730 | 8.220 | **2.549** | Timeout |
| Add persistent property | **7.415** | 7.722 | 7.850 | Timeout | Timeout |
| GSP page body | **0.140** | 0.213 | 0.196 | 0.492 | 0.176 |
| TagLib body | 1.791 | 8.321 | 7.826 | **1.265** | Timeout |
| Add TagLib field | 7.767 | 9.997 | **6.513** | Timeout | Timeout |
| Interceptor body | 1.426 | 9.918 | 10.842 | **0.898** | Timeout |
| Add interceptor field | **7.220** | 10.642 | 7.742 | Timeout | Timeout |
| Change URL mapping | **4.803** | 7.913 | 7.307 | Timeout | Timeout |
| Change translated message | 0.305 | **0.010** | 0.066 | 0.035 | 0.058 |
| GSP layout | 0.721 | 1.370 | 0.959 | 0.734 | **0.652** |
| GSP template | **0.135** | 0.498 | 0.315 | 0.465 | 0.174 |
| Change domain constraint | **5.880** | 9.282 | 10.116 | Timeout | Timeout |
| Add basic collection (hasMany) | **8.515** | 9.013 | 11.071 | Timeout | Timeout |
| Command size constraint | **1.163** | 7.415 | 10.271 | 2.087 | Timeout |
| Change application.yml | **3.599** | 7.689 | Timeout | Timeout | Timeout |
| Change BootStrap.init | **4.124** | 8.299 | 10.412 | Timeout | Timeout |

## GORM rebuilds

All three structural edits beat both DevTools configurations in this pass. HotSwap was fastest for the finder, but it never served the correct persistent property or collection result. The basic collection is a string collection, not an association between two domain classes.

| Edit | Earlier Triumph (s) | Current Triumph (s) | Reduction | Preflight (s) | Close (s) | Replacement startup (s) | Total rebuild (s) | Compiled sources |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Add GORM finder | 8.288 | 6.695 | 19.2% | 0.029 | 0.104 | 4.445 | 4.581 | 3/159 |
| Add persistent property | 7.796 | 7.415 | 4.9% | 0.048 | 0.225 | 4.413 | 4.688 | 5/159 |
| Add basic collection (hasMany) | 10.218 | 8.515 | 16.7% | 0.044 | 0.065 | 5.139 | 5.251 | 5/159 |

The [earlier three-edit run](2026-12-18-grails-scale-gorm.md) used a different commit. These are observed changes, not a controlled estimate of the code's effect. The times for the other configurations also varied. The three edits still exceeded six seconds by 0.695, 1.415 and 2.515 seconds respectively.

Replacement startup alone accounted for 60–66% of the total HTTP wait. Closing the serving context took 65–225 ms. Preflight took 29–48 ms. These phases sit inside the rebuild time. The rest of the HTTP wait includes detection, compilation, validation, publication and the request itself. A separate Flight Recorder diagnostic sampled Grails artefact discovery, Groovy metadata, Spring configuration and Hibernate proxy creation. The diagnostic is excluded from the table.

The changes removed repeated output-tree scans during preflight, reused file attributes during class discovery and bypassed a redundant dependency lookup in the replacement loader. All replacements still use a new application classloader. They keep Hibernate shutdown before replacement startup to protect database state. No bean initialization was deferred to make a timing look better.

## What the harness checked

* The harness started a fresh server for each attempt, verified the old response, started the clock immediately before the first source write and polled the changed endpoint. The timestamp came from receipt of the complete expected HTTP 200 response. Visibility could only be established by HTTP. Each success also passed a separate database-backed probe.
* The first match had to remain correct through at least 60 seconds of observation. A late completion extended the observation by a five-second hold. All 76 successes were stable from their first match, with 86,091 matching responses overall and 22,992 for Triumph. No attempt needed a retry. None of the 29 timeouts established an initial match.
* A successful check does not guarantee availability during the transition. The old context can stop serving before the first correct response. The test measures server response bytes and excludes browser refresh delivery and painting.
* Triumph performed five in-place reloads, four resource refreshes and twelve context rebuilds. All 21 retained the JVM process. The 12 rebuilds changed controller identity. No Triumph edit compiled more than five of the 159 sources.
* DevTools external uses the harness's incremental compiler model, without launching an IDE. DevTools Grails is a bootRun-style launch with Grails' native watcher compiling the source. Both verified the DevTools restart classloader. The configuration file timed out only in the latter of the two, which logged neither a recompile nor a restart for that change.
* HotSwap uses enhanced JetBrains Runtime redefinition over JDWP. Ten HotSwap timeouts followed a reported class redefinition. Grails native logged recompilation for 16 code edits that timed out. Those signals did not count as success.
* All five configurations read published messages under the same zero-cache policy. The four template and translation cases can succeed from a template refresh or published-file reread without a JVM class change. Grails native served these four cases. They should not be used to infer class reload speed.

## Reproduction

The 50-domain fixture ran serially on Windows 11 and JetBrains Runtime 21.0.11 at commit 45bd79e69f3bf47b517402d249a15278a8e9901e. Each batch used the incremental compiler setting, one measured iteration and zero warmup iterations. Application startup and any baseline compiler preparation preceded the timed edit. The harness checked the Git revision and clean source tree, restored a pre-compiler snapshot after every attempt, and rejected unexpected empty or full incremental compilations of class edits.

Batch order was core3 (the three structural GORM edits on Triumph), tr18 (the remaining Triumph edits), ext21 (external DevTools), boot21 (Grails-compiled DevTools), hot21 (HotSwap) and native21 (Grails native). The attempts CSV preserves all 43 original fields plus the batch name. Compile scope is blank when the tool did not expose a count. The summary shows zero compiled sources for resource-only Triumph edits.
