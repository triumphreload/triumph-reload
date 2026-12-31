# Samples and Test Fixtures

These development applications exercise Triumph Reload's public behavior. They aren't production templates. Run commands from the repository root with JBR 21 or 25 available through the configured Foojay toolchain resolver.

| Fixture | Purpose | Main verification |
| --- | --- | --- |
| `grails-sample` | Surgical Grails 9.0.0-M1+ HTTP reload, policy, and recovery cases | `:verification-runner:proveReloads` |
| `spring-sample` | Surgical Spring Boot HTTP reload and policy cases | `:verification-runner:proveReloads` |
| [grails-scale](grails-scale/README.md) | 50-domain Grails layer proofs and four-way comparison | `:verification-runner:proveScaleReloads` and `:verification-runner:proveScaleComparison` |
| `reload-bench` | Engine-only compilation and redefinition benchmark | `:samples:reload-bench:runBench` |
| `devtools-baseline` | Spring Boot DevTools comparison fixture | `:verification-runner:proveReloads` |
| `tcp-failover-proxy` | JDK-only external TCP proxy characterization | `:samples:tcp-failover-proxy:test` and proof suite |

```bash
./gradlew :samples:spring-sample:bootRun
./gradlew :samples:grails-sample:bootRun
./gradlew :samples:grails-scale:bootRun
```

Run one application at a time unless you've assigned distinct ports. On Windows PowerShell or Command Prompt, replace `./gradlew` with `.\gradlew.bat`. Add `-Ptriumph.reload.jbr-version=25` where the launch supports the JBR override. The fixtures attach the agent and framework adapters through project dependencies rather than applying a plugin from the same build.

See [verification](../verification/README.md) before running proof suites: they edit and restore fixture sources, start local servers, and require exclusive access to the checkout. Runtime options use `triumph.reload.*`. Compare observed HTTP output, not just an engine success message.
