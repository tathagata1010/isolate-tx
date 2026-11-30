import type { Isolate } from "./isolate.js";
import type { Transaction } from "./transaction.js";
import type { RunOptions } from "./types.js";

/**
 * Wrap a tool body so every call runs inside `iso.run` (commit on return, retry on conflict,
 * abort on throw). Returns a plain `(args) => Promise<R>` you can hand to any agent framework,
 * e.g. Vercel AI SDK `tool({ execute })`, a LangChain.js tool, or a Mastra tool.
 *
 * ```ts
 * const approveRefund = isolateTool(iso, { agent: "refund-agent", isolation: "serializable" },
 *   async (tx, { account, cents }: { account: string; cents: number }) => { ... });
 * await approveRefund({ account: "42", cents: 7000 });
 * ```
 */
export function isolateTool<A, R>(
  iso: Isolate,
  options: RunOptions,
  fn: (tx: Transaction, args: A) => Promise<R> | R,
): (args: A) => Promise<R> {
  return (args: A) => iso.run(options, (tx) => fn(tx, args));
}
