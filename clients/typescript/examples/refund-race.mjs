// Two support agents approve a $70 refund from the same $100 budget at the same time.
//
//   docker run -p 127.0.0.1:7070:7070 ghcr.io/tathagata1010/isolate
//   npm run build && node examples/refund-race.mjs
//
// With read_committed both approve ($140 sent). With serializable the second agent's commit
// conflicts, `iso.run` retries it against the new $30 balance, and it declines.
//
// Refunds are queued with tx.afterCommit("issue-refund", ...). If the server has no `issue-refund`
// effect configured, the example notes it and counts refunds from the store instead.

import { Isolate, IsolateError } from "isolate-tx";

const iso = new Isolate(); // ISOLATE_URL or http://localhost:7070
const REFUND_CENTS = 7000;
const THINK_MS = 300; // simulated LLM think time
let effectConfigured = true;

const dollars = (cents) => `$${(cents / 100).toFixed(2)}`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function supportAgent(name, isolation, prefix) {
  let attempts = 0;
  const decision = await iso.run({ agent: name, isolation }, async (tx) => {
    attempts++;
    const budget = Number(await tx.read(`${prefix}/budget`));
    await sleep(THINK_MS); // the agent "thinks" while the other one does the same
    if (budget < REFUND_CENTS) return "declined";

    await tx.write(`${prefix}/budget`, String(budget - REFUND_CENTS));
    await tx.write(`${prefix}/refund/${name}`, String(REFUND_CENTS)); // audit record
    if (effectConfigured) {
      try {
        await tx.afterCommit("issue-refund", { agent: name, cents: REFUND_CENTS });
      } catch (err) {
        if (!(err instanceof IsolateError && err.code === "unknown_effect")) throw err;
        effectConfigured = false;
      }
    }
    return "approved";
  });
  return { name, decision, retries: attempts - 1 };
}

async function scenario(isolation) {
  const prefix = `demo/refund-race/${Date.now()}-${isolation}`;
  await iso.run({ agent: "setup" }, (tx) => tx.write(`${prefix}/budget`, "10000"));

  const agents = await Promise.all([
    supportAgent("agent-1", isolation, prefix),
    supportAgent("agent-2", isolation, prefix),
  ]);

  const balance = Number(await iso.get(`${prefix}/budget`));
  let refunded = 0;
  for (const a of agents) refunded += Number((await iso.get(`${prefix}/refund/${a.name}`)) ?? 0);
  const issued = refunded / REFUND_CENTS;
  const retries = agents.reduce((n, a) => n + a.retries, 0);
  const ok = refunded + balance === 10000;

  console.log(
    `${isolation.toUpperCase().padEnd(15)} ${dollars(refunded)} refunded from a $100.00 budget; recorded balance ${dollars(balance)}`,
  );
  console.log(
    `${"".padEnd(15)} refunds issued: ${issued}; automatic retries: ${retries}; invariant: ${ok ? "PRESERVED" : "VIOLATED"}`,
  );
  for (const a of agents) console.log(`${"".padEnd(15)}   ${a.name}: ${a.decision}`);
}

try {
  await iso.health();
  await scenario("read_committed");
  console.log();
  await scenario("serializable");
  if (!effectConfigured) {
    console.log(
      "\nNote: the server has no `issue-refund` effect, so refunds were counted from the store." +
        "\nStart it with ISOLATE_EFFECTS=issue-refund=https://your-endpoint to send real webhooks.",
    );
  }
} catch (err) {
  if (err instanceof IsolateError && (err.code === "network_error" || err.code === "timeout")) {
    console.error(`Could not reach an Isolate server at ${iso.url}.`);
    console.error("Start one with:  docker run -p 127.0.0.1:7070:7070 ghcr.io/tathagata1010/isolate");
    console.error("or point ISOLATE_URL at a running server.");
    process.exitCode = 1;
  } else {
    throw err;
  }
}
