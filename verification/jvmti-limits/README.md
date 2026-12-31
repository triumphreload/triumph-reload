# JVMTI Redefinition Limits Control

This control calls `Instrumentation.redefineClasses` directly. It checks that an existing instance runs a changed method body and reports whether added methods and fields are rejected or accepted by the selected VM. It doesn't establish framework safety.

| Change | Stock JVM expectation | Enhanced JVM characterization |
| --- | --- | --- |
| Method body | Accepted with changed behavior | Accepted with changed behavior |
| Added method | Structural rejection | May be accepted |
| Added field | Structural rejection | May be accepted |

## Run

```bash
./gradlew :verification-runner:proveReloads --tests "*AuxiliaryProofTest.jvmtiLimits*"
```

Run from the repository root; on Windows PowerShell or Command Prompt, replace `./gradlew` with `.\gradlew.bat`. The proof task resolves JBR 21 by default or 25 with `-Ptriumph.reload.jbr-version=25`; the control itself launches the test JVM's Java executable without adding the enhanced flag. It compiles the probe agent, harness, and four target versions into temporary directories and cleans up after execution.

The standalone probe returns 0 for expected stock rejection and 1 for structural acceptance characterized as a deviation from stock limits. The enclosing test accepts either complete characterization, but fails on missing bytes, unexpected linkage errors, or inconsistent results. Structural rejection counts only when `UnsupportedOperationException` reports a structural redefinition failure.

Use the [engine probe](../tier15-engine/README.md) and [framework proofs](../README.md) to validate the higher-level reload contract.
