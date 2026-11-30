# Isolate launch film: storyboard

**Length:** 90 s · **Format:** 1920×1080, 30 fps, H.264 · **Sound:** designed to work muted (social
autoplay), with an optional music bed added in an editor.

**Tone:** confident, calm, precise. Apple-keynote pacing for type, Stripe/Linear-style UI. One idea per
beat; every number on screen is real (from `docs/benchmark-results.md`). No hype words ("revolutionary",
"game-changing"). Short sentences.

**Visual language:** near-black stage with a faint grid; violet→teal brand gradient (`gradients.brand`)
for the product; red→orange (`gradients.danger`) only for the bug. Agent A is always sky blue
(`colors.agentA`), agent B always pink (`colors.agentB`). Money is gold (`colors.money`). Big kinetic
type, frosted panels, springs, never linear motion. Leave breathing room: nothing within 120 px of the
frame edge.

**Facts the film may state** (all verified in the repo):
- Two agents, $100 budget, each approves a $70 refund → $140 refunded without Isolate; $70 with it.
  The second agent retries with fresh data, sees $30 and declines.
- Benchmark: pessimistic policy wasted **0%** tokens (textbook wound-wait wasted **89%** before the fix);
  READ_COMMITTED lost **374 of 400** updates; durable group commit **5,926 commits/s**, p99 **1.8 ms**;
  **0** runtime dependencies; **209** tests.
- Effects (refunds, emails, webhooks) are held until commit, sent once with an idempotency key, never
  for aborted attempts.
- Works from Python (`pip install isolate-tx`), TypeScript (`npm i isolate-tx`), Java, any language
  over HTTP, and MCP (`claude mcp add --transport http isolate http://localhost:7070/mcp`).
- `docker run -p 7070:7070 ghcr.io/tathagata1010/isolate`
- github.com/tathagata1010/isolate-tx · MIT licensed · open source.
- Framework names may appear as plain text chips (LangGraph, CrewAI, OpenAI Agents SDK, Vercel AI SDK,
  Mastra, Claude Code, Cursor). **No third-party logos.**

---

## 1. ColdOpen (0:00–0:05)
Black. A single line types in the center, monospace: `two agents. one $100 budget.` Then a soft
pulse; the line lifts and a second line fades in, larger, display font: **"What could go wrong?"**

## 2. TheBug (0:05–0:19)
Two AgentCards side by side (Support Agent A blue, Support Agent B pink). Center top: a shared
"Refund budget" panel showing **$100** in gold.
- Both cards: status `read budget → $100` (arrows/beam from the budget panel to each card).
- Both start **thinking** (shimmer), token counters climb to ~4,200.
- Both decide: status `approve $70 refund` and each fires a gold "$70" chip that flies out to the
  bottom to a "Refunds sent" tray.
- Budget panel writes `$30` (looks fine!) while the tray counter reads **$140 sent**.
- Red stamp across the tray: **"$140 out of a $100 budget"**, the budget panel gets a red outline.
- Caption at the bottom: "Both agents read before either wrote. **Lost update.**"

## 3. WhyItHappens (0:19–0:27)
Kinetic type over a timeline diagram. Two horizontal lanes (A and B) with bars: `read` → long
`thinking (seconds, $$$)` → `write`. The thinking bars overlap; a red bracket highlights the overlap.
Headline sequence: "Agents read." / "Think for seconds." / "Then write." then "Frameworks decide **who
runs when.**" / "Nothing protects **what they share.**"

## 4. LogoReveal (0:27–0:33)
Everything clears. The LogoMark's two squares start overlapping, then slide apart into their lanes
(isolation) with the bridge appearing. Wordmark "Isolate" resolves. Under it: **"Transactions for AI
agents."** Brand glow swells, background tint shifts from red to violet.

## 5. TheFix (0:33–0:49)
The same scene as TheBug, now with an "Isolate" shield panel between the agents and the budget.
- Both read $100 from one snapshot, think, approve.
- Agent A commits → green check, budget becomes $30, one $70 chip goes to the tray, **but only after
  the commit** (an envelope waits behind a gate labelled `held until commit`, then passes).
- Agent B commits → the shield flashes: **CONFLICT: budget changed since you read it.** Status: `retry
  with fresh data`. Agent B re-reads **$30**, thinks briefly, status `declined: insufficient budget`.
- Tray: **$70 sent**. Green stamp: **"Budget preserved."** Caption: "Conflicts are caught at commit.
  The step re-runs on fresh data."

## 6. HowYouUseIt (0:49–1:03)
"Wrap the step that reads, decides and writes." A CodeWindow types the Python example (≈10 lines,
`iso.run(approve_refund, agent=..., isolation="serializable")`), highlighting `tx.after_commit`. Then
it slides left and smaller as tabs flip to TypeScript (same logic), then a Terminal with the MCP
one-liner. Chips: `Python`, `TypeScript`, `Java`, `HTTP`, `MCP`.

## 7. Proof (1:03–1:12)
"Built like a database." Four StatTiles stagger in: **0%** tokens wasted (pessimistic policy, from 89%
with textbook locking) · **5,926** durable commits/s (fsync + group commit) · **1.8 ms** p99 commit ·
**0** runtime dependencies. Footer line, small mono: "Snapshot & serializable isolation · write-ahead
log · crash recovery · epoch fencing · 209 tests".

## 8. Everywhere (1:12–1:20)
"Fits the stack you already have." A constellation/grid of text chips that pop in with stagger:
LangGraph, CrewAI, OpenAI Agents SDK, Vercel AI SDK, Mastra, Claude Code, Cursor, Python, TypeScript,
Java, Docker, Kubernetes, PostgreSQL, Prometheus. Lines connect them to a central Isolate mark.

## 9. CallToAction (1:20–1:30)
Logo top. Three command lines type in turn: `docker run -p 7070:7070 ghcr.io/tathagata1010/isolate`,
`pip install isolate-tx`, `npm i isolate-tx`. Then the GitHub URL in gradient, and "Open source · MIT".
Final beat: everything fades except the logo and **"Let your agents share safely."** Hold 1.5 s, fade
to black.
