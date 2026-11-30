# Using Isolate with agent frameworks

Isolate doesn't replace your framework. It sits under the tools and nodes that touch shared state. The
pattern is always the same:

> Wrap the step that **reads shared state, decides, and writes** in one transaction. Put irreversible
> actions in `after_commit`. Let the client retry the whole step on a conflict, with fresh reads.

The snippets below are illustrative patterns built on the official clients. They are not official
integrations maintained by those frameworks.

## LangGraph (Python)

```python
from isolate_tx import Isolate
iso = Isolate()

def approve_refund(state):
    def step(tx):
        budget = int(tx.read(f"budgets/{state['account']}") or 0)
        decision = llm_decide(state, budget)          # your LLM call, inside the transaction
        if decision.approve and budget >= decision.amount:
            tx.write(f"budgets/{state['account']}", str(budget - decision.amount))
            tx.after_commit("issue-refund", {"account": state["account"], "amount": decision.amount})
        return decision
    decision = iso.run(step, agent="refund-node", isolation="serializable")
    return {"decision": decision.model_dump()}

graph.add_node("approve_refund", approve_refund)
```

## CrewAI (Python)

```python
from crewai.tools import tool
from isolate_tx import Isolate
iso = Isolate()

@tool("Claim a ticket")
def claim_ticket(ticket_id: str, agent_name: str) -> str:
    """Claims a support ticket so no other agent works on it."""
    def step(tx):
        owner = tx.read(f"tickets/{ticket_id}/owner")
        if owner:
            return f"already claimed by {owner}"
        tx.write(f"tickets/{ticket_id}/owner", agent_name)
        return "claimed"
    return iso.run(step, agent=agent_name)
```

## OpenAI Agents SDK (Python)

```python
from agents import function_tool
from isolate_tx import Isolate
iso = Isolate()

@function_tool
def reserve_seat(flight: str, seat: str, passenger: str) -> str:
    def step(tx):
        if tx.read(f"flights/{flight}/{seat}"):
            return "taken"
        tx.write(f"flights/{flight}/{seat}", passenger)
        tx.after_commit("send-email", {"to": passenger, "seat": seat})
        return "reserved"
    return iso.run(step, agent="booking-agent")
```

## Vercel AI SDK (TypeScript)

```ts
import { tool } from "ai";
import { z } from "zod";
import { Isolate, isolateTool } from "isolate-tx";

const iso = new Isolate();

export const updateInventory = tool({
  description: "Reserve units of a product",
  parameters: z.object({ sku: z.string(), units: z.number() }),
  execute: isolateTool(iso, { agent: "inventory-agent", isolation: "serializable" },
    async (tx, { sku, units }) => {
      const stock = Number((await tx.read(`stock/${sku}`)) ?? 0);
      if (stock < units) return { ok: false, stock };
      await tx.write(`stock/${sku}`, String(stock - units));
      return { ok: true, remaining: stock - units };
    }),
});
```

## LangGraph.js, Mastra and the OpenAI Agents SDK for JS

Same shape: call `isolateTool(iso, options, fn)` and pass the result wherever the framework expects an
async `execute`/`invoke` function, or call `iso.run(options, async (tx) => …)` inside a node.

## Agents that can't run code: MCP

If your agents run inside Claude Code, Claude Desktop, Cursor or another MCP client, give them the
[MCP server](mcp.md) instead. No code needed.

## Java (in-process)

```java
isolate.run(TxOptions.serializable("refund-agent"), tx -> {
    long budget = Long.parseLong(tx.read(BUDGET).orElse("0"));
    if (budget >= 7_000) {
        tx.write(BUDGET, Long.toString(budget - 7_000));
        tx.afterCommit("issue-refund", "7000");
    }
    return null;
});
```

## Where the LLM call goes

| Put the LLM call... | When |
|---|---|
| **Inside** the transaction (as above) | The decision depends on shared state. A conflict re-runs the call with fresh data. You pay for the retry, which the token metrics show |
| **Before** it, then validate inside | The call is expensive and the state rarely changes. Re-check the assumptions inside the transaction and abort if they no longer hold |
| Use `policy: pessimistic` | Many agents fight over the same keys. They wait instead of retrying, so no tokens are wasted (0% in the [benchmark](benchmark-results.md)) |
