/**
 * Official TypeScript/JavaScript client for Isolate, a transaction server for concurrent AI agents.
 * Zero runtime dependencies; uses the global `fetch`.
 *
 * @packageDocumentation
 */
export { Isolate } from "./isolate.js";
export { Transaction, type TxState } from "./transaction.js";
export { isolateTool } from "./tool.js";
export {
  IsolateError,
  TxAbortedError,
  TransactionNotFoundError,
  UnauthorizedError,
  FencedError,
} from "./errors.js";
export { backoffDelay } from "./backoff.js";
export type {
  CommitResult,
  FetchLike,
  Health,
  Isolation,
  IsolateOptions,
  Policy,
  RunOptions,
  Stats,
  TxOptions,
  TxStatus,
} from "./types.js";
