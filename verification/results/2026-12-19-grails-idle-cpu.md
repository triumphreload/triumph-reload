# CPU checks for the Grails reload comparison

The [attempt log](2026-12-19-grails-idle-cpu-attempts.csv) includes rejected attempts. Only a complete matching HTTP 200 response with a valid CPU record earns a timing. The clock starts immediately before the source write. Every accepted save passed a further minute of polling with zero misses and a database check. Application startup, baseline compilation, the idle wait and follow-up checks are outside the clock.

## Result with faster sampling

**No timing qualified under the revised Windows monitor.** Two Triumph controller attempts, on `b09a08f` and `dd218e3`, each reached the two-minute idle timeout before the first edit. Both runs stopped there. The finder and HotSwap were not reached under this protocol. The raw CSV keeps all five attempts across both protocols and identifies the requested sampling interval for each.

The final attempt began after ten quiet seconds averaging 4.02% CPU, with a 9.11% peak. After application startup the machine could no longer sustain five quiet seconds. Checking only at process launch would have missed this.

## Initial one-second check

Measured commit `13e2d6ff5d561256472f0bf154b6e175f0d2d265`. These initial readings have less sensitivity to short bursts. These timings cannot establish which tool is faster under the revised CPU check. One of two Triumph attempts failed the CPU check. The single HotSwap attempt passed.

| Edit | Tool | Wait for idle | CPU before save | CPU during save | Estimated background | Intervals | Edited response |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Controller body | Triumph | 89.8 s | 10.04% | 21.00% | 3.31% | 1 | 552 ms |
| Controller body | HotSwap | 13.2 s | 8.83% | 39.37% | 7.53% | 1 | 845 ms |
| GORM finder | Triumph | — | — | — | — | — | Rejected |

The Triumph finder returned the edited response, but the highest estimated background load was 19.27%, above the 15% limit. The highest total was 33.79%. These peaks may come from different intervals. The timing was discarded.

## How to read these results

The final monitor on `dd218e3` passed the verification suite (117 tests). Commit `b09a08f` introduced the higher sampling rate. The subsequent changes handle transient counter inconsistencies and limit validation to the intervals needed to cover the edit.

The comparison waits up to two minutes for five consecutive samples of about one second at or below 15% total CPU before each edit. During the edit it rejects an interval with total usage at least 85%, estimated background usage above 15%, or missing coverage. CPU coverage extends through the stable response and any later observed publication. Values shown are the highest interval averages. The maxima can come from different intervals.

On Windows the revised monitor uses [GetSystemTimes](https://learn.microsoft.com/en-us/windows/win32/api/processthreadsapi/nf-processthreadsapi-getsystemtimes) and samples about every 205 ms during the edit. It subtracts measured process CPU time for the driver and known benchmark processes, including the application and external compiler worker. Other activity, including system work triggered by the benchmark, can count as background. Sub-interval bursts, individual busy cores, disk contention and thermal throttling can still affect results. Longer edits have more chances to encounter a busy interval.

All runs used the Windows Grails scale fixture with 159 sources, JetBrains Runtime 21, enhanced redefinition and C1 for both application JVMs. Each attempt used a fresh application, one measured iteration and no warmups. Triumph used its optional Groovy worker. HotSwap used the incremental compiler and JDWP. The driver compared full UTF-8 responses with allowances for numeric runtime identifiers. This checks the server response and excludes browser painting. Earlier results without CPU records remain separate.
