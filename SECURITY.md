# Security Policy

## Supported Versions

Security fixes target the `1.0.x` line. Use the latest available 1.0.x release, or the latest release candidate while 1.0.0 is in release-candidate testing. Other development lines and older releases aren't supported security targets.

## Report a Vulnerability Privately

Use [GitHub private vulnerability reporting](https://github.com/triumphreload/triumph-reload/security/advisories/new). Don't disclose vulnerabilities, exploit details, private source, or credentials in a public issue or pull request.

Include the affected version, JBR/Java and framework versions, operating system, a minimal reproduction, expected and observed behavior, impact, and any suggested mitigation. Remove credentials and personal or machine-identifying data. Keep the report private while maintainers investigate and coordinate a fix and disclosure.

Triumph Reload compiles and executes development source and can replace classes and framework contexts. Run it only against trusted local development projects, not as a production hot-patching service. Treat source trees, compiler inputs, agent configuration, and reload output as executable code, not untrusted content.
