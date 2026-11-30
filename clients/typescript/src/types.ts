/**
 * Isolation level of a transaction. `snapshot` is the server default; use `serializable` when the
 * agent's decision depends on values it read but does not write (budgets, on-call rosters).
 */
export type Isolation = "read_committed" | "snapshot" | "serializable";

/**
 * Concurrency policy. `optimistic` validates at commit, `pessimistic` locks keys on read,
 * `adaptive` locks only hot keys when many tokens are at stake.
 */
export type Policy = "optimistic" | "pessimistic" | "adaptive";

/** Options for `Isolate.begin`. Mirrors the body of `POST /v1/tx`. */
export interface TxOptions {
  /** Who runs the transaction, e.g. `"refund-agent"`. Shows up in metrics and audit. */
  agent: string;
  /** Isolation level. Server default: `"snapshot"`. */
  isolation?: Isolation;
  /** Concurrency policy. Server default: `"optimistic"`. */
  policy?: Policy;
  /** Tokens the agent expects to spend per attempt; drives the `adaptive` policy. */
  expectedTokens?: number;
  /** Longest wait for one lock, in ms (`pessimistic`, `adaptive`). Server default: 5000. */
  lockTimeoutMs?: number;
  /** Server aborts the transaction after this many ms without a request. Default 30000, max 600000. */
  idleTimeoutMs?: number;
  /** `txId` of the attempt this one retries, so it keeps its wound-wait age. */
  retryOf?: string;
}

/** Options for `Isolate.run`: everything in {@link TxOptions} plus retry control. */
export interface RunOptions extends TxOptions {
  /** Total attempts, including the first, before the last abort is rethrown. Default 8. */
  maxAttempts?: number;
}

/** Result of a successful commit (`POST /v1/tx/{txId}/commit`). */
export interface CommitResult {
  /** Id of the committed transaction. */
  txId: string;
  /** Commit timestamp (a 64-bit value, so a string). */
  commitTs: string;
  /** True if the transaction wrote nothing. */
  readOnly: boolean;
  /** True if writes are durable but not yet applied to the store. */
  applyPending: boolean;
  /** Number of after-commit effects not yet delivered. */
  pendingEffects: number;
  /** `!applyPending && pendingEffects === 0`: everything the commit implies has happened. */
  complete: boolean;
}

/** Transaction state, as returned by `GET /v1/tx/{txId}`. */
export interface TxStatus {
  /** Transaction id. */
  txId: string;
  /** `"ACTIVE"`, `"COMMITTED"`, `"ABORTED"`, or another server state. */
  status: string;
  /** Agent name given at begin. */
  agent: string;
  /** Snapshot timestamp (string). */
  snapshotTs: string;
  /** Tokens recorded so far for this attempt (string). */
  tokens: string;
  /** Any extra fields the server includes. */
  [extra: string]: unknown;
}

/** Response of `GET /healthz`. */
export interface Health {
  /** `"ok"` when the node is serving. */
  status: string;
  /** Coordinator epoch (string). */
  epoch: string;
  /** Id of this server node. */
  nodeId: string;
  /** Any extra fields the server includes. */
  [extra: string]: unknown;
}

/**
 * Response of `GET /v1/stats`: commits, aborts by reason, retries, useful vs. wasted tokens,
 * latency percentiles and active transactions. The exact fields are defined by the server.
 */
export type Stats = Record<string, unknown>;

/** Minimal `fetch` signature this client needs. The global `fetch` of every modern runtime fits. */
export type FetchLike = (
  input: string,
  init?: {
    method?: string;
    headers?: Record<string, string>;
    body?: string;
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    signal?: any;
  },
) => Promise<{ status: number; text(): Promise<string> }>;

/** Options for `new Isolate()`. */
export interface IsolateOptions {
  /**
   * Server base URL. Default: `process.env.ISOLATE_URL` when available, else `http://localhost:7070`.
   */
  url?: string;
  /** API key, sent as `Authorization: Bearer <key>`. Default: `process.env.ISOLATE_API_KEY` if set. */
  apiKey?: string;
  /** Per-request timeout in ms. Default 30000. Set 0 to disable. */
  timeoutMs?: number;
  /** Custom `fetch` implementation (for tests, proxies, or runtimes without a global `fetch`). */
  fetch?: FetchLike;
}
