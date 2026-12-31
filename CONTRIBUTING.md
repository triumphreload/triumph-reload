# Contributing to Triumph Reload

Thanks for helping make development reloads correct and predictable. Read the [architecture](ARCHITECTURE.md), [verification guide](verification/README.md), and [Code of Conduct](CODE_OF_CONDUCT.md) before proposing a change.

## Prerequisites

- Git and the checked-in Gradle wrapper. You don't need a system Gradle installation.
- A JDK that can run the wrapper and compile Java 21 sources. Sources target Java 21.
- JetBrains Runtime (JBR) 21 or 25 for active reload and HTTP proofs, with `-XX:+AllowEnhancedClassRedefinition`. Stock Java isn't a supported active reload runtime.
- Network access for uncached dependencies and toolchains. The settings apply the Foojay resolver convention, which can provision JetBrains vendor toolchains. If provisioning isn't available for your platform, install a compatible JBR and configure Gradle toolchain discovery.
- Node.js for local documentation tooling; the Antora Gradle task manages its documentation packages. Python 3 is needed only to regenerate the committed scale fixture sources.

The proof tasks select JBR 21 by default. The JBR test/toolchain property is `-Ptriumph.reload.jbr-version=25` for version 25; the harness passes the resolved executable to test JVMs as `triumph.jbrJava`. Don't substitute stock Java to make a required proof pass. Gradle plugin functional tests separately exercise both JBR versions.

## Branches and Versions

`1.0.x` is the default branch and covers Grails 8 and Spring Boot 4.1. `2.0.x` covers Grails 9 and Spring Boot 4.2. Open pull requests against `1.0.x`, unless the change applies only to `2.0.x`.

`1.0.x` and `2.0.x` are intentionally diverged release branches. Do not `git merge` `1.0.x` into `2.0.x` (or `2.0.x` into `1.0.x`): the two lines maintain separate `gradle.properties` baselines, `certified-distributions.txt` AST transform manifests, CI lanes, Grails 8 / Groovy 5 / Jackson 3.2 vs Grails 9 / Groovy 6 / Jackson 3.3 support, and branch-specific docs. Maintainers carry shared fixes across lines by cherry-picking or porting commits individually. Don't rewrite shared history.

The root `gradle.properties` holds the version of each line. Keep plugin and library versions aligned. Grails integration on this line targets Grails 9.0.0-M1+; the [compatibility guide](COMPATIBILITY.md) distinguishes tested combinations from candidates.

## Propose a Change

1. Search existing issues. For a bug, include a minimal reproduction, exact runtime/framework versions, expected behavior, observed behavior, and sanitized engine logs. Report security issues through [SECURITY.md](SECURITY.md), not public issues.
2. Open an issue before a substantial feature or policy expansion so maintainers can discuss the contract and proof needed.
3. Create a descriptive branch from `1.0.x`. Keep each change focused; avoid unrelated formatting, dependency changes, or refactors.
4. Add a regression test, implement the change, and run the affected module and consumer checks. Update user-facing docs when behavior changes.
5. Open a pull request against `1.0.x` with the linked issue, fail-before evidence, exact checks run, and any limits you couldn't verify.

Contributions are provided under the repository's [Apache License 2.0](LICENSE). Commercial support is available from [Triumph Interactive](https://www.triumphreload.com/support/).

## Build and Test

Run from the repository root. In Windows Command Prompt, use `.\gradlew.bat` in place of `./gradlew`.

```bash
./gradlew :triumph-reload-core:build
./gradlew :triumph-reload-engine:test --tests '*ReloadEngineTest'
./gradlew :triumph-reload-agent:test
./gradlew :triumph-reload-watch:test
./gradlew :triumph-reload-spring:test
./gradlew :triumph-reload-grails:test
./gradlew :triumph-reload-gradle:test
./gradlew :verification-runner:test
./gradlew :docs-site:antora
```

Choose the checks for the module you changed, rather than running every example above. Public API changes also need affected consumer compilation and tests. Scope inner-loop tasks to `:module:task` and narrow tests where possible. A final integration check can run `./gradlew build`; it doesn't include the opt-in proof suites.

The real-Gradle comparison-harness integration test is excluded from `:verification-runner:test`. Run it explicitly with `./gradlew :verification-runner:realGradleTest -Ptriumph.realGradleTests=true`; without that property the task is disabled. Like `-Ptriumph.jbrTests=true` for JBR functional coverage, `-Ptriumph.realGradleTests=true` also adds this task to `check`. It launches and cleans up a private Gradle daemon, not an application reload. Default runner tests retain the ownership and cleanup safety checks. CI runs this diagnostic task only on Ubuntu 24.04 x64 in the JBR lane, with failures non-blocking and sanitized daemon-discovery details in the exception message.

## Reload Proofs

```bash
./gradlew :verification-runner:proveReloads
./gradlew :verification-runner:proveScaleReloads -Ptriumph.reload.jbr-version=25
./gradlew :verification-runner:proveScaleComparison
./gradlew :verification-runner:run --args=privacy
```

`proveReloads` runs surgical Spring/Grails HTTP, policy, engine, JVMTI, benchmark, and proxy checks. `proveScaleReloads` runs the 50-domain Grails layer fixture. `proveScaleComparison` needs `jdk.jdi`. Do not run it at the defaults. Run Triumph alone, one iteration, no warmup, and only the edits under decision. Stop if a change compiles the whole application, a body or resource edit exceeds 30 seconds, or HTTP stays stale after an applied report. Fix that before measuring native Grails, HotSwap, or DevTools. See `verification/README.md`.

These tasks need JBR, local HTTP ports, fixture dependencies, writable fixture sources, and exclusive access to a clean checkout. They launch child processes and restore their own edits. Never run proof suites concurrently or edit fixture files mid-run. Missing JBR is a failure. Ordinary `build` doesn't prove live reload behavior.

## Review Bar

- Every fix needs a regression test that fails before the fix and passes after it. Include the failing assertion or output and the passing rerun in the pull request. For a documentation-only correction, show the check or reproducible example that demonstrates the error.
- Never report a reload applied while stale code runs. Check the actual user-visible behavior, usually HTTP, as well as the engine result. Preserve identity assertions where identity is part of the tier's contract.
- Unsupported or unproven enhanced changes must fail closed before mutation. Add negative controls when expanding an allow policy.
- Test failed compilation, publication, and recovery where the change affects them. Don't hide failures behind skips or weaken assertions to obtain a green build.
- Keep performance claims attached to reproducible, sanitized evidence. Don't equate full-Gradle compilation with IntelliJ-style incremental compilation.

## AI-Assisted Contributions

AI coding tools are welcome when used responsibly, subject to the same correctness and proof bar as hand-written changes:

- Disclose any AI tools used in the pull request template.
- Read and understand every changed line before opening a pull request. Unreviewed generated patches or drive-by refactors will be closed.
- Follow the repository instructions in [AGENTS.md](AGENTS.md) and [.github/copilot-instructions.md](.github/copilot-instructions.md).
- Run the failing-before and passing-after regression tests locally and report exact commands and results. Never fabricate test output or benchmark numbers.

## Style

Follow neighboring Java/Groovy code, use descriptive names, and keep API changes small. Java compilation treats lint warnings as errors. Keep framework-specific behavior in its adapter and shared policy/transaction behavior in the engine.

Documentation uses plain language and regular hyphens, never em or en dashes. Put a blank line before and after every Markdown block element, including headings, lists, tables, quotes, and fenced code. Check relative links and never publish local absolute paths, credentials, private application data, or machine-identifying logs.
