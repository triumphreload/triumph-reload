# Tier 1.5 Engine Probe

This probe exercises `ReloadEngine`, not raw instrumentation. It changes primitive, object, and array fields and parameterized, void, and returning methods across instance and static members. It checks preserved compatible state and JVM-default values for newly added fields on an existing instance.

## Run

```bash
./gradlew :verification-runner:run --args="stock"
./gradlew :verification-runner:run --args="run"
```

Run from the repository root; on Windows PowerShell or Command Prompt, replace `./gradlew` with `.\gradlew.bat`. `stock` expects `CONTEXT_REBUILD applied=false` as a negative control. `run` requires JBR 21 or 25 with `-XX:+AllowEnhancedClassRedefinition` and expects `IN_PLACE_ENHANCED applied=true` with changed behavior on the pre-existing instance. Supply `--jbr` or `TRIUMPH_JBR_JAVA` when discovery needs an explicit JBR executable. The runner builds its agent and engine probe artifacts before execution.

This establishes an engine capability, not permission for arbitrary framework redefinition. Spring and Grails 9.0.0-M1+ adapters deny enhanced changes unless every structural class meets an explicit plain Java service or `@RestController` policy. Body-only companions don't need separate structural approval. Constructors and class initializers don't rerun on existing instances.

The [framework HTTP suites](../README.md) add framework refresh, identity, denial, and context-recovery checks. Never treat a reported applied outcome as sufficient when the observed behavior remains stale.
