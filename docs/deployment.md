# Running Isolate in production

## Shapes

| You have | Run |
|---|---|
| A Java service with agents in-process | The library (`isolate-core`), optionally with `isolate-jdbc` for storage |
| Agents in Python, TypeScript, Go... or several services | `isolate-server` (Docker image or jar) and the HTTP clients |
| MCP-capable agents (Claude Code, Cursor...) | `isolate-server`, connect to `/mcp` |

## Docker

```bash
docker run -d --name isolate -p 7070:7070 -v isolate-data:/data \
  -e ISOLATE_API_KEY="$(openssl rand -hex 32)" \
  -e ISOLATE_EFFECTS="issue-refund=https://payments.internal/refund" \
  -e ISOLATE_WEBHOOK_SECRET="$(openssl rand -hex 32)" \
  ghcr.io/tathagata1010/isolate
```

`docker compose up` starts the same thing plus a webhook echo service for local testing.

## Kubernetes

[`deploy/kubernetes/isolate.yaml`](../deploy/kubernetes/isolate.yaml) is a one-replica StatefulSet
with a persistent volume, probes, Prometheus annotations, and secrets for the API key and webhook
secret.

## Configuration

| Flag | Environment | Default | Notes |
|---|---|---|---|
| `--port` | `ISOLATE_PORT` | 7070 | |
| `--bind` | `ISOLATE_BIND` | 0.0.0.0 | Use `127.0.0.1` for a sidecar |
| `--data` | `ISOLATE_DATA_DIR` | `./isolate-data` (`/data` in the image) | `memory` for throwaway runs |
| `--fsync` | `ISOLATE_FSYNC` | true | Turning it off trades crash safety for speed |
| `--api-key` | `ISOLATE_API_KEY` | none | Strongly recommended outside localhost |
| `--effect name=url` | `ISOLATE_EFFECTS` | none | Repeatable; env form `a=url,b=url` |
| | `ISOLATE_WEBHOOK_SECRET` | none | Signs webhooks (`X-Isolate-Signature`) |
| `--node-id` | `ISOLATE_NODE_ID` | host name | Shown in logs, metrics and the log's epoch records |
| `--max-transactions` | `ISOLATE_MAX_TRANSACTIONS` | 10000 | Beyond it, `begin` returns 429 |

## Observability

- `GET /metrics`: Prometheus counters and gauges. The ones to alert on:
  - `isolate_up == 0`: this node was fenced.
  - `isolate_in_flight_commits` stays above 0: a webhook target or store is down.
  - `isolate_pending_background_work` growing: effects are being retried.
  - `rate(isolate_tokens_wasted_total[5m])`: money burned on aborted attempts. If it is high, switch hot
    paths to `policy: pessimistic` or `adaptive`.
- `GET /v1/stats`: the same numbers as JSON.
- `GET /healthz` and `/readyz`: 200 while serving, 503 once fenced.

## Security checklist

- Set `ISOLATE_API_KEY` and put the server behind TLS (ingress, service mesh, or a reverse proxy). The
  server speaks plain HTTP.
- Effects are configured on the server only. Agents name an effect; they can't supply a URL, so a
  prompt-injected agent can't make the server call arbitrary hosts.
- Verify `X-Isolate-Signature` in webhook receivers, and deduplicate on `Idempotency-Key`.
- Keys and values are opaque strings. Don't store secrets in them; they are kept in the log in plain text.
- `/healthz` and `/metrics` are unauthenticated by design. Don't expose them publicly.

## Limits of phase 1, stated plainly

- **One coordinator per log.** High availability today means a fast restart (StatefulSet, systemd):
  recovery replays the log and finishes in-flight commits, and epoch fencing stops a zombie from
  writing. Raft-replicated coordinators are on the roadmap ([ADR-003](adr/ADR-003-coordinator-ha.md)).
- **The server's built-in store is a view of the log.** Startup replays every committed write, so
  startup time and memory grow with history until log compaction ships. For large or long-lived data,
  use the library with `isolate-jdbc`, or keep the source of truth in your own system and use Isolate
  for coordination.
- **Single-region.** Cross-region transactions are not a goal for phase 1.

## Sizing

On a laptop-class machine (see [benchmark results](benchmark-results.md)): about 5,900 durable commits/s
with fsync and 8 concurrent committers (p99 1.8 ms), and 450k/s in memory. Over HTTP, the network round
trips dominate: plan on roughly 1–3 ms per call on localhost. Agent think time (seconds) dwarfs both.
