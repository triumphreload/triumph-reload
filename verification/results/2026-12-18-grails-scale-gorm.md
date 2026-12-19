# GORM reloads on the 50-domain Grails fixture

All nine attempts returned the correct edited HTTP response and passed the follow-up database check. Triumph was quickest on the finder and property. DevTools with the external incremental compiler was quickest on the collection. Each cell is one observation, so small margins may change on another run.

[All nine attempts in milliseconds](2026-12-18-grails-scale-gorm.csv) · [Earlier matrix](2026-12-17-grails-scale-matrix.md)

## Seconds to the first correct response that stayed correct

| Source edit | Triumph | DevTools, external compiler | DevTools, Grails compiler | Previous Triumph | Reduction |
| --- | ---: | ---: | ---: | ---: | ---: |
| Add a finder | **8.288** | 9.233 | 9.690 | 18.846 | 56.0% |
| Add a persistent property | **7.796** | 8.144 | 9.371 | 24.265 | 67.9% |
| Add a basic collection | 10.218 | **9.648** | 11.081 | 21.539 | 52.6% |

The timer started immediately before writing the edit. The harness verified the old response first, then polled over HTTP and timed receipt of the entire expected 200 response. Each first match remained correct through at least 60 seconds of further polling. There were 8,765 matching HTTP responses and zero subsequent misses. Requests could still fail before the first match, particularly during Hibernate replacement.

The finder exercised a new generated query. The other two probes persisted, flushed and read back changed data after clearing the session. They also checked an update or removal before rolling the transaction back. The collection was a basic string collection declared with `hasMany`. A separate database-backed request had to succeed after each observation window. The timing excludes browser refresh delivery and rendering.

## Where Triumph spent time

Triumph prepared source models during startup and rechecked source bytes, parser identity and name resolution on each edit. It indexed static imports once per snapshot and avoided recompiling Java registries that referred to types only by string name. Every edit still rebuilt the Grails context in a new classloader in the same JVM.

| Edit | Triumph sources | External sources | Triumph selection (s) | Triumph scoped compile (s) | Context rebuild (s) | Rebuild share |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Add a finder | 3/159 | 3/159 | 0.232 | 0.641 | 5.469 | 66% |
| Add a persistent property | 5/159 | 5/159 | 0.237 | 1.047 | 4.844 | 62% |
| Add a basic collection | 5/159 | 5/159 | 0.296 | 1.262 | 6.440 | 63% |

Selection and scoped compilation are included in classification. Adding them to classification would double count them. Scoped compilation includes some surrounding engine work. The CSV also gives the compiler's own duration. Detection, preview compilation, validation, publication and request handling contribute to the total.

## How to interpret this run

Both batches ran on 18 December 2026 UTC on clean commit `f5923b28718012507186d3132e7f392433e18e85` with JetBrains Runtime 21.0.11 on Windows 11. Each attempt used a fresh server, one measured edit and zero warmup iterations. The clock excludes startup and baseline compilation. Batch `newtri` ran Triumph first. Batch `newdev` ran the external compiler configuration followed by the Grails compiler configuration. Run order and machine load may affect the differences.

* External DevTools used the harness's incremental compiler model with the Grails watcher disabled. No IDE ran. The harness reset cached Grails injectors between compilations and stopped treating private serialization IDs on generated closures as user constants. The previous finder measurement included compilation of all 159 sources. The repaired external compiler handled three. The old 27.22-second result overstates the cost of incremental DevTools.
* The bootRun-style configuration enabled Grails' source watcher in the sample directory. It used no harness compiler. All three runs logged native recompilation. Grails did not expose a comparable source count, so those CSV fields are blank.
* Both DevTools configurations verified the active restart classloader, used the same polling and quiet periods, and recorded one restart per edit. The earlier large gap between them did not recur.
* The harness fails on external publication errors and unexpected full or empty incremental class compilations. It observes HTTP through publication, checks the source checkout before and after each attempt, and gives every run its own report. Both Grails watcher modes now use the sample directory, and comparison-mode DevTools reads published message resources.

Only these three GORM edits and three configurations were remeasured. The rest of the older matrix remains historical.
