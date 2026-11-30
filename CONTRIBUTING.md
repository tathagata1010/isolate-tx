# Contributing to Isolate

Thanks for helping. Bug reports, docs fixes, new clients and adapters are all welcome.

## Repository map

| Path | What | Build and test |
|---|---|---|
| `isolate-core` | The transaction engine (Java 21, zero dependencies) | `mvn -pl isolate-core test` |
| `isolate-jdbc` | SQL storage adapter | `mvn -pl isolate-jdbc -am test` |
| `isolate-server` | HTTP + MCP server | `mvn -pl isolate-server -am test` |
| `isolate-cli` | The refund demo | `mvn -pl isolate-cli -am test` |
| `isolate-bench` | Benchmarks | `mvn -pl isolate-bench -am exec:java` |
| `clients/python` | Python client (zero dependencies) | `cd clients/python && python -m unittest discover -s tests` |
| `clients/typescript` | TypeScript client (zero runtime dependencies) | `cd clients/typescript && npm ci && npm test` |

`mvn verify` builds and tests every Java module. Start with [the code guide](docs/04-code-guide.md):
it gives a 30-minute reading order through the engine.

## Ground rules

- **Correctness first.** Every change to the engine needs a test that fails without it. Concurrency
  bugs need a test that reproduces the interleaving, not just the happy path.
- **No new runtime dependencies** in `isolate-core`, `isolate-jdbc`, `isolate-server` or the clients.
  Test dependencies are fine.
- **Decisions are written down.** A change to a guarantee, a protocol or a default comes with an ADR in
  `docs/adr/` (copy an existing one) and updates to the HLD/LLD.
- **Numbers come from the benchmark.** If you claim a speed-up, include before/after output of
  `isolate-bench`.
- Keep the code readable for the next person: small classes, comments that say *why*.

## Pull requests

1. Open an issue first for anything bigger than a bug fix, so we can agree on the approach.
2. Keep PRs focused; one concern each.
3. CI must be green: Java, both clients, the end-to-end examples and the Docker build.

## Good first contributions

- A client for another language (Go, Rust, Ruby, C#) following [the HTTP API](docs/http-api.md).
  The Python client is a small, readable reference.
- Run `JdbcResourceAdapterTest` against PostgreSQL or MySQL with Testcontainers and add it to CI.
- Examples for your favorite agent framework in `docs/integrations.md`.

By contributing you agree that your contributions are licensed under the MIT License.
