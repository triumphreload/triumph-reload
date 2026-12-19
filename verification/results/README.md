# Verification Results Manifest

Authoritative benchmark reports and raw CSV attempt logs for the 50-domain Grails 8 scale fixture (`samples/grails-scale`, 159 sources, Windows 11, JetBrains Runtime 21, incremental compilation).

## CPU-gated Triumph vs. HotSwap parity (2026-12-19)

- [Report](2026-12-19-grails-hotswap-parity-3f25f77.md)
- [All 27 recorded attempts (CSV)](2026-12-19-grails-hotswap-parity-3f25f77-attempts.csv)

Covers all 10 shared first edits that JBR enhanced JDWP HotSwap can apply plus 3 consecutive controller session saves on clean detached checkouts of commit `3f25f77`, with strict idle-CPU and active-CPU gating.

## 21-edit five-configuration incremental speed comparison (2026-12-18)

- [Report](2026-12-18-grails-scale-speed.md)
- [All 105 first-edit attempts (CSV)](2026-12-18-grails-scale-speed-attempts.csv)
- [30 consecutive session edits (CSV)](2026-12-18-grails-scale-speed-sessions.csv)
- [Six normal-tiering controls (CSV)](2026-12-18-grails-scale-speed-control.csv)
- [Startup intervals (CSV)](2026-12-18-grails-scale-speed-startup.csv)

Covers all 21 edit scenarios across Triumph Reload, Grails native reload, enhanced JDWP HotSwap, DevTools (IDE incremental compile), and DevTools (`bootRun` Grails compile).

## Publishing new results

Before committing any new measurement report or CSV, sanitize local paths and machine details, add the files to this manifest, and run the privacy check:

```powershell
.\gradlew.bat :verification-runner:run --args="privacy"
```

See [verification/README.md](../README.md) for runner controls and methodology.
