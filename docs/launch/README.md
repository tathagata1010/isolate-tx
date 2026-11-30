# Launch kit

Everything needed to put Isolate in front of developers. Numbers here come from
[benchmark-results.md](../benchmark-results.md); re-run the benchmark before quoting them.

## Before launch (one afternoon)

- [ ] Tag `v0.1.0`. The release workflow publishes the jar, the GHCR image, PyPI and npm (set up
      trusted publishing on PyPI and npm first, and confirm the `isolate-tx` names are free).
- [ ] Make the GHCR package public (GitHub → Packages → isolate → Package settings).
- [ ] Repository settings: description *"Transactions for AI agents: stop concurrent agents from
      overwriting each other. HTTP, MCP, Python, TypeScript, Java."*, website = README, topics:
      `ai-agents multi-agent llm mcp transactions concurrency langgraph crewai distributed-systems mvcc`.
- [ ] Upload a social preview image (Settings → Social preview): the refund before/after.
- [ ] Upload the launch film: drag `video/out/isolate-launch-web.mp4` (5.8 MB) into the README editor on
      GitHub to embed it at the top, and post `video/out/isolate-launch.mp4` (full quality) to YouTube /
      X / LinkedIn with `video/out/isolate-poster.png` as the thumbnail. Rebuild with `cd video && npm run render`
      ([video/README.md](../../video/README.md)).
- [ ] Optional terminal GIF with [`demo.tape`](demo.tape) (`vhs docs/launch/demo.tape`).
- [ ] Enable Discussions; pin a "Show us your agents" thread.
- [ ] Open 5–10 `good first issue`s: Go client, Rust client, Testcontainers for Postgres/MySQL,
      LangGraph example repo, OpenTelemetry spans.

## Where to post (spread over a week, not one day)

| Day | Where | Angle |
|---|---|---|
| 1 | Hacker News (Show HN) | The engineering story: lazy wound-wait, 89% → 0% wasted tokens |
| 1 | X / Bluesky thread | The $140-from-$100 refund bug, with the GIF |
| 2 | r/LangChain, r/LocalLLaMA, r/AI_Agents | "Your multi-agent app has a race condition" + Python snippet |
| 3 | LinkedIn | Business angle: agents that move money need transactions |
| 4 | MCP registries and directories, awesome-mcp-servers, awesome-ai-agents | MCP server listing |
| 5 | dev.to / Hashnode blog post | Long form, see outline below |
| 6 | r/java, r/programming | Group commit 648 → 5,926 commits/s, virtual threads, zero dependencies |

Reply to every comment in the first 48 hours. Turn good questions into FAQ entries.

## Show HN

**Title:** Show HN: Isolate – transactions for AI agents (stops agents overwriting each other)

**Text:**

> When two agents read the same data, think for a few seconds, and write, one silently overwrites the
> other. In my test, two support agents each approved a $70 refund from a $100 budget, and $140 went
> out. Agent frameworks orchestrate who runs when, but nothing stops two agents acting on data that
> changed under them.
>
> Isolate is a transaction manager for that. You wrap the step that reads, decides and writes;
> conflicts are caught at commit and the step is retried with fresh data. Emails, refunds and webhooks
> are held until commit and sent once with an idempotency key, so an aborted attempt never sends
> anything. It runs as a server (HTTP + MCP) with Python and TypeScript clients, or embedded in Java.
>
> The part I found most interesting: in databases an abort costs microseconds, but for an agent it
> throws away paid LLM tokens. Textbook wound-wait locking wasted 89% of tokens under contention in my
> benchmark. It wounds lock holders right after they've paid for their LLM call. Wounding only
> holders that are themselves blocked (the only ones that can form a deadlock) took that to 0%. The
> repo has the ADRs, two adversarial review rounds, and the benchmark.
>
> Limits: one coordinator per log for now (fencing makes failover safe, Raft is on the roadmap),
> isolation is per key (no predicate locks yet). I'd love feedback on the API and on what your agents
> actually share.

## X / Bluesky thread

1. Your multi-agent system has a race condition. Two agents, one $100 budget, each approves a $70
   refund. Both read $100. $140 goes out. The balance says $30, so nothing looks wrong. 🧵
2. Agent frameworks decide who runs when. None of them stop two agents from acting on data that
   changed under them. Databases fixed this decades ago with transactions. Agents never got them.
3. So I built Isolate: transactions for AI agents. Wrap the read → think → write step. Conflicts are
   caught at commit and the step re-runs with fresh data. Refunds and emails fire only after commit,
   once.
4. The twist: an abort in a database costs microseconds. For an agent it burns the tokens it paid
   for. Textbook locking wasted 89% of tokens in my benchmark. A small change to wound-wait took it to 0%.
5. `docker run -p 127.0.0.1:7070:7070 ghcr.io/tathagata1010/isolate`, then `pip install isolate-tx` or
   `npm i isolate-tx`. There's an MCP server for Claude Code and Cursor too. MIT licensed: <link>

## Blog post outline: "Your agents need transactions"

1. The refund bug, with the demo output.
2. Why it happens: lost update and write skew, in pictures (`docs/diagrams/anomalies.svg`).
3. Why "just use a lock" isn't enough: lock expiry, write skew, side effects on failure.
4. The commit point, the outbox, and why effects wait.
5. Pricing aborts in tokens: optimistic vs. pessimistic vs. adaptive, with the benchmark table.
6. The wound-wait story: 89% → 0%.
7. Using it from LangGraph, Vercel AI SDK, and MCP (from `docs/integrations.md`).
8. Limits and roadmap. Ask for feedback.
