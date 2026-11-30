# Isolate as an MCP server

Any agent that speaks the [Model Context Protocol](https://modelcontextprotocol.io) can use Isolate
without an SDK: Claude Code, Claude Desktop, Cursor, VS Code, Windsurf, and agent frameworks with MCP
support. The agents get seven tools that give them a **shared, transactional scratchpad**. Two agents
editing the same plan, ticket or budget can no longer silently overwrite each other.

## Connect

Start the server once (every agent must talk to the **same** server, or they won't see each other):

```bash
docker run -p 127.0.0.1:7070:7070 -v isolate-data:/data ghcr.io/tathagata1010/isolate
```

**Clients with HTTP transport** (recommended) point at `http://localhost:7070/mcp`:

```bash
# Claude Code
claude mcp add --transport http isolate http://localhost:7070/mcp
```

```json
// Cursor (.cursor/mcp.json), VS Code (.vscode/mcp.json) and similar
{ "mcpServers": { "isolate": { "url": "http://localhost:7070/mcp" } } }
```

With an API key, add the header `Authorization: Bearer <key>` in the client's config
(for Claude Code: `--header "Authorization: Bearer $ISOLATE_API_KEY"`).

**Clients that only speak stdio** (Claude Desktop and others) run the bridge from the `isolate-tx` npm
package, which forwards to the shared server. It needs Node.js 18+ and nothing else:

```json
{
  "mcpServers": {
    "isolate": {
      "command": "npx",
      "args": ["-y", "isolate-tx", "mcp"],
      "env": { "ISOLATE_URL": "http://localhost:7070" }
    }
  }
}
```

Add `"ISOLATE_API_KEY": "<key>"` to `env` if the server requires a key. Isolate is also listed in the
[MCP Registry](https://registry.modelcontextprotocol.io) as `io.github.tathagata1010/isolate-tx`.

With a JDK instead of Node, the server jar has the same bridge:
`"command": "java", "args": ["-jar", "/path/to/isolate-server.jar", "mcp", "--url", "http://localhost:7070"]`.

## Tools

| Tool | What it does |
|---|---|
| `begin_transaction` | Starts a transaction (`agent`, optional `isolation`, `policy`, `retry_of`, `idle_timeout_ms`). Returns `txId` |
| `read_keys` | Reads keys at the transaction's snapshot; missing keys are `null` |
| `write_keys` | Buffers writes (`null` deletes); invisible to others until commit |
| `queue_effect` | Queues a configured webhook (email, refund...) that fires only if the commit succeeds |
| `commit_transaction` | Validates and commits, or reports the conflict |
| `abort_transaction` | Throws the attempt away |
| `get_value` | Reads the latest committed value outside a transaction (look, don't decide) |

The server also sends `instructions` on `initialize` that teach the model the read → decide → write →
commit loop, and every conflict comes back with a hint: *"another agent changed data you used: begin
again with `retry_of`, read again, redo your decision with the new values."* That last part matters:
an agent that retries with the values it read before would make the same stale decision.

## Example: two Claude Code subagents sharing a plan

Prompt both subagents with something like:

> Keep the shared task list in Isolate under the key `project/tasks` (a JSON array). To claim a task:
> begin a transaction, read the key, pick an unclaimed task, write the list back with your name on it,
> and commit. If the commit reports a conflict, start over with fresh reads.

Without Isolate, both subagents can read the same list, claim the same task, and the second write
wins. With it, the second commit fails, that agent re-reads, and it claims a different task.

## Transport details

- Streamable HTTP, JSON-response flavor: each `POST /mcp` carries one JSON-RPC message and gets one
  JSON response; notifications get `202 Accepted`. No SSE stream (`GET /mcp` returns 405).
- Protocol versions `2025-06-18`, `2025-03-26` and `2024-11-05` are accepted.
- Tool calls run on the same `TxService` as the HTTP API, so MCP and SDK agents can work on the same
  keys at the same time and see each other's commits.
