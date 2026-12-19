# Architecture

Triumph Reload is a development-time reload engine for Grails 8.0.0+ and Spring Boot applications. Sources target Java 21. Active reload requires JetBrains Runtime (JBR) 21 or 25 and `-XX:+AllowEnhancedClassRedefinition`; JBR 21 is the default. Gradle can run on another compatible JDK because the plugin selects the application toolchain.

## Modules

| Module | Responsibility |
| --- | --- |
| `triumph-reload-core` | Class-file shapes, deltas, classification, tier decisions, and lifecycle contracts |
| `triumph-reload-browser` | Local browser refresh and compile-error overlay, active only while Triumph is attached |
| `triumph-reload-watch` | Framework-neutral source watching and debounced batches |
| `triumph-reload-agent` | Instrumentation capture, runtime capability checks, and class redefinition |
| `triumph-reload-engine` | Compilation, source ownership and reference indexing, policy gates, output publication, and reload transactions |
| `triumph-reload-spring` | Spring singleton policies, resource-cache refresh, and context replacement |
| `triumph-reload-grails` | Grails artefact policies, GSP/i18n refresh, GORM-aware context replacement, and native-watcher ownership |
| `triumph-reload-gradle` | Plugin configuration, JBR toolchains, agent wiring, and development launch tasks |
| `verification-runner` | Portable engine checks, HTTP proof suites, comparison harness, and publication checks |
| `samples` | Spring and Grails fixtures, scale comparison, engine benchmark, and TCP proxy controls |
| `docs-site` | Antora documentation |

## Reload Flow

1. The watcher groups source and resource events after a quiet period. Overflow triggers a rescan against committed source content.
2. The engine compiles candidate Java or Groovy sources into isolated output. It compares class shapes and maps emitted classes to their owning sources.
3. Classification selects a tier. Framework adapters can require a higher tier; enhanced redefinition is denied unless every structural class passes an explicit policy.
4. The engine publishes candidate output and applies the selected operation under its reload transaction. Framework callbacks refresh affected metadata and caches.
5. The engine commits its source and class baseline only after the operation succeeds. Failed publication or replacement restores output and attempts recovery; an untrustworthy recovery requires a JVM restart rather than an applied result.

Body edits can compile only the changed source. Structural edits can expand through the published reference index, but unknown ownership, unsafe deltas, stale indexes, or failed subset compilation force full compilation or reject the candidate. A failed compile must never publish partial output.

## Tiers

| Tier | Operation | State implications |
| --- | --- | --- |
| 0, resource eviction | Publish eligible resources and clear their owning caches | Application objects remain |
| 1, `IN_PLACE` | Standard class redefinition for supported body changes | Existing identity and compatible state remain |
| 1.5, `IN_PLACE_ENHANCED` | JBR structural redefinition after framework approval | Existing identity remains within the proven policy |
| 2, `CONTEXT_REBUILD` | Replace the application loader and framework context | PID remains; beans and in-memory state can change |
| 3, JVM restart | Report changes that need a new process, including build/dependency changes | Caller must restart the application |

## Agent and Enhanced Policy

JBR supplies structural class evolution. Triumph's own `-javaagent` supplies `Instrumentation` access; it doesn't bundle HotswapAgent or Grails `gragent`. Packaging the libraries without enabling a reload launch is inert.

Spring and Grails adapters each provide service and plain Java `@RestController` policies. These require already-instantiated, unproxied beans and unambiguous controller resolution. The Spring singleton policy permits exactly `@Service` or exactly `@Component`, not repositories or mixed annotations. Approved changes may mix unannotated fields, methods, and constructors, including instance and static members. Changed member annotations or non-member class shape fail the enhanced gate.

Constructors and class initializers don't rerun on existing instances. New fields begin at JVM defaults, incompatible fields can lose values, and active frames can continue old bodies. Groovy structural changes, hierarchy changes, proxies, configuration, GORM mappings, and unsupported artefacts require a safer route. Passing a raw JBR capability probe doesn't establish framework safety.

## Framework Adapters

Spring refreshes supported resource and template caches and rebuilds contexts with fresh Boot ConfigData while retaining external configuration precedence. MVC resource-chain caches are decorated before publication with generation fences, so an old in-flight cache miss can't populate a new output generation. Unsupported cache implementations fail closed.

Grails refreshes artefact metadata only when needed and coordinates GSP and message-cache eviction. When enabled, Triumph owns compilation and disables the native development compiler/plugin watcher to avoid competing reloaders. It then notifies plugin watched resources after publication, skipping artefacts it already refreshed. Plugin refresh failures fail the reload. Paths outside Triumph's watched roots aren't preserved.

GORM uses JVM-static registries. Domain and affected artefact rebuilds close the previous Hibernate/GORM before registering the replacement. URL mapping discovery also needs exclusive handoff. Eligible other rebuilds can use a loopback port holder, but a bound port doesn't prove uninterrupted availability or preservation of in-flight requests. Context replacement isn't schema migration or in-place GORM identity preservation.

Runtime configuration uses `triumph.reload.*`, including `triumph.reload.attach`, `triumph.reload.source-roots`, and `triumph.reload.output-directory`. Gradle toolchain selection uses `-Ptriumph.reload.jbr-version=25` to override the default 21. See the [documentation](https://www.triumphreload.com/docs/) for the full configuration contract.

## Browser Feedback

The Spring and Grails auto-attach startup listeners register browser feedback before the servlet
context starts, only when the Triumph agent is present. Replacement contexts repeat registration.
Manual launchers must register `BrowserEndpoint.registerInitializer` before context refresh and wrap
their engine listener with `BrowserEndpoint.listener`. The Grails sample demonstrates this path.

Feedback defaults on for these development launches. Set `-Dtriumph.reload.browser.enabled=false`
to register nothing and retain the original engine listener, or set `-Dtriumph.reload.browser.path=/custom`
to change the default `/__triumph` prefix. The loopback-only `/__triumph/events` SSE endpoint emits
`reload` only after an applied terminal engine callback, `stylesheet` for CSS-only resource commits,
and `error` with diagnostics for failed or refused reloads. The dismissible client overlay clears on
the next success. Remote access cannot be enabled; forwarded address headers are not trusted.

Only bounded, unflushed synchronous HTML responses are instrumented. Compressed, streaming,
asynchronous, non-HTML, and oversized responses are passed through without injection. Applications
using CSP must permit the same-origin client script; the filter does not weaken CSP. Browser events
are best-effort development feedback, not an independent proof that framework state was applied.

The browser module participates in the same Maven publication, source/Javadoc, signing, and
architecture guard lists as the other product modules. Its servlet and Boot APIs are compile-only,
so no servlet container/API is imposed on non-web consumers. Adapters carry its small inert runtime
implementation, but the non-web attachment path does not load servlet classes or register web beans.
The architecture guard's module-list addition expands coverage; no forbidden-mechanism rule changed.

## Proof Harness

[Verification](verification/README.md) separates unit tests, engine probes, HTTP reload proofs, and four-way comparisons. HTTP proofs check changed behavior as well as PID, expected identity, and engine decisions. A successful log line with stale HTTP behavior is a failure.

The [results manifest](verification/results/README.md) links the retained October four-way comparison. Its full-Gradle HotSwap/DevTools compile path isn't an IntelliJ-style incremental compile baseline. Performance evidence must keep its fixture, timing boundary, sample count, and limitations attached to the numbers.

See [CONTRIBUTING.md](CONTRIBUTING.md) for module-scoped checks and the regression-test bar.
