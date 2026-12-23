# Verification Results Manifest

Authoritative benchmark reports and raw CSV attempt logs for the 50-domain scale fixture (`samples/grails-scale`, 159 sources, Windows 11, JetBrains Runtime 21, incremental compilation), separated by Grails line.

## Grails 9.0.0-M1 (`2.0.x`)

### CPU-gated Triumph Reload snapshot (2026-12-23)

- [Report](2026-12-23-grails9-scale-e15e294.md)
- [All 11 accepted attempts (CSV)](2026-12-23-grails9-scale-e15e294-attempts.csv)

Covers all 10 shared fast-path edits plus `controller-signature` structural context rebuild on commit `e15e294` (Grails `9.0.0-M1`, Spring Boot `4.2.0`, Groovy `6.0.1`), with strict idle-CPU and active-CPU gating and side-by-side comparison against the Grails 8.1 (`9be9466`) and Grails 8.0 (`13777d5`) baselines.

### Historical: CPU-gated Triumph Reload snapshot (2026-12-20)

- [Report](2026-12-20-grails9-scale-6cf71c5.md)

Earlier `2.0.0-M1` snapshot on commit `6cf71c5` prior to Stages 1-4 hardening and the classic Groovy call-site fix.

## Grails 8 (`1.0.x`)

### CPU-gated 21-edit + session Triumph scale benchmark (2026-12-23)

- [Report](2026-12-23-grails-scale-9be9466.md)
- [All 24 accepted attempts (CSV)](2026-12-23-grails-scale-9be9466-attempts.csv)

Covers all 21 first-edit scenarios (10 fast-path + 11 structural/config) plus 3 consecutive controller session saves on clean checkout `9be9466` (Grails `8.1.1`, Spring Boot `4.1.3`, Groovy `5.1.4`) with strict idle-CPU and active-CPU gating and the Groovy compiler worker enabled.

### Reference: CPU-gated Triumph vs. HotSwap parity (2026-12-19)

- [Report](2026-12-19-grails-hotswap-parity-3f25f77.md)
- [All 27 recorded attempts (CSV)](2026-12-19-grails-hotswap-parity-3f25f77-attempts.csv)

Covers all 10 shared first edits that JBR enhanced JDWP HotSwap can apply plus 3 consecutive controller session saves on clean detached checkouts of commit `3f25f77`, with strict idle-CPU and active-CPU gating.

### 21-edit five-configuration incremental speed comparison (2026-12-18)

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
