# Security Policy

## Reporting a vulnerability

Please **do not open a public issue** for security problems. Use GitHub's
[private vulnerability reporting](https://github.com/tathagata1010/isolate-tx/security/advisories/new)
instead. You can expect an acknowledgment within 3 working days and a fix or mitigation plan within 30.

## Supported versions

Isolate is pre-1.0. Security fixes go into the latest release only.

## Scope worth reporting

- Isolation or atomicity violations (lost updates, write skew under `serializable`, effects sent for
  aborted transactions, writes from a fenced coordinator accepted).
- Authentication bypass on `/v1` or `/mcp`.
- Ways to make the server call a URL that was not configured as an effect.
- Log corruption that recovery accepts silently.

## Hardening guidance

See the security checklist in [docs/deployment.md](docs/deployment.md#security-checklist).
