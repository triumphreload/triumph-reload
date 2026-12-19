# Three Grails edits that previously interrupted HTTP requests

On 2026-12-17, Triumph served the edited response and kept serving it on all three edits. Each change compiled one of 159 sources, completed in place in one batch, preserved the PID and controller identity, and passed the database check.

Each row is one observation on a fresh 50-domain Grails server, with no warmup. Time starts after the source write and ends when the client receives the complete expected HTTP 200 body. Polling continued for at least 60 seconds after that response. A failed request, stale result or truncated body after the first match would fail this check.

| Edit | Endpoint | First and stable response (ms) | Matching requests | Misses after first match |
| --- | --- | ---: | ---: | ---: |
| GORM service body | /probe | 2329.591 | 957 | 0 |
| TagLib body | /probe/taglib | 3138.102 | 993 | 0 |
| Command size constraint | /probe/command | 1459.774 | 1158 | 0 |

The [raw observations](2026-12-17-grails-scale-in-place.csv) were collected at commit `0d5d353134226757085ca2e4adcd109f8795f51b`. The probes checked the service message in the full JSON response, the full tag output, and the exact validation response. These measurements end at HTTP receipt and exclude browser paint.

## Earlier observations for context

The [earlier check](2026-12-17-grails-scale-recheck.md) ran the original Triumph build, enhanced HotSwap and incremental DevTools. Only Triumph was rerun here. Different runs and one observation per cell limit conclusions about relative speed.

| Edit | Prior Triumph stable (ms) | Prior Triumph misses | Prior HotSwap stable (ms) | Prior DevTools stable (ms) |
| --- | ---: | ---: | ---: | ---: |
| GORM service body | 8262.930 | 127 | 2940.351 | 11430.079 |
| TagLib body | 8906.275 | 131 | 2614.890 | 10544.033 |
| Command size constraint | 8876.329 | 138 | 2528.586 | 9571.679 |

## Reproduce

```powershell
.\gradlew.bat :verification-runner:proveScaleComparison "-Ptriumph.comparisonModes=TRIUMPH" "-Ptriumph.comparisonIterations=1" "-Ptriumph.comparisonWarmups=0" "-Ptriumph.comparisonChanges=gorm-service-body,taglib-body,command-constraint" "-Ptriumph.comparisonCompile=incremental" --console=plain --max-workers=4
```
