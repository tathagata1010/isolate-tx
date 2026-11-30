/** Base delay for retry backoff, in ms. */
export const BACKOFF_BASE_MS = 10;
/** Upper bound for one retry delay, in ms. */
export const BACKOFF_CAP_MS = 1000;

/**
 * Exponential backoff with full jitter: a random delay in `[0, min(cap, base * 2^(retry-1)))`.
 * `retry` is 1 for the first retry. `random` is injectable for tests.
 */
export function backoffDelay(retry: number, random: () => number = Math.random): number {
  const ceiling = Math.min(BACKOFF_CAP_MS, BACKOFF_BASE_MS * 2 ** Math.max(0, retry - 1));
  return Math.floor(random() * ceiling);
}

/** @internal Promise-based sleep. */
export function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}
