# GitHub Copilot Repository Instructions

Read and follow [AGENTS.md](../AGENTS.md) and [CONTRIBUTING.md](../CONTRIBUTING.md) before making changes.

## Engineering standards

- Target Java 21 for source compilation; active reload proofs require JetBrains Runtime (JBR) 21 (default) or 25 with `-XX:+AllowEnhancedClassRedefinition`.
- Keep changes focused on `1.0.x` without unrelated formatting or refactors.
- Java compilation treats lint warnings as errors.
- Keep framework-specific logic in `triumph-reload-grails` or `triumph-reload-spring` and shared policy/transaction logic in `triumph-reload-engine`.
- Unsupported or unproven structural changes must fail closed before class mutation.
- Every fix requires a regression test that fails before the fix and passes after it, verifying actual user-visible behavior (typically HTTP) rather than only an engine applied log.
- Do not run the full `proveScaleComparison` matrix until a narrow Triumph-only slice passes all stop rules in `AGENTS.md`.

## Documentation and copy standards

- Never use em dashes or en dashes anywhere in Markdown, AsciiDoc, comments, PR descriptions, or UI strings. Use regular hyphens (`-`), colons, commas, or parentheses.
- Put a blank line before and after every Markdown block element.
- Never claim "sub-second" reloading across all edit types, and always keep positioning strictly development-time only (never production).
- Never commit local absolute paths, credentials, private data, or anything under `internal-docs/`.
