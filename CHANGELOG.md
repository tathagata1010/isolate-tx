# Changelog

All notable changes are listed here. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/)
and the project uses [Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added
- `isolate-server`: HTTP + JSON API, idle-transaction reaper, `retryOf` for fair retries, webhook
  effects with HMAC signatures and idempotency keys, Prometheus `/metrics`, health checks, API keys.
- MCP server at `/mcp` (Streamable HTTP) and a stdio bridge (`isolate-server mcp`).
- Python client `isolate-tx` (sync and async, zero dependencies).
- TypeScript client `isolate-tx` (Node, Bun, Deno, edge runtimes; zero runtime dependencies).
- `isolate-jdbc`: SQL storage adapter with fenced, idempotent writes.
- Docker image, docker-compose playground, Kubernetes manifest, CI and release workflows.
- `Isolate.beginRetry` and `AgentTransaction.abortReason` in the core API.

## [0.1.0] - initial engine
- MVCC snapshots, snapshot and serializable isolation, optimistic / pessimistic / adaptive policies,
  lazy wound-wait, sagas, transactional outbox, file log with group commit, epoch fencing, recovery.
