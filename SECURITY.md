# Security Policy

## Supported Versions

Security fixes target both maintained lines. Use the latest release of your line. While a line has no final release yet, that is its latest release candidate or milestone.

| Line | Frameworks | Security fixes |
| --- | --- | --- |
| `2.0.x` | Grails 9, Spring Boot 4.2 | Yes |
| `1.0.x` | Grails 8, Spring Boot 4.1 | Yes |
| Older releases and other branches | | No |

## Report a Vulnerability Privately

Use [GitHub private vulnerability reporting](https://github.com/triumphreload/triumph-reload/security/advisories/new). Don't disclose vulnerabilities, exploit details, private source, or credentials in a public issue or pull request.

Include the affected version, JBR/Java and framework versions, operating system, a minimal reproduction, expected and observed behavior, impact, and any suggested mitigation. Remove credentials and personal or machine-identifying data. Keep the report private while maintainers investigate and coordinate a fix and disclosure.

Triumph Reload compiles and executes development source and can replace classes and framework contexts. Run it only against trusted local development projects, not as a production hot-patching service. Treat source trees, compiler inputs, agent configuration, and reload output as executable code, not untrusted content.
